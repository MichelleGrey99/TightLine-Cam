package com.tightline.cam

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : ComponentActivity() {

    private val bg = 0xFF06161D.toInt()
    private val accent = 0xFFFF8A28.toInt()
    private val muted = 0xFF8FB0BA.toInt()

    private lateinit var prefs: Prefs
    private lateinit var previewView: PreviewView
    private lateinit var statusTv: TextView
    private lateinit var camTv: TextView
    private lateinit var micTv: TextView
    private lateinit var remoteTv: TextView
    private lateinit var logTv: TextView
    private lateinit var armBtn: Button
    private lateinit var recBtn: Button
    private lateinit var overlay: FrameLayout
    private lateinit var overlayTv: TextView

    private val ui = Handler(Looper.getMainLooper())
    private var previewAttached = false
    private var wasArmed = false
    private var armRotation = Surface.ROTATION_0

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.CAMERA] == false) toast("Camera permission is needed to record")
        if (res[Manifest.permission.RECORD_AUDIO] == false) toast("Without microphone permission, clips have no sound")
    }

    // ---------- lifecycle ----------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        setContentView(buildUi())
        requestPerms()
        onBackPressedDispatcher.addCallback(this) {
            if (overlay.visibility == View.VISIBLE) hideOverlay() else moveTaskToBack(true)
        }
        Updater.check(this, false)
    }

    override fun onStart() { super.onStart(); previewAttached = false }

    override fun onResume() { super.onResume(); ui.post(tick) }

    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }

    override fun onStop() {
        super.onStop()
        RecorderService.instance?.detachPreview()
        previewAttached = false
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val need = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val missing = need.filter { !hasPerm(it) }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    // ---------- arm / orientation ----------
    @Suppress("DEPRECATION")
    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) (display?.rotation ?: Surface.ROTATION_0) else windowManager.defaultDisplay.rotation

    private fun isPortraitRot(r: Int) = r == Surface.ROTATION_0 || r == Surface.ROTATION_180

    /** Locks the screen the way the clip will be filmed and returns the matching rotation. */
    private fun lockOrientation(): Int {
        val cur = currentRotation()
        val curPortrait = isPortraitRot(cur)
        return when (prefs.orient) {
            "landscape" -> if (!curPortrait) { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED; cur }
                           else { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE; Surface.ROTATION_90 }
            "portrait" -> if (curPortrait) { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED; cur }
                          else { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; Surface.ROTATION_0 }
            else -> { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED; cur }
        }
    }

    private fun armOrDisarm() {
        val s = RecorderService.instance
        if (s?.armed == true) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_DISARM))
            onDisarmed()
            return
        }
        if (!hasPerm(Manifest.permission.CAMERA)) { requestPerms(); return }
        armRotation = lockOrientation()
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecorderService::class.java)
                .setAction(RecorderService.ACTION_ARM)
                .putExtra(RecorderService.EXTRA_ROTATION, armRotation)
        )
        if (prefs.standby == "black") window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        previewAttached = false
        wasArmed = true
        val tip = if (prefs.standby == "black") "Armed ✓ Tap ⬛ Black screen when ready" else "Armed ✓ You can lock the phone now"
        toast(tip)
    }

    private fun onDisarmed() {
        wasArmed = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideOverlay()
        previewAttached = false
    }

    private fun onSettingsChanged(orientationChanged: Boolean = false) {
        val s = RecorderService.instance ?: return
        if (!s.armed) return
        if (s.isRecording) { toast("New settings apply after this clip"); return }
        if (orientationChanged) armRotation = lockOrientation()
        s.applySettings(armRotation)
        previewAttached = false
    }

    // ---------- remote keys while the app is on screen ----------
    private val triggerKeys = setOf(
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_CAMERA, KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in triggerKeys) {
            val name = KeyEvent.keyCodeToString(event.keyCode).removePrefix("KEYCODE_")
            val s = RecorderService.instance
            if (s?.armed == true) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    s.trigger("remote ($name)")
                    flashOverlay()
                }
                return true
            } else if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                remoteTv.text = "Remote test: received $name ✓. Tap ARM, then this button records."
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- periodic screen refresh ----------
    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 500) }
    }

    private fun fmt(nanos: Long): String {
        val s = nanos / 1_000_000_000L
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    private fun refresh() {
        val s = RecorderService.instance
        val armed = s?.armed == true
        if (wasArmed && !armed) onDisarmed() // disarmed from the notification
        if (armed) wasArmed = true
        if (armed && s != null && !previewAttached) { s.attachPreview(previewView.surfaceProvider); previewAttached = true }

        armBtn.text = if (armed) "Disarm" else "🎣 ARM"
        recBtn.isEnabled = armed
        recBtn.text = if (s?.isRecording == true) "■ Stop ${fmt(s.recordedNanos)}" else "● Record"
        recBtn.setTextColor(if (s?.isRecording == true) Color.RED else Color.WHITE)

        val orientName = if (armed && s != null) (if (s.portrait) "Portrait" else "Landscape") else (if (isPortraitRot(currentRotation())) "Portrait" else "Landscape")
        val qual = if (armed && s != null) s.qualityLabel else prefs.profile(orientName == "Portrait").let { "${RecorderService.resLabel(it.res)}${it.fps}" }
        statusTv.text = when {
            s?.isRecording == true -> "● RECORDING · $orientName $qual"
            s?.saving == true -> "Saving clip… · $orientName $qual"
            armed -> "ARMED · $orientName $qual · waiting for the remote"
            else -> "Not armed · will film $orientName $qual"
        }
        statusTv.setTextColor(if (s?.isRecording == true) Color.RED else if (armed) 0xFF3DDC84.toInt() else muted)
        camTv.text = "Camera: ${s?.cameraInfo ?: "–"}"
        val ext = s?.externalMic ?: externalMicNow()
        micTv.text = if (ext != null) "🎤 External mic: $ext ✓" else "🎤 Phone mic. Plug in the DJI receiver to use it"
        if (s != null && s.lastRemote.isNotEmpty()) remoteTv.text = "Last trigger: ${s.lastRemote} ✓"
        logTv.text = RecorderService.logText()

        val rec = s?.isRecording == true
        overlayTv.text = (if (rec) "● REC ${fmt(s?.recordedNanos ?: 0L)}" else if (armed) "ARMED" else "not armed") +
            "\n$orientName $qual · ${if (ext != null) "DJI/ext mic ✓" else "phone mic"}"
        overlayTv.setTextColor(if (rec) 0xFF992222.toInt() else 0xFF333333.toInt())
    }

    private fun externalMicNow(): String? {
        val am = getSystemService(AudioManager::class.java)
        val ext = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type in ext }?.productName?.toString()
    }

    // ---------- black standby overlay ----------
    private fun showOverlay() {
        if (RecorderService.instance?.armed != true) { toast("ARM first"); return }
        overlay.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = 0.01f }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        flashOverlay()
    }

    private fun hideOverlay() {
        if (!::overlay.isInitialized) return
        overlay.visibility = View.GONE
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        if (prefs.standby != "black" || RecorderService.instance?.armed != true) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private val dimText = Runnable { overlayTv.alpha = 0.35f }
    private fun flashOverlay() {
        if (!::overlayTv.isInitialized) return
        overlayTv.alpha = 1f
        ui.removeCallbacks(dimText); ui.postDelayed(dimText, 3000)
    }

    // ---------- UI building ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(text(title.uppercase(), 13f, accent, bold = true).apply { setPadding(0, dp(22), 0, dp(4)) })
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 16f; setOnClickListener { onClick() }
    }

    private fun row(parent: LinearLayout, vararg views: View) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEach { r.addView(it, LinearLayout.LayoutParams(0, dp(60), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }) }
        parent.addView(r)
    }

    /**
     * A setting row: the current value is plain text (not tappable), and only the
     * separate ▼ button opens the list. Scrolling past it can't change anything.
     */
    private fun chooser(parent: LinearLayout, label: String, key: String, def: String,
                        opts: List<Pair<String, String>>, onChange: () -> Unit = {}) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val valueTv = text("", 16f, Color.WHITE)
        fun showValue() { valueTv.text = opts.firstOrNull { it.first == prefs.str(key, def) }?.second ?: opts[0].second }
        showValue()
        labels.addView(text(label, 13f, muted))
        labels.addView(valueTv)
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btn = Button(this).apply {
            text = "▼"; textSize = 18f
            setOnClickListener {
                val cur = opts.indexOfFirst { it.first == prefs.str(key, def) }.coerceAtLeast(0)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(label)
                    .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), cur) { d, which ->
                        d.dismiss()
                        if (opts[which].first != prefs.str(key, def)) {
                            prefs.put(key, opts[which].first); showValue(); onChange()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        row.addView(btn, LinearLayout.LayoutParams(dp(64), dp(52)))
        parent.addView(row)
    }

    private fun switch(parent: LinearLayout, label: String, key: String, def: Boolean) {
        parent.addView(Switch(this).apply {
            text = label; textSize = 15f; setTextColor(Color.WHITE); isChecked = prefs.bool(key, def)
            setPadding(0, dp(10), 0, dp(10))
            setOnCheckedChangeListener { _, c -> prefs.putBool(key, c) }
        })
    }

    private val resOpts = listOf("UHD" to "4K (UHD)", "FHD" to "1080p (Full HD)", "HD" to "720p")
    private val fpsOpts = listOf("30" to "30 fps", "60" to "60 fps (if the phone supports it)", "24" to "24 fps")
    private val brOpts = listOf("0" to "Auto (recommended)", "8" to "8 Mbps (small files)", "16" to "16 Mbps", "30" to "30 Mbps",
        "50" to "50 Mbps", "80" to "80 Mbps (max detail)")

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(14), dp(14), dp(48)) }
        scroll.addView(col)
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        col.addView(text("TightLine Cam", 24f, accent, bold = true))
        statusTv = text("Not armed", 15f, muted).apply { setPadding(0, dp(4), 0, dp(8)) }
        col.addView(statusTv)

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        col.addView(previewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)))

        armBtn = button("🎣 ARM") { armOrDisarm() }
        recBtn = button("● Record") { RecorderService.instance?.trigger("button") }.apply { isEnabled = false }
        row(col, armBtn, recBtn)
        row(col, button("⬛ Black screen") { showOverlay() }, button("🔋 Battery setting") { openBatterySettings() })

        camTv = text("Camera: –", 14f, Color.WHITE).apply { setPadding(0, dp(6), 0, 0) }
        micTv = text("🎤 –", 14f, Color.WHITE).apply { setPadding(0, dp(6), 0, 0) }
        remoteTv = text("Remote: press it to test", 14f, Color.WHITE).apply { setPadding(0, dp(6), 0, 0) }
        col.addView(camTv); col.addView(micTv); col.addView(remoteTv)

        section(col, "Orientation")
        chooser(col, "This phone films in", "orient", "auto", listOf(
            "auto" to "Auto-detect (how it's held when you ARM)",
            "landscape" to "Always landscape",
            "portrait" to "Always portrait"
        )) { onSettingsChanged(orientationChanged = true) }
        col.addView(text("While armed, the screen and the video stay locked to this orientation.", 13f, muted))

        section(col, "▭ Landscape quality")
        chooser(col, "Resolution", "lRes", "UHD", resOpts) { onSettingsChanged() }
        chooser(col, "Frame rate", "lFps", "30", fpsOpts) { onSettingsChanged() }
        chooser(col, "Bitrate", "lBr", "0", brOpts) { onSettingsChanged() }

        section(col, "▯ Portrait quality")
        chooser(col, "Resolution", "pRes", "FHD", resOpts) { onSettingsChanged() }
        chooser(col, "Frame rate", "pFps", "30", fpsOpts) { onSettingsChanged() }
        chooser(col, "Bitrate", "pBr", "0", brOpts) { onSettingsChanged() }

        section(col, "Standby")
        chooser(col, "Standby style", "standby", "black", listOf(
            "black" to "Black screen (screen stays on, most reliable)",
            "off" to "Screen off (press the power button after ARM)"
        ))
        col.addView(text("Screen off saves the most battery. If your remote ever doesn't trigger with the screen off, use Black screen. It always works.", 13f, muted))
        chooser(col, "Camera while waiting", "mode", "hot", listOf(
            "hot" to "Hot: instant start",
            "eco" to "Eco: camera sleeps, ~1 s start delay, saves battery"
        )) { onSettingsChanged() }
        chooser(col, "Pre-roll: keep footage from before you press (Hot mode)", "preroll", "10", listOf(
            "0" to "Off", "5" to "5 seconds", "10" to "10 seconds", "15" to "15 seconds", "30" to "30 seconds", "60" to "60 seconds"
        )) { onSettingsChanged() }
        col.addView(text("With pre-roll on, the camera quietly keeps the last moments in a buffer, so the strike is in the clip. It uses about as much battery as recording.", 13f, muted))
        chooser(col, "Auto-stop a clip after", "maxMin", "20", listOf(
            "10" to "10 minutes", "20" to "20 minutes", "30" to "30 minutes", "60" to "60 minutes", "120" to "2 hours"))
        switch(col, "Beep when recording starts/stops", "beep", true)
        switch(col, "Vibrate when recording starts/stops", "vibrate", true)

        section(col, "Updates")
        col.addView(text("Version ${BuildConfig.VERSION_NAME}", 14f, Color.WHITE))
        col.addView(button("⟳ Check for updates") { Updater.check(this, true) })

        section(col, "Event log")
        logTv = text("", 12f, muted).apply { typeface = Typeface.MONOSPACE }
        col.addView(logTv)

        // Black standby overlay
        overlay = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        overlayTv = text("", 14f, 0xFF333333.toInt()).apply { setPadding(dp(18), dp(18), dp(18), dp(18)) }
        overlay.addView(overlayTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        overlay.addView(text("tap = status · double-tap = record · hold = exit", 12f, 0xFF262626.toInt()).apply { setPadding(0, 0, 0, dp(16)) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { flashOverlay(); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { RecorderService.instance?.trigger("double-tap"); flashOverlay(); return true }
            override fun onLongPress(e: MotionEvent) { hideOverlay() }
        })
        overlay.setOnTouchListener { _, ev -> gd.onTouchEvent(ev); true }
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return root
    }

    private fun openBatterySettings() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        toast("Find TightLine Cam and set it to Unrestricted / Don't optimise")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
