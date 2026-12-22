package com.khaledhalabi.contactsaver

import android.Manifest
import android.app.Activity
import android.content.ContentProviderOperation
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var result: TextView
    private var cryptUri: Uri? = null
    private var keyUri: Uri? = null
    private var newNumbers: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.BLACK)
            layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        }
        val title = TextView(this).apply {
            text = "Halabi Numbers"
            textSize = 30f
            setTextColor(Color.parseColor("#25D366"))
            gravity = Gravity.CENTER
        }
        result = TextView(this).apply {
            text = "1- اختار ملف crypt14\n2- اختار ملف المفتاح\n3- كبس سحب الأرقام"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 60, 0, 60)
        }
        val cryptBtn = Button(this).apply {
            text = "اختيار ملف crypt14"
            textSize = 20f
            setOnClickListener { pickFile(10) }
        }
        val keyBtn = Button(this).apply {
            text = "اختيار ملف المفتاح key"
            textSize = 20f
            setOnClickListener { pickFile(11) }
        }
        val readBtn = Button(this).apply {
            text = "سحب أرقام الشاتات"
            textSize = 20f
            setOnClickListener { checkPermissionAndRead() }
        }
        val saveBtn = Button(this).apply {
            text = "حفظ كل الجديد"
            textSize = 20f
            setOnClickListener { saveAllNew() }
        }
        layout.addView(title)
        layout.addView(result)
        layout.addView(cryptBtn)
        layout.addView(keyBtn)
        layout.addView(readBtn)
        layout.addView(saveBtn)
        setContentView(layout)
    }

    private fun pickFile(code: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, code)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == 10) {
            cryptUri = uri
            result.text = "تم اختيار ملف crypt14\nهلأ اختار ملف المفتاح"
        }
        if (requestCode == 11) {
            keyUri = uri
            result.text = "تم اختيار المفتاح\nهلأ كبس سحب أرقام الشاتات"
        }
    }

    private fun checkPermissionAndRead() {
        if (cryptUri == null || keyUri == null) {
            result.text = "اختار ملف crypt14 والمفتاح بالأول"
            return
        }
        val permissions = arrayOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS
        )
        if (permissions.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(permissions, 1)
        } else readChats()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) readChats()
        else result.text = "لازم تعطي إذن جهات الاتصال"
    }

    private fun readBytes(uri: Uri): ByteArray {
        return contentResolver.openInputStream(uri)!!.use { it.readBytes() }
    }

    private fun tryDecrypt(crypt: ByteArray, keyFile: ByteArray): ByteArray? {
        val keys = mutableListOf<ByteArray>()
        if (keyFile.size == 32) keys.add(keyFile)
        if (keyFile.size >= 158) keys.add(keyFile.copyOfRange(126, 158))
        if (keyFile.size >= 32) keys.add(keyFile.copyOfRange(keyFile.size - 32, keyFile.size))
        val textKey = String(keyFile).replace(Regex("[^0-9a-fA-F]"), "")
        if (textKey.length >= 64) {
            val hex = textKey.take(64)
            keys.add(ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }

        val offsets = listOf(67 to 191, 51 to 67)
        for (key in keys.distinctBy { it.toList() }) {
            for ((ivOffset, dataOffset) in offsets) {
                if (crypt.size <= dataOffset + 16) continue
                val iv = crypt.copyOfRange(ivOffset, ivOffset + 16)
                for (footer in listOf(0, 16, 20)) {
                    try {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(
                            Cipher.DECRYPT_MODE,
                            SecretKeySpec(key, "AES"),
                            GCMParameterSpec(128, iv)
                        )
                        val encrypted = crypt.copyOfRange(dataOffset, crypt.size - footer)
                        val decrypted = cipher.doFinal(encrypted)
                        val db = try {
                            GZIPInputStream(ByteArrayInputStream(decrypted)).use { it.readBytes() }
                        } catch (e: Exception) {
                            decrypted
                        }
                        if (String(db.take(15).toByteArray()).startsWith("SQLite format")) {
                            return db
                        }
                    } catch (e: Exception) {
                    }
                }
            }
        }
        return null
    }

    private fun clean(number: String): String {
        var n = number.replace(Regex("[^0-9+]"), "")
        if (n.startsWith("00")) n = "+" + n.drop(2)
        if (!n.startsWith("+") && n.length == 8) n = "+961$n"
        if (!n.startsWith("+")) n = "+$n"
        return n
    }

    private fun readChats() {
        result.text = "عم يفك الملف ويسحب الشاتات..."
        thread {
            try {
                val crypt = readBytes(cryptUri!!)
                val keyFile = readBytes(keyUri!!)
                val dbBytes = tryDecrypt(crypt, keyFile)
                if (dbBytes == null) {
                    runOnUiThread {
                        result.text = "ما انفك الملف\nتأكد إنو المفتاح هو مفتاح هيدا الملف"
                    }
                    return@thread
                }

                val dbFile = File(cacheDir, "msgstore.db")
                FileOutputStream(dbFile).use { it.write(dbBytes) }
                val db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY
                )

                val chatNumbers = linkedSetOf<String>()
                val queries = listOf(
                    "SELECT raw_string FROM jid WHERE server='s.whatsapp.net'",
                    "SELECT user FROM jid WHERE server='s.whatsapp.net'",
                    "SELECT key_remote_jid FROM chat_list WHERE key_remote_jid LIKE '%@s.whatsapp.net'"
                )
                for (query in queries) {
                    try {
                        db.rawQuery(query, null).use { c ->
                            while (c.moveToNext()) {
                                val value = c.getString(0) ?: continue
                                val number = clean(value.substringBefore("@"))
                                if (number.length >= 8) chatNumbers.add(number)
                            }
                        }
                        if (chatNumbers.isNotEmpty()) break
                    } catch (e: Exception) {
                    }
                }
                db.close()

                val saved = mutableSetOf<String>()
                val savedSelection = "${ContactsContract.Data.MIMETYPE}=? AND " +
                    "(${ContactsContract.RawContacts.ACCOUNT_TYPE} IS NULL OR " +
                    "${ContactsContract.RawContacts.ACCOUNT_TYPE}!=?)"
                val savedArgs = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                    "com.whatsapp"
                )
                contentResolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    savedSelection, savedArgs, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        saved.add(clean(c.getString(0) ?: continue))
                    }
                }

                newNumbers = chatNumbers.filter { it !in saved }
                runOnUiThread {
                    result.text = "أرقام الشاتات: ${chatNumbers.size}\n" +
                        "مسجل قبل: ${chatNumbers.size - newNumbers.size}\n" +
                        "مش مسجل جديد: ${newNumbers.size}"
                }
            } catch (e: Exception) {
                runOnUiThread { result.text = "صار خطأ\n${e.message}" }
            }
        }
    }

    private fun lastClientNumber(): Int {
        var max = 0
        val selection = "${ContactsContract.Data.MIMETYPE}=? AND " +
            "${ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME} LIKE ?"
        val args = arrayOf(
            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
            "عميل %"
        )
        contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME),
            selection, args, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val num = name.replace("عميل", "").trim().toIntOrNull() ?: continue
                if (num > max) max = num
            }
        }
        return max
    }

    private fun saveAllNew() {
        if (newNumbers.isEmpty()) {
            result.text = "ما في أرقام جديدة\nاسحب أرقام الشاتات بالأول"
            return
        }
        result.text = "عم يحفظ كل الجديد..."
        thread {
            try {
                var nextClient = lastClientNumber() + 1
                var count = 0
                for (chunk in newNumbers.chunked(100)) {
                    val ops = arrayListOf<ContentProviderOperation>()
                    for (number in chunk) {
                        val index = ops.size
                        ops.add(
                            ContentProviderOperation.newInsert(
                                ContactsContract.RawContacts.CONTENT_URI
                            )
                                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                                .build()
                        )
                        ops.add(
                            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, index)
                                .withValue(
                                    ContactsContract.Data.MIMETYPE,
                                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                                )
                                .withValue(
                                    ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                                    "عميل ${nextClient++}"
                                )
                                .build()
                        )
                        ops.add(
                            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, index)
                                .withValue(
                                    ContactsContract.Data.MIMETYPE,
                                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                                )
                                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                                .withValue(
                                    ContactsContract.CommonDataKinds.Phone.TYPE,
                                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                                )
                                .build()
                        )
                    }
                    contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                    count += chunk.size
                    runOnUiThread { result.text = "تحفظ $count من ${newNumbers.size}" }
                }
                runOnUiThread {
                    result.text = "خلص الحفظ\nتحفظ جديد: $count"
                    newNumbers = emptyList()
                }
            } catch (e: Exception) {
                runOnUiThread { result.text = "صار خطأ بالحفظ\n${e.message}" }
            }
        }
    }
}
