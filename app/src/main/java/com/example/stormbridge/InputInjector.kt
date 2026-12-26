package com.example.stormbridge

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Sends state through a registered Android gamepad instead of anonymous injected events. */
class InputInjector {
    // Keep the Shizuku /dev/uhid daemon alive across transient BridgeService kills (e.g. LMK).
    private val args = Shizuku.UserServiceArgs(
        ComponentName("com.example.stormbridge", GamepadUserService::class.java.name)
    ).tag("stormbridge_virtual_gamepad").processNameSuffix("virtual_gamepad")
        .daemon(true).version(8)

    private val bridgeToken = Binder()
    private val bindGeneration = AtomicInteger(0)
    @Volatile private var service: IGamepadService? = null
    @Volatile private var ready = false
    @Volatile private var binding = false
    @Volatile private var closed = false
    @Volatile private var statusListener: ((Boolean, String) -> Unit)? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val gen = bindGeneration.get()
            if (closed) return
            binding = false
            val remote = IGamepadService.Stub.asInterface(binder)
            service = remote
            thread(name = "StartVirtualGamepad") {
                try {
                    val error = remote.start()
                    if (closed || gen != bindGeneration.get() || service !== remote) return@thread
                    ready = error.isNullOrEmpty()
                    if (ready) {
                        remote.watchBridge(bridgeToken)
                    }
                    statusListener?.invoke(ready, if (ready) {
                        "Shizuku connected; virtual gamepad ready."
                    } else {
                        "Could not create the virtual gamepad: $error"
                    })
                } catch (e: Exception) {
                    if (!closed && gen == bindGeneration.get() && service === remote) {
                        ready = false
                        statusListener?.invoke(false, "Could not start the virtual gamepad: ${e.message}")
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            ready = false
            binding = false
            service = null
            statusListener?.invoke(false, "Virtual gamepad disconnected. Use Connect Shizuku to retry.")
        }
    }

    fun initShizuku(onStatus: (Boolean, String) -> Unit) {
        if (closed) return
        statusListener = onStatus
        val existing = service
        if (ready && existing?.asBinder()?.pingBinder() == true) {
            try {
                existing.watchBridge(bridgeToken)
            } catch (_: Exception) {
            }
            onStatus(true, "Shizuku connected; virtual gamepad ready.")
            return
        }
        onStatus(false, "Shizuku connected; creating virtual gamepad...")
        if (binding) return
        binding = true
        try {
            Shizuku.bindUserService(args, connection)
        } catch (e: Exception) {
            binding = false
            onStatus(false, "Could not start the gamepad service: ${e.message}")
        }
    }

    fun startUsb(): String = service?.startUsb() ?: "Shizuku gamepad service is not connected."

    fun stopUsb() {
        service?.stopUsb()
    }

    fun usbSnapshot(): String? = service?.usbSnapshot()

    fun shutdownDaemon() {
        bindGeneration.incrementAndGet()
        ready = false
        binding = false
        val remote = service
        service = null
        try {
            remote?.unwatchBridge(bridgeToken)
        } catch (_: Exception) {
        }
        try {
            Shizuku.unbindUserService(args, connection, true)
        } catch (e: Exception) {
            Log.w("InputInjector", "Cannot stop gamepad daemon", e)
        }
    }

    fun close() {
        closed = true
        bindGeneration.incrementAndGet()
        ready = false
        binding = false
        statusListener = null
        try {
            service?.unwatchBridge(bridgeToken)
        } catch (_: Exception) {
        }
        try {
            // The monitor owns no gameplay state. The daemon keeps USB/HID alive.
            Shizuku.unbindUserService(args, connection, false)
        } catch (e: Exception) {
            Log.w("InputInjector", "Cannot unbind gamepad service", e)
        }
        service = null
    }
}
