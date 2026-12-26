package com.example.stormbridge

import android.content.Context
import android.os.Binder
import androidx.annotation.Keep
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Runs with Shizuku's shell identity, which can access /dev/uhid. */
@Keep
class GamepadUserService @Keep constructor(context: Context) : IGamepadService.Stub() {
    @Volatile
    private var hidProcess: Process? = null
    private var writer: BufferedWriter? = null
    private val bridgeWatchLock = Any()
    @Volatile
    private var watchedToken: IBinder? = null
    private var watchedRecipient: IBinder.DeathRecipient? = null
    private val usbReportBuf = ByteArray(VirtualGamepadReport.REPORT_SIZE)
    private val lastUsbReport = ByteArray(VirtualGamepadReport.REPORT_SIZE)
    private var hasLastUsbReport = false
    private val reportJson = StringBuilder(112)
    private val reportChars = CharArray(128)
    private val packageManager = context.packageManager
    @Volatile
    private var verifiedOwnerUid = CallerUidPolicy.sanitizeInitialOwnerUid(context.applicationInfo.uid)

    private val usb = PrivilegedUsbReader(context) { state ->
        sendUsbState(state)
    }

    private fun isOwnerCaller(callingUid: Int): Boolean {
        val currentOwner = verifiedOwnerUid
        val authorized = CallerUidPolicy.isAuthorizedAppCaller(callingUid, currentOwner) { uid ->
            packageManager?.getPackagesForUid(uid)
        }
        if (authorized && callingUid != currentOwner) {
            verifiedOwnerUid = callingUid
        }
        return authorized
    }

    private fun enforceOwnerCaller() {
        val callingUid = Binder.getCallingUid()
        if (!isOwnerCaller(callingUid)) {
            throw SecurityException("Unauthorized caller UID $callingUid")
        }
    }

    private fun enforceDestroyCaller() {
        val callingUid = Binder.getCallingUid()
        if (!CallerUidPolicy.isAuthorizedDestroyCaller(
                callingUid = callingUid,
                serviceUid = android.os.Process.myUid(),
                isOwnerApp = isOwnerCaller(callingUid)
            )
        ) {
            throw SecurityException("Unauthorized destroy caller UID $callingUid")
        }
    }

    @Synchronized
    private fun sendUsbState(state: GamepadState) {
        VirtualGamepadReport.encodeInto(state, usbReportBuf)
        if (hasLastUsbReport && lastUsbReport.contentEquals(usbReportBuf)) return
        if (writer == null) return
        try {
            writeReport(usbReportBuf)
            usbReportBuf.copyInto(lastUsbReport)
            hasLastUsbReport = true
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Cannot write gamepad report", e)
            stopHid()
            exitProcess(1)
        }
    }

