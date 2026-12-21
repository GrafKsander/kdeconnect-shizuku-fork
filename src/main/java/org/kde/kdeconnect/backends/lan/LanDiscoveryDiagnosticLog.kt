/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.backends.lan

import android.content.Context
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Bounded, low-volume diagnostics for LAN discovery and connection setup.
 * Never records clipboard contents, private keys, or certificate material.
 */
object LanDiscoveryDiagnosticLog {
    private const val FILE_NAME = "lan-discovery-diagnostics.log"
    private const val MAX_BYTES = 512 * 1024L
    private val lock = Any()
    private val lastRecordedAt = ConcurrentHashMap<String, Long>()

    fun record(
        context: Context,
        message: String,
        throttleKey: String? = null,
        throttleMs: Long = 30_000L
    ) {
        if (throttleKey != null) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lastRecordedAt) {
                val previous = lastRecordedAt[throttleKey]
                if (previous != null && now - previous < throttleMs) return
                lastRecordedAt[throttleKey] = now
            }
        }

        synchronized(lock) {
            try {
                val appContext = context.applicationContext
                val file = appContext.getFileStreamPath(FILE_NAME)
                if (file.exists() && file.length() > MAX_BYTES) {
                    val old = file.readText()
                    file.writeText(old.takeLast((MAX_BYTES / 4).toInt()))
                }
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                appContext.openFileOutput(FILE_NAME, Context.MODE_APPEND).bufferedWriter().use {
                    it.append(timestamp).append(" ").append(message).append('\n')
                }
            } catch (_: Exception) {
                // Diagnostics must never interfere with KDE Connect networking.
            }
        }
    }

    fun read(context: Context): String = synchronized(lock) {
        try {
            val file = context.applicationContext.getFileStreamPath(FILE_NAME)
            if (file.exists()) file.readText() else ""
        } catch (_: Exception) {
            ""
        }
    }
}
