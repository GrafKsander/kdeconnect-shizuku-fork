/*
 * SPDX-FileCopyrightText: 2026 KDE Connect Shizuku Fork contributors
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import org.kde.kdeconnect.Device.SendPacketStatusCallback
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect_tp.BuildConfig
import org.kde.kdeconnect_tp.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

@LoadablePlugin
class ClipboardImagePlugin : Plugin() {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "kdeconnect-clipboard-image-transfer").apply { isDaemon = true }
    }
    private val receivedTransferIds = ConcurrentHashMap.newKeySet<String>()
    private val receivedTransferOrder = ConcurrentLinkedQueue<String>()

    private val imageObserver = object : ClipboardListener.ClipboardImageObserver {
        override fun clipboardImageAvailable(file: File, mimeType: String, transferId: String) {
            if (!device.canSendPacketType(PACKET_TYPE_CLIPBOARD_IMAGE)) return
            worker.execute {
                sendImage(file, mimeType, transferId)
            }
        }
    }

    override val displayName: String
        get() = context.getString(R.string.pref_plugin_clipboard_image)

    override val description: String
        get() = context.getString(R.string.pref_plugin_clipboard_image_desc)

    override val isEnabledByDefault: Boolean = true

    override fun onCreate() {
        ClipboardListener.instance(context).registerImageObserver(imageObserver)
    }

    override fun onDestroy() {
        ClipboardListener.instance(context).removeImageObserver(imageObserver)
        worker.shutdown()
    }

    override val supportedPacketTypes: Array<String> = arrayOf(PACKET_TYPE_CLIPBOARD_IMAGE)
    override val outgoingPacketTypes: Array<String> = arrayOf(PACKET_TYPE_CLIPBOARD_IMAGE)

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.type != PACKET_TYPE_CLIPBOARD_IMAGE) return false

        val payload = np.payload
        val transferId = np.getString("transferId")
        val mimeType = np.getString("mimeType")
        val expectedSha256 = np.getString("sha256").lowercase()

        val sourceDeviceId = np.getString("sourceDeviceId")
        if (sourceDeviceId != device.deviceId) {
            payload?.close()
            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=packet_rejected id=${transferId.take(8)} reason=source_device_mismatch")
            Log.w(TAG, "Rejected clipboard image packet: source device ID mismatch")
            return false
        }

        if (payload == null ||
            transferId.isBlank() ||
            transferId.length > MAX_TRANSFER_ID_LENGTH ||
            extensionForMimeType(mimeType) == null ||
            expectedSha256.length != SHA256_HEX_LENGTH ||
            expectedSha256.any { it !in "0123456789abcdef" } ||
            np.payloadSize == 0L ||
            np.payloadSize > MAX_IMAGE_SIZE
        ) {
            payload?.close()
            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=packet_rejected id=${transferId.take(8)} reason=invalid_packet")
            Log.w(TAG, "Rejected invalid clipboard image packet")
            return false
        }

        if (!receivedTransferIds.add(transferId)) {
            payload.close()
            Log.d(TAG, "Ignoring duplicate clipboard image transfer")
            return true
        }
        receivedTransferOrder.add(transferId)
        while (receivedTransferOrder.size > MAX_REMEMBERED_TRANSFERS) {
            receivedTransferOrder.poll()?.let(receivedTransferIds::remove)
        }

        ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=packet_accepted id=${transferId.take(8)} mime=$mimeType size=${np.payloadSize}")
        try {
            worker.execute {
                receiveImage(np, transferId, mimeType, expectedSha256)
            }
        } catch (error: RuntimeException) {
            payload.close()
            receivedTransferIds.remove(transferId)
            Log.w(TAG, "Could not queue clipboard image receive", error)
        }
        return true
    }

    private fun sendImage(file: File, mimeType: String, transferId: String) {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_IMAGE_SIZE) {
            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=send stage=source_rejected id=${transferId.take(8)}")
            return
        }
        ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=send stage=begin id=${transferId.take(8)} mime=$mimeType size=${file.length()}")

        val payload = try {
            NetworkPacket.Payload(FileInputStream(file), file.length())
        } catch (error: Exception) {
            Log.w(TAG, "Could not open clipboard image for sending", error)
            return
        }

        try {
            val packet = NetworkPacket(PACKET_TYPE_CLIPBOARD_IMAGE)
            packet["transferId"] = transferId
            packet["sourceDeviceId"] = DeviceHelper.getDeviceId(context)
            packet["mimeType"] = mimeType
            packet["sha256"] = sha256(file)
            packet["filename"] = file.name
            packet.payload = payload

            device.sendPacket(packet, object : SendPacketStatusCallback() {
                override fun onSuccess() {
                    // The LAN link streams payloads asynchronously and owns their lifetime.
                    // Closing here would truncate the image immediately after sending its header.
                    ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=send stage=queued id=${transferId.take(8)}")
                    Log.d(TAG, "Clipboard image packet queued for " + device.name)
                }

                override fun onFailure(e: Throwable) {
                    payload.close()
                    ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=send stage=failed id=${transferId.take(8)} error=${e.javaClass.simpleName}")
                    Log.w(TAG, "Clipboard image send failed to " + device.name, e)
                }
            })
        } catch (error: Exception) {
            payload.close()
            Log.w(TAG, "Could not prepare clipboard image packet", error)
        }
    }

    private fun receiveImage(
        packet: NetworkPacket,
        transferId: String,
        mimeType: String,
        expectedSha256: String
    ) {
        val payload = packet.payload ?: return
        val extension = extensionForMimeType(mimeType) ?: run {
            payload.close()
            receivedTransferIds.remove(transferId)
            return
        }
        val directory = File(context.cacheDir, "clipboard-images/received")
        val target = File(directory, "received-" + UUID.randomUUID() + "." + extension)

        ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=save_begin id=${transferId.take(8)} mime=$mimeType expectedSize=${packet.payloadSize}")
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Cannot create received image cache")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            val input = payload.inputStream ?: throw IllegalStateException("Image payload stream is missing")
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    received += count.toLong()
                    if (received > MAX_IMAGE_SIZE) {
                        throw IllegalStateException("Received image exceeds size limit")
                    }
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
                output.flush()
            }

            if (received <= 0L) {
                throw IllegalStateException("Received image is empty")
            }
            if (packet.payloadSize > 0L && received != packet.payloadSize) {
                throw IllegalStateException("Received image size does not match packet")
            }
            if (toHex(digest.digest()) != expectedSha256) {
                throw IllegalStateException("Received image checksum does not match")
            }

            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=file_verified id=${transferId.take(8)} size=$received checksum=ok")
            val uri: Uri = FileProvider.getUriForFile(
                context,
                BuildConfig.APPLICATION_ID + ".fileprovider",
                target
            )
            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=uri_created id=${transferId.take(8)}")
            ClipboardListener.instance(context).setImage(uri, mimeType, transferId)
            ClipboardHistoryRepository.get(context).addImage(target, mimeType, device.name)
            cleanupReceivedImages(directory, target)
            Log.i(TAG, "Received clipboard image (" + received + " bytes) from " + device.name)
        } catch (error: Exception) {
            target.delete()
            receivedTransferIds.remove(transferId)
            ImageDiagnosticLog.record(context, "IMAGE_FLOW direction=receive stage=failed id=${transferId.take(8)} error=${error.javaClass.simpleName}")
            Log.w(TAG, "Clipboard image receive failed", error)
        } finally {
            payload.close()
        }
    }

    private fun cleanupReceivedImages(directory: File, currentFile: File) {
        directory.listFiles()
            ?.filter { it.isFile && it != currentFile }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_CACHED_RECEIVED_IMAGES - 1)
            ?.forEach { it.delete() }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return toHex(digest.digest())
    }

    private fun toHex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            bytes.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }

    private fun extensionForMimeType(mimeType: String): String? = when (mimeType.lowercase()) {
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

    companion object {
        private const val TAG = "KDEClipboardImage"
        private const val PACKET_TYPE_CLIPBOARD_IMAGE = "kdeconnect.clipboard.image"
        private const val MAX_IMAGE_SIZE = 128L * 1024L * 1024L
        private const val MAX_TRANSFER_ID_LENGTH = 128
        private const val SHA256_HEX_LENGTH = 64
        private const val MAX_REMEMBERED_TRANSFERS = 128
        private const val MAX_CACHED_RECEIVED_IMAGES = 10
    }
}
