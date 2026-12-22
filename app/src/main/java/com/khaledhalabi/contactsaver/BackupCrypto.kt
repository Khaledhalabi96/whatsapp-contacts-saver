package com.khaledhalabi.contactsaver

import android.content.Context
import android.provider.ContactsContract

object BackupCrypto {

    fun lastClientNumber(context: Context): Int {
        var max = 0
        val uri = ContactsContract.Data.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME
        )
        val selection = "${ContactsContract.Data.MIMETYPE}=? AND " +
            "${ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME} LIKE ?"
        val args = arrayOf(
            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
            "عميل %"
        )
        context.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val num = name.replace("عميل", "").trim().toIntOrNull() ?: continue
                if (num > max) max = num
            }
        }
        return max
    }
}
