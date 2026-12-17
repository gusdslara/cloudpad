package dev.gusdslara.cloudpad

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.InputDevice
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@InvokeArg
class IdArgs {
    lateinit var id: String
}

@InvokeArg
class OpenArgs {
    lateinit var id: String
    lateinit var onReport: Channel
}

@InvokeArg
class SendReportArgs {
    lateinit var id: String
    var reportId: Int = 0
    var data: IntArray = IntArray(0)
}

@InvokeArg
class FeatureReportArgs {
    lateinit var id: String
    var reportId: Int = 0
}

@InvokeArg
class MotionStartArgs {
    var phone: Boolean = false
    lateinit var onSample: Channel
}

/**
 * Raw HID reports of motion-capable controllers plugged in by USB, for the page's `navigator.hid`
 * look-alike (inject/prelude.js). Android has no WebHID and apps cannot read /dev/hidraw, so the
 * controller's HID interface is claimed through the USB Host API instead.
 *
 * That is only the fallback. Android 12+ exposes the sensors of controllers its drivers know, by USB or
 * Bluetooth, while they stay normal gamepads: see the motion* commands at the end.
 *
 * Claiming the interface detaches the kernel driver: while the gyro reads the controller, Android no
 * longer sees it as a gamepad. The prelude rebuilds the gamepad from the same reports.
 */
@TauriPlugin
class HidPlugin(private val activity: Activity) : Plugin(activity) {
    companion object {
        private const val TAG = "CloudPad/Hid"
        private const val ACTION_USB_PERMISSION = "dev.gusdslara.cloudpad.USB_PERMISSION"

        /** (vendor, product) of the controllers whose reports the userscript parses */
        private val SUPPORTED = setOf(
            // Sony DualSense / DualSense Edge / DualShock 4
            0x054c to 0x0ce6, 0x054c to 0x0df2, 0x054c to 0x05c4, 0x054c to 0x09cc, 0x054c to 0x0ba0,
            // Nintendo Switch Pro Controller / Joy-Con
            0x057e to 0x2009, 0x057e to 0x2006, 0x057e to 0x2007, 0x057e to 0x200e,
        )

        private const val READ_TIMEOUT_MS = 100

        /** Key of the phone's own sensors (input device ids are positive or -1) */
        private const val PHONE = -100
    }

    private class Open(
        val device: UsbDevice,
        val connection: UsbDeviceConnection,
        val iface: UsbInterface,
        val input: UsbEndpoint,
        val output: UsbEndpoint?,
    ) {
        @Volatile var running = true
    }

