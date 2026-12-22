package com.khaledhalabi.contactsaver

import android.Manifest
import android.app.Activity
import android.content.ContentProviderOperation
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.ContactsContract
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var result: TextView
    private var allNumbers: List<String> = emptyList()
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
            text = "كبس قراءة أرقام الواتساب"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 60, 0, 60)
        }

        val readBtn = Button(this).apply {
            text = "قراءة أرقام الواتساب"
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
        layout.addView(readBtn)
        layout.addView(saveBtn)
        setContentView(layout)
    }

    private fun checkPermissionAndRead() {
        val permissions = arrayOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS
        )
        if (permissions.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(permissions, 1)
        } else {
            readNumbers()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            readNumbers()
        } else {
            result.text = "لازم تعطي إذن جهات الاتصال"
        }
    }

    private fun clean(number: String): String {
        var n = number.replace(Regex("[^0-9+]"), "")
        if (n.startsWith("00")) n = "+" + n.drop(2)
        if (!n.startsWith("+") && n.length == 8) n = "+961$n"
        if (!n.startsWith("+") && n.startsWith("961")) n = "+$n"
        return n
    }

    private fun readNumbers() {
        result.text = "عم يقرا..."
        thread {
            val whatsapp = linkedSetOf<String>()
            val selection = "${ContactsContract.Data.MIMETYPE}=? AND " +
                "${ContactsContract.RawContacts.ACCOUNT_TYPE}=?"
            val args = arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                "com.whatsapp"
            )
            contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                selection, args, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = clean(c.getString(0) ?: continue)
                    if (n.length >= 8) whatsapp.add(n)
                }
            }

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

            allNumbers = whatsapp.toList()
            newNumbers = allNumbers.filter { it !in saved }

            runOnUiThread {
                result.text = "الكل: ${allNumbers.size}\n" +
                    "محفوظ قبل: ${allNumbers.size - newNumbers.size}\n" +
                    "جديد: ${newNumbers.size}"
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
            result.text = "ما في أرقام جديدة\nاقرا الأرقام بالأول"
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
