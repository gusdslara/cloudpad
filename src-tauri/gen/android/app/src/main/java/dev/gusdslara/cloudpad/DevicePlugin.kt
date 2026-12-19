package dev.gusdslara.cloudpad

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.CombinedVibration
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Toast
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

@InvokeArg
class VibrateArgs {
    lateinit var json: String
    var intensity: Double = 1.0
}

@InvokeArg
class RumbleArgs {
    var strong: Double = 0.0
    var weak: Double = 0.0
    var duration: Long = 0
}

@InvokeArg
class ActionArgs {
    lateinit var action: String
}

@InvokeArg
class SaveImageArgs {
    lateinit var name: String
    /** data: URL or bare base64 */
    var data: String? = null
    /** or a remote image to download */
    var url: String? = null
    var folder: String = "CloudPad"
}

@InvokeArg
class ShortcutArgs {
    lateinit var id: String
    lateinit var label: String
    /** cloudpad://PLAY/<slug>/<productId> or cloudpad://REMOTE_PLAY/<serverId>/<resolution> */
    lateinit var link: String
    var iconUrl: String? = null
}

@InvokeArg
class UrlArgs {
    lateinit var url: String
}

@InvokeArg
class PlayingArgs {
    var playing: Boolean = false
}

@InvokeArg
class CaptureArgs {
    lateinit var onEvent: Channel
}

/**
 * The device side of Better xCloud's `AppInterface` (the one its own Android app provides), so the official
 * script's app-only features work in CloudPad: vibration, volume/brightness shortcuts, screenshots, home screen
 * shortcuts, mouse capture for mouse & keyboard, and the stream's lifecycle. Plus controller rumble.
 */
@TauriPlugin
class DevicePlugin(private val activity: Activity) : Plugin(activity) {
    companion object {
        private const val TAG = "CloudPad/Device"

        /** Deep link the app was opened with (home screen shortcut), until the page takes it */
        @Volatile
        var pendingLink: String? = null
    }

    private val io = Executors.newSingleThreadExecutor()
    private var webView: WebView? = null
    private var captureChannel: Channel? = null
    private var defaultModeId = 0

    override fun load(webView: WebView) {
        super.load(webView)
        this.webView = webView
    }

    /** Test builds only (the Rust side calls it with --features inspect) */
    @Command
    fun enableInspect(invoke: Invoke) {
        activity.runOnUiThread { WebView.setWebContentsDebuggingEnabled(true) }
        invoke.resolve()
    }

