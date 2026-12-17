package org.lenslink.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.hardware.camera2.CaptureResult as Result
import android.hardware.camera2.params.MeteringRectangle
import android.os.Build
import kotlin.math.min
import kotlin.math.roundToInt

internal class CameraControls {
    var result: Result? = null
    var metering: MeteringRectangle? = null

    fun initializeManual(values: MutableMap<String, Double>, schema: Map<String, Field>, requested: Map<String, Double>) {
        if ("iso" !in requested) result?.get(Result.SENSOR_SENSITIVITY)?.let {
            schema["iso"]?.let { field -> values["iso"] = field.clamp(it.toDouble()) }
        }
        if ("shutter" !in requested) result?.get(Result.SENSOR_EXPOSURE_TIME)?.let {
            schema["shutter"]?.let { field -> values["shutter"] = field.clamp(it / 1000.0) }
        }
    }

    private fun crop(profile: CameraProfile, zoom: Double): Rect? {
        val array = profile.info.get(C.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        if (Build.VERSION.SDK_INT >= 30 && profile.supports(R.CONTROL_ZOOM_RATIO)) return Rect(array)
        val width = (array.width() / zoom).roundToInt().coerceIn(2, array.width())
        val height = (array.height() / zoom).roundToInt().coerceIn(2, array.height())
        val left = array.centerX() - width / 2
        val top = array.centerY() - height / 2
        return Rect(left, top, left + width, top + height)
    }

    // x/y describe the unrotated, unmirrored video after the UI removed its letterbox.
    fun focusPoint(profile: CameraProfile, mode: Mode, zoom: Double, x: Double, y: Double): Boolean {
        if (!profile.tapFocus) return false
        val region = result?.get(Result.SCALER_CROP_REGION)?.let(::Rect) ?: crop(profile, zoom) ?: return false
        val ratio = mode.width.toDouble() / mode.height
        if (region.width().toDouble() / region.height() > ratio) {
            val width = (region.height() * ratio).roundToInt()
            region.inset((region.width() - width) / 2, 0)
        } else {
            val height = (region.width() / ratio).roundToInt()
            region.inset(0, (region.height() - height) / 2)
        }
        val span = (min(region.width(),region.height()) / 12).coerceAtLeast(2)
        val left = (region.left + x * region.width()).roundToInt().minus(span / 2)
            .coerceIn(region.left, (region.right - span).coerceAtLeast(region.left))
        val top = (region.top + y * region.height()).roundToInt().minus(span / 2)
            .coerceIn(region.top, (region.bottom - span).coerceAtLeast(region.top))
        metering = MeteringRectangle(left, top, span, span, MeteringRectangle.METERING_WEIGHT_MAX)
        return true
    }

    fun apply(builder: R.Builder, profile: CameraProfile, mode: Mode, values: Map<String, Double>,
              focusOverride: Boolean, focusTrigger: Int?) {
        fun <T> set(key: R.Key<T>, value: T) { if (profile.supports(key)) builder.set(key,value) }
        fun int(id: String) = values[id]?.toInt()
        set(R.CONTROL_MODE, R.CONTROL_MODE_AUTO)
        val manual = int("exposure") == 1
        if (manual) {
            set(R.CONTROL_AE_MODE,R.CONTROL_AE_MODE_OFF)
            set(R.SENSOR_SENSITIVITY, values.getValue("iso").toInt())
            set(R.SENSOR_EXPOSURE_TIME, values.getValue("shutter").toLong() * 1000)
            set(R.SENSOR_FRAME_DURATION,1_000_000_000L / mode.rate)
        } else {
            set(R.CONTROL_AE_MODE,R.CONTROL_AE_MODE_ON)
            set(R.CONTROL_AE_TARGET_FPS_RANGE,android.util.Range(mode.minRate,mode.rate))
            set(R.CONTROL_AE_LOCK,int("aeLock") == 1)
            values["ev"]?.let { ev -> profile.info.get(C.CONTROL_AE_COMPENSATION_STEP)?.toDouble()
                ?.takeIf { it > 0 }?.let { set(R.CONTROL_AE_EXPOSURE_COMPENSATION,(ev / it).roundToInt()) } }
        }
        val whiteBalance = int("wb") ?: R.CONTROL_AWB_MODE_AUTO
        set(R.CONTROL_AWB_MODE, whiteBalance)
        set(R.CONTROL_AWB_LOCK, whiteBalance == R.CONTROL_AWB_MODE_AUTO && int("awbLock") == 1)
        if (Build.VERSION.SDK_INT >= 36 && whiteBalance == R.CONTROL_AWB_MODE_OFF) {
            int("wbKelvin")?.let { kelvin ->
                set(R.COLOR_CORRECTION_MODE, R.COLOR_CORRECTION_MODE_CCT)
                set(R.COLOR_CORRECTION_COLOR_TEMPERATURE, kelvin)
            }
        }
        val focus = int("focus")
        if (focusOverride || int("focusLock") == 1) set(R.CONTROL_AF_MODE, R.CONTROL_AF_MODE_AUTO)
        else if (focus != null) {
            set(R.CONTROL_AF_MODE,focus.coerceAtLeast(0))
            if (focus <= 0) set(R.LENS_FOCUS_DISTANCE,if (focus < 0) 0f else values.getValue("distance").toFloat())
        }
        if (focusOverride || focus == 1 || int("focusLock") == 1) {
            metering?.let { set(R.CONTROL_AF_REGIONS,arrayOf(it)) }
        }
        focusTrigger?.let { set(R.CONTROL_AF_TRIGGER,it) }

        values["zoom"]?.let { zoom ->
            if (Build.VERSION.SDK_INT >= 30 && profile.supports(R.CONTROL_ZOOM_RATIO)) set(R.CONTROL_ZOOM_RATIO,zoom.toFloat())
            else crop(profile,zoom)?.let { set(R.SCALER_CROP_REGION,it) }
        }
        val stabilization = int("stabilization")
        if (stabilization != null) {
            val canElectronic = mode.width <= 1920 && mode.height <= 1080 && mode.rate <= 30 &&
                profile.info.get(C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.contains(R.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
            val canOptical = profile.info.get(C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(R.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            val useElectronic = stabilization == 2 || stabilization == -1 && canElectronic
            val useOptical = stabilization == 1 || stabilization == -1 && !useElectronic && canOptical
            set(R.CONTROL_VIDEO_STABILIZATION_MODE,if (useElectronic) R.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else R.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            set(R.LENS_OPTICAL_STABILIZATION_MODE,if (useOptical) R.LENS_OPTICAL_STABILIZATION_MODE_ON
                else R.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }

        val torch = int("torch") == 1
        if ("torch" in values) set(R.FLASH_MODE,if (torch) R.FLASH_MODE_TORCH else R.FLASH_MODE_OFF)
        if (Build.VERSION.SDK_INT >= 35 && torch) int("torchLevel")?.let { set(R.FLASH_STRENGTH_LEVEL,it) }
        int("antibanding")?.let { set(R.CONTROL_AE_ANTIBANDING_MODE,it) }
        int("noise")?.takeIf { it >= 0 }?.let { set(R.NOISE_REDUCTION_MODE,it) }
        int("edge")?.takeIf { it >= 0 }?.let { set(R.EDGE_MODE,it) }
        int("tone")?.takeIf { it >= 0 }?.let {
            set(R.TONEMAP_MODE,R.TONEMAP_MODE_PRESET_CURVE)
            set(R.TONEMAP_PRESET_CURVE,it)
        }
    }
}

internal data class Preset(val name: String, val mode: String, val values: Map<String, Double>) {
    fun json() = org.json.JSONObject().put("name", name).put("mode",mode).put("values",org.json.JSONObject(values))
}

internal data class CameraPanel(
    val epoch: Int, val camera: CameraProfile, val cameras: List<CameraProfile>, val active: Mode,
    val modes: List<Mode>, val fields: List<Field>, val values: Map<String, Double>,
    val presets: List<Preset>, val notice: String, val pending: String? = null
) {
    fun json() = org.json.JSONObject().put("kind","camera").put("epoch",epoch).put("active", camera.id)
        .put("lenses",org.json.JSONArray(cameras.filter { it.choices.isNotEmpty() }.map(CameraProfile::lensJson)))
        .put("mode",active.json()).put("modes",org.json.JSONArray(modes.map(Mode::json)))
        .put("fields",org.json.JSONArray(fields.map(Field::json))).put("values",org.json.JSONObject(values))
        .put("presets",org.json.JSONArray(presets.map { it.name }))
        .put("tapFocus",camera.tapFocus).put("singleFocus",camera.focusTrigger).put("notice",notice)
        .put("pending",pending ?: org.json.JSONObject.NULL)
}

