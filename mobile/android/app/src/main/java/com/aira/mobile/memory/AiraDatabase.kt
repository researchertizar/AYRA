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

/**
 * Lightweight local SQLite memory store (zero Room/KSP build overhead).
 * v2 adds `badge` column for action execution pills in the conversation stream.
 */
class AiraDatabase(context: Context) : SQLiteOpenHelper(context, "aira_mobile.db", null, 2) {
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE messages ADD COLUMN badge TEXT")
            } catch (_: Exception) {
                // Column may already exist on upgraded dev builds
            }
        }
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

    fun clearMessages() {
        writableDatabase.delete("messages", null, null)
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
