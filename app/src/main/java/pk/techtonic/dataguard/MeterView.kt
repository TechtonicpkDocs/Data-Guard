package pk.techtonic.dataguard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Professional circular usage gauge: background ring + progress arc
 * with the used percentage in the centre. Green below 80%, amber
 * 80-95%, red at/over the limit (or while blocked).
 */
class MeterView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var fraction = 0f
    private var blocked = false
    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 12f * density
        color = Color.parseColor("#E0E0E0")
        strokeCap = Paint.Cap.ROUND
    }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 12f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1B5E20")
        textSize = 26f * density
        textAlign = Paint.Align.CENTER
    }

    fun setProgress(f: Float, isBlocked: Boolean) {
        fraction = f.coerceIn(0f, 1f)
        blocked = isBlocked
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = min(
            MeasureSpec.getSize(widthMeasureSpec),
            MeasureSpec.getSize(heightMeasureSpec)
        )
        val want = if (size > 0) size else (220 * density).toInt()
        setMeasuredDimension(want, want)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = 10f * density
        val rect = RectF(pad, pad, width - pad, height - pad)
        canvas.drawArc(rect, 0f, 360f, false, bgPaint)
        val color = when {
            blocked || fraction >= 0.95f -> Color.parseColor("#C62828")
            fraction >= 0.80f -> Color.parseColor("#F9A825")
            else -> Color.parseColor("#1B5E20")
        }
        fgPaint.color = color
        canvas.drawArc(rect, -90f, 360f * fraction, false, fgPaint)
        val pct = (fraction * 100).toInt()
        canvas.drawText("$pct%", width / 2f, height / 2f + 9f * density, textPaint)
    }
}
