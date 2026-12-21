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

            // FIX: modern WhatsApp does not store the JID text in the chat
            // table. It stores jid_row_id, and the real JID lives in the
            // "jid" table. The old code only looked for "@s.whatsapp.net"
            // text, found nothing, and returned 0.
            val jidById = HashMap<Long, String>()
            if (tables.any { it.equals("jid", true) }) {
                forEachRow(database, "jid", cancelled) { row ->
                    val id = longValue(row, "_id") ?: longValue(row, "id") ?: return@forEachRow
                    val raw = textValue(row, "raw_string")
                    val user = textValue(row, "user")
                    val server = textValue(row, "server")
                    val jid = when {
                        !raw.isNullOrBlank() && raw.contains('@') -> raw.lowercase(Locale.ROOT)
                        !user.isNullOrBlank() && !server.isNullOrBlank() ->
                            "${user.substringBefore(':')}@$server".lowercase(Locale.ROOT)
                        else -> null
                    }
                    if (jid != null) jidById[id] = jid
                }
            }
            progress(55)

            // LID -> phone mapping, if any table carries both
            val lidToPhone = HashMap<String, String>()
            for (table in tables) {
                val name = table.lowercase(Locale.ROOT)
                if (!name.contains("lid")) continue
                runCatching {
                    forEachRow(database, table, cancelled) { row ->
                        val jids = resolveJids(row, jidById)
                        val lid = jids.firstOrNull { it.endsWith("@lid") }
                        val phone = jids.firstOrNull {
                            it.endsWith("@s.whatsapp.net") || it.endsWith("@c.us")
                        }
                        if (lid != null && phone != null) lidToPhone[lid] = phone
                    }
                }
            }

            fun toNumber(jid: String): String? {
                val resolved = if (jid.endsWith("@lid")) lidToPhone[jid] ?: return null else jid
                return numberFromJid(resolved)
            }

            val chats = LinkedHashMap<Long, String>()
            val chatNames = LinkedHashMap<String, String>()
            val chatNumbers = LinkedHashSet<String>()

            val chatTable = tables.firstOrNull { it.equals("chat", true) }
                ?: tables.firstOrNull { it.equals("chats", true) }
            if (chatTable != null) {
                forEachRow(database, chatTable, cancelled) { row ->
                    val id = longValue(row, "_id") ?: longValue(row, "id")
                    val jid = resolveJids(row, jidById).firstOrNull() ?: return@forEachRow
                    if (id != null) chats[id] = jid
                    textValue(row, "subject")?.takeIf(String::isNotBlank)
                        ?.let { chatNames[jid] = it }
                    if (mode == Mode.ALL || mode == Mode.CHATS) {
                        toNumber(jid)?.let(chatNumbers::add)
                    }
                }
            }
            progress(70)

            // Fallback: if chat table gave nothing, scan message-like tables
            if ((mode == Mode.ALL || mode == Mode.CHATS) && chatNumbers.isEmpty()) {
                tables.filter { it.contains("message", true) || it.contains("chat", true) }
                    .forEach { table ->
                        runCatching {
                            forEachRow(database, table, cancelled) { row ->
                                if (isOwnRow(row)) return@forEachRow
                                resolveJids(row, jidById).forEach { jid ->
                                    toNumber(jid)?.let(chatNumbers::add)
                                }
                                longValue(row, "chat_row_id")?.let { chats[it] }
                                    ?.let { jid -> toNumber(jid)?.let(chatNumbers::add) }
                            }
                        }
                    }
            }
            progress(80)

            val groups = LinkedHashMap<String, MutableSet<String>>()
            if (mode == Mode.ALL || mode == Mode.GROUPS) {
                tables.filter {
                    val n = it.lowercase(Locale.ROOT)
                    n.contains("group_participant") || n.contains("group_member") ||
                        n == "participants" || n.contains("participant_user")
                }.forEach { table ->
                    runCatching {
                        forEachRow(database, table, cancelled) { row ->
                            val all = resolveJids(row, jidById)
                            val groupJid = all.firstOrNull { it.endsWith("@g.us") }
                                ?: return@forEachRow
                            val name = chatNames[groupJid] ?: groupJid
                            val target = groups.getOrPut(name) { LinkedHashSet() }
                            all.filter { it != groupJid }
                                .mapNotNull { toNumber(it) }
                                .forEach(target::add)
                        }
                    }
                }
            }
            progress(90)

            val labels = if (mode == Mode.LABELS) {
                extractLabels(database, tables, chats, jidById, cancelled, ::toNumber)
            } else emptyMap()

            val groupResults = groups.mapValues { it.value.toSet() }
                .filterValues { it.isNotEmpty() }
            val all = when (mode) {
                Mode.CHATS -> chatNumbers
                Mode.GROUPS -> groupResults.values.flatten().toCollection(LinkedHashSet())
                Mode.LABELS -> labels.values.flatten().toCollection(LinkedHashSet())
                Mode.ALL -> LinkedHashSet<String>().apply {
                    addAll(chatNumbers)
                    groupResults.values.forEach(::addAll)
                }
            }
            progress(95)
            return Result(all, groupResults, labels)
        } finally {
            database.close()
        }
    }

    private fun extractLabels(
        database: SQLiteDatabase,
        tables: List<String>,
        chats: Map<Long, String>,
        jidById: Map<Long, String>,
        cancelled: () -> Boolean,
        toNumber: (String) -> String?
    ): Map<String, Set<String>> {
        val labelTables = tables.filter { it.contains("label", true) }
        val labelNames = HashMap<String, String>()
        labelTables.filterNot { it.contains("_message", true) || it.contains("_chat", true) }
            .forEach { table ->
                runCatching {
                    forEachRow(database, table, cancelled) { row ->
                        val id = (longValue(row, "_id") ?: longValue(row, "label_id"))?.toString()
                        val name = textValue(row, "name") ?: textValue(row, "label_name")
                        if (id != null && !name.isNullOrBlank()) labelNames[id] = name
                    }
                }
            }
        val result = LinkedHashMap<String, MutableSet<String>>()
        for (table in labelTables) {
            runCatching {
                forEachRow(database, table, cancelled) { row ->
                    val labelId = (longValue(row, "label_id")
                        ?: longValue(row, "label_row_id"))?.toString()
                    val labelName = textValue(row, "name")?.takeIf(String::isNotBlank)
                        ?: labelId?.let(labelNames::get) ?: table
                    val jids = resolveJids(row, jidById).toMutableSet()
                    longValue(row, "chat_row_id")?.let { chats[it] }?.let(jids::add)
                    longValue(row, "chat_id")?.let { chats[it] }?.let(jids::add)
                    jids.mapNotNull(toNumber)
                        .forEach { result.getOrPut(labelName) { LinkedHashSet() }.add(it) }
                }
            }
        }
        return result.filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() }
    }

    // Resolve every JID in a row: text JIDs, and *_jid_row_id references
    // into the jid table.
    private fun resolveJids(row: Map<String, Any?>, jidById: Map<Long, String>): List<String> {
        val result = LinkedHashSet<String>()
        for ((column, value) in row) {
            val name = column.lowercase(Locale.ROOT)
            when {
                name.endsWith("jid_row_id") || name == "jid_id" || name == "raw_jid_row_id" -> {
                    val id = (value as? Number)?.toLong()
                        ?: value?.toString()?.toLongOrNull()
                    if (id != null) jidById[id]?.let(result::add)
                }
                name.contains("jid") || name.contains("participant") ||
                    name.contains("member") || name.contains("phone") -> {
                    val text = value?.toString() ?: continue
                    JID.findAll(text).forEach { result.add(it.value.lowercase(Locale.ROOT)) }
                }
            }
        }
        return result.toList()
    }

    private fun longValue(row: Map<String, Any?>, column: String): Long? {
        val value = row.entries.firstOrNull { it.key.equals(column, true) }?.value ?: return null
        return (value as? Number)?.toLong() ?: value.toString().toLongOrNull()
    }

    private fun textValue(row: Map<String, Any?>, column: String): String? =
        row.entries.firstOrNull { it.key.equals(column, true) }?.value?.toString()

    private fun query(database: SQLiteDatabase, sql: String): List<Map<String, Any?>> {
        val results = ArrayList<Map<String, Any?>>()
        database.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) results.add(readRow(cursor))
        }
        return results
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
                else -> null
            }
            row[cursor.getColumnName(index)] = value
        }
        return row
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

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) error("تم إلغاء العملية.")
    }

    private val JID = Regex("[^\\s,;\\\"']+@[a-z0-9.-]+", RegexOption.IGNORE_CASE)
}