    override fun startUsb(): String {
        enforceOwnerCaller()
        val identity = Binder.clearCallingIdentity()
        return try {
            val error = usb.start()
            Log.i("StormVirtualGamepad", "Privileged USB start: ${if (error.isEmpty()) "ready" else error}")
            error
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Privileged USB start failed", e)
            "USB start failed: ${e.message}"
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun stopUsb() {
        enforceOwnerCaller()
        usb.stop()
    }

    override fun usbSnapshot(): String {
        enforceOwnerCaller()
        return usb.snapshot()
    }

    @Synchronized
    override fun start(): String {
        enforceOwnerCaller()
        if (hidProcess?.isAlive == true && findDevice() != null) return ""
        stopHid()
        return try {
            val child = ProcessBuilder("/system/bin/hid", "-")
                .redirectErrorStream(true)
                .start()
            hidProcess = child
            writer = child.outputStream.bufferedWriter(Charsets.UTF_8)
            thread(name = "HidOutput", isDaemon = true) {
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i("StormVirtualGamepad", it) }
                    }
                } catch (e: Exception) {
                    if (hidProcess === child) Log.e("StormVirtualGamepad", "HID output ended", e)
                }
                if (hidProcess === child) {
                    Log.e("StormVirtualGamepad", "HID process exited unexpectedly")
                    exitProcess(1)
                }
            }
            writeCommand(JSONObject().apply {
                put("id", 1)
                put("command", "register")
                put("name", VirtualGamepadReport.DEVICE_NAME)
                put("vid", VirtualGamepadReport.VENDOR_ID)
                put("pid", VirtualGamepadReport.PRODUCT_ID)
                put("bus", "usb")
                put("descriptor", JSONArray(VirtualGamepadReport.descriptor))
            })

            // UHID_OPEN precedes InputReader registration. Wait for Android's real device.
            val deadline = SystemClock.elapsedRealtime() + 5000L
            var device = findDevice()
            while (device == null && child.isAlive && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(50L)
                device = findDevice()
            }
            check(device != null && device.supportsSource(InputDevice.SOURCE_GAMEPAD) &&
                device.getMotionRange(android.view.MotionEvent.AXIS_X) != null) {
                "Android could not register the virtual gamepad."
            }
            writeReport(VirtualGamepadReport.neutral())
            hasLastUsbReport = false
            Log.i("StormVirtualGamepad", "Gamepad ready: id=${device.id}, sources=${device.sources}")
            ""
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Cannot create gamepad", e)
            stopHid()
            e.message ?: e.javaClass.simpleName
        }
    }

    override fun watchBridge(bridgeToken: IBinder?) {
        enforceOwnerCaller()
        if (bridgeToken == null) return
        val recipient = IBinder.DeathRecipient { onWatchedBridgeDied(bridgeToken) }
        synchronized(bridgeWatchLock) {
            clearWatchedLocked()
            watchedToken = bridgeToken
            watchedRecipient = recipient
        }
        try {
            bridgeToken.linkToDeath(recipient, 0)
            Log.i("StormVirtualGamepad", "Watching bridge process")
        } catch (_: RemoteException) {
            onWatchedBridgeDied(bridgeToken)
        }
    }

    override fun unwatchBridge(bridgeToken: IBinder?) {
        enforceOwnerCaller()
        if (bridgeToken == null) return
        synchronized(bridgeWatchLock) {
            if (watchedToken === bridgeToken) {
                clearWatchedLocked()
                Log.i("StormVirtualGamepad", "Unwatched bridge intentionally")
            }
        }
    }

    private fun onWatchedBridgeDied(deadToken: IBinder) {
        synchronized(bridgeWatchLock) {
            if (watchedToken !== deadToken) return
            watchedToken = null
            watchedRecipient = null
            if (usb.isRunning) {
                Log.i("StormVirtualGamepad", "Monitor service died; USB/HID forwarding continues in Shizuku")
                return
            }
        }

        // Never leave buttons or sticks pressed after an unexpected LMK kill.
        resetToNeutralSafely()
        Log.i("StormVirtualGamepad", "Monitor service died while idle; not restarting it")
    }

    @Synchronized
    private fun resetToNeutralSafely() {
        if (writer == null) return
        try {
            writeReport(VirtualGamepadReport.neutral())
        } catch (e: Exception) {
            Log.w("StormVirtualGamepad", "Could not reset HID to neutral after bridge death", e)
        }
    }

    private fun clearWatchedLocked() {
        val token = watchedToken
        val recipient = watchedRecipient
        watchedToken = null
        watchedRecipient = null
        if (token != null && recipient != null) {
            try {
                token.unlinkToDeath(recipient, 0)
            } catch (_: Exception) {
            }
        }
    }

    private fun writeReport(report: ByteArray) {
        val out = checkNotNull(writer)
        VirtualGamepadReport.formatReportJson(report, reportJson)
        val len = reportJson.length
        reportJson.getChars(0, len, reportChars, 0)
        out.write(reportChars, 0, len)
        out.flush()
    }

    private fun writeCommand(command: JSONObject) {
        checkNotNull(writer).apply {
            write(command.toString())
            newLine()
            flush()
        }
    }

    private fun findDevice(): InputDevice? = InputDevice.getDeviceIds()
        .asSequence()
        .mapNotNull(InputDevice::getDevice)
        .firstOrNull { it.name == VirtualGamepadReport.DEVICE_NAME &&
            it.vendorId == VirtualGamepadReport.VENDOR_ID &&
            it.productId == VirtualGamepadReport.PRODUCT_ID }

    @Synchronized
    private fun stopHid() {
        val child = hidProcess
        hidProcess = null
        try {
            if (writer != null) writeReport(VirtualGamepadReport.neutral())
            writer?.close()
        } catch (_: Exception) {
        } finally {
            writer = null
            child?.destroy()
        }
    }

    override fun destroy() {
        enforceDestroyCaller()
        synchronized(bridgeWatchLock) {
            clearWatchedLocked()
        }
        usb.stop()
        stopHid()
        exitProcess(0)
    }
}