    private fun phoneVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) {
            (activity.getSystemService(android.content.Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            activity.getSystemService(android.content.Context.VIBRATOR_SERVICE) as Vibrator
        }

    private fun effect(durationMs: Long, strength: Double, vibrator: Vibrator): VibrationEffect? {
        if (durationMs <= 0 || strength <= 0) {
            return null
        }
        val amplitude = (strength.coerceIn(0.0, 1.0) * 255).roundToInt().coerceIn(1, 255)
        return VibrationEffect.createOneShot(durationMs, if (vibrator.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE)
    }

    /** Better xCloud's device vibration: the game's rumble on the phone, like its own app (strongest motor) */
    @Command
    fun vibrate(invoke: Invoke) {
        val args = invoke.parseArgs(VibrateArgs::class.java)
        try {
            val data = JSONObject(args.json)
            val percent = listOf("leftMotorPercent", "rightMotorPercent", "leftTriggerMotorPercent", "rightTriggerMotorPercent")
                .maxOf { data.optDouble(it, 0.0) }
            val duration = data.optLong("durationMs", 0)
            val vibrator = phoneVibrator()
            if (vibrator == null || !vibrator.hasVibrator()) {
                invoke.resolve()
                return
            }
            val e = effect(duration, percent / 100.0 * args.intensity, vibrator)
            if (e == null) vibrator.cancel() else vibrator.vibrate(e)
        } catch (e: Exception) {
            Log.w(TAG, "vibrate", e)
        }
        invoke.resolve()
    }

    /** Vibration motors of connected controllers (Android 12+), whatever the connection */
    private fun controllerVibrators(): List<VibratorManager> {
        if (Build.VERSION.SDK_INT < 31) {
            return emptyList()
        }
        return InputDevice.getDeviceIds().toList().mapNotNull { id -> InputDevice.getDevice(id) }
            .filter { !it.isVirtual && (it.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD }
            .map { it.vibratorManager }
            .filter { it.vibratorIds.isNotEmpty() }
    }

    @Command
    fun rumbleInfo(invoke: Invoke) {
        invoke.resolve(JSObject().put("controllers", controllerVibrators().size))
    }

    /** The game's rumble on the controller itself, for WebViews whose gamepads have no vibrationActuator */
    @Command
    fun rumble(invoke: Invoke) {
        val args = invoke.parseArgs(RumbleArgs::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            for (manager in controllerVibrators()) {
                try {
                    val ids = manager.vibratorIds
                    if (args.duration <= 0 || (args.strong <= 0 && args.weak <= 0)) {
                        manager.cancel()
                        continue
                    }
                    val combined = CombinedVibration.startParallel()
                    ids.forEachIndexed { i, id ->
                        // Two motors: the first one is the strong (left) one
                        val strength = if (ids.size >= 2 && i == 1) args.weak else if (ids.size >= 2) args.strong else max(args.strong, args.weak)
                        val vibrator = manager.getVibrator(id)
                        effect(args.duration, strength, vibrator)?.let { combined.addVibrator(id, it) }
                    }
                    manager.vibrate(combined.combine())
                } catch (e: Exception) {
                    Log.w(TAG, "rumble", e)
                }
            }
        }
        invoke.resolve()
    }

    /** Better xCloud's device shortcuts (controller shortcuts menu) */
    @Command
    fun runShortcut(invoke: Invoke) {
        val action = invoke.parseArgs(ActionArgs::class.java).action
        val audio = activity.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        when (action) {
            "device.volume.inc" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "device.volume.dec" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "device.sound.toggle" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            "device.brightness.inc", "device.brightness.dec" -> activity.runOnUiThread {
                val attrs = activity.window.attributes
                var current = attrs.screenBrightness
                if (current < 0) {
                    current = try {
                        Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
                    } catch (e: Exception) {
                        0.5f
                    }
                }
                attrs.screenBrightness = (current + if (action.endsWith("inc")) 0.1f else -0.1f).coerceIn(0.01f, 1f)
                activity.window.attributes = attrs
            }
        }
        invoke.resolve()
    }

    /** Screenshots and wallpapers: Pictures/<folder> in the gallery */
    @Command
    fun saveImage(invoke: Invoke) {
        val args = invoke.parseArgs(SaveImageArgs::class.java)
        io.execute {
            try {
                val bytes = when {
                    args.data != null -> Base64.decode(args.data!!.substringAfter("base64,"), Base64.DEFAULT)
                    args.url != null -> URL(args.url).openStream().use { it.readBytes() }
                    else -> throw IllegalArgumentException("no image")
                }
                val safe = args.name.replace(Regex("[^\\w. -]"), "_")
                val mime = if (bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
                val folder = args.folder.replace(Regex("[^\\w/ -]"), "_")
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, safe)
                        put(MediaStore.Images.Media.MIME_TYPE, mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + folder)
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("MediaStore refused the image")
                    activity.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                } else {
                    // Older Android: the app's own Pictures folder (no storage permission needed)
                    val dir = File(activity.getExternalFilesDir(Environment.DIRECTORY_PICTURES), folder).apply { mkdirs() }
                    File(dir, safe).writeBytes(bytes)
                }
                invoke.resolve()
            } catch (e: Exception) {
                Log.w(TAG, "saveImage", e)
                invoke.reject(e.toString())
            }
        }
    }

    @Command
    fun toast(invoke: Invoke) {
        val text = invoke.parseArgs(ActionArgs::class.java).action
        activity.runOnUiThread { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show() }
        invoke.resolve()
    }

    @Command
    fun closeApp(invoke: Invoke) {
        invoke.resolve()
        activity.runOnUiThread { activity.finishAndRemoveTask() }
    }

    /** "App settings" in Better xCloud's dialog: the system page of the app (permissions, storage...) */
    @Command
    fun openAppSettings(invoke: Invoke) {
        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        invoke.resolve()
    }

    /** Links that leave xCloud (TrueAchievements, help pages): the user's browser */
    @Command
    fun openUrl(invoke: Invoke) {
        val url = invoke.parseArgs(UrlArgs::class.java).url
        if (url.startsWith("https://") || url.startsWith("http://")) {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        invoke.resolve()
    }

    /** A game (or console) on the home screen, opened through a deep link */
    @Command
    fun createShortcut(invoke: Invoke) {
        val args = invoke.parseArgs(ShortcutArgs::class.java)
        if (Build.VERSION.SDK_INT < 26) {
            invoke.reject("Android 8.0+")
            return
        }
        io.execute {
            try {
                val manager = activity.getSystemService(ShortcutManager::class.java)
                if (!manager.isRequestPinShortcutSupported) {
                    invoke.reject("launcher does not support pinned shortcuts")
                    return@execute
                }
                val icon = args.iconUrl?.let {
                    try {
                        val bitmap = URL(it).openStream().use { s -> BitmapFactory.decodeStream(s) }
                        Icon.createWithAdaptiveBitmap(android.graphics.Bitmap.createScaledBitmap(bitmap, 432, 432, true))
                    } catch (e: Exception) {
                        null
                    }
                } ?: Icon.createWithResource(activity, activity.applicationInfo.icon)
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(args.link), activity, activity.javaClass)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                val info = ShortcutInfo.Builder(activity, args.id)
                    .setShortLabel(args.label.take(24))
                    .setLongLabel(args.label)
                    .setIcon(icon)
                    .setIntent(intent)
                    .build()
                manager.requestPinShortcut(info, null)
                invoke.resolve()
            } catch (e: Exception) {
                Log.w(TAG, "createShortcut", e)
                invoke.reject(e.toString())
            }
        }
    }

    /** The deep link the app was (re)opened with, once */
    @Command
    fun takeDeepLink(invoke: Invoke) {
        val link = pendingLink
        pendingLink = null
        invoke.resolve(JSObject().put("link", link))
    }

    /** While a stream plays: keep the screen on (always on already) and prefer 60 Hz, like Better xCloud's app */
    @Command
    fun setPlaying(invoke: Invoke) {
        val playing = invoke.parseArgs(PlayingArgs::class.java).playing
        activity.runOnUiThread {
            val attrs = activity.window.attributes
            if (Build.VERSION.SDK_INT >= 23) {
                val display = activity.windowManager.defaultDisplay
                val current = display.mode
                if (playing) {
                    defaultModeId = attrs.preferredDisplayModeId
                    // The 60 Hz mode with the current resolution, when the screen runs faster: video is 60 fps
                    display.supportedModes
                        .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                        .firstOrNull { it.refreshRate in 59f..61f }
                        ?.let { attrs.preferredDisplayModeId = it.modeId }
                } else {
                    attrs.preferredDisplayModeId = defaultModeId
                }
            }
            activity.window.attributes = attrs
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        invoke.resolve()
    }

    /**
     * Mouse & keyboard: captures the mouse (relative movement, like pointer lock) and streams what it does in
     * Better xCloud's pointer protocol (version 2): the page reads it as if from its app's pointer server.
     */
    @Command
    fun startPointerCapture(invoke: Invoke) {
        captureChannel = invoke.parseArgs(CaptureArgs::class.java).onEvent
        val view = webView
        if (view == null || Build.VERSION.SDK_INT < 26) {
            invoke.reject("pointer capture needs Android 8.0+")
            return
        }
        activity.runOnUiThread {
            var buttons = 0
            view.setOnCapturedPointerListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_SCROLL -> send(4, short(-event.getAxisValue(MotionEvent.AXIS_VSCROLL)), short(event.getAxisValue(MotionEvent.AXIS_HSCROLL)))
                    else -> {
                        val dx = event.x
                        val dy = event.y
                        if (dx != 0f || dy != 0f) {
                            send(1, short(dx), short(dy))
                        }
                        val now = event.buttonState
                        val changed = now xor buttons
                        // Better xCloud's pointer protocol uses Android's own button bits (1 left, 2 right, 4 middle)
                        for (bit in listOf(MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_TERTIARY, MotionEvent.BUTTON_BACK, MotionEvent.BUTTON_FORWARD)) {
                            if (changed and bit != 0) {
                                sendButton(if (now and bit != 0) 2 else 3, bit)
                            }
                        }
                        buttons = now
                    }
                }
                true
            }
            view.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
                if (!focused) sendCapture(false)
            }
            view.requestFocus()
            view.requestPointerCapture()
            sendCapture(true)
            invoke.resolve()
        }
    }

    @Command
    fun stopPointerCapture(invoke: Invoke) {
        activity.runOnUiThread {
            if (Build.VERSION.SDK_INT >= 26) {
                webView?.releasePointerCapture()
                webView?.setOnCapturedPointerListener(null)
            }
            sendCapture(false)
            invoke.resolve()
        }
    }

    private fun short(v: Float) = v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

    private fun send(type: Int, a: Int, b: Int) {
        val buf = ByteBuffer.allocate(5).put(type.toByte()).putShort(a.toShort()).putShort(b.toShort())
        emit(buf.array())
    }

    private fun sendButton(type: Int, button: Int) = emit(byteArrayOf(type.toByte(), button.toByte()))

    private fun sendCapture(has: Boolean) = emit(byteArrayOf(5, if (has) 1 else 0))

    private fun emit(bytes: ByteArray) {
        captureChannel?.send(JSObject().put("b", Base64.encodeToString(bytes, Base64.NO_WRAP)))
    }
}
