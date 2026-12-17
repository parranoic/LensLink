package org.lenslink.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest as R
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Range
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal const val AVC = "video/avc"

internal data class Mode(val width: Int, val height: Int, val rate: Int, val minRate: Int = rate) {
    val id get() = "${width}x${height}:$minRate-$rate"
    val label get() = "${width} × $height · " + if (minRate == rate) "$rate fps" else "up to $rate fps"
    val pixels get() = width.toLong() * height
    fun json() = JSONObject().put("id", id).put("label", label).put("width", width).put("height", height)
        .put("fps", rate).put("minFps", minRate)
}

internal data class EncoderChoice(val mode: Mode, val encoder: MediaCodecInfo, val duration: Long) {
    val range get() = Range(mode.minRate, mode.rate)
}

internal data class Option(val value: Double, val label: String) {
    constructor(value: Int, label: String) : this(value.toDouble(), label)
    fun json() = JSONObject().put("value", value).put("label", label)
}

internal data class Field(
    val id: String, val group: String, val label: String, val initial: Double,
    val options: List<Option> = emptyList(),
    val min: Double = 0.0, val max: Double = 0.0, val step: Double = 0.0,
    val style: String = "", val requires: String? = null, val requiresValue: Double = 0.0
) {
    fun json() = JSONObject().put("id", id).put("group", group).put("label", label).put("initial", initial)
        .put("options", JSONArray(options.map(Option::json))).put("min", min).put("max", max).put("step", step)
        .put("style", style).put("requires", requires ?: JSONObject.NULL).put("requiresValue", requiresValue)

    fun valid(value: Double): Boolean = value.isFinite() && if (options.isNotEmpty())
        options.any { it.value == value }
    else value >= min - 1e-6 && value <= max + 1e-6 &&
        (step <= 0 || abs((value - min) / step - ((value - min) / step).roundToInt()) < 1e-3)

    fun clamp(value: Double): Double {
        val clamped = value.coerceIn(min, max)
        return if (step > 0) (min + ((clamped - min) / step).roundToInt() * step).coerceIn(min, max) else clamped
    }
}

