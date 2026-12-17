package org.lenslink.camera

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

internal class AndroidProPanel(private val root: LinearLayout) {
    private val context = root.context
    private val handler = Handler(Looper.getMainLooper())
    private var current: CameraPanel? = null
    private var layoutKey: Any? = null
    private val display = mutableListOf<(CameraPanel) -> Unit>()
    private val expanded = mutableSetOf("Video", "Lens")
    private val effects = mutableMapOf<String,Runnable>()
    private var feedback: TextView? = null
    private var lastError = ""
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    fun bind(panel: CameraPanel?) {
        current = panel
        val wide = root.width >= dp(520)
        val key = panel?.let { listOf(it.camera.id,it.fields,it.modes,it.presets,wide,it.tapKey()) }
        if (key != layoutKey || root.childCount == 0) {
            layoutKey = key
            root.removeAllViews()
            display.clear()
            feedback = null
            if (panel == null) {
                root.addView(text("Start streaming to load controls for the active lens.", true))
                return
            }
            build(panel,wide)
        }
        if (panel != null) display.forEach { it(panel) }
    }

    private fun CameraPanel.tapKey() = camera.tapFocus to camera.focusTrigger

    private fun resolutionName(width: Int, height: Int): String? = when (width to height) {
        3840 to 2160 -> "4K"
        2560 to 1440 -> "2K (1440p)"
        1920 to 1080 -> "1080p"
        1280 to 720 -> "720p"
        854 to 480, 848 to 480, 720 to 480, 640 to 480 -> "480p"
        else -> null
    }

