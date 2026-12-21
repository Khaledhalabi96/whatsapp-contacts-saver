package com.khaledhalabi.contactsaver

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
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
                    while (true) {
                        checkCancelled(cancelled)
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            } ?: error("تعذر فتح ملف النسخة الاحتياطية.")
            progress(10)

            RandomAccessFile(encrypted, "r").use { input ->
                val header = parseHeader(input)
                aesKey = when (header.format) {
                    15 -> deriveCrypt15Key(hexKey.filter { !it.isWhitespace() })
                    14 -> {
                        if (crypt14KeyUri == null) {
                            error("يتطلب ملف crypt14 ملف المفتاح الأصلي من واتساب، وليس مفتاح 64 رمزاً.")
                        }
                        readCrypt14Key(context, crypt14KeyUri)
                    }
                    else -> error("صيغة النسخة الاحتياطية غير مدعومة.")
                }
                checkCancelled(cancelled)
                decryptPayload(encrypted, header, aesKey!!, plain, cancelled) { fraction ->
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
            if (failure is InterruptedException) throw failure
            if (failure is IllegalStateException && failure.message == "تم إلغاء العملية.") throw failure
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
            val extract = javax.crypto.Mac.getInstance("HmacSHA256")
            extract.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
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
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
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
                return payload.copyOfRange(99, 131)
            } finally {
                payload.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    // FIX: the old version called inflater.setInput() for every decrypted chunk.
    // Any bytes the inflater had not consumed yet were thrown away, so the zlib
    // stream broke in the middle and threw "بيانات النسخة المضغوطة تالفة".
    // InflaterInputStream keeps the leftover bytes correctly.
    private fun decryptPayload(
        encrypted: File,
        header: Header,
        key: ByteArray,
        output: File,
        cancelled: () -> Boolean,
        progress: (Float) -> Unit
    ) {
        val fileLength = encrypted.length()
        val trailer = ByteArray(16)
        RandomAccessFile(encrypted, "r").use { raf ->
            raf.seek(fileLength - 16)
            raf.readFully(trailer)
        }
        val md5 = MessageDigest.getInstance("MD5")
        FileInputStream(encrypted).use { input ->
            var remaining = fileLength - 16
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                checkCancelled(cancelled)
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) break
                md5.update(buffer, 0, count)
                remaining -= count
            }
        }
        val hasChecksum = MessageDigest.isEqual(md5.digest(), trailer)
        val tagStart = if (hasChecksum) fileLength - 32 else fileLength - 16
        if (tagStart <= header.dataStart) error("ملف النسخة غير مكتمل.")
        val tag = ByteArray(16)
        RandomAccessFile(encrypted, "r").use { raf ->
            raf.seek(tagStart)
            raf.readFully(tag)
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.iv))

        val cipherTextLength = tagStart - header.dataStart
        val body = LimitedInputStream(FileInputStream(encrypted).apply {
            var skipped = 0L
            while (skipped < header.dataStart) {
                val s = skip(header.dataStart - skipped)
                if (s <= 0) break
                skipped += s
            }
        }, cipherTextLength)
        val cipherStream = CipherInputStream(
            SequenceInputStream(body, tag.inputStream()),
            cipher
        )

        // Peek at the first bytes to decide zlib vs plain SQLite,
        // without losing them: push them back in front of the stream.
        val prefix = ByteArray(16)
        var prefixCount = 0
        while (prefixCount < prefix.size) {
            val count = cipherStream.read(prefix, prefixCount, prefix.size - prefixCount)
            if (count < 0) break
            prefixCount += count
        }
        if (prefixCount < 2) error("تعذر قراءة البيانات المفكوكة.")
        val isZlib = prefix[0] == 0x78.toByte() &&
            ((((prefix[0].toInt() and 0xff) shl 8) or (prefix[1].toInt() and 0xff)) % 31 == 0)
        val isSqlite = prefixCount >= SQLITE_HEADER.size &&
            prefix.copyOf(SQLITE_HEADER.size).contentEquals(SQLITE_HEADER)
        if (!isZlib && !isSqlite) {
            error("المفتاح غير صحيح أو الملف ليس نسخة WhatsApp مدعومة.")
        }

        val plainStream: InputStream = SequenceInputStream(
            prefix.copyOf(prefixCount).inputStream(),
            cipherStream
        )
        val source: InputStream = if (isZlib) InflaterInputStream(plainStream) else plainStream

        var plainSize = 0L
        val sqliteHeader = ByteArray(SQLITE_HEADER.size)
        var sqliteHeaderCount = 0
        try {
            source.use { input ->
                output.outputStream().buffered().use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled(cancelled)
                        val count = try {
                            input.read(buffer)
                        } catch (failure: Exception) {
                            if (failure is IllegalStateException) throw failure
                            error("تعذر التحقق من المفتاح أو سلامة الملف.")
                        }
                        if (count < 0) break
                        if (sqliteHeaderCount < sqliteHeader.size) {
                            val take = minOf(count, sqliteHeader.size - sqliteHeaderCount)
                            System.arraycopy(buffer, 0, sqliteHeader, sqliteHeaderCount, take)
                            sqliteHeaderCount += take
                        }
                        stream.write(buffer, 0, count)
                        plainSize += count
                        if (plainSize > MAX_PLAIN_BYTES) error("حجم قاعدة البيانات المفككة يتجاوز الحد الآمن.")
                        progress((plainSize.toFloat() / (plainSize + 1_000_000L)).coerceIn(0f, 0.99f))
                    }
                }
            }
        } catch (failure: Exception) {
            output.delete()
            throw failure
        }
        // FIX: the old version wiped sqliteHeader in a finally block
        // before this check, so the check could never pass.
        if (sqliteHeaderCount < SQLITE_HEADER.size || !sqliteHeader.contentEquals(SQLITE_HEADER)) {
            output.delete()
            error("البيانات المفكوكة ليست قاعدة بيانات SQLite صالحة.")
        }
        progress(1f)
    }

    private class LimitedInputStream(
        private val input: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val value = input.read()
            if (value >= 0) remaining--
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (remaining <= 0) return -1
            val count = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
            if (count > 0) remaining -= count
            return count
        }
        override fun close() = input.close()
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
