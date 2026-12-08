package com.funapp.gazeheatmap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.view.View
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** 크고 흐린 시선 점 */
class DotView(ctx: Context, color: Int = Color.rgb(255, 91, 58), sizeDp: Float = 76f, alpha: Float = 0.42f) : View(ctx) {
    private var pos: FloatArray? = null
    private val r = sizeDp / 2 * resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fun c(a: Float) = Color.argb((a * 255).roundToInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
        shader = RadialGradient(
            0f, 0f, r,
            intArrayOf(c(alpha), c(alpha * .67f), c(alpha * .24f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 0.65f, 0.72f),
            Shader.TileMode.CLAMP,
        )
    }

    fun setGaze(p: FloatArray?) {
        pos = p
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val p = pos ?: return
        canvas.save()
        canvas.translate(p[0], p[1])
        canvas.drawCircle(0f, 0f, r, paint)
        canvas.restore()
    }
}

/** 기록한 시선 점(x, y, 머문 시간)으로 열지도를 그려요. 웹 버전 drawHeat와 같은 방식. */
class HeatmapView(ctx: Context, private val pts: List<FloatArray>) : View(ctx) {
    private val s = 6
    private var bmp: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private val lut: IntArray = run {
        val stops = floatArrayOf(0f, .3f, .5f, .75f, 1f)
        val cols = intArrayOf(0x2a6cff, 0x22d3c5, 0x7ad84a, 0xffd23a, 0xff3b2f)
        IntArray(256) { i ->
            val t = i / 255f
            var k = 0
            while (k < stops.size - 2 && t > stops[k + 1]) k++
            val f = ((t - stops[k]) / (stops[k + 1] - stops[k])).coerceIn(0f, 1f)
            fun ch(c: Int, sh: Int) = (c shr sh) and 0xff
            fun mix(sh: Int) = (ch(cols[k], sh) + (ch(cols[k + 1], sh) - ch(cols[k], sh)) * f).roundToInt()
            (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w > 0 && h > 0) bmp = build(w, h)
    }

    private fun build(w: Int, h: Int): Bitmap {
        val gw = (w + s - 1) / s
        val gh = (h + s - 1) / s
        val g = FloatArray(gw * gh)
        val r = max(4, (min(w, h) * 0.1f / s).roundToInt())
        val sig2 = 2f * (r / 2f).pow(2)
        val kx = ArrayList<Int>(); val ky = ArrayList<Int>(); val kv = ArrayList<Float>()
        for (dy in -r..r) for (dx in -r..r) {
            val v = exp(-(dx * dx + dy * dy) / sig2)
            if (v > .02f) { kx.add(dx); ky.add(dy); kv.add(v) }
        }
        for (p in pts) {
            val cx = (p[0] / s).roundToInt(); val cy = (p[1] / s).roundToInt()
            for (i in kx.indices) {
                val x = cx + kx[i]; val y = cy + ky[i]
                if (x < 0 || y < 0 || x >= gw || y >= gh) continue
                g[y * gw + x] += kv[i] * p[2]
            }
        }
        var mx = 0f
        for (v in g) if (v > mx) mx = v
        val px = IntArray(gw * gh)
        if (mx > 0) for (i in g.indices) {
            val v = g[i] / mx
            if (v < .04f) continue
            val k = min(255, (v.pow(.8f) * 255).roundToInt())
            val a = (min(1f, .25f + v * .75f) * 200).roundToInt()
            px[i] = (a shl 24) or lut[k]
        }
        return Bitmap.createBitmap(px, gw, gh, Bitmap.Config.ARGB_8888)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.argb(72, 10, 10, 14))
        val b = bmp ?: return
        canvas.drawBitmap(b, null, Rect(0, 0, b.width * s, b.height * s), paint)
    }
}
