package org.lenslink.camera

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Size
import android.view.OrientationEventListener

internal object LensState {
    @Volatile var service: LensService? = null
    @Volatile var texture: SurfaceTexture? = null
    @Volatile var displayRotation = 0
    @Volatile var sensorOrientation = 0
    @Volatile var previewSize: Size? = null
    @Volatile var previewReady = false
    @Volatile var panel: CameraPanel? = null
    @Volatile var telemetry = ""
    @Volatile var ip = ""
    @Volatile var computer = ""
    @Volatile var capture = ""
    @Volatile var linkError = ""
    @Volatile var pairing: PairRequest? = null
    @Volatile var blackSignal = 0
    @Volatile var front = false
}

class LensService : Service() {
    @Volatile private var video: Capture? = null
    @Volatile private var link: Link? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var orientation: OrientationEventListener? = null
    private val prefs by lazy { getSharedPreferences("lenslink", Context.MODE_PRIVATE) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (video != null) return START_NOT_STICKY

        val channel = "camera"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Camera streaming", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, LensService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, channel).setSmallIcon(R.drawable.lens)
            .setContentTitle("LensLink camera is on")
            .setContentText("Available to paired computers on Wi-Fi")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop streaming", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        else startForeground(1, notification)

        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LensLink:capture")
            .apply { setReferenceCounted(false); acquire() }
        @Suppress("DEPRECATION")
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LensLink:WiFi")
            .apply { setReferenceCounted(false); acquire() }

        LensState.capture = "Starting camera…"
        LensState.front = if (prefs.getBoolean("rememberCamera", true)) prefs.getBoolean("front", false) else false
        video = Capture(this, { link?.publish(it) }, { LensState.capture = it })
        link = Link(this, ::control, { legacy -> video?.compatibilityLimit(legacy) }, ::cameraCommand)
        LensState.service = this
        video?.attach(LensState.texture)
        video?.orientDisplay(LensState.displayRotation)
        video?.start(LensState.front)
        orientation = object : OrientationEventListener(this) {
            private var last = ORIENTATION_UNKNOWN

            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                val distance = if (last == ORIENTATION_UNKNOWN) 180 else
                    kotlin.math.abs((degrees - last + 540) % 360 - 180)
                if (distance < 55) return
                val closest = ((degrees + 45) / 90 * 90) % 360
                if (closest == last) return
                last = closest
                // OrientationEventListener and Display#getRotation number the turns in opposite directions.
                video?.orientDevice((360 - closest) % 360)
            }
        }.apply { if (canDetectOrientation()) enable() }
        link?.start()
        return START_NOT_STICKY
    }

    private fun control(command: Int) {
        when (command) {
            1 -> video?.keyframe()
            2 -> mainExecutorCompat { switchCamera() }
            3 -> mainExecutorCompat { LensState.blackSignal++ }
            4 -> video?.congested()
            5 -> video?.stable()
        }
    }

    private fun mainExecutorCompat(block: () -> Unit) =
        android.os.Handler(mainLooper).post { if (LensState.service === this) block() }

    internal fun switchCamera() {
        LensState.front = !LensState.front
        if (prefs.getBoolean("rememberCamera", true)) prefs.edit().putBoolean("front", LensState.front).apply()
        video?.start(LensState.front)
    }

    internal fun attach(texture: SurfaceTexture?) { video?.attach(texture) }
    internal fun orient(degrees: Int) { video?.orientDisplay(degrees) }
    internal fun revoke(key: String) { link?.revoke(key) }
    internal fun cameraCommand(command: org.json.JSONObject, reply: (String?) -> Unit) {
        val capture = video
        if (capture == null) reply("The phone camera is stopped.") else capture.command(command,reply)
    }

    override fun onDestroy() {
        LensState.service = null
        orientation?.disable()
        link?.close()
        video?.close()
        wifi?.let { if (it.isHeld) it.release() }
        wake?.let { if (it.isHeld) it.release() }
        LensState.capture = ""
        LensState.computer = ""
        LensState.ip = ""
        LensState.linkError = ""
        LensState.previewSize = null
        LensState.previewReady = false
        LensState.panel = null
        LensState.telemetry = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
