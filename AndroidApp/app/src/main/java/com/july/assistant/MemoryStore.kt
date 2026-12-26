package com.july.assistant

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.util.Locale

/**
 * Tier 3 persistent local memory backed by Android's built-in SQLite + FTS4
 * (with zero extra Gradle dependencies for small APKs and 4 GB RAM devices).
 *
 * Uses FTS4 (`tokenize=unicode61`) for broad compatibility back to API 26, and
 * falls back cleanly to a LIKE scan if FTS is unavailable. Only returns the
 * top 2–3 matching facts per query.
 */
class MemoryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    FactRetriever {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS facts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS facts_fts USING fts4(content)"
            )
        }.onFailure {
            Log.w(TAG, "FTS virtual table unavailable; using LIKE fallback")
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    override fun save(fact: String) {
        val clean = fact.trim().take(300)
        if (clean.isEmpty()) return
        runCatching {
            val db = writableDatabase
            val cv = ContentValues().apply {
                put("content", clean)
                put("created_at", System.currentTimeMillis())
            }
            val rowId = db.insertWithOnConflict("facts", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            if (rowId != -1L) {
                runCatching {
                    val fts = ContentValues().apply {
                        put("rowid", rowId)
                        put("content", clean)
                    }
                    db.insert("facts_fts", null, fts)
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed saving fact", it)
        }
    }

    override fun search(query: String, limit: Int): List<String> {
        val capped = limit.coerceIn(1, 3)
        val tokens = query.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
            .distinct()
            .take(6)
        if (tokens.isEmpty()) return emptyList()

        val db = runCatching { readableDatabase }.getOrNull() ?: return emptyList()

        // Try FTS match first.
        val ftsQuery = tokens.joinToString(" OR ") { "$it*" }
        val ftsResults = runCatching {
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT content FROM facts_fts WHERE facts_fts MATCH ? LIMIT ?",
                arrayOf(ftsQuery, capped.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(cursor.getString(0))
                }
            }
            out
        }.getOrNull()

        if (!ftsResults.isNullOrEmpty()) return ftsResults

        // Fallback: simple LIKE query on the base table.
        return runCatching {
            val where = tokens.joinToString(" OR ") { "LOWER(content) LIKE ?" }
            val args = tokens.map { "%$it%" }.toTypedArray() + capped.toString()
            val out = mutableListOf<String>()
            db.rawQuery(
                "SELECT content FROM facts WHERE $where ORDER BY created_at DESC LIMIT ?",
                args
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(cursor.getString(0))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val TAG = "MemoryStore"
        private const val DB_NAME = "july_memory.db"
        private const val DB_VERSION = 1
    }
}
