package pk.techtonic.dataguard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.min

/**
 * Professional circular usage gauge: background ring + progress arc
 * with the used percentage in the centre. Green below 80%, amber
 * 80-95%, red at/over the limit (or while blocked).
 * Colours come from resources (v1.1.0) so the dark theme applies.
 */
class MeterView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var fraction = 0f
    private var blocked = false
    private val density = resources.displayMetrics.density

    private val trackColor = ContextCompat.getColor(context, R.color.meter_track)
    private val textColor = ContextCompat.getColor(context, R.color.meter_text)
    private val okColor = ContextCompat.getColor(context, R.color.green_dark)
    private val warnColor = ContextCompat.getColor(context, R.color.amber)
    private val dangerColor = ContextCompat.getColor(context, R.color.red)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14f * density
        color = trackColor
        strokeCap = Paint.Cap.ROUND
    }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = 30f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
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
            blocked || fraction >= 0.95f -> dangerColor
            fraction >= 0.80f -> warnColor
            else -> okColor
        }
        fgPaint.color = color
        canvas.drawArc(rect, -90f, 360f * fraction, false, fgPaint)
        val pct = (fraction * 100).toInt()
        canvas.drawText("$pct%", width / 2f, height / 2f + 10f * density, textPaint)
    }
}
