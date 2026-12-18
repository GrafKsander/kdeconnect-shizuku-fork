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
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import org.kde.kdeconnect_tp.BuildConfig
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

class ClipboardListener {
    enum class ClipboardContentType {
        Text,
        Password,
    }

    interface ClipboardObserver {
        fun clipboardChanged(content: String, contentType: ClipboardContentType)
    }

    interface ClipboardImageObserver {
        fun clipboardImageAvailable(file: File, mimeType: String, transferId: String)
    }

    private val observers: HashSet<ClipboardObserver> = HashSet()
    private val imageObservers = CopyOnWriteArraySet<ClipboardImageObserver>()
    private val incomingImageUris = ConcurrentHashMap<String, Long>()
    private val imageCopyAttempts = ConcurrentHashMap<String, Long>()

    private val context: Context
    var currentContent: String? = null
        private set
    var currentContentType: ClipboardContentType = ClipboardContentType.Text
        private set
    var updateTimestamp: Long = 0
        private set

    private lateinit var cm: ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val imageCopyWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kdeconnect-clipboard-image-copy").apply { isDaemon = true }
    }

    @Volatile
    private var shizukuBindingInFlight = false

    @Volatile
    private var shizukuBinderReceived = false

    @Volatile
    private var shizukuPermissionRequestInFlight = false

    @Volatile
    private var shizukuService: IClipboardMonitorService? = null

    @Volatile
    private var shizukuReconnectBackoffMs = 1000L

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
            errorType: String?,
            clipStamp: String?
        ) {
            if (uri.isNullOrBlank() || clipStamp.isNullOrBlank()) return
            if (isIncomingImageUri(uri)) {
                Log.d(TAG, "Ignoring clipboard image received from another device")
                return
            }
            mainHandler.post {
                imageDiag("IMAGE_DIAG source=shizuku-service package=$packageName status=${openResult ?: "queued"}")
                imageCopyWorker.execute {
                    copyClipboardImageFromShizuku(clipStamp, mimeType)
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
                if (contentType != ClipboardContentType.Password) {
                    ClipboardHistoryRepository.get(context).addText(text, ClipboardHistoryRepository.LOCAL_SOURCE)
                }

                val snapshot = observers.toList()
                for (observer in snapshot) {
                    observer.clipboardChanged(text, contentType)
                }
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        shizukuBinderReceived = true
        shizukuReconnectBackoffMs = 1000L
        mainHandler.removeCallbacks(shizukuReconnectRunnable)
        Log.d(TAG, "Shizuku binder received")
        ensureClipboardMonitor()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.removeCallbacks(shizukuBindWatchdog)
        mainHandler.removeCallbacks(shizukuReconnectRunnable)
        shizukuBinderReceived = false
        shizukuService = null
        shizukuBindingInFlight = false
        shizukuPermissionRequestInFlight = false
        shizukuReconnectBackoffMs = 1000L
        Log.w(TAG, "Shizuku binder died; waiting for binder recovery")
    }

    private val shizukuBindWatchdog: Runnable = Runnable {
        if (shizukuBindingInFlight && shizukuService == null) {
            Log.w(TAG, "Shizuku UserService bind timed out; unbinding and scheduling retry")
            shizukuBindingInFlight = false
            try {
                Shizuku.unbindUserService(userServiceArgs(), userServiceConnection, true)
            } catch (t: Throwable) {
                Log.w(TAG, "Timed-out UserService unbind failed", t)
            }
            scheduleShizukuReconnect()
        }
    }

    private val shizukuReconnectRunnable = Runnable {
        if (shizukuService == null && !shizukuBindingInFlight) {
            if (isShizukuAvailableAndAuthorized()) {
                startShizukuClipboardMonitor()
            } else {
                ensureClipboardMonitor()
            }
        }
    }

    private fun scheduleShizukuReconnect() {
        if (!shizukuBinderReceived || !isShizukuAvailable()) return
        mainHandler.removeCallbacks(shizukuReconnectRunnable)
        val delay = shizukuReconnectBackoffMs
        shizukuReconnectBackoffMs = (shizukuReconnectBackoffMs * 2L).coerceAtMost(30_000L)
        Log.i(TAG, "Scheduling Shizuku UserService reconnect in ${delay}ms")
        mainHandler.postDelayed(shizukuReconnectRunnable, delay)
    }

    private val userServiceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mainHandler.removeCallbacks(shizukuBindWatchdog)
            Log.d(TAG, "Shizuku user service connected: $name")
            shizukuBindingInFlight = false

            try {
                val remote = IClipboardMonitorService.Stub.asInterface(service)
                    ?: throw IllegalStateException("Shizuku returned a null service")
                shizukuService = remote
                remote.start(privilegedCallback)
                shizukuReconnectBackoffMs = 1000L
                mainHandler.removeCallbacks(shizukuReconnectRunnable)
                Log.d(TAG, "Requested remote clipboard monitor start")
                stopReadLogsListener()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed starting Shizuku clipboard monitor", t)
                shizukuService = null
                scheduleShizukuReconnect()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainHandler.removeCallbacks(shizukuBindWatchdog)
            Log.d(TAG, "Shizuku user service disconnected: $name")
            shizukuService = null
            shizukuBindingInFlight = false
            scheduleShizukuReconnect()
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
            Shizuku.addBinderDeadListener(binderDeadListener)
            Log.d(TAG, "Registered Shizuku binder listeners")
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
            .tag("clipboard_monitor_v6")
            .processNameSuffix("clipboard_monitor_v6")
            .version(6)
            .debuggable(BuildConfig.DEBUG)
    }

    private fun startShizukuClipboardMonitor() {
        if (shizukuService != null || shizukuBindingInFlight) {
            Log.d(TAG, "Shizuku clipboard monitor already started/binding")
            return
        }

        shizukuBindingInFlight = true
        Log.d(TAG, "Binding Shizuku user service")
        mainHandler.removeCallbacks(shizukuBindWatchdog)
        mainHandler.postDelayed(shizukuBindWatchdog, 10_000L)

        try {
            Shizuku.bindUserService(userServiceArgs(), userServiceConnection)
        } catch (t: Throwable) {
            mainHandler.removeCallbacks(shizukuBindWatchdog)
            shizukuBindingInFlight = false
            Log.w(TAG, "Shizuku.bindUserService failed", t)
            scheduleShizukuReconnect()
        }
    }

    fun onClipboardChanged() {
        try {
            val clip = cm.primaryClip!!
            val item = clip.getItemAt(0)
            if (isIncomingImageUri(item.uri?.toString())) {
                Log.d(TAG, "Ignoring clipboard change caused by received image")
                return
            }
            diagnoseClip("app-main", clip, context.packageName)
            val imageMimeType = (0 until clip.description.mimeTypeCount)
                .map { index -> clip.description.getMimeType(index) }
                .firstOrNull { it.startsWith("image/") }
            if (item.uri != null && imageMimeType != null && shizukuService == null) {
                copyClipboardImageFromApp(item.uri, imageMimeType)
            }
            // Do not coerce a URI-only image clip to its textual content:// string.
            // The image must be read as binary data, not propagated as clipboard text.
            val content = item.text?.toString()
                ?: item.htmlText
                ?: if (item.uri == null && item.intent != null) item.coerceToText(context).toString() else return
            val contentType = detectContentType(clip)

            if (content == currentContent && contentType == currentContentType) {
                return
            }
            if (contentType != ClipboardContentType.Password) {
                ClipboardHistoryRepository.get(context).addText(content, ClipboardHistoryRepository.LOCAL_SOURCE)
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

    private fun copyClipboardImageFromShizuku(clipStamp: String, mimeType: String?) {
        val remote = shizukuService ?: run {
            imageDiag("IMAGE_DIAG source=image-copy result=service_unavailable", warning = true)
            return
        }
        val directory = File(context.cacheDir, "clipboard-images")
        val extension = imageExtension(mimeType) ?: "jpg"
        val target = File(directory, "clipboard-${System.currentTimeMillis()}.$extension")
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Cannot create clipboard image cache")
            }
            directory.listFiles()?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(10)
                ?.forEach { it.delete() }
            val result = ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_WRITE_ONLY
            ).use { descriptor ->
                remote.copyClipboardImageToFile(descriptor, clipStamp)
            }
            if (result == "ok" && target.exists() && target.length() > 0L) {
                val normalizedMimeType = mimeType?.takeIf { imageExtension(it) != null }
                imageDiag("IMAGE_DIAG source=image-copy result=success bytesRead=${target.length()} file=${target.name}")
                if (normalizedMimeType != null) {
                    publishClipboardImage(target, normalizedMimeType)
                } else {
                    imageDiag("IMAGE_DIAG source=image-copy result=unsupported_mime", warning = true)
                    target.delete()
                }
            } else {
                imageDiag("IMAGE_DIAG source=image-copy result=$result bytesRead=${target.length()}", warning = true)
                target.delete()
            }
        } catch (t: Throwable) {
            target.delete()
            imageDiag("IMAGE_DIAG source=image-copy result=failure error=${t.javaClass.simpleName}", warning = true)
        }
    }

    private fun copyClipboardImageFromApp(uri: Uri, mimeType: String) {
        val uriKey = uri.toString()
        val now = System.currentTimeMillis()
        imageCopyAttempts.entries.forEach { entry ->
            if (now - entry.value > IMAGE_COPY_ATTEMPT_TTL_MS) {
                imageCopyAttempts.remove(entry.key, entry.value)
            }
        }
        if (imageCopyAttempts.containsKey(uriKey)) return

        val input = try {
            context.contentResolver.openInputStream(uri)
        } catch (error: Throwable) {
            imageDiag("IMAGE_DIAG source=manual-image-copy result=failure error=${error.javaClass.simpleName}", warning = true)
            null
        } ?: return

        if (imageCopyAttempts.putIfAbsent(uriKey, now) != null) {
            input.close()
            return
        }

        val extension = imageExtension(mimeType) ?: "img"
        val directory = File(context.cacheDir, "clipboard-images")
        val target = File(directory, "clipboard-manual-${now}.${extension}")
        try {
            imageCopyWorker.execute {
                try {
                    if (!directory.exists() && !directory.mkdirs()) {
                        throw IllegalStateException("Cannot create clipboard image cache")
                    }
                    directory.listFiles()?.filter { it.isFile }
                        ?.sortedByDescending { it.lastModified() }
                        ?.drop(10)
                        ?.forEach { it.delete() }

                    var copied = 0L
                    input.use { source ->
                        FileOutputStream(target).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                val count = source.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                copied += count.toLong()
                                if (copied > MAX_CLIPBOARD_IMAGE_SIZE) {
                                    throw IllegalStateException("Clipboard image exceeds size limit")
                                }
                                output.write(buffer, 0, count)
                            }
                            output.flush()
                        }
                    }

                    if (copied <= 0L) {
                        throw IllegalStateException("Clipboard image is empty")
                    }
                    imageDiag("IMAGE_DIAG source=manual-image-copy result=success bytesRead=$copied file=${target.name}")
                    if (imageExtension(mimeType) != null) {
                        publishClipboardImage(target, mimeType)
                    } else {
                        imageDiag("IMAGE_DIAG source=manual-image-copy result=unsupported_mime", warning = true)
                        target.delete()
                    }
                } catch (error: Throwable) {
                    runCatching { input.close() }
                    target.delete()
                    imageCopyAttempts.remove(uriKey)
                    imageDiag("IMAGE_DIAG source=manual-image-copy result=failure error=${error.javaClass.simpleName}", warning = true)
                }
            }
        } catch (error: RuntimeException) {
            input.close()
            imageCopyAttempts.remove(uriKey)
            imageDiag("IMAGE_DIAG source=manual-image-copy result=queue_failure", warning = true)
        }
    }

    private fun publishClipboardImage(file: File, mimeType: String, recordHistory: Boolean = true) {
        val transferId = UUID.randomUUID().toString()
        imageObservers.forEach { observer ->
            runCatching {
                observer.clipboardImageAvailable(file, mimeType, transferId)
            }.onFailure { error ->
                Log.w(TAG, "Clipboard image observer failed", error)
            }
        }
        if (recordHistory) ClipboardHistoryRepository.get(context).addImage(file, mimeType, ClipboardHistoryRepository.LOCAL_SOURCE)
    }

    private fun imageExtension(mimeType: String?): String? = when (mimeType?.lowercase(Locale.ROOT)) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp" -> "bmp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/avif" -> "avif"
        else -> null
    }

    fun registerImageObserver(observer: ClipboardImageObserver) {
        imageObservers.add(observer)
    }

    fun removeImageObserver(observer: ClipboardImageObserver) {
        imageObservers.remove(observer)
    }

    private fun markIncomingImageUri(uri: String) {
        val now = System.currentTimeMillis()
        incomingImageUris.entries.forEach { entry ->
            if (now - entry.value > INCOMING_IMAGE_URI_TTL_MS) {
                incomingImageUris.remove(entry.key, entry.value)
            }
        }
        if (incomingImageUris.size >= MAX_INCOMING_IMAGE_URIS) {
            incomingImageUris.entries.minByOrNull { it.value }?.let { oldest ->
                incomingImageUris.remove(oldest.key, oldest.value)
            }
        }
        incomingImageUris[uri] = now
    }

    private fun isIncomingImageUri(uri: String?): Boolean {
        if (uri.isNullOrBlank()) return false
        val now = System.currentTimeMillis()
        incomingImageUris.entries.forEach { entry ->
            if (now - entry.value > INCOMING_IMAGE_URI_TTL_MS) {
                incomingImageUris.remove(entry.key, entry.value)
            }
        }
        return incomingImageUris.containsKey(uri)
    }

    fun setImage(uri: Uri, mimeType: String, transferId: String) {
        mainHandler.post {
            val shortId = transferId.take(8)
            if (!this::cm.isInitialized) {
                imageDiag("IMAGE_FLOW direction=receive stage=clipboard_failed id=$shortId error=manager_uninitialized", warning = true)
                Log.w(TAG, "Clipboard manager is not initialized; received image was not applied")
                return@post
            }
            try {
                markIncomingImageUri(uri.toString())
                currentContent = null
                currentContentType = ClipboardContentType.Text
                updateTimestamp = System.currentTimeMillis()
                val description = ClipDescription("KDE Connect image", arrayOf(mimeType))
                cm.setPrimaryClip(ClipData(description, ClipData.Item(uri)))
                imageDiag("IMAGE_FLOW direction=receive stage=clipboard_set id=$shortId mime=$mimeType")
            } catch (error: Throwable) {
                imageDiag("IMAGE_FLOW direction=receive stage=clipboard_failed id=$shortId error=${error.javaClass.simpleName}", warning = true)
                Log.w(TAG, "Could not apply received image to clipboard", error)
            }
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

    @JvmOverloads
    fun setText(text: String?, source: String = "KDE Connect") {
        if (text == currentContent) return
        if (!text.isNullOrBlank()) ClipboardHistoryRepository.get(context).addText(text, source)
        if (!this::cm.isInitialized) {
            mainHandler.post { applyReceivedText(text) }
            return
        }
        applyReceivedText(text)
    }

    private fun applyReceivedText(text: String?) {
        if (!this::cm.isInitialized || text == currentContent) return
        updateTimestamp = System.currentTimeMillis()
        currentContent = text
        currentContentType = ClipboardContentType.Text
        cm.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    /** Restore a history item without creating another history entry. */
    fun restoreText(text: String) {
        if (!this::cm.isInitialized) {
            mainHandler.post { restoreText(text) }
            return
        }
        updateTimestamp = System.currentTimeMillis()
        currentContent = text
        currentContentType = ClipboardContentType.Text
        cm.setPrimaryClip(ClipData.newPlainText(null, text))
        observers.toList().forEach { it.clipboardChanged(text, ClipboardContentType.Text) }
    }

    /** Restore a stored image and notify the existing image-sync observers. */
    fun restoreImage(file: File, mimeType: String) {
        if (!this::cm.isInitialized) {
            mainHandler.post { restoreImage(file, mimeType) }
            return
        }
        if (!file.isFile) return
        val uri = FileProvider.getUriForFile(context, BuildConfig.APPLICATION_ID + ".fileprovider", file)
        markIncomingImageUri(uri.toString())
        currentContent = null
        currentContentType = ClipboardContentType.Text
        updateTimestamp = System.currentTimeMillis()
        cm.setPrimaryClip(ClipData(ClipDescription("KDE Connect image", arrayOf(mimeType)), ClipData.Item(uri)))
        publishClipboardImage(file, mimeType, recordHistory = false)
    }

    companion object {
        private const val TAG = "KDEClipboard"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val INCOMING_IMAGE_URI_TTL_MS = 10 * 60 * 1000L
        private const val MAX_INCOMING_IMAGE_URIS = 64
        private const val IMAGE_COPY_ATTEMPT_TTL_MS = 10_000L
        private const val MAX_CLIPBOARD_IMAGE_SIZE = 128L * 1024L * 1024L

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
