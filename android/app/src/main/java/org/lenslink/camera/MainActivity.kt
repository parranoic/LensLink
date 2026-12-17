package org.lenslink.camera

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.*
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.util.Consumer
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter
import androidx.window.layout.WindowLayoutInfo
import kotlin.math.min

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val handler = Handler(android.os.Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("lenslink", MODE_PRIVATE) }
    private lateinit var preview: TextureView
    private lateinit var overlay: View
    private var pairingDialog: AlertDialog? = null
    private var presentedPairing: PairRequest? = null
    private var seenBlack = 0
    private var transformKey = ""
    private val producerTransform = FloatArray(16)
    private var producerSwapsAxes: Boolean? = null
    private var producerReady = false
    private lateinit var proPanel: AndroidProPanel
    private var showingPro = false
    private var tracker: WindowInfoTrackerCallbackAdapter? = null
    private val windowListener = Consumer<WindowLayoutInfo> { info ->
        val hinge = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
            it.isSeparating || it.state == FoldingFeature.State.HALF_OPENED
        }
        findViewById<AdaptiveCameraLayout>(R.id.body).fold(hinge)
    }
    private val refresh = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 180)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        overlay = findViewById(R.id.blackOverlay)
        proPanel = AndroidProPanel(findViewById(R.id.proControls))
        configureInsets()
        showingPro = prefs.getBoolean("showPro",false)
        setPro(showingPro)
        preview.surfaceTextureListener = this
        findViewById<Button>(R.id.stream).setOnClickListener {
            if (LensState.service != null) stopService(Intent(this, LensService::class.java))
            else requestStart()
        }
        findViewById<Button>(R.id.switchCamera).setOnClickListener { LensState.service?.switchCamera() }
        findViewById<Button>(R.id.blackScreen).setOnClickListener { black(true) }
        findViewById<Button>(R.id.settings).setOnClickListener { settings() }
        findViewById<Button>(R.id.pro).setOnClickListener { setPro(!showingPro) }
        preview.setOnTouchListener { _, event ->
            if (!showingPro || !LensState.previewReady || LensState.panel?.camera?.tapFocus != true) false
            else {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    preview.performClick()
                    focusPreview(event.x,event.y)
                }
                true
            }
        }
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true
            override fun onDoubleTap(event: MotionEvent): Boolean { black(false); return true }
        })
        overlay.setOnTouchListener { _, event -> gestures.onTouchEvent(event); true }
        seenBlack = LensState.blackSignal
        if (savedInstanceState?.getBoolean("black") == true && LensState.service != null) black(true)
    }

    private fun setPro(enabled: Boolean) {
        showingPro = enabled
        prefs.edit().putBoolean("showPro",enabled).apply()
        findViewById<View>(R.id.proControls).visibility = if (enabled) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.pro).text = if (enabled) "Simple" else "Pro"
        if (enabled) proPanel.bind(LensState.panel)
    }

    private fun configureInsets() {
        if (Build.VERSION.SDK_INT < 30) return
        window.setDecorFitsSystemWindows(false)
        val body = findViewById<View>(R.id.content)
        val l = body.paddingLeft; val t = body.paddingTop
        val r = body.paddingRight; val b = body.paddingBottom
        body.setOnApplyWindowInsetsListener { view, source ->
            val safe = source.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            var left = safe.left
            var right = safe.right
            if (Build.VERSION.SDK_INT >= 31) {
                left = maxOf(left,(source.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0)/3)
                right = maxOf(right,(source.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0)/3)
            }
            view.setPadding(l+left,t+safe.top,r+right,b+safe.bottom)
            source
        }
    }

    private fun requestStart() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotification", false) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("askedNotification", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        } else startForegroundService(Intent(this, LensService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 2 || code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestStart()
        else if (code == 1) AlertDialog.Builder(this).setTitle("Camera permission required")
            .setMessage("Allow camera access to start LensLink. If Android stopped asking, open LensLink’s permissions in Settings.")
            .setPositiveButton("OK", null).show()
    }

    private fun updateUi() {
        val running = LensState.service != null
        val linked = LensState.computer.isNotEmpty()
        val state = findViewById<TextView>(R.id.status)
        val status = when {
            !running -> "Camera stopped"
            linked -> "Connected to ${LensState.computer}"
            LensState.linkError.isNotEmpty() -> LensState.linkError
            LensState.ip.isEmpty() -> "Waiting for Wi-Fi"
            else -> "Ready to connect"
        }
        if (state.text.toString() != status) state.text = status
        val statusColor = getColor(when {
            linked -> R.color.live
            running && LensState.linkError.isNotEmpty() -> R.color.issue
            else -> R.color.foreground
        })
        if (state.currentTextColor != statusColor) state.setTextColor(statusColor)
        val badge = findViewById<TextView>(R.id.previewBadge)
        badge.visibility = if (running && LensState.previewReady) View.VISIBLE else View.GONE
        val badgeText = if (linked) "●  Live" else "Local preview"
        if (badge.text.toString() != badgeText) badge.text = badgeText
        if (badge.currentTextColor != statusColor) badge.setTextColor(statusColor)
        val address = findViewById<TextView>(R.id.address)
        val health = if (showingPro && running && LensState.telemetry.isNotEmpty())
            runCatching { org.json.JSONObject(LensState.telemetry) }.getOrNull() else null
        val battery = health?.optInt("battery",-1) ?: -1
        val detail = if (!running) "Connect your PC and phone to the same Wi-Fi." else
            listOf(LensState.ip, LensState.capture, if (battery >= 0) "$battery% battery" else "")
            .filter { running && it.isNotBlank() }.joinToString("  ·  ")
        if (address.text.toString() != detail) address.text = detail
        val hint = findViewById<TextView>(R.id.previewHint)
        val previewMessage = if (!running) "Camera is off" else if (LensState.panel?.pending != null) "Configuring camera…"
            else "Local preview unavailable for this camera session"
        if (hint.text.toString() != previewMessage) hint.text = previewMessage
        hint.visibility = if (running && LensState.previewReady) View.GONE else View.VISIBLE
        if (showingPro) proPanel.bind(LensState.panel)
        val stream = findViewById<Button>(R.id.stream)
        val command = if (running) "Stop streaming" else "Start streaming"
        if (stream.text.toString() != command) stream.text = command
        findViewById<Button>(R.id.switchCamera).isEnabled = running
        findViewById<Button>(R.id.blackScreen).isEnabled = running
        if (!running && overlay.visibility == View.VISIBLE) black(false)
        if (seenBlack != LensState.blackSignal) {
            seenBlack = LensState.blackSignal
            if (running) black(overlay.visibility != View.VISIBLE)
        }
        val request = LensState.pairing
        if (request !== presentedPairing) {
            pairingDialog?.dismiss()
            presentedPairing = request
            if (request != null) {
                if (overlay.visibility == View.VISIBLE) black(false)
                pairingDialog = AlertDialog.Builder(this)
                    .setTitle("Pair with ${request.name}?")
                    .setMessage("Enter ${request.code.chunked(4).joinToString(" ")} on the computer, then allow this connection.")
                    .setPositiveButton("Allow") { _, _ -> request.finish(true) }
                    .setNegativeButton("Decline") { _, _ -> request.finish(false) }
                    .setOnCancelListener { request.finish(false) }
                    .show()
            }
        }
        orientation()
        transformPreview()
    }

    private fun black(enabled: Boolean) {
        overlay.visibility = if (enabled) View.VISIBLE else View.GONE
        findViewById<View>(R.id.content).importantForAccessibility = if (enabled)
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (enabled) controller.hide(WindowInsets.Type.systemBars()) else controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (enabled)
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                else 0
        }
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun settings() {
        val keys = arrayOf("rememberCamera", "reconnect", "autoBlack")
        val enabled = BooleanArray(keys.size) { prefs.getBoolean(keys[it], it < 2) }
        AlertDialog.Builder(this).setTitle("Settings")
            .setMultiChoiceItems(arrayOf("Remember last camera", "Automatically reconnect", "Black screen on connection"),
                enabled) { _, i, selected -> prefs.edit().putBoolean(keys[i], selected).apply() }
            .setNeutralButton("Paired computers") { _, _ -> paired() }
            .setNegativeButton("Updates") { _, _ -> showUpdates() }
            .setPositiveButton("Done", null).show()
    }

    private fun showUpdates() {
        val installedName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val installed = ReleaseVersion.parse(installedName)
        val dialog = AlertDialog.Builder(this).setTitle("LensLink updates")
            .setMessage("Android version $installedName. Checking GitHub…")
            .setNeutralButton("GitHub releases") { _, _ -> openReleaseLink(ReleaseUpdates.releasesPage) }
            .setNegativeButton("Close", null)
            .setPositiveButton("Download APK", null).show()
        val download = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        download.isEnabled = false
        Thread({
            val release = try { ReleaseUpdates.check() }
            catch (_: java.io.IOException) { null }
            catch (_: org.json.JSONException) { null }
            handler.post {
                if (!dialog.isShowing || isFinishing || isDestroyed) return@post
                if (release == null) {
                    dialog.setMessage("Could not check GitHub. Try again or open the releases page.")
                    return@post
                }
                dialog.setMessage(when {
                    installed == null -> "Latest GitHub release is ${release.version}."
                    release.version > installed -> "Update available. You have $installed. GitHub has ${release.version}."
                    release.version == installed -> "LensLink is up to date at $installed."
                    else -> "Your build $installed is newer than GitHub release ${release.version}."
                })
                if (release.apk != null && (installed == null || release.version >= installed)) {
                    download.isEnabled = true
                    download.setOnClickListener { openReleaseLink(release.apk) }
                }
            }
        }, "LensLink update check").start()
    }

    private fun openReleaseLink(address: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)))
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Open github.com/parranoic/LensLink/releases in a browser.",
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun paired() {
        val peers = prefs.all.filterKeys { it.startsWith("peer:") }.entries.sortedBy { it.value.toString() }
        val builder = AlertDialog.Builder(this).setTitle("Paired computers").setPositiveButton("Done", null)
        if (peers.isEmpty()) builder.setMessage("No paired computers")
        else builder.setItems(peers.map { it.value.toString() }.toTypedArray()) { _, i ->
            val peer = peers[i]
            AlertDialog.Builder(this).setTitle("Revoke ${peer.value}?").setMessage("This computer will need to pair again.")
                .setNegativeButton("Cancel", null).setPositiveButton("Revoke") { _, _ ->
                    val service = LensState.service
                    if (service != null) service.revoke(peer.key) else prefs.edit().remove(peer.key).apply()
                }.show()
        }
        builder.show()
    }

    private fun orientation() {
        @Suppress("DEPRECATION")
        val degrees = windowManager.defaultDisplay.rotation * 90
        if (LensState.displayRotation == degrees) return
        LensState.displayRotation = degrees
        LensState.service?.orient(degrees)
    }

    private fun transformPreview() {
        val size = LensState.previewSize ?: return
        val w = preview.width.toFloat()
        val h = preview.height.toFloat()
        if (w <= 0 || h <= 0) return
        val sensor = LensState.sensorOrientation
        val sensorSwapsAxes = sensor % 180 == 90
        val swaps = producerSwapsAxes ?: sensorSwapsAxes
        val sourceW = if (swaps) size.height else size.width
        val sourceH = if (swaps) size.width else size.height
        // Camera2 applies a sensor transform to TextureView buffers. Some
        // producers leave the axes in sensor order, so inspect the actual buffer.
        val sensorCorrection = if (sensorSwapsAxes && !swaps) sensor else 0
        val angle = sensorCorrection - LensState.displayRotation
        val key = "$sourceW/$sourceH/$w/$h/$angle"
        if (transformKey == key) return
        transformKey = key
        val rotated = kotlin.math.abs(angle) % 180 == 90
        val orientedW = (if (rotated) sourceH else sourceW).toFloat()
        val orientedH = (if (rotated) sourceW else sourceH).toFloat()
        val scale = min(w / orientedW, h / orientedH)
        // TextureView initially stretches the buffer to the view. Undo that
        // stretch before rotating, then fit the rotated image uniformly.
        val transform = Matrix().apply {
            setTranslate(-w / 2, -h / 2)
            postScale(sourceW / w, sourceH / h)
            postRotate(angle.toFloat())
            postScale(scale, scale)
            postTranslate(w / 2, h / 2)
        }
        preview.setTransform(transform)
    }

    override fun onResume() { super.onResume(); handler.post(refresh); orientation() }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    override fun onStart() {
        super.onStart()
        tracker = WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this)).also {
            it.addWindowLayoutInfoListener(this,java.util.concurrent.Executor { runOnUiThread(it) },windowListener)
        }
    }
    override fun onStop() {
        tracker?.removeWindowLayoutInfoListener(windowListener)
        tracker = null
        super.onStop()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (overlay.visibility == View.VISIBLE) {
            black(false)
        } else {
            stopService(Intent(this, LensService::class.java))
            finish()
        }
    }

    override fun onDestroy() {
        if (isFinishing && !isChangingConfigurations) stopService(Intent(this, LensService::class.java))
        super.onDestroy()
    }
    override fun onSaveInstanceState(state: Bundle) {
        state.putBoolean("black",overlay.visibility == View.VISIBLE)
        super.onSaveInstanceState(state)
    }
    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        orientation()
        transformKey = ""
        preview.post { transformPreview() }
    }

    private fun focusPreview(x: Float,y: Float) {
        if (!producerReady) return
        val transform = Matrix()
        if (!preview.getTransform(null).invert(transform)) return
        val point = floatArrayOf(x,y)
        transform.mapPoints(point)
        val u = point[0] / preview.width
        val v = 1f - point[1] / preview.height
        if (u !in 0f..1f || v !in 0f..1f) return
        val sx = producerTransform[0]*u + producerTransform[4]*v + producerTransform[12]
        val sy = producerTransform[1]*u + producerTransform[5]*v + producerTransform[13]
        proPanel.focus(sx.toDouble().coerceIn(0.0,1.0),sy.toDouble().coerceIn(0.0,1.0))
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        producerSwapsAxes = null
        producerReady = false
        LensState.texture = surface
        LensState.service?.attach(surface)
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = transformPreview()
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        surface.getTransformMatrix(producerTransform)
        producerReady = true
        val swaps = kotlin.math.abs(producerTransform[1]) > kotlin.math.abs(producerTransform[0])
        if (swaps != producerSwapsAxes) {
            producerSwapsAxes = swaps
            transformPreview()
        }
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (LensState.texture === surface) {
            LensState.texture = null
            LensState.service?.attach(null)
        }
        return true
    }
}
