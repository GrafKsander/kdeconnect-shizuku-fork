/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import org.kde.kdeconnect_tp.BuildConfig
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClipboardListener {
    enum class ClipboardContentType {
        Text,
        Password,
    }

    interface ClipboardObserver {
        fun clipboardChanged(content: String, contentType: ClipboardContentType)
    }

    private val observers: HashSet<ClipboardObserver> = HashSet()

    private val context: Context
    var currentContent: String? = null
        private set
    var currentContentType: ClipboardContentType = ClipboardContentType.Text
        private set
    var updateTimestamp: Long = 0
        private set

    private lateinit var cm: ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var shizukuBindingInFlight = false

    @Volatile
    private var shizukuBinderReceived = false

    @Volatile
    private var shizukuPermissionRequestInFlight = false

    @Volatile
    private var shizukuService: IClipboardMonitorService? = null

    @Volatile
    private var readLogsWorker: Thread? = null

    @Volatile
    private var readLogsProcess: Process? = null

    private val privilegedCallback = object : IClipboardMonitorCallback.Stub() {
        override fun onClipboardUriObserved(
            uri: String?,
            mimeType: String?,
            packageName: String?,
            openResult: String?,
            bytesRead: Long,
            errorType: String?
        ) {
            if (uri.isNullOrBlank()) return
            mainHandler.post {
                imageDiag("IMAGE_DIAG source=shizuku-service package=$packageName openResult=${openResult ?: "unknown"} bytesRead=$bytesRead error=${errorType ?: "none"}")
                diagnoseUri("shizuku-to-app", Uri.parse(uri), mimeType, packageName)
                // URI grants are not transferred with the URI string over Binder.
                // Bring the app to the foreground so Android can grant clipboard access
                // to this process, then re-read the original ClipData there.
                try {
                    context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
                    imageDiag("IMAGE_DIAG source=shizuku-to-app foregroundActivity=launched")
                } catch (t: Throwable) {
                    imageDiag("IMAGE_DIAG source=shizuku-to-app foregroundActivity=failed error=${t.javaClass.simpleName}", warning = true)
                }
            }
        }

        override fun onClipboardTextChanged(text: String?, isSensitive: Boolean) {
            if (text.isNullOrEmpty()) return

            Log.d(TAG, "Shizuku monitor delivered clipboard text")

            mainHandler.post {
                val contentType = if (isSensitive) {
                    ClipboardContentType.Password
                } else {
                    ClipboardContentType.Text
                }
                if (text == currentContent && contentType == currentContentType) return@post

                updateTimestamp = System.currentTimeMillis()
                currentContent = text
                currentContentType = contentType

                val snapshot = observers.toList()
                for (observer in snapshot) {
                    observer.clipboardChanged(text, contentType)
                }
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        shizukuBinderReceived = true
        Log.d(TAG, "Shizuku binder received")
        ensureClipboardMonitor()
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(TAG, "Shizuku user service connected: $name")
            shizukuBindingInFlight = false

            try {
                val remote = IClipboardMonitorService.Stub.asInterface(service)
                shizukuService = remote
                remote?.start(privilegedCallback)
                Log.d(TAG, "Requested remote clipboard monitor start")
                stopReadLogsListener()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed starting Shizuku clipboard monitor", t)
                shizukuService = null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "Shizuku user service disconnected: $name")
            shizukuService = null
            shizukuBindingInFlight = false
            ensureClipboardMonitor()
        }
    }

    private constructor(ctx: Context) {
        context = ctx.applicationContext

        Handler(Looper.getMainLooper()).post {
            cm = context.getSystemService<ClipboardManager>()!!
            cm.addPrimaryClipChangedListener { this.onClipboardChanged() }
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Log.d(TAG, "Registered Shizuku binder listener")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register Shizuku binder listener", t)
        }

        ensureClipboardMonitor()
    }

    fun registerObserver(observer: ClipboardObserver) {
        observers.add(observer)
    }

    fun removeObserver(observer: ClipboardObserver) {
        observers.remove(observer)
    }

    private fun hasReadLogsPermission(): Boolean {
        return Build.VERSION.SDK_INT > Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
    }

    private fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    private fun isShizukuAvailableAndAuthorized(): Boolean {
        return try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensureClipboardMonitor() {
        val hasReadLogs = hasReadLogsPermission()
        val binderReceived = shizukuBinderReceived
        val shizukuAvailable = if (binderReceived) isShizukuAvailable() else false
        val shizukuAuthorized = if (binderReceived) isShizukuAvailableAndAuthorized() else false

        Log.d(
            TAG,
            "ensureClipboardMonitor: readLogs=$hasReadLogs binderReceived=$binderReceived shizukuAvailable=$shizukuAvailable shizukuAuthorized=$shizukuAuthorized"
        )

        if (shizukuAuthorized) {
            startShizukuClipboardMonitor()
            stopReadLogsListener()
            return
        }

        if (hasReadLogs) {
            startReadLogsListener()
        }

        if (!binderReceived) {
            Log.d(TAG, "Shizuku binder not received yet")
            return
        }

        if (shizukuAvailable) {
            requestShizukuPermission()
        } else {
            Log.d(TAG, "Shizuku binder unavailable")
        }
    }

    private fun requestShizukuPermission() {
        if (shizukuPermissionRequestInFlight) {
            Log.d(TAG, "Shizuku permission request already in flight")
            return
        }

        shizukuPermissionRequestInFlight = true
        Log.d(TAG, "Requesting Shizuku permission")

        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != SHIZUKU_PERMISSION_REQUEST_CODE) return

                Shizuku.removeRequestPermissionResultListener(this)
                shizukuPermissionRequestInFlight = false

                Log.d(TAG, "Shizuku permission result: $grantResult")

                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    startShizukuClipboardMonitor()
                    stopReadLogsListener()
                }
            }
        }

        Shizuku.addRequestPermissionResultListener(listener)
        try {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            Shizuku.removeRequestPermissionResultListener(listener)
            shizukuPermissionRequestInFlight = false
            Log.w(TAG, "Shizuku.requestPermission failed", t)
        }
    }

    private fun clipboardLogcatFilter(): String {
        return if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            "E ClipboardService"
        } else {
            "ClipboardService:E"
        }
    }

    private fun clipboardLogcatSince(): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
    }

    private fun startReadLogsListener() {
        val existing = readLogsWorker
        if (existing != null && existing.isAlive) return

        readLogsWorker = Thread({
            var localProcess: Process? = null
            try {
                localProcess = Runtime.getRuntime().exec(
                    arrayOf("logcat", "-T", clipboardLogcatSince(), clipboardLogcatFilter(), "*:S")
                )
                readLogsProcess = localProcess

                BufferedReader(InputStreamReader(localProcess.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        if (line.contains(BuildConfig.APPLICATION_ID)) {
                            Log.d(TAG, "READ_LOGS fallback observed denial; launching floating activity")
                            mainHandler.post {
                                try {
                                    context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
                                } catch (t: Throwable) {
                                    Log.w(TAG, "READ_LOGS fallback launch failed", t)
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "READ_LOGS fallback watcher failed", t)
            } finally {
                try {
                    localProcess?.destroy()
                } catch (_: Throwable) {
                }

                if (readLogsProcess === localProcess) {
                    readLogsProcess = null
                }
                readLogsWorker = null
            }
        }, "kdeconnect-clipboard-readlogs").apply {
            isDaemon = true
            start()
        }

        Log.d(TAG, "Started READ_LOGS clipboard fallback")
    }

    private fun stopReadLogsListener() {
        try {
            readLogsWorker?.interrupt()
        } catch (_: Throwable) {
        }

        try {
            readLogsProcess?.destroy()
        } catch (_: Throwable) {
        }

        readLogsWorker = null
        readLogsProcess = null
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(
            ComponentName(context, ClipboardMonitorUserService::class.java)
        )
            .daemon(false)
            .tag("clipboard_monitor_v5")
            .processNameSuffix("clipboard_monitor_v5")
            .version(5)
            .debuggable(BuildConfig.DEBUG)
    }

    private fun startShizukuClipboardMonitor() {
        if (shizukuService != null || shizukuBindingInFlight) {
            Log.d(TAG, "Shizuku clipboard monitor already started/binding")
            return
        }

        shizukuBindingInFlight = true
        Log.d(TAG, "Binding Shizuku user service")

        try {
            Shizuku.bindUserService(userServiceArgs(), userServiceConnection)
        } catch (t: Throwable) {
            shizukuBindingInFlight = false
            Log.w(TAG, "Shizuku.bindUserService failed", t)
        }
    }

    fun onClipboardChanged() {
        try {
            val clip = cm.primaryClip!!
            diagnoseClip("app-main", clip, context.packageName)
            val item = clip.getItemAt(0)
            // Do not coerce a URI-only image clip to its textual content:// string.
            // The image must be read as binary data, not propagated as clipboard text.
            val content = item.text?.toString()
                ?: item.htmlText
                ?: if (item.uri == null && item.intent != null) item.coerceToText(context).toString() else return
            val contentType = detectContentType(clip)

            if (content == currentContent && contentType == currentContentType) {
                return
            }
            updateTimestamp = System.currentTimeMillis()
            currentContent = content
            currentContentType = contentType

            for (observer in observers) {
                observer.clipboardChanged(content, contentType)
            }
        } catch (_: Exception) {
            // probably clipboard was not text or access was denied
        }
    }

    private fun imageDiag(message: String, warning: Boolean = false) {
        if (warning) Log.w(TAG, message) else Log.i(TAG, message)
        ImageDiagnosticLog.record(context, message)
    }

    private fun diagnoseClip(source: String, clip: ClipData, packageName: String?) {
        if (clip.itemCount <= 0) {
            imageDiag("IMAGE_DIAG source=$source itemCount=0")
            return
        }
        val item = clip.getItemAt(0)
        val uri = item.uri
        val mimeTypes = (0 until clip.description.mimeTypeCount)
            .joinToString(",") { index -> clip.description.getMimeType(index) }
        imageDiag("IMAGE_DIAG source=$source package=$packageName itemCount=${clip.itemCount} mimeTypes=$mimeTypes hasUri=${uri != null} uid=${android.os.Process.myUid()}")
        if (uri != null) diagnoseUri(source, uri, mimeTypes, packageName)
    }

    private fun diagnoseUri(source: String, uri: Uri, mimeType: String?, packageName: String?) {
        imageDiag("IMAGE_DIAG source=$source package=$packageName scheme=${uri.scheme} authority=${uri.authority} mimeType=$mimeType uid=${android.os.Process.myUid()}")
        try {
            val resolver = context.contentResolver
            resolver.openInputStream(uri).use { stream ->
                if (stream == null) {
                    imageDiag("IMAGE_DIAG source=$source openResult=null", warning = true)
                    return
                }
                val buffer = ByteArray(8192)
                var total = 0
                while (total < 65536) {
                    val count = stream.read(buffer, 0, minOf(buffer.size, 65536 - total))
                    if (count <= 0) break
                    total += count
                }
                imageDiag("IMAGE_DIAG source=$source openResult=success bytesRead=$total limit=65536")
            }
        } catch (t: Throwable) {
            imageDiag("IMAGE_DIAG source=$source openResult=failure error=${t.javaClass.simpleName}", warning = true)
        }
    }

    fun setText(text: String?) {
        if (this::cm.isInitialized) {
            if (text == currentContent) {
                return
            }
            updateTimestamp = System.currentTimeMillis()
            currentContent = text
            currentContentType = ClipboardContentType.Text
            cm.setPrimaryClip(ClipData.newPlainText(null, text))
        }
    }

    companion object {
        private const val TAG = "KDEClipboard"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

        private var _instance: ClipboardListener? = null

        fun instance(context: Context): ClipboardListener {
            return _instance ?: ClipboardListener(context).also { _instance = it }
        }

        fun detectContentType(clip: ClipData?): ClipboardContentType {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return ClipboardContentType.Text
            }
            if (clip?.description?.extras
                    ?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
            ) {
                return ClipboardContentType.Password
            }
            return ClipboardContentType.Text
        }
    }
}