internal data class CameraProfile(
    val id: String, val info: C, val label: String, val opticalRatio: Double?, val choices: List<EncoderChoice>
) {
    val facing = info.get(C.LENS_FACING)
    val front get() = facing == C.LENS_FACING_FRONT
    fun supports(key: R.Key<*>) = info.availableCaptureRequestKeys?.contains(key) == true
    val choicesByMode get() = choices.groupBy { it.mode.id }
    val tapFocus get() = supports(R.CONTROL_AF_REGIONS) && supports(R.CONTROL_AF_TRIGGER) &&
        (info.get(C.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 &&
        info.get(C.CONTROL_AF_AVAILABLE_MODES)?.contains(R.CONTROL_AF_MODE_AUTO) == true
    val focusTrigger get() = supports(R.CONTROL_AF_TRIGGER) &&
        info.get(C.CONTROL_AF_AVAILABLE_MODES)?.contains(R.CONTROL_AF_MODE_AUTO) == true

    fun lensJson() = JSONObject().put("id", id).put("label", label).put("front", front)
        .put("ratio", opticalRatio ?: JSONObject.NULL)

    fun fields(mode: Mode): List<Field> = buildList {
        fun options(id: String, group: String, label: String, initial: Int, entries: List<Option>) {
            if (entries.isNotEmpty()) add(Field(id, group, label,
                entries.firstOrNull { it.value.toInt() == initial }?.value ?: entries.first().value, options = entries))
        }
        fun toggle(id: String, group: String, label: String, initial: Int = 0) =
            options(id, group, label, initial, listOf(Option(0, "Off"), Option(1, "On")))
        fun picks(values: IntArray?, names: Map<Int, String>) = (values ?: intArrayOf()).distinct().map { Option(it, names[it] ?: "Mode $it") }
        val sensorNs = if (supports(R.SENSOR_EXPOSURE_TIME)) info.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE) else null
        val iso = if (supports(R.SENSOR_SENSITIVITY)) info.get(C.SENSOR_INFO_SENSITIVITY_RANGE) else null
        val shutterLimit = minOf(sensorNs?.upper ?: 0L, 1_000_000_000L / mode.rate)
        val manual = info.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true &&
            supports(R.CONTROL_AE_MODE) && supports(R.SENSOR_FRAME_DURATION) && iso != null && sensorNs != null &&
            shutterLimit >= sensorNs.lower
        if (manual) {
            options("exposure", "Exposure", "Exposure mode", 0, listOf(Option(0,"Auto"), Option(1,"Manual")))
            add(Field("iso", "Exposure", "ISO", iso!!.lower.toDouble(), min = iso.lower.toDouble(),
                max = iso.upper.toDouble(), step = 1.0, style = "iso", requires = "exposure", requiresValue = 1.0))
            val lowerUs = (sensorNs!!.lower + 999) / 1000
            val upperUs = shutterLimit / 1000
            add(Field("shutter", "Exposure", "Shutter speed", (upperUs / 2).coerceAtLeast(lowerUs).toDouble(),
                min = lowerUs.toDouble(), max = max(lowerUs, upperUs).toDouble(), step = 1.0,
                style = "shutter", requires = "exposure", requiresValue = 1.0))
        }
        val ev = info.get(C.CONTROL_AE_COMPENSATION_RANGE)
        val evStep = info.get(C.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: 0.0
        if (supports(R.CONTROL_AE_EXPOSURE_COMPENSATION) && ev != null && ev.lower < ev.upper && evStep > 0)
            add(Field("ev", "Exposure", "Exposure compensation", 0.0, min = ev.lower * evStep, max = ev.upper * evStep,
                step = evStep, style = "ev", requires = if (manual) "exposure" else null))
        if (supports(R.CONTROL_AE_LOCK) && info.get(C.CONTROL_AE_LOCK_AVAILABLE) == true)
            add(Field("aeLock","Exposure","Exposure lock",0.0, listOf(Option(0,"Off"),Option(1,"On")),
                requires = if (manual) "exposure" else null))

        if (supports(R.CONTROL_AWB_MODE)) {
            val modes = info.get(C.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            val temperatures = if (Build.VERSION.SDK_INT >= 36 &&
                R.CONTROL_AWB_MODE_OFF in modes &&
                supports(R.COLOR_CORRECTION_MODE) && supports(R.COLOR_CORRECTION_COLOR_TEMPERATURE) &&
                info.get(C.COLOR_CORRECTION_AVAILABLE_MODES)?.contains(R.COLOR_CORRECTION_MODE_CCT) == true
            ) info.get(C.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE)?.takeIf { it.lower < it.upper } else null
            options("wb", "White balance", "White balance", R.CONTROL_AWB_MODE_AUTO,
                picks(modes.filter { it != R.CONTROL_AWB_MODE_OFF || temperatures != null }.toIntArray(),
                    mapOf(0 to "Manual Kelvin", 1 to "Auto", 2 to "Incandescent", 3 to "Fluorescent",
                        4 to "Warm fluorescent", 5 to "Daylight", 6 to "Cloudy", 7 to "Twilight", 8 to "Shade")))
            if (temperatures != null) {
                add(Field("wbKelvin", "White balance", "Color temperature", temperatures.clamp(5500).toDouble(),
                    min = temperatures.lower.toDouble(), max = temperatures.upper.toDouble(), step = 1.0,
                    style = "kelvin", requires = "wb", requiresValue = R.CONTROL_AWB_MODE_OFF.toDouble()))
            }
        }
        if (supports(R.CONTROL_AWB_LOCK) && info.get(C.CONTROL_AWB_LOCK_AVAILABLE) == true)
            add(Field("awbLock","White balance","White balance lock",0.0,listOf(Option(0,"Off"),Option(1,"On")),
                requires = "wb", requiresValue = R.CONTROL_AWB_MODE_AUTO.toDouble()))

        val af = (info.get(C.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()).toSet()
        val focusMax = info.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val manualFocus = R.CONTROL_AF_MODE_OFF in af && supports(R.LENS_FOCUS_DISTANCE) && focusMax > 0f
        if (supports(R.CONTROL_AF_MODE)) {
            val modes = buildList {
                if (R.CONTROL_AF_MODE_CONTINUOUS_VIDEO in af) add(Option(3,"Continuous video"))
                if (focusTrigger) add(Option(1,"Single autofocus"))
                if (manualFocus) { add(Option(0,"Manual")); add(Option(-1,"Infinity")) }
            }
            options("focus","Focus","Focus mode",3,modes)
            if (manualFocus) add(Field("distance","Focus","Focus distance",0.0,
                min=0.0,max=focusMax.toDouble(),style="distance",requires="focus"))
            if (focusTrigger) toggle("focusLock","Focus","Focus lock")
        }

        val zoom = if (Build.VERSION.SDK_INT >= 30 && supports(R.CONTROL_ZOOM_RATIO)) info.get(C.CONTROL_ZOOM_RATIO_RANGE) else null
        val zoomMax = zoom?.upper ?: if (supports(R.SCALER_CROP_REGION)) info.get(C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f else 1f
        if (zoomMax > (zoom?.lower ?: 1f)) add(Field("zoom", "Lens", if (zoom != null) "Camera zoom ratio" else "Digital zoom", 1.0,
            min = (zoom?.lower ?: 1f).toDouble(), max = zoomMax.toDouble(), style = "zoom"))

        val optical = supports(R.LENS_OPTICAL_STABILIZATION_MODE) &&
            info.get(C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(R.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val electronic = supports(R.CONTROL_VIDEO_STABILIZATION_MODE) &&
            info.get(C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(R.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
        if (optical || electronic) options("stabilization","Lens","Stabilization",-1, buildList {
            add(Option(-1,"Auto")); add(Option(0,"Off"))
            if (optical) add(Option(1,"Optical"))
            if (electronic && mode.width <= 1920 && mode.height <= 1080 && mode.rate <= 30) add(Option(2,"Electronic"))
        })
        if (info.get(C.FLASH_INFO_AVAILABLE) == true && supports(R.FLASH_MODE)) {
            toggle("torch","Lighting","Torch")
            if (Build.VERSION.SDK_INT >= 35 && supports(R.FLASH_STRENGTH_LEVEL)) {
                val strength = info.get(C.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                if (strength > 1) add(Field("torchLevel","Lighting","Torch intensity",
                    (info.get(C.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: 1).toDouble(),
                    min=1.0,max=strength.toDouble(),step=1.0,requires="torch",requiresValue=1.0))
            }
        }
        val processing = mapOf(0 to "Off", 1 to "Fast", 2 to "High quality", 3 to "Minimal", 4 to "ZSL")
        if (supports(R.CONTROL_AE_ANTIBANDING_MODE)) options("antibanding","Processing","Anti-flicker",3,
            picks(info.get(C.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES), mapOf(0 to "Off", 1 to "50 Hz", 2 to "60 Hz", 3 to "Auto")))
        if (supports(R.NOISE_REDUCTION_MODE)) options("noise","Processing","Noise reduction",-1,
            listOf(Option(-1,"Camera default")) + picks(info.get(C.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES), processing))
        if (supports(R.EDGE_MODE)) options("edge","Processing","Edge enhancement",-1,
            listOf(Option(-1,"Camera default")) + picks(info.get(C.EDGE_AVAILABLE_EDGE_MODES), processing - 3 + (3 to "ZSL")))
        if (supports(R.TONEMAP_MODE) && supports(R.TONEMAP_PRESET_CURVE) &&
            info.get(C.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.contains(R.TONEMAP_MODE_PRESET_CURVE) == true)
            options("tone","Processing","Tonemapping",-1,listOf(Option(-1,"Camera default"), Option(0,"sRGB"),Option(1,"Rec. 709")))
        toggle("adaptive","Video","Adaptive quality")
    }

    fun diagnostics() = lensJson().apply {
        put("hardwareLevel", info.get(C.INFO_SUPPORTED_HARDWARE_LEVEL))
        put("facing", facing)
        put("sensorOrientation", info.get(C.SENSOR_ORIENTATION))
        put("sensorPixels", info.get(C.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.toString())
        put("sensorMillimeters", info.get(C.SENSOR_INFO_PHYSICAL_SIZE)?.toString())
        put("focalLengthsMm", JSONArray((info.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: floatArrayOf()).toList()))
        put("physicalCameraIds", if (Build.VERSION.SDK_INT >= 28) JSONArray(info.physicalCameraIds.sorted()) else JSONArray())
        put("platformFpsRanges", JSONArray(info.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.toString() }))
        put("manualColorCorrectionKeys", supports(R.COLOR_CORRECTION_GAINS) && supports(R.COLOR_CORRECTION_TRANSFORM))
        put("requestKeys", JSONArray(info.availableCaptureRequestKeys.orEmpty().map { it.name }))
        put("videoModes", JSONArray(choices.distinctBy { it.mode.id }.map { it.mode.json().put("minFrameDurationNs", it.duration) }))
        choices.firstOrNull()?.let { put("fieldsAtDefaultMode", JSONArray(fields(it.mode).map(Field::json))) }
    }
}

internal class CameraCapabilitiesManager(context: Context) {
    val manager = context.getSystemService(CameraManager::class.java)
    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { encoder ->
            encoder.isEncoder && encoder.supportedTypes.any { it.equals(AVC, true) } &&
                if (Build.VERSION.SDK_INT >= 29) encoder.isHardwareAccelerated
                else !encoder.name.startsWith("OMX.google.", true) && !encoder.name.startsWith("c2.android.", true)
        }
    }

    private fun equivalent(info: C): Double? {
        val focal = info.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val size = info.get(C.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return (focal / size.width).toDouble().takeIf { it.isFinite() && it > 0 }
    }

    fun profiles(): List<CameraProfile> {
        val infos = manager.cameraIdList.mapNotNull { id ->
            runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
        }
        val rear = infos.firstOrNull { it.second.get(C.LENS_FACING) == C.LENS_FACING_BACK }
        val main = rear?.second?.let(::equivalent)
        return infos.map { (id, info) ->
            val front = info.get(C.LENS_FACING) == C.LENS_FACING_FRONT
            val back = info.get(C.LENS_FACING) == C.LENS_FACING_BACK
            val ratio = if (back && main != null) equivalent(info)?.div(main) else null
            val kind = when {
                front -> "Front"
                !back -> "External"
                id == rear?.first -> "Main wide"
                ratio != null && ratio < 0.85 -> "Ultrawide"
                ratio != null && ratio > 1.25 -> "Telephoto"
                else -> "Rear"
            }
            val ratioName = ratio?.let { " · " + java.lang.String.format(java.util.Locale.ROOT,"%.1f×",it) } ?: ""
            CameraProfile(id, info, "$kind$ratioName · $id", ratio, choices(info))
        }
    }

    private fun choices(info: C): List<EncoderChoice> {
        val map = info.get(C.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val ranges = info.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val encoderCaps = encoders.mapNotNull { encoder ->
            val caps = runCatching { encoder.getCapabilitiesForType(AVC) }.getOrNull() ?: return@mapNotNull null
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) return@mapNotNull null
            caps.videoCapabilities?.let { encoder to it }
        }
        val sizes = map.getOutputSizes(MediaCodec::class.java).orEmpty().filter {
            it.width in 320..3840 && it.height in 240..2160 && it.width % 2 == 0 && it.height % 2 == 0
        }
        val choices = sizes.flatMap { size ->
            val duration = runCatching { map.getOutputMinFrameDuration(MediaCodec::class.java, size) }.getOrDefault(0)
            val limit = if (duration > 0) (1e9 / duration + 0.1).toInt() else 30
            val maxRate = if (size.width > 2560 || size.height > 1440) 30 else 60
            ranges.filter { it.upper in 15..minOf(limit,maxRate) && it.upper in setOf(15, 20, 24, 25, 30, 50, 60) }
                .groupBy { it.upper }.values.mapNotNull { it.maxByOrNull { range -> range.lower } }.flatMap { fps ->
                    val mode = Mode(size.width, size.height, fps.upper, fps.lower)
                    encoderCaps.filter { (_, caps) ->
                        runCatching { caps.areSizeAndRateSupported(size.width, size.height, fps.upper.toDouble()) }.getOrDefault(false)
                    }.map { (encoder, _) -> EncoderChoice(mode, encoder, duration) }
                }
        }
        return choices.sortedWith(compareBy<EncoderChoice>(
            { if (it.mode.width <= 1920 && it.mode.height <= 1080) 0 else 1 },
            { abs(it.mode.rate - 30) },
            { abs(1920L * 1080 - it.mode.pixels) },
            { abs(it.mode.width.toDouble() / it.mode.height - 16.0 / 9) },
            { it.mode.rate - it.mode.minRate }))
    }

    fun encoderDiagnostics(): JSONArray = JSONArray(encoders.map { encoder ->
        val caps = encoder.getCapabilitiesForType(AVC)
        JSONObject().put("name", encoder.name).put("type", AVC)
            .put("widths", caps.videoCapabilities?.supportedWidths?.toString())
            .put("heights", caps.videoCapabilities?.supportedHeights?.toString())
            .put("rates", caps.videoCapabilities?.supportedFrameRates?.toString())
            .put("bitrate", caps.videoCapabilities?.bitrateRange?.toString())
            .put("surfaceInput", MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in caps.colorFormats)
            .put("profiles", JSONArray(caps.profileLevels.map {
                JSONObject().put("profile", it.profile).put("level", it.level)
            }))
    })
}

internal fun deviceInfo() = JSONObject().put("model", Build.MODEL).put("manufacturer",Build.MANUFACTURER)
    .put("android",Build.VERSION.RELEASE).put("sdk",Build.VERSION.SDK_INT)

