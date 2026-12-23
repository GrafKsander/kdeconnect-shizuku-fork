/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

data class ClipboardHistoryEntry(
    val id: String,
    val type: String,
    val text: String?,
    val imagePath: String?,
    val mimeType: String?,
    val timestamp: Long,
    val source: String,
    val pinned: Boolean
)

class ClipboardHistoryRepository private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val imageDirectory = File(appContext.filesDir, "clipboard-history/images")
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) { changeListeners.add(listener) }

    fun removeChangeListener(listener: () -> Unit) { changeListeners.remove(listener) }

    private fun notifyChanged() {
        changeListeners.forEach { listener ->
            try { listener() } catch (_: Exception) { }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE $TABLE (
                id TEXT PRIMARY KEY NOT NULL,
                type TEXT NOT NULL,
                text_content TEXT,
                image_path TEXT,
                mime_type TEXT,
                timestamp INTEGER NOT NULL,
                source TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                fingerprint TEXT NOT NULL
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX clipboard_history_timestamp ON $TABLE(timestamp DESC)")
        db.execSQL("CREATE INDEX clipboard_history_fingerprint ON $TABLE(fingerprint, timestamp DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun isEnabled(): Boolean = preferences.getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getLimit(): Int = preferences.getInt(KEY_LIMIT, DEFAULT_LIMIT)

    fun setLimit(limit: Int) {
        preferences.edit().putInt(KEY_LIMIT, limit.coerceIn(5, 100)).apply()
        synchronized(lock) { prune(writableDatabase) }
    }

    /** 0 means unlimited retention. */
    fun getRetentionDays(): Int = preferences.getInt(KEY_RETENTION_DAYS, DEFAULT_RETENTION_DAYS)

    fun setRetentionDays(days: Int) {
        preferences.edit().putInt(KEY_RETENTION_DAYS, days.coerceAtLeast(0)).apply()
        synchronized(lock) { prune(writableDatabase) }
    }

    fun addText(text: String, source: String) {
        if (!isEnabled() || text.isBlank()) return
        try {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val fingerprint = digest("text:$text")
                if (isRecentDuplicate(writableDatabase, fingerprint, now)) return
                val values = ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("type", TYPE_TEXT)
                    put("text_content", text)
                    put("timestamp", now)
                    put("source", source.ifBlank { LOCAL_SOURCE })
                    put("pinned", 0)
                    put("fingerprint", fingerprint)
                }
                writableDatabase.insert(TABLE, null, values)
                prune(writableDatabase)
            }
            notifyChanged()
        } catch (_: Exception) {
            // History storage must never interfere with clipboard synchronization.
        }
    }

    fun addImage(sourceFile: File, mimeType: String, source: String) {
        if (!isEnabled() || !sourceFile.isFile || sourceFile.length() <= 0L ||
            sourceFile.length() > MAX_IMAGE_BYTES || !mimeType.startsWith("image/")
        ) return

        val fingerprint = digestFile(sourceFile) ?: return
        try {
            if (!imageDirectory.exists()) imageDirectory.mkdirs()
            if (!imageDirectory.isDirectory) return
        } catch (_: Exception) {
            return
        }
        val extension = sourceFile.extension.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "img"
        val storedFile = File(imageDirectory, "${UUID.randomUUID()}.$extension")
        try {
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(storedFile).use { output -> input.copyTo(output) }
            }
        } catch (_: Exception) {
            storedFile.delete()
            return
        }

        var committed = false
        try {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                if (isRecentDuplicate(writableDatabase, fingerprint, now)) return@synchronized
                val values = ContentValues().apply {
                    put("id", UUID.randomUUID().toString())
                    put("type", TYPE_IMAGE)
                    put("image_path", storedFile.absolutePath)
                    put("mime_type", mimeType)
                    put("timestamp", now)
                    put("source", source.ifBlank { LOCAL_SOURCE })
                    put("pinned", 0)
                    put("fingerprint", fingerprint)
                }
                if (writableDatabase.insert(TABLE, null, values) == -1L) return@synchronized
                committed = true
                prune(writableDatabase)
            }
        } catch (_: Exception) {
            // Keep a committed file if pruning fails; the writableDatabase still references it.
        }
        if (!committed) storedFile.delete() else notifyChanged()
    }

    fun getEntries(pinnedOnly: Boolean, typeFilter: String): List<ClipboardHistoryEntry> {
        synchronized(lock) {
            prune(writableDatabase)
            val clauses = mutableListOf<String>()
            if (pinnedOnly) clauses += "pinned = 1"
            when (typeFilter) {
                TYPE_TEXT, TYPE_IMAGE -> clauses += "type = '$typeFilter'"
            }
            val where = clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
            val result = mutableListOf<ClipboardHistoryEntry>()
            writableDatabase.query(TABLE, null, where, null, null, null, "timestamp DESC").use { cursor ->
                while (cursor.moveToNext()) {
                    result += ClipboardHistoryEntry(
                        id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
                        type = cursor.getString(cursor.getColumnIndexOrThrow("type")),
                        text = cursor.getString(cursor.getColumnIndexOrThrow("text_content")),
                        imagePath = cursor.getString(cursor.getColumnIndexOrThrow("image_path")),
                        mimeType = cursor.getString(cursor.getColumnIndexOrThrow("mime_type")),
                        timestamp = cursor.getLong(cursor.getColumnIndexOrThrow("timestamp")),
                        source = cursor.getString(cursor.getColumnIndexOrThrow("source")),
                        pinned = cursor.getInt(cursor.getColumnIndexOrThrow("pinned")) != 0
                    )
                }
            }
            return result
        }
    }

    fun setPinned(id: String, pinned: Boolean) {
        val changed = synchronized(lock) {
            val count = writableDatabase.update(TABLE, ContentValues().apply { put("pinned", if (pinned) 1 else 0) }, "id = ?", arrayOf(id))
            prune(writableDatabase)
            count > 0
        }
        if (changed) notifyChanged()
    }

    fun delete(id: String) {
        val changed = synchronized(lock) {
            val image = imagePathFor(id)
            val deleted = writableDatabase.delete(TABLE, "id = ?", arrayOf(id)) > 0
            if (deleted) image?.let(::File)?.delete()
            deleted
        }
        if (changed) notifyChanged()
    }

    /** Clears unpinned entries by default; pinned entries are removed only when requested. */
    fun clearHistory(includePinned: Boolean = false) {
        synchronized(lock) {
            if (includePinned) {
                writableDatabase.delete(TABLE, null, null)
                imageDirectory.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            } else {
                deleteMatching(writableDatabase, "pinned = 0", emptyArray())
            }
        }
        notifyChanged()
    }

    fun clearAll() = clearHistory(includePinned = true)

    private fun imagePathFor(id: String): String? {
        writableDatabase.query(TABLE, arrayOf("image_path"), "id = ?", arrayOf(id), null, null, null).use {
            return if (it.moveToFirst()) it.getString(0) else null
        }
    }

    private fun isRecentDuplicate(db: SQLiteDatabase, fingerprint: String, now: Long): Boolean {
        db.query(
            TABLE, arrayOf("id"), "fingerprint = ? AND timestamp >= ?",
            arrayOf(fingerprint, (now - DUPLICATE_WINDOW_MS).toString()), null, null, null, "1"
        ).use { return it.moveToFirst() }
    }

    private fun prune(db: SQLiteDatabase) {
        val retention = getRetentionDays()
        if (retention > 0) {
            val cutoff = System.currentTimeMillis() - retention * DAY_MS
            deleteMatching(db, "pinned = 0 AND timestamp < ?", arrayOf(cutoff.toString()))
        }
        val limit = getLimit()
        val staleIds = mutableListOf<String>()
        db.rawQuery(
            "SELECT id FROM $TABLE WHERE pinned = 0 ORDER BY timestamp DESC LIMIT -1 OFFSET ?",
            arrayOf(limit.toString())
        ).use { cursor -> while (cursor.moveToNext()) staleIds += cursor.getString(0) }
        staleIds.forEach { id ->
            val path = imagePathFor(id)
            if (db.delete(TABLE, "id = ?", arrayOf(id)) > 0) path?.let(::File)?.delete()
        }
    }

    private fun deleteMatching(db: SQLiteDatabase, where: String, args: Array<String>) {
        val paths = mutableListOf<String>()
        db.query(TABLE, arrayOf("image_path"), where, args, null, null, null).use {
            while (it.moveToNext()) it.getString(0)?.let(paths::add)
        }
        db.delete(TABLE, where, args)
        paths.forEach { File(it).delete() }
    }

    private fun digest(value: String): String = digestBytes(value.toByteArray(Charsets.UTF_8))

    private fun digestFile(file: File): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null
    }

    private fun digestBytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val TYPE_TEXT = "text"
        const val TYPE_IMAGE = "image"
        const val LOCAL_SOURCE = "This device"
        const val LEGACY_LOCAL_SOURCE = "На этом устройстве"
        private const val DATABASE_NAME = "clipboard-history.db"
        private const val DATABASE_VERSION = 1
        private const val TABLE = "entries"
        private const val PREFERENCES = "clipboard_history_preferences"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_LIMIT = "limit"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val DEFAULT_LIMIT = 100
        private const val DEFAULT_RETENTION_DAYS = 30
        private const val MAX_IMAGE_BYTES = 128L * 1024L * 1024L
        private const val DUPLICATE_WINDOW_MS = 2000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private val lock = Any()
        @Volatile private var instance: ClipboardHistoryRepository? = null

        fun get(context: Context): ClipboardHistoryRepository =
            instance ?: synchronized(this) {
                instance ?: ClipboardHistoryRepository(context).also { instance = it }
            }
    }
}
