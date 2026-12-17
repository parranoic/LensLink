package org.lenslink.camera

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import androidx.window.layout.FoldingFeature
import kotlin.math.roundToInt

/** Partitions this actual app window, keeping the TextureView attached during resizing. */
class AdaptiveCameraLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context,attrs) {
    private var foldBounds: Rect? = null
    private var foldHorizontal = false
    private var previewArea = Rect()
    private var controlArea = Rect()
    private val location = IntArray(2)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    internal fun fold(feature: FoldingFeature?) {
        val bounds = feature?.bounds
        val horizontal = feature?.orientation == FoldingFeature.Orientation.HORIZONTAL
        if (bounds == foldBounds && horizontal == foldHorizontal) return
        foldBounds = bounds?.let(::Rect)
        foldHorizontal = horizontal
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w,h)
        val (preview, controls) = partition(w,h)
        previewArea = preview
        controlArea = controls
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val area = if (i == 0) preview else controls
            child.measure(MeasureSpec.makeMeasureSpec(area.width().coerceAtLeast(0),MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(area.height().coerceAtLeast(0),MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            val area = if (i == 0) previewArea else controlArea
            getChildAt(i).layout(area.left,area.top,area.right,area.bottom)
        }
    }

    private fun partition(w: Int,h: Int): Pair<Rect,Rect> {
        val gap = dp(12)
        val feature = foldBounds?.let(::Rect)
        if (feature != null) {
            getLocationInWindow(location)
            feature.offset(-location[0],-location[1])
            if (foldHorizontal && feature.top in dp(75)..(h-dp(95)) && feature.bottom < h-dp(70)) {
                return Rect(0,0,w,(feature.top-gap/2).coerceAtLeast(0)) to
                    Rect(0,(feature.bottom+gap/2).coerceAtMost(h),w,h)
            }
            if (!foldHorizontal && feature.left in dp(170)..(w-dp(195)) && feature.right < w-dp(160)) {
                return Rect(0,0,(feature.left-gap/2).coerceAtLeast(0),h) to
                    Rect((feature.right+gap/2).coerceAtMost(w),0,w,h)
            }
        }
        val wide = w >= dp(560) && w > h * 1.15
        if (wide) {
            val sidebar = if (w >= dp(840)) (w * 0.30).roundToInt().coerceIn(dp(246),dp(460))
                else (w * 0.38).roundToInt().coerceAtLeast(dp(230))
            return Rect(0,0,w-sidebar-gap,h) to Rect(w-sidebar,0,w,h)
        }
        if (h < dp(200)) return Rect() to Rect(0,0,w,h)
        val minControls = dp(if (w < dp(340)) 184 else 154).coerceAtMost(h)
        val preview = (h * if (w >= dp(600)) 0.57 else 0.49).roundToInt()
            .coerceIn(0,(h-minControls-gap).coerceAtLeast(0))
        return Rect(0,0,w,preview) to Rect(0,(preview+gap).coerceAtMost(h),w,h)
    }
}

