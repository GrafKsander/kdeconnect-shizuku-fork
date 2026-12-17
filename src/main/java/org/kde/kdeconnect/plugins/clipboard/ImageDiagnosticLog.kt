/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small, private diagnostic journal for clipboard image URI investigations.
 * Never pass full content URIs or clipboard contents to this class.
 */
object ImageDiagnosticLog {
    private const val FILE_NAME = "clipboard-image-diagnostics.log"
    private const val MAX_BYTES = 512 * 1024
    private val lock = Any()

    fun record(context: Context, message: String) {
        synchronized(lock) {
            try {
                val file = context.applicationContext.getFileStreamPath(FILE_NAME)
                if (file.exists() && file.length() > MAX_BYTES) {
                    val old = file.readText()
                    file.writeText(old.takeLast(MAX_BYTES / 2))
                }
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                context.applicationContext.openFileOutput(FILE_NAME, Context.MODE_APPEND).bufferedWriter().use {
                    it.append(timestamp).append(" ").append(message).append('\n')
                }
            } catch (_: Exception) {
                // Diagnostics must never interfere with clipboard monitoring.
            }
        }
    }

    fun read(context: Context): String {
        synchronized(lock) {
            val file = context.applicationContext.getFileStreamPath(FILE_NAME)
            return if (file.exists()) file.readText() else ""
        }
    }
}
