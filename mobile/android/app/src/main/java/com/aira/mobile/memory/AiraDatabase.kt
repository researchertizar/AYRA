package com.aira.mobile.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.aira.mobile.core.AutomationRuleDraft
import com.aira.mobile.core.MemoryKind
import com.aira.mobile.core.MemorySensitivity
import com.aira.mobile.core.ModelProposal
import com.aira.mobile.security.EncryptedEnvelope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

data class PersistedAutomationRule(
    val id: Long,
    val name: String,
    val enabled: Boolean,
    val triggerKind: String,
    val hour24: Int,
    val minute: Int,
    val prayerName: String,
    val offsetMinutes: Int,
    val recurrence: String,
    val apiUrl: String,
    val jsonField: String,
    val targetValue: String,
    val actionToolId: String,
    val actionLabel: String,
    val nextRunAtMs: Long,
    val lastFiredOccurrenceMin: Long,
    val generation: Int
)

data class PersistedReminder(
    val id: Long,
    val title: String,
    val dueAtMs: Long,
    val state: String
)

/**
 * Local SQLite v4 persistence, FTS4 memory index, automation store, quota ledger & encrypted state.
 * Forward-migrates cleanly from v1/v2/v3 without losing any user chats, notes, or action logs.
 */
class AiraDatabase(
    context: Context,
    private val crypto: EncryptedEnvelope = EncryptedEnvelope()
) : SQLiteOpenHelper(context, "aira_mobile.db", null, 4) {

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
        createV4AgentTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE messages ADD COLUMN badge TEXT")
            } catch (_: Exception) {}
        }
        if (oldVersion < 3) {
            createActionHistoryTable(db)
        }
        if (oldVersion < 4) {
            createV4AgentTables(db)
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

    private fun createV4AgentTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL,
                encrypted_content TEXT NOT NULL,
                trigger_phrase TEXT NOT NULL DEFAULT '',
                encrypted_target_cmd TEXT NOT NULL DEFAULT '',
                sensitivity TEXT NOT NULL DEFAULT 'STANDARD',
                confirmed INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        try {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts4(record_id, permitted_search_text)"
            )
        } catch (_: Exception) {
            // Fallback plain index table if vendor SQLite omits FTS4
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS memory_fts (record_id INTEGER PRIMARY KEY, permitted_search_text TEXT NOT NULL)"
            )
        }
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS automation_rules (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                trigger_kind TEXT NOT NULL,
                hour24 INTEGER NOT NULL DEFAULT -1,
                minute INTEGER NOT NULL DEFAULT 0,
                prayer_name TEXT NOT NULL DEFAULT '',
                offset_minutes INTEGER NOT NULL DEFAULT 0,
                recurrence TEXT NOT NULL DEFAULT 'daily',
                api_url TEXT NOT NULL DEFAULT '',
                json_field TEXT NOT NULL DEFAULT '',
                target_value TEXT NOT NULL DEFAULT '',
                action_tool_id TEXT NOT NULL DEFAULT 'reminder.notify',
                action_label TEXT NOT NULL DEFAULT '',
                next_run_at INTEGER NOT NULL DEFAULT 0,
                last_fired_occurrence_min INTEGER NOT NULL DEFAULT -1,
                generation INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS reminders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                encrypted_title TEXT NOT NULL,
                due_at INTEGER NOT NULL,
                state TEXT NOT NULL DEFAULT 'SCHEDULED',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS provider_usage (
                provider_id TEXT NOT NULL,
                day_key TEXT NOT NULL,
                request_count INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (provider_id, day_key)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS data_cache (
                cache_key TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                provenance TEXT NOT NULL,
                fetched_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dismissed_suggestions (
                suggestion_key TEXT PRIMARY KEY,
                dismissed_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    // ─── Messages & Action Audit ─────────────────────────────────────────────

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

    // ─── Encrypted Memory, Aliases & Corrections (v4) ────────────────────────

    fun saveStructuredMemory(proposal: ModelProposal.MemoryProposal): Long {
        val cleanContent = proposal.content.trim()
        if (cleanContent.isEmpty()) return -1L
        val normTrigger = MemoryAndLearningEngine.normalizePhrase(proposal.triggerPhrase)
        val db = writableDatabase
        val now = System.currentTimeMillis()

        // If updating an existing alias/correction with the same trigger phrase, supersede it cleanly
        if (normTrigger.isNotEmpty()) {
            db.delete("memory_records", "trigger_phrase = ?", arrayOf(normTrigger))
        }

        val encContent = crypto.encryptText(cleanContent, "memory_records:content")
        val encTarget = if (proposal.targetCommand.isNotBlank()) {
            crypto.encryptText(proposal.targetCommand.trim(), "memory_records:target")
        } else ""

        val values = ContentValues().apply {
            put("kind", proposal.kind.name)
            put("encrypted_content", encContent)
            put("trigger_phrase", normTrigger)
            put("encrypted_target_cmd", encTarget)
            put("sensitivity", proposal.sensitivity.name)
            put("confirmed", 1)
            put("updated_at", now)
        }
        val rowId = db.insert("memory_records", null, values)
        if (rowId > 0) {
            val tags = MemoryAndLearningEngine.buildPermittedSearchTags(
                cleanContent,
                normTrigger,
                proposal.sensitivity
            )
            if (tags.isNotEmpty()) {
                try {
                    val fts = ContentValues().apply {
                        put("record_id", rowId)
                        put("permitted_search_text", tags)
                    }
                    db.insert("memory_fts", null, fts)
                } catch (_: Exception) {}
            }
        }
        return rowId
    }

    fun listStructuredMemories(limit: Int = 30): List<StoredMemoryRecord> {
        val out = ArrayList<StoredMemoryRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, kind, encrypted_content, trigger_phrase, encrypted_target_cmd, sensitivity, confirmed, updated_at
            FROM memory_records
            ORDER BY updated_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val kind = runCatching { MemoryKind.valueOf(c.getString(1)) }.getOrDefault(MemoryKind.FACT)
                val content = crypto.decryptText(c.getString(2), "memory_records:content") ?: continue
                val trig = c.getString(3).orEmpty()
                val rawTarget = c.getString(4).orEmpty()
                val target = if (rawTarget.isNotEmpty()) {
                    crypto.decryptText(rawTarget, "memory_records:target").orEmpty()
                } else ""
                val sens = runCatching { MemorySensitivity.valueOf(c.getString(5)) }.getOrDefault(MemorySensitivity.STANDARD)
                val confirmed = c.getInt(6) != 0
                val updated = c.getLong(7)
                out.add(StoredMemoryRecord(id, kind, content, trig, target, sens, confirmed, updated))
            }
        }
        return out
    }

    fun searchRelevantMemories(query: String, limit: Int = 8): List<StoredMemoryRecord> {
        val tokens = query.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .take(4)
        if (tokens.isEmpty()) return listStructuredMemories(limit)

        val matchedIds = LinkedHashSet<Long>()
        try {
            val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
            readableDatabase.rawQuery(
                "SELECT record_id FROM memory_fts WHERE permitted_search_text MATCH ? LIMIT ?",
                arrayOf(ftsQuery, limit.toString())
            ).use { c ->
                while (c.moveToNext()) matchedIds.add(c.getLong(0))
            }
        } catch (_: Exception) {}

        val all = listStructuredMemories(40)
        if (matchedIds.isEmpty()) return all.take(limit)
        val prioritized = all.filter { it.id in matchedIds } + all.filter { it.id !in matchedIds }
        return prioritized.take(limit)
    }

    fun deleteStructuredMemory(id: Long) {
        writableDatabase.delete("memory_records", "id = ?", arrayOf(id.toString()))
        try {
            writableDatabase.delete("memory_fts", "record_id = ?", arrayOf(id.toString()))
        } catch (_: Exception) {}
    }

    // Legacy wrappers kept seamless so all existing callers & UI notes merge cleanly
    fun addMemoryNote(note: String) {
        val clean = note.trim()
        if (clean.isEmpty()) return
        saveStructuredMemory(
            ModelProposal.MemoryProposal(
                kind = MemoryKind.FACT,
                content = clean,
                sensitivity = MemoryAndLearningEngine.classifySensitivity(clean)
            )
        )
    }

    fun listMemoryNotes(limit: Int = 20): List<String> {
        val structured = listStructuredMemories(limit).map { it.content }
        val legacy = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT note FROM preferences ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val note = cursor.getString(0)?.trim().orEmpty()
                if (note.isNotEmpty()) legacy.add(note)
            }
        }
        return (structured + legacy).distinct().take(limit)
    }

    fun clearMemoryNotes() {
        writableDatabase.delete("preferences", null, null)
        writableDatabase.delete("memory_records", null, null)
        try {
            writableDatabase.delete("memory_fts", null, null)
        } catch (_: Exception) {}
    }

    // ─── Persistent Reminders & Dynamic Automations (v4) ─────────────────────

    fun insertReminder(title: String, dueAtMs: Long): Long {
        val enc = crypto.encryptText(title.trim(), "reminders:title")
        val cv = ContentValues().apply {
            put("encrypted_title", enc)
            put("due_at", dueAtMs)
            put("state", "SCHEDULED")
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("reminders", null, cv)
    }

    fun activeReminders(limit: Int = 25): List<PersistedReminder> {
        val out = ArrayList<PersistedReminder>()
        readableDatabase.rawQuery(
            "SELECT id, encrypted_title, due_at, state FROM reminders WHERE state = 'SCHEDULED' ORDER BY due_at ASC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val title = crypto.decryptText(c.getString(1), "reminders:title") ?: "Reminder"
                out.add(PersistedReminder(id, title, c.getLong(2), c.getString(3)))
            }
        }
        return out
    }

    fun getReminderById(id: Long): PersistedReminder? {
        readableDatabase.rawQuery(
            "SELECT id, encrypted_title, due_at, state FROM reminders WHERE id = ?",
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToFirst()) {
                val title = crypto.decryptText(c.getString(1), "reminders:title") ?: "Reminder"
                return PersistedReminder(c.getLong(0), title, c.getLong(2), c.getString(3))
            }
        }
        return null
    }

    fun markReminderFired(id: Long) {
        val cv = ContentValues().apply { put("state", "FIRED") }
        writableDatabase.update("reminders", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteReminder(id: Long) {
        writableDatabase.delete("reminders", "id = ?", arrayOf(id.toString()))
    }

    fun upsertAutomationRule(draft: AutomationRuleDraft, nextRunAtMs: Long): Long {
        val cv = ContentValues().apply {
            put("name", draft.name)
            put("enabled", 1)
            put("trigger_kind", draft.triggerKind)
            put("hour24", draft.hour24)
            put("minute", draft.minute)
            put("prayer_name", draft.prayerName)
            put("offset_minutes", draft.offsetMinutes)
            put("recurrence", draft.recurrence)
            put("api_url", draft.apiUrl)
            put("json_field", draft.jsonField)
            put("target_value", draft.targetValue)
            put("action_tool_id", draft.actionToolId)
            put("action_label", draft.actionArgs["label"] ?: draft.name)
            put("next_run_at", nextRunAtMs)
            put("last_fired_occurrence_min", -1L)
            put("generation", 1)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("automation_rules", null, cv)
    }

    fun listAutomationRules(): List<PersistedAutomationRule> {
        val out = ArrayList<PersistedAutomationRule>()
        readableDatabase.rawQuery(
            """
            SELECT id, name, enabled, trigger_kind, hour24, minute, prayer_name, offset_minutes,
                   recurrence, api_url, json_field, target_value, action_tool_id, action_label,
                   next_run_at, last_fired_occurrence_min, generation
            FROM automation_rules
            ORDER BY id DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readRuleRow(c))
            }
        }
        return out
    }

    fun getAutomationRule(id: Long): PersistedAutomationRule? {
        readableDatabase.rawQuery(
            """
            SELECT id, name, enabled, trigger_kind, hour24, minute, prayer_name, offset_minutes,
                   recurrence, api_url, json_field, target_value, action_tool_id, action_label,
                   next_run_at, last_fired_occurrence_min, generation
            FROM automation_rules
            WHERE id = ?
            """.trimIndent(),
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToFirst()) return readRuleRow(c)
        }
        return null
    }

    private fun readRuleRow(c: android.database.Cursor): PersistedAutomationRule =
        PersistedAutomationRule(
            id = c.getLong(0),
            name = c.getString(1),
            enabled = c.getInt(2) != 0,
            triggerKind = c.getString(3),
            hour24 = c.getInt(4),
            minute = c.getInt(5),
            prayerName = c.getString(6),
            offsetMinutes = c.getInt(7),
            recurrence = c.getString(8),
            apiUrl = c.getString(9),
            jsonField = c.getString(10),
            targetValue = c.getString(11),
            actionToolId = c.getString(12),
            actionLabel = c.getString(13),
            nextRunAtMs = c.getLong(14),
            lastFiredOccurrenceMin = c.getLong(15),
            generation = c.getInt(16)
        )

    fun updateRuleScheduleAndDedup(id: Long, nextRunAtMs: Long, firedOccurrenceMin: Long? = null, enabled: Boolean? = null) {
        val cv = ContentValues().apply {
            put("next_run_at", nextRunAtMs)
            if (firedOccurrenceMin != null) put("last_fired_occurrence_min", firedOccurrenceMin)
            if (enabled != null) put("enabled", if (enabled) 1 else 0)
        }
        writableDatabase.update("automation_rules", cv, "id = ?", arrayOf(id.toString()))
    }

    fun setRuleEnabled(id: Long, enabled: Boolean, nextRunAtMs: Long) {
        val currentGen = getAutomationRule(id)?.generation ?: 1
        val cv = ContentValues().apply {
            put("enabled", if (enabled) 1 else 0)
            put("next_run_at", nextRunAtMs)
            put("generation", currentGen + 1)
        }
        writableDatabase.update("automation_rules", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteAutomationRule(id: Long) {
        writableDatabase.delete("automation_rules", "id = ?", arrayOf(id.toString()))
    }

    // ─── Free Cloud Provider Daily Quota & Data Cache ────────────────────────

    fun todayKey(nowMs: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    fun getProviderRequestsToday(providerId: String, nowMs: Long = System.currentTimeMillis()): Int {
        val day = todayKey(nowMs)
        readableDatabase.rawQuery(
            "SELECT request_count FROM provider_usage WHERE provider_id = ? AND day_key = ?",
            arrayOf(providerId.lowercase(Locale.US), day)
        ).use { c ->
            if (c.moveToFirst()) return c.getInt(0)
        }
        return 0
    }

    fun incrementProviderRequestsToday(providerId: String, nowMs: Long = System.currentTimeMillis()): Int {
        val p = providerId.lowercase(Locale.US)
        val day = todayKey(nowMs)
        val next = getProviderRequestsToday(p, nowMs) + 1
        val cv = ContentValues().apply {
            put("provider_id", p)
            put("day_key", day)
            put("request_count", next)
        }
        writableDatabase.insertWithOnConflict("provider_usage", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return next
    }

    fun putCache(key: String, payloadJson: String, provenance: String, ttlMs: Long) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("cache_key", key)
            put("payload_json", payloadJson)
            put("provenance", provenance)
            put("fetched_at", now)
            put("expires_at", now + ttlMs)
        }
        writableDatabase.insertWithOnConflict("data_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getFreshCache(key: String, nowMs: Long = System.currentTimeMillis()): Pair<String, String>? {
        readableDatabase.rawQuery(
            "SELECT payload_json, provenance, expires_at FROM data_cache WHERE cache_key = ?",
            arrayOf(key)
        ).use { c ->
            if (c.moveToFirst() && c.getLong(2) >= nowMs) {
                return c.getString(0) to c.getString(1)
            }
        }
        return null
    }

    fun dismissSuggestion(key: String) {
        val cv = ContentValues().apply {
            put("suggestion_key", key)
            put("dismissed_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("dismissed_suggestions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun dismissedSuggestionKeys(): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery("SELECT suggestion_key FROM dismissed_suggestions", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }
}
