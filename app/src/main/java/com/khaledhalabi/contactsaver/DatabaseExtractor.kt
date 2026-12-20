package com.khaledhalabi.contactsaver

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Locale

internal object DatabaseExtractor {
    enum class Mode { ALL, CHATS, GROUPS, LABELS }

    data class Result(
        val numbers: Set<String>,
        val groups: Map<String, Set<String>>,
        val labels: Map<String, Set<String>>
    )

    fun extract(
        file: File,
        mode: Mode,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit = {}
    ): Result {
        val database = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val tables = query(database, "SELECT name FROM sqlite_master WHERE type='table'")
                .mapNotNull { it["name"]?.toString() }
            val ownJids = HashSet<String>()
            val chats = LinkedHashMap<Long, String>()
            val chatNames = LinkedHashMap<String, String>()

            for ((tableIndex, table) in tables.withIndex()) {
                checkCancelled(cancelled)
                val columns = columns(database, table)
                val inspectIdentity = columns.any { isOwnFlagColumn(it) || isSelfIdentityColumn(it) } ||
                    table.equals("chat", true) || table.equals("chats", true)
                if (inspectIdentity) {
                    forEachRow(database, table, cancelled) { row ->
                        if (isOwnRow(row)) {
                            row.forEach { (column, value) ->
                                if (isJidColumn(column)) ownJids.addAll(extractJids(value))
                            }
                        }
                        progress(50 + ((tableIndex + 1) * 45 / tables.size.coerceAtLeast(1)))
                        row.forEach { (column, value) ->
                            if (isSelfIdentityColumn(column)) {
                                val jid = normalizeJid(value?.toString())
                                if (jid != null) ownJids.add(jid)
                                else value?.toString()?.filter(Char::isDigit)
                                    ?.takeIf { it.length in 8..15 && !it.startsWith('0') }
                                    ?.let { ownJids.add("$it@s.whatsapp.net") }
                            }
                        }
                        if (table.equals("chat", true) || table.equals("chats", true)) {
                            val jid = findJids(row).firstOrNull()
                            val id = row.entries.firstOrNull {
                                it.key.equals("_id", true) || it.key.equals("id", true)
                            }?.value?.toString()?.toLongOrNull()
                            if (jid != null) {
                                row.entries.firstOrNull {
                                    it.key.contains("subject", true) || it.key.contains("name", true)
                                }?.value?.toString()?.takeIf(String::isNotBlank)?.let { chatNames[jid] = it }
                                if (id != null) chats[id] = jid
                            }
                        }
                    }
                }
            }

            val chatNumbers = LinkedHashSet<String>()
            if (mode == Mode.ALL || mode == Mode.CHATS) {
                val chatTables = tables.filter {
                    it.equals("chat", true) || it.equals("chats", true)
                }.ifEmpty {
                    tables.filter { it.contains("message", true) }
                }
                chatTables.forEach { table ->
                    checkCancelled(cancelled)
                    forEachRow(database, table, cancelled) { row ->
                        val isMe = isOwnRow(row)
                        if (!isMe) findJids(row)
                            .filter { it.endsWith("@s.whatsapp.net") || it.endsWith("@c.us") }
                            .filterNot { it in ownJids }
                            .forEach { jid -> numberFromJid(jid)?.let(chatNumbers::add) }
                    }
                }
            }

            val groups = LinkedHashMap<String, MutableSet<String>>()
            if (mode == Mode.ALL || mode == Mode.GROUPS) {
                val groupTables = tables.filter {
                    it.contains("group_participant", true) ||
                        it.contains("group_member", true) ||
                        it.contains("participant", true)
                }
                groupTables.forEach { table ->
                    checkCancelled(cancelled)
                    forEachRow(database, table, cancelled) { row ->
                        val groupJid = row.entries.firstOrNull {
                            it.key.contains("group", true) || it.key.equals("gjid", true)
                        }?.value?.toString()?.let(::normalizeJid)
                            ?: row.values.mapNotNull { normalizeJid(it?.toString()) }
                                .firstOrNull { it.endsWith("@g.us") }
                        val participants = row.entries.filter {
                            it.key.contains("participant", true) ||
                                it.key.contains("member", true) ||
                                it.key.equals("jid", true)
                        }.flatMap { extractJids(it.value) }
                        if (groupJid != null && groupJid.endsWith("@g.us")) {
                            val name = chatNames[groupJid] ?: groupJid
                            val target = groups.getOrPut(name) { LinkedHashSet() }
                            participants.filterNot { it in ownJids }
                                .mapNotNull(::numberFromJid)
                                .forEach(target::add)
                        }
                    }
                }
            }

            val labels = if (mode == Mode.LABELS) extractLabels(database, tables, chats, ownJids, cancelled)
                else emptyMap()
            val groupResults = groups.mapValues { it.value.toSet() }
            val all = when (mode) {
                Mode.CHATS -> chatNumbers
                Mode.GROUPS -> groupResults.values.flatten().toCollection(LinkedHashSet())
                Mode.LABELS -> labels.values.flatten().toCollection(LinkedHashSet())
                Mode.ALL -> LinkedHashSet<String>().apply {
                    addAll(chatNumbers)
                    groupResults.values.forEach(::addAll)
                }
            }
            return Result(all, groupResults, labels)
        } finally {
            database.close()
        }
    }

    private fun extractLabels(
        database: SQLiteDatabase,
        tables: List<String>,
        chats: Map<Long, String>,
        ownJids: Set<String>,
        cancelled: () -> Boolean
    ): Map<String, Set<String>> {
        val labelTables = tables.filter { it.contains("label", true) }
        val labelNames = HashMap<String, String>()
        labelTables.filterNot { it.contains("_message", true) || it.contains("_chat", true) }
            .forEach { table ->
                forEachRow(database, table, cancelled) { row ->
                    val id = row.entries.firstOrNull {
                        it.key.equals("_id", true) || it.key.equals("label_id", true)
                    }?.value?.toString()
                    val name = row.entries.firstOrNull {
                        it.key.equals("name", true) || it.key.contains("label_name", true)
                    }?.value?.toString()?.takeIf(String::isNotBlank)
                    if (id != null && name != null) labelNames[id] = name
                }
            }
        val messageJids = HashMap<Long, String>()
        tables.filter { it.contains("message", true) }.forEach { table ->
            forEachRow(database, table, cancelled) { row ->
                val id = row.entries.firstOrNull {
                    it.key.equals("_id", true) || it.key.equals("id", true)
                }?.value?.toString()?.toLongOrNull()
                val jid = findJids(row).firstOrNull()
                if (id != null && jid != null) messageJids[id] = jid
            }
        }
        val result = LinkedHashMap<String, MutableSet<String>>()
        for (table in labelTables) {
            checkCancelled(cancelled)
            forEachRow(database, table, cancelled) { row ->
                val directName = row.entries.firstOrNull {
                    it.key.equals("name", true) || it.key.contains("label_name", true)
                }?.value?.toString()?.takeIf(String::isNotBlank)
                val labelId = row.entries.firstOrNull {
                    it.key.equals("label_id", true) || it.key.equals("label_row_id", true)
                }?.value?.toString()
                val labelName = directName ?: labelId?.let(labelNames::get) ?: table
                val values = row.entries.filter { isJidColumn(it.key) }
                    .flatMap { extractJids(it.value) }
                    .toMutableSet()
                if (values.isEmpty()) {
                    val chatId = row.entries.firstOrNull {
                        it.key.equals("chat_row_id", true) || it.key.equals("chat_id", true)
                    }?.value?.toString()?.toLongOrNull()
                    chatId?.let(chats::get)?.let(values::add)
                }
                if (values.isEmpty()) {
                    val messageId = row.entries.firstOrNull {
                        it.key.equals("message_row_id", true) || it.key.equals("message_id", true)
                    }?.value?.toString()?.toLongOrNull()
                    messageId?.let(messageJids::get)?.let(values::add)
                }
                values.filterNot { it in ownJids }
                    .mapNotNull(::numberFromJid)
                    .forEach { result.getOrPut(labelName) { LinkedHashSet() }.add(it) }
            }
        }
        return result.filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() }
    }

    private fun query(database: SQLiteDatabase, sql: String): List<Map<String, Any?>> {
        val results = ArrayList<Map<String, Any?>>()
        database.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) results.add(readRow(cursor))
        }
        return results
    }

    private fun columns(database: SQLiteDatabase, table: String): List<String> {
        val safeTable = table.replace("\"", "\"\"")
        val result = ArrayList<String>()
        database.rawQuery("PRAGMA table_info(\"$safeTable\")", null).use { cursor ->
            while (cursor.moveToNext()) result.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
        }
        return result
    }

    private fun forEachRow(
        database: SQLiteDatabase,
        table: String,
        cancelled: () -> Boolean = { false },
        action: (Map<String, Any?>) -> Unit
    ) {
        val safeTable = table.replace("\"", "\"\"")
        database.rawQuery("SELECT * FROM \"$safeTable\"", null).use { cursor ->
            while (cursor.moveToNext()) {
                checkCancelled(cancelled)
                action(readRow(cursor))
            }
        }
    }

    private fun readRow(cursor: Cursor): Map<String, Any?> {
        val row = LinkedHashMap<String, Any?>()
        for (index in 0 until cursor.columnCount) {
            val value = when (cursor.getType(index)) {
                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                Cursor.FIELD_TYPE_BLOB -> null
                else -> null
            }
            row[cursor.getColumnName(index)] = value
        }
        return row
    }

    private fun findJids(row: Map<String, Any?>): List<String> =
        row.entries.filter { isJidColumn(it.key) }
            .flatMap { extractJids(it.value) }

    private fun isJidColumn(column: String): Boolean {
        val name = column.lowercase(Locale.ROOT)
        return name.contains("jid") || name.contains("phone") || name.contains("number") ||
            name.contains("participant") || name.contains("member")
    }

    private fun extractJids(value: Any?): List<String> {
        val text = value?.toString() ?: return emptyList()
        return JID.findAll(text).mapNotNull { normalizeJid(it.value) }.toList()
    }

    private fun normalizeJid(value: String?): String? {
        val text = value?.trim()?.lowercase(Locale.ROOT) ?: return null
        return JID.find(text)?.value
    }

    private fun numberFromJid(jid: String): String? {
        val server = jid.substringAfter('@')
        if (server != "s.whatsapp.net" && server != "c.us") return null
        val local = jid.substringBefore('@').substringBefore(':')
        if (!local.matches(Regex("[0-9]{8,15}")) || local.startsWith('0')) return null
        return "+$local"
    }

    private fun isOwnRow(row: Map<String, Any?>): Boolean = row.entries.any { (key, value) ->
        val column = key.lowercase(Locale.ROOT)
        (column.contains("is_me") || column == "isme" || column == "is_self") &&
            (value == 1L || value == "1" || value.toString().equals("true", true))
    }

    private fun isOwnFlagColumn(column: String): Boolean {
        val name = column.lowercase(Locale.ROOT)
        return name.contains("is_me") || name == "isme" || name == "is_self"
    }

    private fun isSelfIdentityColumn(column: String): Boolean {
        val name = column.lowercase(Locale.ROOT)
        return name in setOf("my_jid", "self_jid", "me_jid", "my_phone", "phone_number", "my_number")
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) error("تم إلغاء العملية.")
    }

    private val JID = Regex("[^\\s,;\\\"']+@[a-z0-9.-]+", RegexOption.IGNORE_CASE)
}
