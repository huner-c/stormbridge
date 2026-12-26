package com.example.stormbridge

import android.hardware.usb.*
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

data class GamepadState(
    val buttons: Int,      // Combined bitmask from bytes 2 and 3.
    val lt: Float,         // 0.0f .. 1.0f
    val rt: Float,         // 0.0f .. 1.0f
    val lx: Float,         // -1.0f .. 1.0f
    val ly: Float,         // -1.0f .. 1.0f (inverted for Android's Y axis).
    val rx: Float,         // -1.0f .. 1.0f
    val ry: Float          // -1.0f .. 1.0f (inverted for Android's Y axis).
)

class XInputReader(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onStateUpdate: (GamepadState) -> Unit
) {
    @Volatile
    private var session: Session? = null

    val isRunning: Boolean
        get() = session?.running == true

    private class Session(
        val connection: UsbDeviceConnection,
        val claimedInterfaces: List<UsbInterface>,
        val input: UsbRequest,
        val output: UsbRequest?
    ) {
        @Volatile
        var running = true
            private set

        @Volatile
        var pollerThread: Thread? = null

        private var inputClosed = false
        private var outputClosed = output == null
        private var connectionClosed = false

        @Synchronized
        fun requestStop() {
            if (!running) return
            running = false
            if (!inputClosed) {
                try {
                    input.cancel()
                } catch (_: Exception) {
                }
            }
            if (!outputClosed) {
                try {
                    output?.cancel()
                } catch (_: Exception) {
                }
            }
        }

        @Synchronized
        fun closeOutputIfOpen() {
            if (outputClosed) return
            outputClosed = true
            try {
                output?.close()
            } catch (_: Exception) {
            }
        }

        // Native UsbRequest.close() touches the connection handle, so close requests first.
        @Synchronized
        fun closeResources() {
            running = false
            if (!inputClosed) {
                inputClosed = true
                try {
                    input.close()
                } catch (_: Exception) {
                }
            }
            if (!outputClosed) {
                outputClosed = true
                try {
                    output?.close()
                } catch (_: Exception) {
                }
            }
            if (!connectionClosed) {
                connectionClosed = true
                releaseInterfaces(connection, claimedInterfaces)
                connection.close()
            }
        }
    }

    private companion object {
        fun releaseInterfaces(conn: UsbDeviceConnection, interfaces: List<UsbInterface>) {
            for (claimed in interfaces) {
                try {
                    conn.releaseInterface(claimed)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun start(): Boolean {
        // XInput interface: class 0xff (255), subclass 0x5d (93).
        val intf = XInputDeviceFilter.findXInputInterface(device) ?: return false

        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT &&
                ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) {
                if (ep.maxPacketSize >= XInputDeviceFilter.MIN_XINPUT_PACKET_SIZE) epIn = ep
            } else if (ep.direction == UsbConstants.USB_DIR_OUT) {
                epOut = ep
            }
        }

        val inputEndpoint = epIn ?: return false
        val inputBufferSize = XInputDeviceFilter.resolvePacketBufferSize(inputEndpoint.maxPacketSize)
            ?: return false
        val conn = usbManager.openDevice(device) ?: return false

        if (!conn.claimInterface(intf, true)) {
            conn.close()
            return false
        }

        // Claim companion interfaces too so kernel usbhid detaches any dummy input devices
        // that would otherwise claim port 0 ahead of StormBridge Virtual Gamepad.
        val claimedInterfaces = mutableListOf(intf)
        for (i in 0 until device.interfaceCount) {
            val other = device.getInterface(i)
            if (other.id != intf.id && conn.claimInterface(other, true)) {
                claimedInterfaces.add(other)
                Log.i("XInputReader",
                    "Detached kernel driver by claiming extra interface ${other.id} (class=${other.interfaceClass})")
            }
        }

        val inputRequest = UsbRequest()
        if (!inputRequest.initialize(conn, inputEndpoint)) {
            inputRequest.close()
            releaseInterfaces(conn, claimedInterfaces)
            conn.close()
            return false
        }
        val outputRequest = epOut?.let { endpoint ->
            UsbRequest().let { request ->
                if (request.initialize(conn, endpoint)) request
                else {
                    request.close()
                    null
                }
            }
        }
        val active = Session(conn, claimedInterfaces, inputRequest, outputRequest)
        session = active
        Log.i("XInputReader", "Opened interface ${intf.id}, IN=${inputEndpoint.address}, type=${inputEndpoint.type}")

        active.pollerThread = thread(start = true, name = "XInputPoller") {
            // Interrupt endpoints require UsbRequest, including the optional LED command.
            val byteBuf = ByteBuffer.allocateDirect(inputBufferSize)
                .order(ByteOrder.LITTLE_ENDIAN)
            val ledBuffer = ByteBuffer.allocateDirect(3).apply {
                put(byteArrayOf(0x01, 0x03, 0x02))
                flip()
            }
            var rawPackets = 0L
            try {
                // Some third-party XInput receivers wait for the host's capability query.
                // Apply this startup quirk only to the tested Storm receiver.
                if (XInputDeviceFilter.isStormReceiver(device.vendorId, device.productId)) {
                    val capabilities = ByteArray(20)
                    val result = conn.controlTransfer(
                        0xC1, 0x01, 0x0100, intf.id,
                        capabilities, capabilities.size, 250
                    )
                    Log.i("XInputReader", "XInput capability query returned $result bytes")
                }
                if (outputRequest != null) {
                    if (!outputRequest.queue(ledBuffer)) {
                        Log.w("XInputReader", "LED request could not be queued")
                        active.closeOutputIfOpen()
                    }
                }
                check(inputRequest.queue(byteBuf)) { "USB input request could not be queued" }
                while (active.running) {
                    // Block without a polling timeout so an idle controller triggers zero wakeups.
                    val completed = conn.requestWait()
                    if (!active.running) break
                    check(completed != null) { "USB request failed or device disconnected" }
                    if (completed === outputRequest) {
                        Log.i("XInputReader", "LED request completed: ${ledBuffer.position()} bytes")
                        active.closeOutputIfOpen()
                        continue
                    }
                    if (completed !== inputRequest) continue
                    val bytesRead = byteBuf.position().coerceIn(0, inputBufferSize)
                    rawPackets++
                    if (rawPackets <= 5L) {
                        val hex = buildString(bytesRead * 3) {
                            for (i in 0 until bytesRead) {
                                if (i > 0) append(' ')
                                append("%02x".format(byteBuf.get(i).toInt() and 0xff))
                            }
                        }
                        Log.d("XInputReader", "IN $bytesRead bytes: $hex")
                    }
                    // Standard XInput state reports start with 0x00, 0x14.
                    if (bytesRead >= 14 && byteBuf.get(0) == 0x00.toByte() && byteBuf.get(1) == 0x14.toByte()) {
                        val btnLow = byteBuf.get(2).toInt() and 0xFF
                        val btnHigh = byteBuf.get(3).toInt() and 0xFF
                        val buttons = btnLow or (btnHigh shl 8)

                        val lt = (byteBuf.get(4).toInt() and 0xFF) / 255f
                        val rt = (byteBuf.get(5).toInt() and 0xFF) / 255f

                        val lx = normalizeAxis(byteBuf.getShort(6))
                        // Android uses negative Y values for up.
                        val ly = -normalizeAxis(byteBuf.getShort(8))
                        val rx = normalizeAxis(byteBuf.getShort(10))
                        val ry = -normalizeAxis(byteBuf.getShort(12))

                        onStateUpdate(GamepadState(buttons, lt, rt, lx, ly, rx, ry))
                    }
                    byteBuf.clear()
                    if (active.running) {
                        check(inputRequest.queue(byteBuf)) { "USB input request could not be requeued" }
                    }
                }
            } catch (e: Exception) {
                if (active.running) Log.e("XInputReader", "USB reader stopped", e)
            } finally {
                active.closeResources()
                onStateUpdate(GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f))
            }
        }
        return true
    }

    private fun normalizeAxis(raw: Short): Float {
        return (raw.toInt() / 32768f).coerceIn(-1f, 1f)
    }

    fun stop() {
        val active = session ?: return
        session = null
        active.requestStop()
        val poller = active.pollerThread
        if (poller != null && poller !== Thread.currentThread()) {
            try {
                poller.join(500L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        active.closeResources()
    }
}
