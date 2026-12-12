package com.tightline.cam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Range
import android.view.KeyEvent
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.AudioStats
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the camera while armed. Runs as a foreground service so recording keeps going
 * with the screen locked/off. Listens for the volume button (and media buttons) through
 * a MediaSession, which Android delivers even when the screen is off.
 */
class RecorderService : LifecycleService() {

    companion object {
        const val ACTION_ARM = "com.tightline.cam.ARM"
        const val ACTION_TOGGLE = "com.tightline.cam.TOGGLE"
        const val ACTION_DISARM = "com.tightline.cam.DISARM"
        const val EXTRA_ROTATION = "rotation"
        private const val CHANNEL = "tightline"
        private const val NOTIF_ID = 7

        @Volatile var instance: RecorderService? = null
        private val logLines = ArrayDeque<String>()

        fun addLog(msg: String) {
            val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(logLines) {
                logLines.addFirst("$t  $msg")
                while (logLines.size > 80) logLines.removeLast()
            }
        }

        fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

        fun resLabel(r: String) = when (r) { "UHD" -> "4K"; "HD" -> "720p"; else -> "1080p" }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var previewBound = false
    private var rotation = Surface.ROTATION_0
    private var lastTrigger = 0L
    private var silencedWarned = false

    var armed = false
        private set
    var isRecording = false
        private set
    var recordedNanos = 0L
        private set
    var cameraInfo = "–"
        private set
    var externalMic: String? = null
        private set
    var lastRemote = ""
        private set

    val portrait: Boolean get() = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180
    val qualityLabel: String get() = prefs.profile(portrait).let { "${resLabel(it.res)}${it.fps}" }

    // ---------- lifecycle ----------
    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "TightLine Cam", NotificationManager.IMPORTANCE_LOW))
        getSystemService(AudioManager::class.java).registerAudioDeviceCallback(micCallback, main)
        refreshMic()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_ARM -> arm(intent.getIntExtra(EXTRA_ROTATION, Surface.ROTATION_0))
            ACTION_TOGGLE -> trigger("notification")
            ACTION_DISARM -> disarm()
            else -> if (!armed) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        try { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(micCallback) } catch (_: Exception) {}
        session?.release(); session = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ---------- arm / disarm ----------
    private fun arm(rot: Int) {
        rotation = rot
        goForeground()
        if (armed) {
            if (!isRecording) rebindIfHot()
            return
        }
        armed = true
        silencedWarned = false
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tightline:armed").apply { acquire(12 * 60 * 60 * 1000L) }
        setupMediaSession()
        if (prefs.mode == "eco") cameraInfo = "Eco mode: camera sleeps until you press (about 1 s delay)"
        else bindCamera()
        addLog("Armed · ${if (portrait) "portrait" else "landscape"} · $qualityLabel · ${prefs.mode} mode")
        updateNotif()
    }

    /** Called by the screen when settings change while armed. */
    fun applySettings(rot: Int) {
        rotation = rot
        if (!isRecording) rebindIfHot()
        updateNotif()
    }

    private fun rebindIfHot() {
        if (prefs.mode == "hot") bindCamera() else {
            try { provider?.unbindAll() } catch (_: Exception) {}
            videoCapture = null; preview = null; previewBound = false
            cameraInfo = "Eco mode: camera sleeps until you press (about 1 s delay)"
        }
    }

    private fun goForeground() {
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotif(), type)
    }

    fun disarm() {
        val wasRecording = recording != null
        if (wasRecording) { recording?.stop(); recording = null; addLog("■ Stopped (disarm)") }
        armed = false
        // Give an active clip a moment to finish saving before the camera closes.
        main.postDelayed({ finishDisarm() }, if (wasRecording) 2000L else 0L)
    }

    private fun finishDisarm() {
        if (armed) return
        session?.isActive = false
        session?.release(); session = null
        try { provider?.unbindAll() } catch (_: Exception) {}
        videoCapture = null; preview = null; previewBound = false; camera = null
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        cameraInfo = "–"
        addLog("Disarmed")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------- camera ----------
    private fun bindCamera(onReady: (() -> Unit)? = null) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val prof = prefs.profile(portrait)
                val q = when (prof.res) { "UHD" -> Quality.UHD; "HD" -> Quality.HD; else -> Quality.FHD }

                fun buildCapture(withFps: Boolean): VideoCapture<Recorder> {
                    val rb = Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                    if (prof.bitrateMbps > 0) rb.setTargetVideoEncodingBitRate(prof.bitrateMbps * 1_000_000)
                    val vb = VideoCapture.Builder(rb.build()).setTargetRotation(rotation)
                    if (withFps) vb.setTargetFrameRate(Range(prof.fps, prof.fps))
                    return vb.build()
                }

                val pv = Preview.Builder().setTargetRotation(rotation).build()
                val sp = surfaceProvider
                if (sp != null) pv.setSurfaceProvider(sp)

                p.unbindAll()
                var vc = buildCapture(true)
                val cam: Camera = try {
                    if (sp != null) p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc)
                    else p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                } catch (e: Exception) {
                    addLog("${prof.fps} fps not available with this setup, using the camera's default frame rate")
                    p.unbindAll()
                    vc = buildCapture(false)
                    if (sp != null) p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc)
                    else p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                }
                camera = cam; preview = pv; videoCapture = vc; previewBound = sp != null
                cameraInfo = describeQuality(cam, q)
                addLog("Camera ready: $cameraInfo")
                updateNotif()
                onReady?.invoke()
            } catch (e: Exception) {
                cameraInfo = "Camera error: ${e.message}"
                addLog("⚠ Camera failed: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @Suppress("DEPRECATION")
    private fun describeQuality(cam: Camera, wanted: Quality): String {
        return try {
            val info = cam.cameraInfo
            val order = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
            val start = order.indexOf(wanted).coerceAtLeast(0)
            val used = order.drop(start).firstOrNull { QualitySelector.isQualitySupported(info, it) } ?: wanted
            val size = QualitySelector.getResolution(info, used)
            val label = mapOf(Quality.UHD to "4K", Quality.FHD to "1080p", Quality.HD to "720p", Quality.SD to "480p")[used] ?: "?"
            val sizeTxt = size?.let { " (${it.width}×${it.height})" } ?: ""
            if (used == wanted) "$label$sizeTxt ✓" else "⚠ This phone can't do ${mapOf(Quality.UHD to "4K", Quality.FHD to "1080p", Quality.HD to "720p")[wanted]}. Using $label$sizeTxt"
        } catch (e: Exception) { "ready" }
    }

    /** The screen hands us its preview surface while it's visible. */
    fun attachPreview(sp: Preview.SurfaceProvider) {
        surfaceProvider = sp
        val p = provider ?: return
        val pv = preview ?: return
        if (videoCapture == null) return
        pv.setSurfaceProvider(sp)
        if (!previewBound) {
            try { p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv); previewBound = true }
            catch (e: Exception) { addLog("Preview unavailable: ${e.message}") }
        }
    }

    /** Screen hidden or locked: drop the preview, keep the camera recording. */
    fun detachPreview() {
        surfaceProvider = null
        val pv = preview ?: return
        if (previewBound) {
            try { provider?.unbind(pv) } catch (_: Exception) {}
            previewBound = false
        }
    }

    // ---------- recording ----------
    fun trigger(source: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrigger < 900) return // remotes often fire twice per press
        lastTrigger = now
        lastRemote = source
        if (!armed) return
        if (recording != null) stopRec(source) else startRec(source)
    }

    private fun startRec(source: String) {
        val vc = videoCapture
        if (vc == null) {
            if (prefs.mode == "eco") { addLog("Waking camera…"); bindCamera { startRec(source) } }
            else addLog("⚠ Camera not ready yet. Press again in a moment")
            return
        }
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val name = "TightLine_${if (portrait) "Portrait" else "Landscape"}_${qualityLabel}_$stamp"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/TightLine")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .setDurationLimitMillis(prefs.maxMin * 60_000L)
            .build()
        try {
            var pending = vc.output.prepareRecording(this, out)
            if (hasPerm(Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
            recording = pending.asPersistentRecording().start(ContextCompat.getMainExecutor(this)) { onEvent(it) }
            addLog("● Recording started ($source) → $name.mp4")
        } catch (e: Exception) {
            recording = null
            addLog("⚠ Couldn't start (still saving the last clip?): ${e.message}")
        }
    }

    private fun stopRec(source: String) {
        recording?.stop()
        recording = null
        addLog("■ Recording stopped ($source)")
    }

    private fun onEvent(e: VideoRecordEvent) {
        when (e) {
            is VideoRecordEvent.Start -> {
                isRecording = true; recordedNanos = 0
                feedback(true); updateNotif()
            }
            is VideoRecordEvent.Status -> {
                recordedNanos = e.recordingStats.recordedDurationNanos
                if (e.recordingStats.audioStats.audioState == AudioStats.AUDIO_STATE_SOURCE_SILENCED && !silencedWarned) {
                    silencedWarned = true
                    addLog("⚠ The phone silenced the mic (another app using it?)")
                }
            }
            is VideoRecordEvent.Finalize -> {
                isRecording = false
                recording = null
                when (e.error) {
                    VideoRecordEvent.Finalize.ERROR_NONE -> addLog("✓ Saved to Gallery → Movies/TightLine")
                    VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> addLog("✓ Auto-stop limit reached, clip saved")
                    else -> addLog("⚠ Recording ended with error ${e.error} ${e.cause?.message ?: ""} (the clip is usually still saved)")
                }
                feedback(false); updateNotif()
                if (armed && prefs.mode == "eco") rebindIfHot()
            }
            else -> {}
        }
    }

    // ---------- remote: volume + media buttons via MediaSession (works with screen off) ----------
    private fun setupMediaSession() {
        val s = MediaSession(this, "TightLineCam")
        s.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ke = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                if (ke != null && ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
                    trigger("remote (${KeyEvent.keyCodeToString(ke.keyCode).removePrefix("KEYCODE_")})")
                }
                return true
            }
        })
        // A "remote playback" volume provider makes Android hand us every volume press,
        // including from the Bluetooth remote, instead of changing the phone's volume.
        s.setPlaybackToRemote(object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
            override fun onAdjustVolume(direction: Int) {
                if (direction != 0) main.post { trigger(if (direction > 0) "volume +" else "volume −") }
            }
        })
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                .build()
        )
        s.isActive = true
        session = s
        addLog("Listening for remote / volume buttons (also with screen off)")
    }

    // ---------- DJI / external mic watch ----------
    private fun isExternal(d: AudioDeviceInfo): Boolean {
        val types = mutableSetOf(
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        )
        if (Build.VERSION.SDK_INT >= 31) types.add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        return d.type in types
    }

    fun refreshMic() {
        val am = getSystemService(AudioManager::class.java)
        externalMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { isExternal(it) }?.productName?.toString()
    }

    private val micCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshMic()
            addedDevices?.firstOrNull { it.isSource && isExternal(it) }?.let {
                addLog("🎤 External mic connected: ${it.productName}" + if (isRecording) " (used from the next clip)" else "")
                updateNotif()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val lost = removedDevices?.firstOrNull { it.isSource && isExternal(it) }
            refreshMic()
            if (lost != null) {
                addLog("⚠ External mic disconnected: ${lost.productName}" + if (isRecording) ". Recording continues on the phone mic" else "")
                if (armed) vibrate(longArrayOf(0, 80, 80, 80, 80, 80))
                updateNotif()
            }
        }
    }

    // ---------- feedback ----------
    private fun feedback(start: Boolean) {
        if (prefs.beep) {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                tg.startTone(if (start) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_BEEP2, 250)
                main.postDelayed({ tg.release() }, 700)
            } catch (_: Exception) {}
        }
        if (prefs.vibrate) vibrate(if (start) longArrayOf(0, 250) else longArrayOf(0, 100, 120, 100))
    }

    private fun vibrate(pattern: LongArray) {
        try {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
            else getSystemService(Vibrator::class.java)
            v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    // ---------- notification ----------
    private fun buildNotif(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val toggle = PendingIntent.getService(this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_TOGGLE), flags)
        val stop = PendingIntent.getService(this, 2, Intent(this, RecorderService::class.java).setAction(ACTION_DISARM), flags)
        val state = when { isRecording -> "● RECORDING"; armed -> "Armed: press the remote"; else -> "Starting…" }
        val mic = externalMic?.let { "🎤 $it" } ?: "phone mic"
        val text = "$state · ${if (portrait) "Portrait" else "Landscape"} $qualityLabel · $mic"
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("TightLine Cam")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, if (isRecording) "Stop" else "Record", toggle)
            .addAction(0, "Disarm", stop)
            .build()
    }

    private fun updateNotif() {
        if (armed) try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif()) } catch (_: Exception) {}
    }
}
