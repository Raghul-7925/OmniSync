package com.omnisync.app.hid

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Driverless Classic Bluetooth HID (Keyboard + Relative Mouse) fallback,
 * using Android's BluetoothHidDevice API (API 28+).
 */
@SuppressLint("MissingPermission")
class BluetoothHidController(context: Context) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = btManager?.adapter
    private val executor = Executors.newSingleThreadExecutor()

    private var hidDevice: BluetoothHidDevice? = null
    private var hostDevice: BluetoothDevice? = null

    private val _status = MutableStateFlow("HID Idle")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val callback: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                _status.value = if (registered) "HID Registered (ready to pair)" else "HID Unregistered"
                if (registered && pluggedDevice != null) {
                    hostDevice = pluggedDevice
                    _isConnected.value = true
                    _status.value = "HID Connected: ${pluggedDevice.name ?: pluggedDevice.address}"
                } else if (!registered) {
                    _isConnected.value = false
                }
            }

            override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        hostDevice = device
                        _isConnected.value = true
                        _status.value = "HID Connected: ${device?.name ?: device?.address}"
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        if (hostDevice == device) hostDevice = null
                        _isConnected.value = false
                        _status.value = "HID Disconnected"
                    }
                }
            }
        }
    } else null

    fun start(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            _status.value = "BT HID requires Android 9+"
            return
        }
        val bt = adapter ?: return
        bt.getProfileProxy(context.applicationContext, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    val hid = proxy as BluetoothHidDevice
                    hidDevice = hid
                    val sdp = BluetoothHidDeviceAppSdpSettings(
                        "OmniSync HID",
                        "Keyboard & Mouse",
                        "OmniSync",
                        BluetoothHidDevice.SUBCLASS1_COMBO,
                        HID_DESCRIPTOR
                    )
                    hid.registerApp(sdp, null, null, executor, callback as BluetoothHidDevice.Callback)
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                hidDevice = null
                _isConnected.value = false
                _status.value = "HID Service Disconnected"
            }
        }, BluetoothProfile.HID_DEVICE)
    }

    fun connectHost(device: BluetoothDevice) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) hidDevice?.connect(device)
    }

    fun connectHidByMac(mac: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val bt = adapter ?: return false
        return runCatching {
            val dev = bt.getRemoteDevice(mac.trim().uppercase())
            hidDevice?.connect(dev) ?: false
        }.getOrDefault(false)
    }

    fun sendMouseReport(buttonsMask: Byte, dx: Int, dy: Int, wheel: Int = 0) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = hostDevice ?: return
        val clampedDx = dx.coerceIn(-127, 127).toByte()
        val clampedDy = dy.coerceIn(-127, 127).toByte()
        val clampedWheel = wheel.coerceIn(-127, 127).toByte()
        hid.sendReport(host, 2, byteArrayOf(buttonsMask, clampedDx, clampedDy, clampedWheel))
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun sendKeyTap(modifier: Byte, hidUsageId: Byte) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = hostDevice ?: return
        executor.execute {
            hid.sendReport(host, 1, byteArrayOf(modifier, 0, hidUsageId, 0, 0, 0, 0, 0))
            try { Thread.sleep(12) } catch (_: InterruptedException) {}
            hid.sendReport(host, 1, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))
        }
    }

    fun sendConsumerMask(mask: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val hid = hidDevice ?: return
        val host = hostDevice ?: return
        executor.execute {
            hid.sendReport(host, 3, byteArrayOf((mask and 0xFF).toByte()))
            try { Thread.sleep(25) } catch (_: InterruptedException) {}
            hid.sendReport(host, 3, byteArrayOf(0))
        }
    }

    fun sendNamedKey(key: String) {
        when (key.lowercase()) {
            "vol_up" -> { sendConsumerMask(0x01); return }
            "vol_down" -> { sendConsumerMask(0x02); return }
            "vol_mute" -> { sendConsumerMask(0x04); return }
            "play_pause" -> { sendConsumerMask(0x08); return }
            "next_track" -> { sendConsumerMask(0x10); return }
            "prev_track" -> { sendConsumerMask(0x20); return }
            "home" -> { sendConsumerMask(0x40); return }
            "back" -> { sendConsumerMask(0x80); return }
        }
        val usage: Byte = when (key.lowercase()) {
            "enter", "ok" -> 0x28
            "esc", "escape" -> 0x29
            "backspace" -> 0x2A
            "tab" -> 0x2B
            "space" -> 0x2C
            "right" -> 0x4F
            "left" -> 0x50
            "down" -> 0x51
            "up" -> 0x52
            else -> {
                if (key.length == 1) {
                    val ch = key[0]
                    val mod: Byte = if (ch.isUpperCase()) 0x02 else 0x00
                    val c = ch.lowercaseChar()
                    val u: Byte = when {
                        c in 'a'..'z' -> (0x04 + (c - 'a')).toByte()
                        c in '1'..'9' -> (0x1E + (c - '1')).toByte()
                        c == '0' -> 0x27
                        c == ' ' -> 0x2C
                        c == '-' -> 0x2D
                        c == '.' -> 0x37
                        c == ',' -> 0x36
                        c == '/' -> 0x38
                        else -> return
                    }
                    sendKeyTap(mod, u)
                    return
                } else return
            }
        }
        sendKeyTap(0, usage)
    }

    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            hidDevice?.unregisterApp()
            adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hidDevice)
        }
        hidDevice = null
        hostDevice = null
        _isConnected.value = false
    }

    companion object {
        // Composite HID Descriptor:
        // Report ID 1 = Keyboard, Report ID 2 = Mouse (3 buttons + X/Y + Wheel), Report ID 3 = Consumer Control (8-bit bitmask)
        val HID_DESCRIPTOR = byteArrayOf(
            // Keyboard (Report ID 1)
            0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x01,
            0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(), 0x15, 0x00,
            0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
            0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
            0xC0.toByte(),
            // Mouse (Report ID 2)
            0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x02,
            0x09, 0x01, 0xA1.toByte(), 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            0x95.toByte(), 0x03, 0x75, 0x01, 0x81.toByte(), 0x02,
            0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x01,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x03,
            0x81.toByte(), 0x06,
            0xC0.toByte(), 0xC0.toByte(),
            // Consumer Control (Report ID 3): 8-bit bitmask (Vol+, Vol-, Mute, Play/Pause, Next, Prev, Home, Back)
            0x05, 0x0C, 0x09, 0x01, 0xA1.toByte(), 0x01, 0x85.toByte(), 0x03,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08,
            0x0A, 0xE9.toByte(), 0x00,  // bit 0: Vol+
            0x0A, 0xEA.toByte(), 0x00,  // bit 1: Vol-
            0x0A, 0xE2.toByte(), 0x00,  // bit 2: Mute
            0x0A, 0xCD.toByte(), 0x00,  // bit 3: Play/Pause
            0x0A, 0xB5.toByte(), 0x00,  // bit 4: Next
            0x0A, 0xB6.toByte(), 0x00,  // bit 5: Prev
            0x0A, 0x23, 0x02,           // bit 6: AC Home
            0x0A, 0x24, 0x02,           // bit 7: AC Back
            0x81.toByte(), 0x02,
            0xC0.toByte()
        )
    }
}
