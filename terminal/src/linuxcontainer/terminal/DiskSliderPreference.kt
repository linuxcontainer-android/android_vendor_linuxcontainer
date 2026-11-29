// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.preference.PreferenceViewHolder
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider

/**
 * The size of a disk: the whole range on the slider, the part its files
 * take (up to FLOOR) shown in the color of errors, which the thumb does not
 * go into.
 */
class DiskSliderPreference @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : SliderPreference(context, attrs) {
    /** The lowest value the thumb may take: what is used. */
    var floor = 0
        set(value) {
            field = value
            notifyChanged()
        }

    private var marked: Slider? = null
    private var mark: FloorMark? = null

    init {
        /* While dragging too: the thumb stops at the floor */
        setExtraChangeListener { slider, value, _ ->
            if (value < floor) slider.value = floor.toFloat().coerceAtMost(slider.valueTo)
        }
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val slider = holder.findViewById(com.android.settingslib.widget.preference.slider.R.id.slider)
            as? Slider ?: return
        if (marked !== slider) {
            mark?.let { marked?.overlay?.remove(it) }
            val m = FloorMark(slider, MaterialColors.getColor(slider,
                    R.attr.colorError, 0xffb3261e.toInt()))
            slider.overlay.add(m)
            marked = slider
            mark = m
        }
        mark?.floor = floor
        slider.post {
            mark?.setBounds(0, 0, slider.width, slider.height)
            slider.invalidate()
        }
    }

    /*
     * The used part of the track: from its start (half its height before the
     * first value, for its rounded end, as the slider draws it) to the floor,
     * cut straight there
     */
    private class FloorMark(private val slider: Slider, color: Int) : Drawable() {
        var floor = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        private val rect = RectF()
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val from = slider.valueFrom
            val to = slider.valueTo
            if (to <= from || floor <= from) return
            val fraction = ((floor - from) / (to - from)).coerceIn(0f, 1f)
            val h = slider.trackHeight.toFloat()
            val start = slider.trackSidePadding.toFloat()
            val cy = slider.height / 2f
            rect.set(start - h / 2, cy - h / 2, start + slider.trackWidth * fraction, cy + h / 2)
            val r = h / 2
            path.reset()
            path.addRoundRect(rect, floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r), Path.Direction.CW)
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
