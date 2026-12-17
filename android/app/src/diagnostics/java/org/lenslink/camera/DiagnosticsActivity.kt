package org.lenslink.camera

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Present only in the separate diagnostic application ID. No footage or credentials are exported. */
class DiagnosticsActivity : Activity() {
    private val worker = Handler(Looper.getMainLooper())
    private var capture: Capture? = null
    private lateinit var screen: TextView
    private val folder by lazy { File(filesDir,"diagnostics").apply { mkdirs() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = TextView(this).apply { textSize = 17f; setPadding(36,64,36,32); text = "LensLink device diagnostics" }
        setContentView(screen)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) begin()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA),1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) begin()
        else finishReport(JSONObject().put("status","camera_permission_denied"))
    }

    private fun begin() {
        File(folder,"streaming-test.json").delete()
        val probe = intent.getBooleanExtra("probe",true)
        val front = intent.getBooleanExtra("front",false)
        Thread {
            try {
                val manager = CameraCapabilitiesManager(applicationContext)
                val profiles = manager.profiles()
                val display = resources.configuration
                save("device-info.json",deviceInfo().put("windowWidthDp",display.screenWidthDp)
                    .put("windowHeightDp",display.screenHeightDp).put("densityDpi",display.densityDpi).put("fontScale",display.fontScale))
                save("camera-capabilities.json",JSONArray(profiles.map(CameraProfile::diagnostics)))
                save("encoder-capabilities.json",manager.encoderDiagnostics())
                save("supported-video-modes.json",JSONArray(profiles.map { lens ->
                    lens.lensJson().put("modes",JSONArray(lens.choices.distinctBy { it.mode.id }.map { it.mode.json() }))
                }))
                worker.post {
                    if (isDestroyed) return@post
                    if (probe) probe(front) else finishReport(JSONObject().put("status","capabilities_only"))
                }
            } catch (_: Exception) {
                worker.post { finishReport(JSONObject().put("status","capability_query_failed")) }
            }
        }.start()
    }

    private fun probe(front: Boolean) {
        val requestedMode = intent.getStringExtra("mode")?.take(64)
        val requestedId = intent.getStringExtra("cameraId")?.take(24)
        val samples = AtomicInteger()
        val first = AtomicLong()
        val last = AtomicLong()
        val actual = AtomicReference<Mode?>()
        val status = AtomicReference("")
        screen.text = "LensLink device diagnostics\n\nChecking hardware encoder output…"
        capture = Capture(this,{ frame ->
            val now = SystemClock.elapsedRealtime()
            first.compareAndSet(0,now)
            last.set(now)
            actual.set(frame.mode)
            samples.incrementAndGet()
        },status::set).apply { start(front,requestedMode,requestedId) }
        worker.postDelayed({
            val count = samples.get()
            val seconds = (last.get()-first.get())/1000.0
            val actualId = LensState.panel?.camera?.id
            val matched = (requestedMode == null || actual.get()?.id == requestedMode) &&
                (requestedId == null || actualId == requestedId)
            val result = JSONObject().put("status",if (count > 5) {
                    if (matched) "encoded_frames" else "fallback_mode"
                } else "no_encoded_frames")
                .put("test","Local Camera2 to MediaCodec probe. Wi-Fi and Windows were not involved.")
                .put("requestedLens",if (front) "front" else "rear")
                .put("requestedMode",requestedMode ?: JSONObject.NULL)
                .put("cameraId",actualId ?: JSONObject.NULL)
                .put("frames",count).put("fps",if (seconds > 0) (count-1)/seconds else JSONObject.NULL)
                .put("mode",actual.get()?.json() ?: JSONObject.NULL)
                .put("cameraStatus",status.get())
            capture?.close()
            capture = null
            finishReport(result)
        },8500)
    }

    private fun save(name: String, data: Any) {
        val staged = File(folder,"$name.tmp")
        staged.writeText(when (data) { is JSONArray -> data.toString(2); is JSONObject -> data.toString(2); else -> data.toString() })
        check(staged.renameTo(File(folder,name)))
    }

    private fun finishReport(result: JSONObject) {
        save("streaming-test.json",result)
        screen.text = "LensLink device diagnostics\n\n${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}\n\n" +
            result.optString("status").replace('_',' ') + "\n" + result.optJSONObject("mode")?.optString("label").orEmpty()
    }

    override fun onDestroy() {
        worker.removeCallbacksAndMessages(null)
        capture?.close()
        super.onDestroy()
    }
}

