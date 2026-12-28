package com.aira.mobile.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class ChatEntry(val id: Long, val role: String, val text: String, val createdAt: Long)

/**
 * Lightweight local SQLite memory store (zero Room/KSP build overhead).
 */
class AiraDatabase(context: Context) : SQLiteOpenHelper(context, "aira_mobile.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                text TEXT NOT NULL,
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
        // v1 schema
    }

    fun addMessage(role: String, text: String) {
        val values = ContentValues().apply {
            put("role", role)
            put("text", text)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("messages", null, values)
    }

    fun recentMessages(limit: Int = 50): List<ChatEntry> {
        val out = mutableListOf<ChatEntry>()
        readableDatabase.rawQuery(
            "SELECT id, role, text, created_at FROM messages ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    ChatEntry(
                        id = cursor.getLong(0),
                        role = cursor.getString(1),
                        text = cursor.getString(2),
                        createdAt = cursor.getLong(3)
                    )
                )
            }
        }
        return out.reversed()
    }

    fun clearMessages() {
        writableDatabase.delete("messages", null, null)
    }
}
