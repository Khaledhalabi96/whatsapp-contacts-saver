package com.khaledhalabi.contactsaver

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object BackupCrypto {
    data class Decrypted(val file: File, val format: Int)
    data class Header(val format: Int, val iv: ByteArray, val dataStart: Long)

    fun decrypt(
        context: Context,
        backupUri: Uri,
        crypt14KeyUri: Uri?,
        hexKey: String,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit
    ): Decrypted {
        val id = UUID.randomUUID().toString()
        val encrypted = File(context.cacheDir, "halabi-$id.backup")
        val plain = File(context.cacheDir, "halabi-$id.db")
        var aesKey: ByteArray? = null
        try {
            context.contentResolver.openInputStream(backupUri)?.use { input ->
                encrypted.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        checkCancelled(cancelled)
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > context.cacheDir.usableSpace) {
                            error("مساحة التخزين المؤقت غير كافية لمعالجة النسخة.")
                        }
                        output.write(buffer, 0, count)
                        copied += count
                        progress((copied / (copied + 1_000_000L) * 10).toInt().coerceIn(0, 10))
                    }
                    buffer.fill(0)
                }
            } ?: error("تعذر فتح ملف النسخة الاحتياطية.")

            RandomAccessFile(encrypted, "r").use { input ->
                val header = parseHeader(input)
                aesKey = when (header.format) {
                    15 -> deriveCrypt15Key(hexKey)
                    14 -> {
                        if (crypt14KeyUri == null) {
                            error("يتطلب ملف crypt14 ملف المفتاح الأصلي من واتساب، وليس مفتاح 64 رمزاً.")
                        }
                        readCrypt14Key(context, crypt14KeyUri)
                    }
                    else -> error("صيغة النسخة الاحتياطية غير مدعومة.")
                }
                checkCancelled(cancelled)
                decryptPayload(input, header, aesKey!!, plain, cancelled) { fraction ->
                    progress(10 + (fraction * 35).toInt().coerceIn(0, 35))
                }
                if (!plain.exists() || plain.length() < SQLITE_HEADER.size) {
                    error("الملف لا يحتوي على قاعدة بيانات صالحة.")
                }
                progress(45)
                return Decrypted(plain, header.format)
            }
        } catch (failure: Exception) {
            plain.delete()
            if (failure is InterruptedException) {
                throw failure
            }
            if (failure is IllegalStateException && failure.message == "تم إلغاء العملية.") {
                throw failure
            }
            throw IllegalStateException(
                failure.message ?: "تعذر فك تشفير النسخة. تحقق من المفتاح وسلامة الملف.",
                failure
            )
        } finally {
            aesKey?.fill(0)
            encrypted.delete()
        }
    }

    private fun parseHeader(file: RandomAccessFile): Header {
        if (file.length() < 32) error("ملف النسخة قصير أو غير صالح.")
        file.seek(0)
        val first = file.readUnsignedByte()
        var headerLength = (first and 0x7f).toLong()
        var prefixStart = 1L
        if (first and 0x80 != 0) {
            var shift = 7
            var byte: Int
            do {
                if (shift >= 35) error("طول ترويسة النسخة غير صالح.")
                byte = file.readUnsignedByte()
                headerLength = headerLength or ((byte and 0x7f).toLong() shl shift)
                shift += 7
            } while (byte and 0x80 != 0)
            prefixStart = file.filePointer
        } else {
            val marker = file.readUnsignedByte()
            if (marker == 1) prefixStart = 2L
        }
        if (headerLength < 1L || headerLength > 4096L || prefixStart + headerLength > file.length()) {
            error("طول ترويسة النسخة غير صالح.")
        }
        val prefix = ByteArray(headerLength.toInt())
        file.seek(prefixStart)
        file.readFully(prefix)
        val fields = Proto.fields(prefix)
        val iv15 = fields.firstOrNull { it.number == 3 && it.bytes != null }
            ?.bytes?.let { Proto.fields(it).firstOrNull { field -> field.number == 1 }?.bytes }
        val iv14 = fields.firstOrNull { it.number == 2 && it.bytes != null }
            ?.bytes?.let { Proto.fields(it).firstOrNull { field -> field.number == 5 }?.bytes }
        val iv = iv15 ?: iv14 ?: error("لم يتم التعرف على ترويسة crypt14 أو crypt15.")
        if (iv.size != 16) error("قيمة IV في ترويسة النسخة غير صالحة.")
        val format = if (iv15 != null) 15 else 14
        return Header(format, iv, prefixStart + headerLength)
    }

    private fun deriveCrypt15Key(value: String): ByteArray {
        if (!value.matches(Regex("[0-9a-fA-F]{64}"))) {
            error("أدخل مفتاح النسخة الاحتياطية المكوّن من 64 رمزاً سداسيّاً عشرياً.")
        }
        val root = ByteArray(32) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        return try {
            val zeroSalt = ByteArray(32)
            val extract = javax.crypto.Mac.getInstance("HmacSHA256")
            extract.init(SecretKeySpec(zeroSalt, "HmacSHA256"))
            val pseudorandomKey = extract.doFinal(root)
            try {
                val expand = javax.crypto.Mac.getInstance("HmacSHA256")
                expand.init(SecretKeySpec(pseudorandomKey, "HmacSHA256"))
                expand.update("backup encryption".toByteArray(Charsets.US_ASCII))
                expand.update(1.toByte())
                expand.doFinal()
            } finally {
                pseudorandomKey.fill(0)
                root.fill(0)
            }
        } catch (failure: Exception) {
            root.fill(0)
            throw failure
        }
    }

    private fun readCrypt14Key(context: Context, uri: Uri): ByteArray {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = java.io.ByteArrayOutputStream(160)
            val buffer = ByteArray(512)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > 4096) error("ملف مفتاح crypt14 غير صالح؛ حجمه كبير جداً.")
                output.write(buffer, 0, count)
            }
            buffer.fill(0)
            output.toByteArray()
        }
            ?: error("تعذر فتح ملف مفتاح crypt14.")
        try {
            if (bytes.size !in 131..4096) error("ملف crypt14 غير صالح؛ اختر ملف المفتاح الأصلي.")
            val payload = bytes.copyOfRange(bytes.size - 131, bytes.size)
            try {
                if (payload[0] != 0.toByte() || payload[1] != 1.toByte()) {
                    error("نسخة ملف مفتاح crypt14 غير مدعومة.")
                }
                val googleId = payload.copyOfRange(35, 51)
                val expected = MessageDigest.getInstance("SHA-256").digest(googleId)
                val actual = payload.copyOfRange(51, 83)
                googleId.fill(0)
                if (!MessageDigest.isEqual(expected, actual)) error("ملف مفتاح crypt14 تالف.")
                expected.fill(0)
                actual.fill(0)
                return payload.copyOfRange(99, 131)
            } finally {
                payload.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun decryptPayload(
        input: RandomAccessFile,
        header: Header,
        key: ByteArray,
        output: File,
        cancelled: () -> Boolean,
        progress: (Float) -> Unit
    ) {
        val fileLength = input.length()
        val md5 = MessageDigest.getInstance("MD5")
        val trailer = ByteArray(16)
        input.seek(fileLength - 16)
        input.readFully(trailer)
        input.seek(0)
        val hashBuffer = ByteArray(64 * 1024)
        var hashed = 0L
        val hashEnd = fileLength - 16
        while (hashed < hashEnd) {
            checkCancelled(cancelled)
            val count = minOf(hashBuffer.size.toLong(), hashEnd - hashed).toInt()
            input.readFully(hashBuffer, 0, count)
            md5.update(hashBuffer, 0, count)
            hashed += count
            progress((hashed.toFloat() / fileLength.coerceAtLeast(1L)) * 0.1f)
        }
        val hasChecksum = MessageDigest.isEqual(md5.digest(), trailer)
        val tagStart = if (hasChecksum) fileLength - 32 else fileLength - 16
        if (tagStart <= header.dataStart) error("ملف النسخة غير مكتمل.")
        val tag = ByteArray(16)
        input.seek(tagStart)
        input.readFully(tag)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.iv))
        cipher.updateAAD(ByteArray(0))
        val inflater = Inflater()
        val plainBuffer = ByteArray(64 * 1024)
        val prefix = ByteArray(SQLITE_HEADER.size)
        val sqliteHeader = ByteArray(SQLITE_HEADER.size)
        var sqliteHeaderCount = 0
        var zlib = false
        var formatKnown = false
        var prefixSize = 0
        var inflaterFinished = false
        var position = header.dataStart
        var plainSize = 0L

        output.outputStream().buffered().use { stream ->
            fun emit(bytes: ByteArray, count: Int) {
                if (count == 0) return
                if (sqliteHeaderCount < sqliteHeader.size) {
                    val take = minOf(count, sqliteHeader.size - sqliteHeaderCount)
                    System.arraycopy(bytes, 0, sqliteHeader, sqliteHeaderCount, take)
                    sqliteHeaderCount += take
                }
                stream.write(bytes, 0, count)
                plainSize += count
                if (plainSize > MAX_PLAIN_BYTES) error("حجم قاعدة البيانات المفككة يتجاوز الحد الآمن.")
            }

            fun inflate(bytes: ByteArray, count: Int) {
                if (count == 0) return
                if (inflater.finished()) error("تحتوي النسخة على بيانات بعد نهاية الضغط.")
                inflater.setInput(bytes, 0, count)
                while (!inflater.needsInput() && !inflater.finished()) {
                    val inflated = try {
                        inflater.inflate(plainBuffer)
                    } catch (_: DataFormatException) {
                        error("بيانات النسخة المضغوطة تالفة.")
                    }
                    if (inflated > 0) emit(plainBuffer, inflated)
                    else if (inflater.needsDictionary()) error("تعذر فك ضغط قاعدة البيانات.")
                    else break
                }
                inflaterFinished = inflater.finished()
                if (inflaterFinished && inflater.remaining != 0) {
                    error("تحتوي النسخة على بيانات زائدة بعد قاعدة البيانات.")
                }
            }

            fun consumeDecrypted(bytes: ByteArray) {
                if (bytes.isEmpty()) return
                var offset = 0
                if (!formatKnown) {
                    val take = minOf(bytes.size, prefix.size - prefixSize)
                    System.arraycopy(bytes, 0, prefix, prefixSize, take)
                    prefixSize += take
                    offset += take
                    val possibleZlib = prefixSize >= 2 &&
                        prefix[0] == 0x78.toByte() &&
                        ((((prefix[0].toInt() and 0xff) shl 8) or (prefix[1].toInt() and 0xff)) % 31 == 0)
                    val possibleSqlite = prefixSize == prefix.size && prefix.contentEquals(SQLITE_HEADER)
                    if (possibleZlib) {
                        formatKnown = true
                        zlib = true
                        inflate(prefix, prefixSize)
                    } else if (possibleSqlite) {
                        formatKnown = true
                        emit(prefix, prefixSize)
                    } else if (prefixSize == prefix.size) {
                        error("المفتاح غير صحيح أو الملف ليس نسخة WhatsApp مدعومة.")
                    }
                    if (!formatKnown) return
                }
                if (offset < bytes.size) {
                    if (zlib) inflate(bytes, bytes.size - offset)
                    else emit(bytes.copyOfRange(offset, bytes.size), bytes.size - offset)
                }
            }

            try {
                input.seek(header.dataStart)
                val encryptedBuffer = ByteArray(64 * 1024)
                while (position < tagStart) {
                    checkCancelled(cancelled)
                    val count = minOf(encryptedBuffer.size.toLong(), tagStart - position).toInt()
                    input.readFully(encryptedBuffer, 0, count)
                    val decrypted = cipher.update(encryptedBuffer, 0, count)
                    if (decrypted != null) consumeDecrypted(decrypted)
                    position += count
                    progress(0.1f + ((position - header.dataStart).toFloat() /
                        (tagStart - header.dataStart).coerceAtLeast(1L)) * 0.85f)
                }
                val finalBytes = try {
                    cipher.doFinal(tag)
                } catch (_: AEADBadTagException) {
                    error("تعذر التحقق من المفتاح أو سلامة الملف.")
                }
                consumeDecrypted(finalBytes)
                if (!formatKnown) error("تعذر قراءة البيانات المفكوكة.")
                if (zlib && !inflaterFinished) error("ملف النسخة المضغوط غير مكتمل.")
                stream.flush()
                encryptedBuffer.fill(0)
            } finally {
                inflater.end()
                encryptedBufferWipe(hashBuffer, plainBuffer, prefix, sqliteHeader, trailer, tag)
            }
        }
        if (sqliteHeaderCount < SQLITE_HEADER.size || !sqliteHeader.contentEquals(SQLITE_HEADER)) {
            output.delete()
            error("البيانات المفكوكة ليست قاعدة بيانات SQLite صالحة.")
        }
    }

    private fun encryptedBufferWipe(vararg buffers: ByteArray) {
        buffers.forEach { it.fill(0) }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) error("تم إلغاء العملية.")
    }

    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private const val MAX_PLAIN_BYTES = 8L * 1024L * 1024L * 1024L

    private object Proto {
        data class Field(val number: Int, val bytes: ByteArray?, val value: Long?)

        fun fields(data: ByteArray): List<Field> {
            val result = ArrayList<Field>()
            var offset = 0
            while (offset < data.size) {
                val tag = readVarint(data, offset)
                offset = tag.second
                val number = (tag.first ushr 3).toInt()
                val wire = (tag.first and 7).toInt()
                if (number == 0) error("ترويسة النسخة غير صالحة.")
                when (wire) {
                    0 -> {
                        val value = readVarint(data, offset)
                        offset = value.second
                        result.add(Field(number, null, value.first))
                    }
                    1 -> {
                        if (offset + 8 > data.size) error("ترويسة النسخة غير مكتملة.")
                        offset += 8
                        result.add(Field(number, null, null))
                    }
                    2 -> {
                        val length = readVarint(data, offset)
                        offset = length.second
                        if (length.first < 0L || length.first > (data.size - offset).toLong()) {
                            error("ترويسة النسخة غير مكتملة.")
                        }
                        val value = data.copyOfRange(offset, offset + length.first.toInt())
                        offset += value.size
                        result.add(Field(number, value, null))
                    }
                    5 -> {
                        if (offset + 4 > data.size) error("ترويسة النسخة غير مكتملة.")
                        offset += 4
                        result.add(Field(number, null, null))
                    }
                    else -> error("ترويسة النسخة تستخدم صيغة غير مدعومة.")
                }
            }
            return result
        }

        private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
            var value = 0L
            var shift = 0
            var offset = start
            while (offset < data.size && shift < 64) {
                val byte = data[offset++].toInt() and 0xff
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return value to offset
                shift += 7
            }
            error("ترويسة النسخة غير صالحة.")
        }
    }
}
