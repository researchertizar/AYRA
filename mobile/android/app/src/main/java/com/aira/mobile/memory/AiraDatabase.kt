package com.aira.mobile.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class ChatEntry(
    val id: Long,
    val role: String,
    val text: String,
    val badge: String?,
    val createdAt: Long
)

data class ActionAuditEntry(
    val id: Long,
    val tool: String,
    val triggerText: String,
    val outcomeSummary: String,
    val statusBadge: String,
    val createdAt: Long
)

/**
 * Lightweight local SQLite memory & audit store (zero Room/KSP build overhead).
 * v2: `badge` column on `messages`.
 * v3: `action_history` audit ledger + full-text message search.
 */
class AiraDatabase(context: Context) : SQLiteOpenHelper(context, "aira_mobile.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
                badge TEXT,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE preferences (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                note TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createActionHistoryTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE messages ADD COLUMN badge TEXT")
            } catch (_: Exception) {
                // Column may already exist on upgraded dev builds
            }
        }
        if (oldVersion < 3) {
            createActionHistoryTable(db)
        }
    }

    private fun createActionHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS action_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                tool TEXT NOT NULL,
                trigger_text TEXT NOT NULL,
                outcome_summary TEXT NOT NULL,
                status_badge TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun addMessage(role: String, text: String, badge: String? = null) {
        val values = ContentValues().apply {
            put("role", role)
            put("text", text)
            put("badge", badge)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("messages", null, values)
    }

    fun recentMessages(limit: Int = 50): List<ChatEntry> {
        val out = mutableListOf<ChatEntry>()
        readableDatabase.rawQuery(
            "SELECT id, role, text, badge, created_at FROM messages ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    ChatEntry(
                        id = cursor.getLong(0),
                        role = cursor.getString(1),
                        text = cursor.getString(2),
                        badge = if (cursor.isNull(3)) null else cursor.getString(3),
                        createdAt = cursor.getLong(4)
                    )
                )
            }
        }
        return out.reversed()
    }

    fun searchMessages(query: String, limit: Int = 120): List<ChatEntry> {
        val needle = query.trim()
        if (needle.isEmpty()) return recentMessages(limit).reversed()
        val pattern = "%$needle%"
        val out = mutableListOf<ChatEntry>()
        readableDatabase.rawQuery(
            """
            SELECT id, role, text, badge, created_at
            FROM messages
            WHERE text LIKE ? COLLATE NOCASE OR COALESCE(badge, '') LIKE ? COLLATE NOCASE
            ORDER BY id DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(pattern, pattern, limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    ChatEntry(
                        id = cursor.getLong(0),
                        role = cursor.getString(1),
                        text = cursor.getString(2),
                        badge = if (cursor.isNull(3)) null else cursor.getString(3),
                        createdAt = cursor.getLong(4)
                    )
                )
            }
        }
        return out
    }

    fun clearMessages() {
        writableDatabase.delete("messages", null, null)
    }

    fun recordAction(
        tool: String,
        triggerText: String,
        outcomeSummary: String,
        statusBadge: String
    ) {
        val values = ContentValues().apply {
            put("tool", tool.take(60))
            put("trigger_text", triggerText.take(220))
            put("outcome_summary", outcomeSummary.take(300))
            put("status_badge", statusBadge.take(40))
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("action_history", null, values)
    }

    fun recentActions(limit: Int = 100): List<ActionAuditEntry> {
        val out = mutableListOf<ActionAuditEntry>()
        readableDatabase.rawQuery(
            """
            SELECT id, tool, trigger_text, outcome_summary, status_badge, created_at
            FROM action_history
            ORDER BY id DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    ActionAuditEntry(
                        id = cursor.getLong(0),
                        tool = cursor.getString(1),
                        triggerText = cursor.getString(2),
                        outcomeSummary = cursor.getString(3),
                        statusBadge = cursor.getString(4),
                        createdAt = cursor.getLong(5)
                    )
                )
            }
        }
        return out
    }

    fun clearActions() {
        writableDatabase.delete("action_history", null, null)
    }

    fun addMemoryNote(note: String) {
        val clean = note.trim()
        if (clean.isEmpty()) return
        val values = ContentValues().apply {
            put("note", clean)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("preferences", null, values)
    }

    fun listMemoryNotes(limit: Int = 20): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT note FROM preferences ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val note = cursor.getString(0)?.trim().orEmpty()
                if (note.isNotEmpty()) out.add(note)
            }
        }
        return out
    }

    fun clearMemoryNotes() {
        writableDatabase.delete("preferences", null, null)
    }
}