    private fun build(panel: CameraPanel, wide: Boolean) {
        feedback = text("",true).also(root::addView)
        display += { state ->
            feedback?.text = lastError.ifBlank { state.pending?.let { "Applying $it…" } ?: state.notice }
            feedback?.visibility = if (feedback?.text.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        val sections = panel.fields.groupBy(Field::group)
        for (group in listOf("Video","Lens","Exposure","White balance","Focus","Lighting","Processing","Presets")) {
            if (group !in sections && group !in listOf("Video","Lens","Presets")) continue
            val area = section(group)
            if (group == "Video") {
                val resolutions = panel.modes.groupBy { it.width to it.height }.values
                    .sortedByDescending { it.first().pixels }
                    .mapNotNull { modes ->
                        val mode = modes.first()
                        resolutionName(mode.width, mode.height)?.let { it to modes }
                    }.distinctBy { it.first }
                val resolution = action("Resolution") {
                    val state = current ?: return@action
                    choose("Resolution", resolutions.map { it.first }) { index ->
                        val modes = resolutions[index].second
                        val sameRate = modes.firstOrNull { it.rate == state.active.rate }
                        send(JSONObject().put("op","mode").put("mode",(sameRate ?: modes.first()).id))
                    }
                }
                val rate = action("Frame rate") {
                    val state = current ?: return@action
                    val items = state.modes.filter { it.width == state.active.width && it.height == state.active.height }
                        .sortedBy { it.rate }
                    choose("Frame rate",items.map { if(it.minRate == it.rate) "${it.rate} fps" else "Up to ${it.rate} fps" }) {
                        send(JSONObject().put("op","mode").put("mode",items[it].id))
                    }
                }
                area.addView(resolution); area.addView(rate)
                display += { state ->
                    resolution.text = resolutionName(state.active.width, state.active.height)
                        ?: "${state.active.width} × ${state.active.height}"
                    rate.text = if (state.active.rate == state.active.minRate) "${state.active.rate} fps" else "Up to ${state.active.rate} fps"
                    resolution.isEnabled = state.pending == null && resolutions.isNotEmpty()
                    rate.isEnabled = state.pending == null && state.modes.isNotEmpty()
                }
            }
            if (group == "Lens") {
                val lens = action(panel.camera.label) {
                    val lenses = current?.cameras?.filter { it.choices.isNotEmpty() }.orEmpty()
                    choose("Switch optical lens",lenses.map { it.label }) {
                        send(JSONObject().put("op","lens").put("camera",lenses[it].id))
                    }
                }
                area.addView(lens)
                display += { lens.text = it.camera.label; lens.isEnabled = it.pending == null }
                if (panel.fields.any { it.id == "zoom" }) area.addView(action("Reset zoom to 1×") { value("zoom",1.0) })
            }
            if (group == "Focus" && panel.camera.focusTrigger)
                area.addView(action("Focus now") { send(JSONObject().put("op","focus")) })
            if (group == "Presets") {
                area.addView(action("Create preset") { name("New preset") { preset("create",it) } })
                if (panel.presets.isNotEmpty()) area.addView(action("Manage presets") {
                    val names = current?.presets?.map(Preset::name).orEmpty()
                    choose("Camera presets",names) { at ->
                        val selected = names[at]
                        val options = listOf("Apply", "Update from current settings", "Rename", "Duplicate", "Delete")
                        choose(selected,options) { selection ->
                            when (selection) {
                                0 -> preset("apply",selected)
                                1 -> preset("update",selected)
                                2 -> name("Rename preset",selected) { preset("rename",selected,it) }
                                3 -> name("Duplicate preset") { preset("duplicate",selected,it) }
                                4 -> AlertDialog.Builder(context).setMessage("Delete preset \"$selected\"?")
                                    .setNegativeButton("Cancel",null).setPositiveButton("Delete") { _,_ -> preset("delete",selected) }.show()
                            }
                        }
                    }
                })
                area.addView(action("Restore camera defaults") { send(JSONObject().put("op","reset")) })
            }
            val fields = sections[group].orEmpty()
            if (wide) fields.chunked(2).forEach { pair ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEach { field -> row.addView(editor(field),LinearLayout.LayoutParams(0,-2,1f)) }
                area.addView(row)
            } else fields.forEach { area.addView(editor(it)) }
        }
    }

    private fun section(name: String): LinearLayout {
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6),0,dp(6),dp(6)) }
        val toggle = action(name) {
            if (!expanded.add(name)) expanded.remove(name)
            content.visibility = if (name in expanded) View.VISIBLE else View.GONE
        }
        content.visibility = if (name in expanded) View.VISIBLE else View.GONE
        root.addView(toggle); root.addView(content)
        return content
    }

    private fun editor(field: Field): View {
        val enabled: (CameraPanel) -> Boolean = { state ->
            state.pending == null && (field.requires == null || state.values[field.requires] == field.requiresValue)
        }
        if (field.options.isNotEmpty()) {
            val item = action(field.label) {
                choose(field.label,field.options.map(Option::label)) { value(field.id,field.options[it].value) }
            }
            display += { state ->
                val option = field.options.firstOrNull { it.value == state.values[field.id] }
                item.text = "${field.label}: ${option?.label.orEmpty()}"
                item.isEnabled = enabled(state)
            }
            return item
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6),dp(4),dp(6),dp(4)) }
        val label = text(field.label,false)
        val knob = SeekBar(context).apply {
            max = if (field.step > 0) (((field.max-field.min)/field.step).roundToInt()).coerceIn(1,1000) else 240
            minimumHeight = dp(48)
            contentDescription = field.label
        }
        val logarithmic = field.style == "shutter" && field.min > 0 && field.max > field.min
        fun toProgress(n: Double): Int {
            val fraction = if (field.max == field.min) 0.0 else if (logarithmic)
                ln(n.coerceAtLeast(field.min)/field.min)/ln(field.max/field.min)
            else (n-field.min)/(field.max-field.min)
            return (fraction*knob.max).roundToInt().coerceIn(0,knob.max)
        }
        fun fromProgress(step: Int): Double {
            val fraction = step.toDouble()/knob.max
            return field.clamp(if (logarithmic) field.min*exp(fraction*ln(field.max/field.min))
                else field.min+fraction*(field.max-field.min))
        }
        var dragging = false
        knob.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                effects.remove(field.id)?.let(handler::removeCallbacks)
                value(field.id,fromProgress(bar.progress))
            }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                val selected = fromProgress(progress)
                label.text = "${field.label} · ${format(field,selected)}"
                if (!fromUser) return
                effects.remove(field.id)?.let(handler::removeCallbacks)
                val epoch = current?.epoch
                val job = Runnable {
                    effects.remove(field.id)
                    if (current?.epoch == epoch) value(field.id,selected)
                }
                effects[field.id] = job
                handler.postDelayed(job,180)
            }
        })
        display += { state ->
            val applied = state.values[field.id] ?: field.initial
            if (!dragging && field.id !in effects) {
                knob.progress = toProgress(applied)
                label.text = "${field.label} · ${format(field,applied)}"
            }
            knob.isEnabled = enabled(state)
            label.alpha = if (knob.isEnabled) 1f else .55f
        }
        row.addView(label); row.addView(knob)
        return row
    }

    fun focus(x: Double,y: Double) = send(JSONObject().put("op","focus").put("x",x).put("y",y))

    private fun preset(action: String, name: String, newName: String? = null) =
        send(JSONObject().put("op","preset").put("action",action).put("name",name).put("newName",newName))

    private fun value(field: String, value: Double) =
        send(JSONObject().put("op","set").put("values",JSONObject().put(field,value)))

    private fun send(message: JSONObject) {
        val opened = current ?: return
        val service = LensState.service ?: return
        lastError = ""
        service.cameraCommand(message.put("epoch",opened.epoch)) { failure ->
            if (failure != null) handler.post { lastError = failure }
        }
    }

    private fun name(title: String, initial: String = "", accept: (String) -> Unit) {
        val input = EditText(context).apply { setSingleLine(true); setText(initial); setSelection(text.length); hint = "Preset name" }
        AlertDialog.Builder(context).setTitle(title).setView(input).setNegativeButton("Cancel",null)
            .setPositiveButton("Save") { _,_ -> accept(input.text.toString()) }.show()
    }

    private fun choose(title: String, labels: List<String>, pick: (Int) -> Unit) {
        if (labels.isNotEmpty()) AlertDialog.Builder(context).setTitle(title).setItems(labels.toTypedArray()) { _,index -> pick(index) }.show()
    }

    private fun action(label: String, perform: () -> Unit) = Button(context).apply {
        text = label; isAllCaps = false; minHeight = dp(48); setPadding(dp(10),dp(4),dp(10),dp(4))
        backgroundTintList = ColorStateList.valueOf(Color.rgb(33,38,44))
        setTextColor(Color.rgb(241,243,245)); setOnClickListener { perform() }
    }

    private fun text(label: String, muted: Boolean) = TextView(context).apply {
        text = label; textSize = if (muted) 12f else 13f
        setTextColor(if (muted) Color.rgb(167,175,188) else Color.rgb(241,243,245))
        setPadding(dp(3),dp(3),dp(3),dp(3))
    }

    private fun format(field: Field,value: Double) = when (field.style) {
        "shutter" -> if (value >= 1_000_000) String.format(Locale.ROOT,"%.2f s",value/1e6)
            else "1/${(1e6/value.coerceAtLeast(1.0)).roundToInt()}"
        "ev" -> String.format(Locale.ROOT,"%+.2f EV",value)
        "kelvin" -> "${value.roundToInt()} K"
        "zoom" -> String.format(Locale.ROOT,"%.2f×",value)
        "distance" -> if (value == 0.0) "∞" else String.format(Locale.ROOT,"%.2f m",1/value)
        else -> value.roundToInt().toString()
    }
}

