package org.lenslink.camera

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import kotlin.math.abs

internal data class AccessUnit(val mode: Mode, val rotation: Int, val key: Boolean, val time: Long, val bytes: ByteArray)

internal class Capture(context: Context, private val emit: (AccessUnit) -> Unit, private val report: (String) -> Unit) {
    private val app = context.applicationContext
    private val capabilities = CameraCapabilitiesManager(app)
    private val cameras = capabilities.manager
    private val preferences = app.getSharedPreferences("lenslink_camera_v2", Context.MODE_PRIVATE)
    private val controls = CameraControls()
    private val thread = HandlerThread("LensLink camera").apply { start() }
    private val worker = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var texture: SurfaceTexture? = null
    private var mode: Mode? = null
    private var previewSize: Size? = null
    private var profiles = emptyList<CameraProfile>()
    private var selected: CameraProfile? = null
    private var requestedLens: String? = null
    private var requestedMode: String? = null
    private var fields = emptyMap<String, Field>()
    private var settings = emptyMap<String, Double>()
    private val perLens = mutableMapOf<String, Working>()
    private var previous: Working? = null
    private var changeReply: ((String?) -> Unit)? = null
    private var pendingLabel: String? = null
    private var notice = ""
    private var legacyPeer = false
    private var focusOverride = false
    private var focusRelease = 0L
    private var lastTelemetry = 0L
    private var lastAdapt = 0L
    private var generation = 0
    private var sessionGeneration = 0
    private var front = false
    private var closed = false
    private var wanted = false
    private var configuration = ByteArray(0)
    private var nalLength = 4
    private var frameRotation = 0
    private var displayRotation = 0
    private var deviceRotation: Int? = null
    private var bitrate = 0
    private var nominalBitrate = 0
    private var lastKey = 0L
    private var startedAt = 0L
    private var lastFrameAt = 0L
    private var fallbackIndex = 0
    private var withoutPreview = false

    private data class Working(val camera: String, val mode: String, val values: Map<String, Double>)

    fun start(useFront: Boolean, preferredMode: String? = null, preferredLens: String? = null) = worker.post {
        if (closed) return@post
        if (!wanted || front != useFront) {
            if (pendingLabel != null) return@post
            if (profiles.isEmpty()) profiles = runCatching { capabilities.profiles() }.getOrDefault(emptyList())
            val remembered = preferences.getString("lastLens", null)
            val desired = if (!wanted) profiles.firstOrNull { it.id == remembered && it.front == useFront } else null
            val profile = profiles.firstOrNull { it.id == preferredLens && it.choices.isNotEmpty() }
                ?: desired ?: profiles.firstOrNull { it.front == useFront && it.choices.isNotEmpty() }
                ?: profiles.firstOrNull { it.choices.isNotEmpty() }
            if (profile == null) { report("No usable hardware H.264 camera"); return@post }
            val saved = perLens[profile.id]
            val nextMode = preferredMode ?: saved?.mode ?: preferences.getString("mode:${profile.id}", null)
            front = useFront
            wanted = true
            restart(profile, nextMode, saved?.values ?: emptyMap(), null)
        }
    }

    fun attach(value: SurfaceTexture?) = worker.post {
        if (closed || texture === value) return@post
        texture = value
        LensState.previewReady = false
        withoutPreview = false
        configure()
    }

    fun orientDisplay(degrees: Int) = worker.post {
        displayRotation = degrees
        updateRotation()
    }

    fun orientDevice(degrees: Int) = worker.post {
        deviceRotation = degrees
        updateRotation()
    }

    fun keyframe() = worker.post { requestKey() }

    fun congested() = worker.post {
        if (settings["adaptive"] == 1.0 && bitrate > nominalBitrate / 3) {
            setBitrate((bitrate * 3 / 4).coerceAtLeast(nominalBitrate / 3))
            publishPanel("Adaptive quality reduced encoder bitrate to ${bitrate / 1000} kb/s")
        }
        requestKey()
    }