    private val usb = activity.getSystemService(Context.USB_SERVICE) as UsbManager
    private val open = ConcurrentHashMap<String, Open>()
    /** Devices we already asked permission for in this run: asking again on every refresh would loop the dialog */
    private val asked = mutableSetOf<String>()
    private val writer = Executors.newSingleThreadExecutor()

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = deviceFrom(intent) ?: return
            asked.remove(device.deviceName)
            closeDevice(device.deviceName)
        }
    }

    init {
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(detachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(detachReceiver, filter)
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceFrom(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun supported(device: UsbDevice) = (device.vendorId to device.productId) in SUPPORTED

    private fun hidInterface(device: UsbDevice): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }

    private fun requestPermission(device: UsbDevice) {
        if (!asked.add(device.deviceName)) {
            return
        }
        // UsbManager fills in the result extras, so the intent must stay mutable; it is explicit (our package)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(activity.packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(activity, 0, intent, flags))
        Log.i(TAG, "asked permission for ${device.productName}")
    }

    /** Supported controllers we may open. Plugged ones without permission get the system dialog once. */
    @Command
    fun list(invoke: Invoke) {
        val devices = JSArray()
        for (device in usb.deviceList.values) {
            // Android already gives us this controller's gyroscope: no need to take the controller away from it
            val native = gamepads().any { it.vendorId == device.vendorId && it.productId == device.productId && gyroOf(it) != null }
            if (!supported(device) || native || hidInterface(device) == null) {
                continue
            }
            if (!usb.hasPermission(device)) {
                requestPermission(device)
                continue
            }
            devices.put(JSObject().apply {
                put("id", device.deviceName)
                put("vendorId", device.vendorId)
                put("productId", device.productId)
                put("productName", device.productName ?: "Controller")
                // Opening it detaches Android's driver: the page rebuilds the gamepad from the reports
                put("exclusive", true)
            })
        }
        invoke.resolve(JSObject().put("devices", devices) as JSObject)
    }

    @Command
    fun open(invoke: Invoke) {
        val args = invoke.parseArgs(OpenArgs::class.java)
        closeDevice(args.id)
        val device = usb.deviceList[args.id]
        if (device == null || !usb.hasPermission(device)) {
            invoke.reject("device is not available")
            return
        }
        val iface = hidInterface(device)
        val connection = usb.openDevice(device)
        if (iface == null || connection == null) {
            invoke.reject("cannot open device")
            return
        }
        // force: detach the kernel HID driver, the only way to get the raw reports
        if (!connection.claimInterface(iface, true)) {
            connection.close()
            invoke.reject("cannot claim the HID interface")
            return
        }
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) input = input ?: ep else output = output ?: ep
        }
        if (input == null) {
            connection.releaseInterface(iface)
            connection.close()
            invoke.reject("no interrupt IN endpoint")
            return
        }
        val handle = Open(device, connection, iface, input, output)
        open[args.id] = handle
        Thread({ reader(handle, args.onReport) }, "hid-reader").start()
        Log.i(TAG, "opened ${device.productName} ${"%04x:%04x".format(device.vendorId, device.productId)}, out ${output != null}")
        invoke.resolve()
    }

    /** Over USB the Switch Pro Controller stays silent until the host does its handshake (what Linux's hid-nintendo does) */
    private fun nintendoUsbHandshake(h: Open) {
        val buf = ByteArray(h.input.maxPacketSize.coerceAtLeast(64))
        for (cmd in intArrayOf(0x02, 0x03, 0x02, 0x04)) {
            write(h, byteArrayOf(0x80.toByte(), cmd.toByte()))
            // Wait for the 0x81 reply; give up quietly, clones may not answer at all
            val until = System.currentTimeMillis() + 300
            while (System.currentTimeMillis() < until) {
                val n = h.connection.bulkTransfer(h.input, buf, buf.size, 50)
                if (n > 1 && buf[0] == 0x81.toByte() && buf[1] == cmd.toByte()) break
            }
        }
    }

    private fun reader(h: Open, channel: Channel) {
        if (h.device.vendorId == 0x057e && h.device.productId == 0x2009) {
            nintendoUsbHandshake(h)
        }
        val buf = ByteArray(h.input.maxPacketSize.coerceAtLeast(64))
        while (h.running) {
            val n = h.connection.bulkTransfer(h.input, buf, buf.size, READ_TIMEOUT_MS)
            if (n <= 0) {
                continue // timeout; unplugging is reported by the detach broadcast
            }
            // All supported controllers use numbered reports: the first byte is the report id
            val data = JSArray()
            for (i in 1 until n) data.put(buf[i].toInt() and 0xff)
            try {
                channel.send(JSObject().apply {
                    put("reportId", buf[0].toInt() and 0xff)
                    put("data", data)
                })
            } catch (e: Exception) {
                Log.w(TAG, "channel closed", e)
                break
            }
        }
    }

    private fun write(h: Open, bytes: ByteArray): Boolean {
        val n = if (h.output != null) {
            h.connection.bulkTransfer(h.output, bytes, bytes.size, 100)
        } else {
            // SET_REPORT (output) on the control pipe
            h.connection.controlTransfer(0x21, 0x09, (2 shl 8) or (bytes[0].toInt() and 0xff), h.iface.id, bytes, bytes.size, 100)
        }
        return n >= 0
    }

    private fun closeDevice(id: String) {
        val h = open.remove(id) ?: return
        h.running = false
        writer.execute {
            // Let the reader's pending transfer time out before the connection goes away
            Thread.sleep(READ_TIMEOUT_MS.toLong() + 20)
            h.connection.releaseInterface(h.iface)
            h.connection.close()
        }
    }

    @Command
    fun close(invoke: Invoke) {
        closeDevice(invoke.parseArgs(IdArgs::class.java).id)
        invoke.resolve()
    }

    @Command
    fun sendReport(invoke: Invoke) {
        val args = invoke.parseArgs(SendReportArgs::class.java)
        val h = open[args.id]
        if (h == null) {
            invoke.reject("device is not open")
            return
        }
        val bytes = ByteArray(args.data.size + 1)
        bytes[0] = args.reportId.toByte()
        args.data.forEachIndexed { i, b -> bytes[i + 1] = b.toByte() }
        writer.execute {
            if (write(h, bytes)) invoke.resolve() else invoke.reject("write failed")
        }
    }

    @Command
    fun featureReport(invoke: Invoke) {
        val args = invoke.parseArgs(FeatureReportArgs::class.java)
        val h = open[args.id]
        if (h == null) {
            invoke.reject("device is not open")
            return
        }
        writer.execute {
            // GET_REPORT (feature) on the control pipe; the reply starts with the report id
            val buf = ByteArray(256)
            val n = h.connection.controlTransfer(0xa1, 0x01, (3 shl 8) or args.reportId, h.iface.id, buf, buf.size, 500)
            if (n < 0) {
                invoke.reject("feature report failed")
                return@execute
            }
            val data = JSArray()
            for (i in 1 until n) data.put(buf[i].toInt() and 0xff)
            invoke.resolve(JSObject().put("data", data) as JSObject)
        }
    }

    // ---------- Motion sensors exposed by Android ----------

    private val sensorThread = HandlerThread("motion").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)
    private val inputManager = activity.getSystemService(Context.INPUT_SERVICE) as InputManager

    // Touched only on sensorHandler
    private val listeners = mutableMapOf<Int, Pair<SensorManager, SensorEventListener>>()
    private var channel: Channel? = null
    private var phone = false

    init {
        // Controllers paired or plugged in while playing
        inputManager.registerInputDeviceListener(object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = refreshMotion()
            override fun onInputDeviceChanged(id: Int) = refreshMotion()
            override fun onInputDeviceRemoved(id: Int) = refreshMotion()
        }, sensorHandler)
    }

    private fun gamepads(): List<InputDevice> = InputDevice.getDeviceIds().toList()
        .mapNotNull { InputDevice.getDevice(it) }
        .filter { !it.isVirtual && (it.supportsSource(InputDevice.SOURCE_GAMEPAD) || it.supportsSource(InputDevice.SOURCE_JOYSTICK) || (it.isExternal() && gyroOf(it) != null)) }

    private fun InputDevice.isExternal() = Build.VERSION.SDK_INT >= 29 && isExternal

    /** Android may list a controller's sensors as a device of their own, next to its gamepad */
    private fun cleanName(device: InputDevice) = device.name.removeSuffix(" Motion Sensors").removeSuffix(" IMU")

    private fun gyroOf(device: InputDevice): Sensor? =
        if (Build.VERSION.SDK_INT >= 31) device.sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) else null

    private fun listen(key: Int, manager: SensorManager, name: String, vendorId: Int, productId: Int, isPhone: Boolean) {
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            private var a: FloatArray? = null
            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                    a = event.values.copyOf(3)
                    return
                }
                val out = channel ?: return
                val toDeg = 180.0 / Math.PI
                try {
                    out.send(JSObject().apply {
                        put("name", name)
                        put("vendorId", vendorId)
                        put("productId", productId)
                        put("phone", isPhone)
                        put("w", JSArray().apply { for (i in 0..2) put(event.values[i] * toDeg) })
                        a?.let { v -> put("a", JSArray().apply { for (i in 0..2) put((v[i] / SensorManager.GRAVITY_EARTH).toDouble()) }) }
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "motion channel closed", e)
                }
            }
        }
        // 100 Hz: faster than any stream's frame rate, and below the limit that needs a permission
        val ok = manager.registerListener(listener, gyro, 10_000, sensorHandler)
        accel?.let { manager.registerListener(listener, it, 10_000, sensorHandler) }
        listeners[key] = manager to listener
        Log.i(TAG, "motion sensor of $name: $ok")
    }

    /** Runs on sensorHandler */
    private fun refreshMotion() {
        val wanted = if (channel == null) emptyList() else gamepads().filter { gyroOf(it) != null }
        val keys = wanted.map { it.id }.toMutableSet()
        if (channel != null && phone) keys.add(PHONE)
        listeners.keys.filter { it !in keys }.forEach { key ->
            listeners.remove(key)?.let { (manager, listener) -> manager.unregisterListener(listener) }
        }
        if (Build.VERSION.SDK_INT >= 31) {
            for (device in wanted) {
                if (device.id !in listeners) listen(device.id, device.sensorManager, cleanName(device), device.vendorId, device.productId, false)
            }
        }
        if (PHONE in keys && PHONE !in listeners) {
            listen(PHONE, activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager, Build.MODEL, 0, 0, true)
        }
    }

    /** Every connected controller, and whether Android exposes a gyroscope for it */
    @Command
    fun motionList(invoke: Invoke) {
        val list = JSArray()
        for (device in gamepads()) {
            list.put(JSObject().apply {
                put("name", cleanName(device))
                put("vendorId", device.vendorId)
                put("productId", device.productId)
                put("gyro", gyroOf(device) != null)
            })
        }
        invoke.resolve(JSObject().put("controllers", list) as JSObject)
    }

    @Command
    fun motionStart(invoke: Invoke) {
        val args = invoke.parseArgs(MotionStartArgs::class.java)
        sensorHandler.post {
            channel = args.onSample
            phone = args.phone
            refreshMotion()
        }
        invoke.resolve()
    }

    @Command
    fun motionStop(invoke: Invoke) {
        sensorHandler.post {
            channel = null
            refreshMotion()
        }
        invoke.resolve()
    }
}
