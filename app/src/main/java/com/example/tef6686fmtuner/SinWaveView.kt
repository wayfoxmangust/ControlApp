package com.example.tef6686fmtuner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

// Медленно плывущие синусоиды голубых оттенков — декоративный фон
class SinWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Wave(
        val color: Int,       // ARGB с прозрачностью
        val amplitudeDp: Float,
        val baseFrac: Float,  // центр волны по высоте экрана (0..1)
        val periodFrac: Float,// период в долях ширины экрана
        val speed: Float,     // рад/с — чем меньше, тем медленнее
        val strokeDp: Float
    )

    private val waves = listOf(
        Wave(0x4D4FC3F9, 42f, 0.22f, 1.4f, 1.2f, 4f),
        Wave(0x3D2196F3, 60f, 0.55f, 1.9f, 0.9f, 3f),
        Wave(0x3379DAF7, 52f, 0.82f, 2.6f, 0.6f, 3f)
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    // Предаллоцированный путь: onDraw не создаёт мусор
    private val path = Path()

    // Явный цикл перерисовки: ~30 кадров в секунду, только пока вид на экране
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 33)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.post(tick)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        // время в секундах с периодическим сбросом: Float на больших числах врёт,
        // поэтому считаем в Long с остатком и работаем в Double
        val t = (System.currentTimeMillis() % 6_283_185L) * 0.001
        val density = resources.displayMetrics.density

        for (wave in waves) {
            // деструктуризация: color, amplitudeDp, baseFrac, periodFrac, speed, strokeDp
            val (color, ampDp, baseFrac, periodFrac, speed, strokeDp) = wave

            paint.color = color
            paint.strokeWidth = strokeDp * density
            val amp = ampDp * density
            val baseY = h * baseFrac
            val period = (w * periodFrac).coerceAtLeast(100f)
            val phase = t * speed

            path.reset()
            var started = false
            var x = 0f
            while (x <= w + 12f) {
                val y = (baseY + amp * sin(2.0 * Math.PI * x / period + phase)).toFloat()
                if (!started) { path.moveTo(x, y); started = true } else path.lineTo(x, y)
                x += 12f
            }
            canvas.drawPath(path, paint)
        }
    }
}