    fun stable() = worker.post {
        if (settings["adaptive"] == 1.0 && bitrate in 1 until nominalBitrate)
            setBitrate((bitrate + nominalBitrate / 8).coerceAtMost(nominalBitrate))
    }

    private fun setBitrate(value: Int) {
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, value) })
            bitrate = value
        } catch (_: IllegalStateException) {}
    }

    private fun requestKey() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKey < 220) return
        lastKey = now
        try {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: IllegalStateException) {}
    }

    private fun updateRotation() {
        val info = selected?.info ?: return
        val sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val sign = if (info.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) 1 else -1
        val rotation = ((sensor + sign * (deviceRotation ?: displayRotation) + 360) % 360) / 90
        if (rotation != frameRotation) android.util.Log.d("LensLink", "Outgoing orientation: ${rotation * 90}° clockwise")
        frameRotation = rotation
        LensState.sensorOrientation = sensor
    }

    private fun compatible(profile: CameraProfile, values: Map<String, Double>) = profile.choices.filter { choice ->
        val selected = choice.mode
        (!(legacyPeer || values["stabilization"] == 2.0) ||
            selected.width <= 1920 && selected.height <= 1080 && selected.rate <= 30) &&
            (values["exposure"] != 1.0 || (values["shutter"] ?: 0.0) <= 1_000_000.0 / selected.rate)
    }

    private fun choices(profile: CameraProfile): List<EncoderChoice> {
        val available = compatible(profile, settings)
        val match = available.filter { it.mode.id == requestedMode }
        val requested = match.firstOrNull()?.mode
        val fallback = available.filter { choice ->
            val candidate = choice.mode
            candidate.id != requestedMode &&
                candidate.width <= minOf(requested?.width ?: 1920,1920) &&
                candidate.height <= minOf(requested?.height ?: 1080,1080) &&
                candidate.rate <= minOf(requested?.rate ?: 30,30)
        }
        return match + fallback
    }

    private fun captureValues() = mode?.let { active -> selected?.let { Working(it.id, active.id, settings.toMap()) } }

    private fun restart(profile: CameraProfile, nextMode: String?, values: Map<String, Double>, reply: ((String?) -> Unit)?) {
        previous = captureValues()?.takeIf { lastFrameAt > 0 }
        previous?.let { perLens[it.camera] = it }
        requestedLens = profile.id
        requestedMode = nextMode
        settings = values.toMap()
        notice = ""
        changeReply = reply
        pendingLabel = nextMode?.let { profile.choicesByMode[it]?.firstOrNull()?.mode?.label } ?: profile.label
        fallbackIndex = 0
        withoutPreview = false
        open()
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        release()
        if (closed || !wanted) return
        val current = generation
        try {
            val profile = profiles.firstOrNull { it.id == requestedLens } ?: error("No camera is available")
            val id = profile.id
            val info = profile.info
            selected = profile
            front = profile.front
            LensState.front = profile.front
            controls.result = null
            controls.metering = null
            focusOverride = false
            updateRotation()
            val choices = choices(profile)
            val choice = choices.getOrNull(fallbackIndex) ?: error("No stable hardware H.264 camera mode")
            val active = choice.mode
            val size = Size(active.width,active.height)
            val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            previewSize = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
                .filter { it.width <= 1280 && it.height <= 960 }
                .minByOrNull { abs(it.width.toDouble() / it.height - size.width.toDouble() / size.height) * 10000 +
                    abs(it.width - minOf(size.width, 1280)) } ?: size
            LensState.previewSize = previewSize
            mode = active
            fields = profile.fields(active).associateBy { it.id }
            settings = fields.mapValues { (id, field) -> settings[id]?.takeIf(field::valid) ?: field.initial }
            publishPanel()
            val caps = choice.encoder.getCapabilitiesForType(AVC)
            nominalBitrate = requireNotNull(caps.videoCapabilities).bitrateRange.clamp(
                (10_000_000L * active.width * active.height * active.rate / (1920L * 1080 * 30))
                    .coerceIn(800_000L,42_000_000L).toInt())
            bitrate = nominalBitrate
            val format = MediaFormat.createVideoFormat(AVC, active.width, active.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_FRAME_RATE, active.rate)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline })
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            val encoder = MediaCodec.createByCodecName(choice.encoder.name)
            codec = encoder
            encoder.setCallback(callback(current, active), worker)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = encoder.createInputSurface()
            encoder.start()
            cameras.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (current != generation) { camera.close(); return }
                    device = camera
                    configure()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (current == generation) retry("Camera interrupted", false)
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (current == generation) retry("Camera unavailable ($error)", false)
                }
            }, worker)
            startedAt = SystemClock.elapsedRealtime()
            lastFrameAt = 0
            monitor(current)
        } catch (failure: Exception) {
            val status = when (failure) {
                is CameraAccessException -> when (failure.reason) {
                    CameraAccessException.CAMERA_DISABLED -> "Android has disabled camera access."
                    CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> "The camera is in use by another app."
                    CameraAccessException.CAMERA_DISCONNECTED -> "The camera became unavailable during a device transition."
                    else -> "Android could not open this camera."
                }
                is SecurityException -> "Unlock the phone and allow camera access."
                else -> "Camera or encoder rejected the mode."
            }
            retry(status,failure !is CameraAccessException && failure !is SecurityException)
        }
    }

    private fun retry(message: String, lowerMode: Boolean) {
        report(message)
        val rollback = previous
        if (pendingLabel != null && rollback != null) {
            val reply = changeReply
            previous = null
            changeReply = null
            pendingLabel = null
            requestedLens = rollback.camera
            requestedMode = rollback.mode
            settings = rollback.values
            fallbackIndex = 0
            withoutPreview = false
            notice = "$message. Restoring the previous working mode."
            reply?.invoke(notice)
        } else {
            val count = selected?.let { choices(it).size } ?: 0
            if (lowerMode && fallbackIndex + 1 < count) fallbackIndex++
            else if (lowerMode && pendingLabel != null && lastFrameAt == 0L && count == 0) {
                changeReply?.invoke(message)
                pendingLabel = null
                changeReply = null
                notice = message
                publishPanel()
                release()
                return
            }
        }
        release()
        val current = generation
        worker.postDelayed({ if (generation == current && wanted && !closed) open() }, 1200)
    }

    private fun monitor(current: Int) {
        worker.postDelayed({
            if (generation != current || closed) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            if (now - maxOf(lastFrameAt, startedAt) > 5500) retry("Camera stalled", true)
            else {
                if (settings["adaptive"] == 1.0 && now - lastAdapt > 30_000) {
                    val health = phoneHealth()
                    if (health.optInt("thermal", -1) >= 3 || health.optInt("battery", 100) in 0..10 &&
                        !health.optBoolean("charging")) adapt(now)
                }
                monitor(current)
            }
        }, 2000)
    }

    private fun configure() {
        val camera = device ?: return
        val target = encoderSurface ?: return
        val current = ++sessionGeneration
        session?.close()
        session = null
        previewSurface?.release()
        val local = if (withoutPreview) null else texture
        val size = previewSize
        previewSurface = if (local != null && size != null) {
            local.setDefaultBufferSize(size.width, size.height)
            Surface(local)
        } else null
        val outputs = listOfNotNull(target, previewSurface)
        try {
            camera.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(value: CameraCaptureSession) {
                    if (current != sessionGeneration) { value.close(); return }
                    session = value
                    try {
                        applyRepeating(settings)
                        LensState.previewReady = outputs.size > 1
                        requestKey()
                    } catch (_: Exception) { recoverConfiguration(outputs.size) }
                }
                override fun onConfigureFailed(value: CameraCaptureSession) {
                    value.close()
                    if (current == sessionGeneration) recoverConfiguration(outputs.size)
                }
            }, worker)
        } catch (_: Exception) { recoverConfiguration(outputs.size) }
    }

    private fun recoverConfiguration(outputs: Int) {
        if (outputs > 1) {
            withoutPreview = true
            LensState.previewReady = false
            configure()
        } else retry("Capture mode rejected", true)
    }

    private val cameraResults = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (session !== this@Capture.session) return
            controls.result = result
            val now = SystemClock.elapsedRealtime()
            if (focusOverride && focusRelease == 0L && settings["focusLock"] != 1.0 && settings["focus"] != 1.0) {
                val af = result.get(CaptureResult.CONTROL_AF_STATE)
                if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    val generationAtFocus = sessionGeneration
                    focusRelease = now
                    worker.postDelayed({
                        if (generationAtFocus == sessionGeneration && focusOverride && settings["focusLock"] != 1.0 &&
                            settings["focus"] != 1.0) {
                            focusOverride = false
                            focusRelease = 0
                            controls.metering = null
                            runCatching { applyRepeating(settings) }
                        }
                    }, 1100)
                }
            }
            if (now - lastTelemetry < 1000) return
            lastTelemetry = now
            val measured = phoneHealth().put("kind","telemetry").put("epoch",generation).put("bitrate",bitrate)
                .put("iso",result.get(CaptureResult.SENSOR_SENSITIVITY) ?: JSONObject.NULL)
                .put("shutterUs",result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1000) ?: JSONObject.NULL)
                .put("focusDiopters",result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: JSONObject.NULL)
                .put("focusState",result.get(CaptureResult.CONTROL_AF_STATE) ?: JSONObject.NULL)
                .put("autoExposureState",result.get(CaptureResult.CONTROL_AE_STATE) ?: JSONObject.NULL)
                .put("whiteBalanceState",result.get(CaptureResult.CONTROL_AWB_STATE) ?: JSONObject.NULL)
                .put("requestedFps", mode?.rate ?: JSONObject.NULL).put("rotation",frameRotation)
            LensState.telemetry = measured.toString()
        }
    }

    private fun phoneHealth(): JSONObject {
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL,-1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE,100)?.coerceAtLeast(1) ?: 100
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS,-1)
        val thermal = if (Build.VERSION.SDK_INT >= 29) app.getSystemService(PowerManager::class.java).currentThermalStatus else null
        return JSONObject().put("battery",if (level >= 0) 100 * level / scale else JSONObject.NULL)
            .put("charging",status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("batteryC",battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?.takeUnless { it == Int.MIN_VALUE }?.div(10.0) ?: JSONObject.NULL)
            .put("thermal",thermal ?: JSONObject.NULL)
    }

    private fun request(values: Map<String,Double>, trigger: Int? = null): CaptureRequest {
        val camera = device ?: error("Camera not ready")
        val profile = selected ?: error("Camera not ready")
        val current = mode ?: error("Camera not ready")
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            listOfNotNull(encoderSurface,previewSurface).forEach(::addTarget)
            controls.apply(this,profile,current,values,focusOverride,trigger)
        }.build()
    }

    private fun applyRepeating(values: Map<String,Double>) {
        val target = session ?: error("Camera session is transitioning")
        target.setRepeatingRequest(request(values),cameraResults,worker)
    }

    private fun focus(values: Map<String,Double>, lock: Boolean) {
        val target = session ?: error("Camera session is transitioning")
        target.capture(request(values, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL),cameraResults,worker)
        applyRepeating(values)
        if (lock) target.capture(request(values,CaptureRequest.CONTROL_AF_TRIGGER_START),cameraResults,worker)
    }

    private fun presets(profile: CameraProfile): ArrayList<Preset> = runCatching {
        val rows = JSONArray(preferences.getString("presets:${profile.id}","[]"))
        ArrayList((0 until rows.length()).map { position ->
            val row = rows.getJSONObject(position)
            Preset(row.getString("name"),row.getString("mode"),numericValues(row.getJSONObject("values")))
        })
    }.getOrDefault(ArrayList())

    private fun numericValues(payload: JSONObject): Map<String, Double> =
        payload.keys().asSequence().associateWith { key ->
            (payload.opt(key) as? Number)?.toDouble() ?: error("Invalid numeric value for $key")
        }

    private fun publishPanel(message: String? = null) {
        if (message != null) notice = message
        val camera = selected ?: return
        val active = mode ?: return
        val available = compatible(camera, settings).map(EncoderChoice::mode).distinctBy(Mode::id)
        LensState.panel = CameraPanel(generation,camera,profiles,active,available,fields.values.toList(),settings,
            presets(camera),notice,pendingLabel)
    }

    private fun applyWorkingMode(active: Mode) {
        val profile = selected ?: return
        val oldReply = changeReply
        pendingLabel = null
        previous = null
        changeReply = null
        preferences.edit().putString("lastLens",profile.id).apply {
            if (requestedMode == active.id) putString("mode:${profile.id}",active.id)
        }.apply()
        publishPanel()
        oldReply?.invoke(null)
    }

    fun compatibilityLimit(legacy: Boolean) = worker.post {
        if (legacyPeer == legacy || closed) return@post
        legacyPeer = legacy
        val current = mode
        val profile = selected
        if (legacy && current != null && profile != null && (current.width > 1920 || current.height > 1080 || current.rate > 30)) {
            // The v1 receiver rejects frames outside its documented geometry limits.
            restart(profile,null,settings,null)
            publishPanel("The connected v1 receiver requires a mode at or below 1080p30.")
        } else publishPanel()
    }

    private fun adapt(now: Long) {
        val current = mode ?: return
        val profile = selected ?: return
        if (pendingLabel != null || lastFrameAt == 0L) return
        lastAdapt = now
        val lower = compatible(profile,settings).map(EncoderChoice::mode)
            .filter { it.pixels <= current.pixels && it.rate <= current.rate &&
                (it.pixels < current.pixels || it.rate < current.rate) }
            .maxByOrNull { it.pixels * it.rate } ?: return
        restart(profile,lower.id,settings,null)
        publishPanel("Adaptive quality selected ${lower.label} to reduce heat or battery load.")
    }

    fun command(message: JSONObject, reply: (String?) -> Unit) = worker.post {
        try {
            check(!closed && pendingLabel == null && lastFrameAt > 0) { "Camera is transitioning. Try again when video resumes." }
            check(message.optInt("epoch",-1) == generation) { "The active camera changed. Refresh the controls and try again." }
            val profile = requireNotNull(selected)
            val current = requireNotNull(mode)
            when (message.optString("op")) {
                "mode" -> {
                    val next = compatible(profile,settings).firstOrNull { it.mode.id == message.optString("mode") }?.mode
                        ?: error("This video mode is unavailable with the current settings.")
                    if (next == current) reply(null) else restart(profile,next.id,settings,reply)
                }
                "lens" -> {
                    val next = profiles.firstOrNull { it.id == message.optString("camera") && it.choices.isNotEmpty() }
                        ?: error("This lens cannot be opened by LensLink.")
                    if (next.id == profile.id) reply(null) else {
                        val saved = perLens[next.id]
                        restart(next,saved?.mode,saved?.values ?: emptyMap(),reply)
                    }
                }
                "reset" -> {
                    val target = compatible(profile,emptyMap()).firstOrNull()?.mode ?: error("No default mode is available.")
                    applyConfiguration(profile,target,current,emptyMap(),reply)
                }
                "set" -> {
                    val update = numericValues(message.getJSONObject("values"))
                    check(update.isNotEmpty() && update.size <= fields.size) { "Invalid camera settings." }
                    val values = settings.toMutableMap()
                    update.forEach { (id,value) ->
                        val field = fields[id] ?: error("This camera does not support $id.")
                        check(field.valid(value)) { "${field.label} is outside its supported range." }
                        values[id] = value
                    }
                    update.keys.forEach { id ->
                        val field = fields.getValue(id)
                        check(field.requires == null || values[field.requires] == field.requiresValue) {
                            "${field.label} is unavailable in the selected mode."
                        }
                    }
                    if (values["exposure"] == 1.0 && settings["exposure"] != 1.0)
                        controls.initializeManual(values,fields,update)
                    val oldOverride = focusOverride
                    val oldMetering = controls.metering
                    if ("focus" in update || "zoom" in update) {
                        focusOverride = false
                        focusRelease = 0
                        controls.metering = null
                    }
                    try {
                        if (values["focusLock"] == 1.0 && values["focus"]?.let { it <= 0 } == true)
                            error("Select an autofocus mode before locking focus.")
                        if ("focusLock" in update || values["focus"] == 1.0 && "focus" in update)
                            focus(values,values["focusLock"] == 1.0 || values["focus"] == 1.0)
                        else applyRepeating(values)
                    } catch (failure: Exception) {
                        focusOverride = oldOverride
                        controls.metering = oldMetering
                        runCatching { applyRepeating(settings) }
                        throw failure
                    }
                    settings = values.toMap()
                    if (values["adaptive"] == 0.0 && bitrate < nominalBitrate) setBitrate(nominalBitrate)
                    publishPanel("")
                    reply(null)
                }
                "focus" -> {
                    check(profile.focusTrigger && settings["focus"]?.let { it > 0 } == true) { "Select an autofocus mode first." }
                    if (message.has("x") || message.has("y")) {
                        val x = message.optDouble("x",Double.NaN)
                        val y = message.optDouble("y",Double.NaN)
                        check(x in 0.0..1.0 && y in 0.0..1.0 &&
                            controls.focusPoint(profile,current,settings["zoom"] ?: 1.0,x,y)) { "This focus point is unavailable." }
                    }
                    focusOverride = true
                    focusRelease = 0
                    focus(settings,true)
                    reply(null)
                }
                "preset" -> editPreset(message,profile,current,reply)
                else -> reply("Unsupported camera command.")
            }
        } catch (error: Exception) {
            reply(error.message?.take(160) ?: "The camera rejected the setting.")
        }
    }

    private fun editPreset(command: JSONObject, profile: CameraProfile, mode: Mode, reply: (String?) -> Unit) {
        val rows = presets(profile)
        fun name(key: String) = command.optString(key).trim().also {
            check(it.length in 1..36 && it.none(Char::isISOControl)) { "Use a preset name of 1–36 characters." }
        }
        val name = name("name")
        val index = rows.indexOfFirst { it.name == name }
        val values = settings.filterKeys { it != "torch" && it != "focusLock" && it != "aeLock" && it != "awbLock" }
        when (command.optString("action")) {
            "create" -> { check(index < 0 && rows.size < 24) { "Preset name already in use or the 24-preset limit was reached." }
                rows.add(Preset(name,mode.id,values)) }
            "update" -> { check(index >= 0) { "Preset does not exist." }; rows[index] = Preset(name,mode.id,values) }
            "delete" -> { check(index >= 0) { "Preset does not exist." }; rows.removeAt(index) }
            "rename", "duplicate" -> {
                check(index >= 0) { "Preset does not exist." }
                val next = name("newName")
                check(rows.none { it.name == next }) { "Preset name is already in use." }
                val revised = rows[index].copy(name = next)
                if (command.optString("action") == "rename") rows[index] = revised
                else { check(rows.size < 24) { "The 24-preset limit was reached." }; rows.add(revised) }
            }
            "apply" -> {
                check(index >= 0) { "Preset does not exist." }
                val saved = rows[index]
                val candidate = compatible(profile,saved.values).firstOrNull { it.mode.id == saved.mode }?.mode
                    ?: error("The preset video mode is unavailable on this connection.")
                val schema = profile.fields(candidate).associateBy(Field::id)
                check(saved.values.all { (key,value) -> schema[key]?.valid(value) == true }) {
                    "The preset contains settings this lens no longer supports."
                }
                applyConfiguration(profile,candidate,mode,saved.values,reply)
                return
            }
            else -> error("Unknown preset action.")
        }
        check(preferences.edit().putString("presets:${profile.id}",JSONArray(rows.map(Preset::json)).toString()).commit()) {
            "Could not save camera presets."
        }
        publishPanel()
        reply(null)
    }

    private fun applyConfiguration(profile: CameraProfile, target: Mode, current: Mode, values: Map<String,Double>,
                                   reply: (String?) -> Unit) {
        if (target != current) { restart(profile,target.id,values,reply); return }
        val updated = fields.mapValues { (id,field) -> values[id] ?: field.initial }
        val oldOverride = focusOverride
        val oldMetering = controls.metering
        focusOverride = false
        focusRelease = 0
        controls.metering = null
        try {
            if (updated["focus"] == 1.0) focus(updated,true)
            else applyRepeating(updated)
        } catch (failure: Exception) {
            focusOverride = oldOverride
            controls.metering = oldMetering
            runCatching { applyRepeating(settings) }
            throw failure
        }
        settings = updated
        if (updated["adaptive"] != 1.0 && bitrate < nominalBitrate) setBitrate(nominalBitrate)
        publishPanel("")
        reply(null)
    }

    private fun callback(current: Int, active: Mode) = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (current != generation) return
            configuration = (0..2).mapNotNull { format.getByteBuffer("csd-$it")?.let(::copy) }
                .fold(ByteArray(0)) { all, bytes -> all + normalizeConfig(bytes) }
        }
        override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
            if (current == generation) retry("Encoder interrupted", true)
        }
        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (current != generation) return
            try {
                val buffer = codec.getOutputBuffer(index) ?: return
                if (info.size == 0) return
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val bytes = copy(buffer)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    val config = normalizeConfig(bytes)
                    if (config.isNotEmpty()) configuration = config
                    return
                }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val frame = annexB(bytes)
                if (frame.isEmpty()) return
                if (lastFrameAt == 0L) {
                    report(active.label)
                    applyWorkingMode(active)
                }
                lastFrameAt = SystemClock.elapsedRealtime()
                emit(AccessUnit(active, frameRotation, key, info.presentationTimeUs, if (key) configuration + frame else frame))
            } finally { runCatching { codec.releaseOutputBuffer(index, false) } }
        }
    }

    private fun normalizeConfig(bytes: ByteArray): ByteArray {
        if (bytes.size < 7 || bytes[0] != 1.toByte()) return annexB(bytes)
        return runCatching {
            val reader = ByteBuffer.wrap(bytes)
            reader.position(4)
            nalLength = (reader.get().toInt() and 3) + 1
            val output = java.io.ByteArrayOutputStream()
            fun readNals(count: Int) = repeat(count) {
                val length = reader.short.toInt() and 65535
                val nal = ByteArray(length)
                reader.get(nal)
                output.write(startCode)
                output.write(nal)
            }
            readNals(reader.get().toInt() and 31)
            readNals(reader.get().toInt() and 255)
            output.toByteArray()
        }.getOrDefault(ByteArray(0))
    }

    private fun annexB(bytes: ByteArray): ByteArray {
        if (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || bytes[2] == 0.toByte() && bytes[3] == 1.toByte())) return bytes
        val output = java.io.ByteArrayOutputStream(bytes.size)
        var at = 0
        while (at + nalLength <= bytes.size) {
            var length = 0L
            repeat(nalLength) { length = (length shl 8) or (bytes[at++].toLong() and 255) }
            if (length <= 0 || length > bytes.size - at) break
            output.write(startCode)
            output.write(bytes, at, length.toInt())
            at += length.toInt()
            if (at == bytes.size) return output.toByteArray()
        }
        return if (bytes.isNotEmpty() && (bytes[0].toInt() and 31) in 1..23) startCode + bytes else ByteArray(0)
    }

    private fun copy(buffer: ByteBuffer) = ByteArray(buffer.remaining()).also { buffer.get(it) }

    private fun release() {
        generation++
        sessionGeneration++
        session?.close()
        device?.close()
        session = null
        device = null
        previewSurface?.release()
        encoderSurface?.release()
        previewSurface = null
        encoderSurface = null
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        configuration = ByteArray(0)
        nalLength = 4
    }

    fun close() {
        worker.post {
            closed = true
            wanted = false
            release()
            thread.quitSafely()
        }
    }

    companion object { private val startCode = byteArrayOf(0, 0, 0, 1) }
}
