package com.funapp.gazeheatmap

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs

/** 웹 화면에서 보정한 결과(특징 → 화면 비율 좌표)를 앱에서도 쓰려고 저장·불러와요. */
class GazeModel(
    private val mu: DoubleArray,
    private val sd: DoubleArray,
    private val wx: DoubleArray,
    private val wy: DoubleArray,
    private val quad: Boolean = false,
    private val corr: List<DoubleArray> = emptyList(),
    private val bias: DoubleArray = doubleArrayOf(0.0, 0.0),
    private val v2: Boolean = false,
    private val d0: Double = 0.0,
    private val yaw0: Double? = null,
    private val nv: Int = 22,
) {
    /** 보정할 때보다 고개가 몇 도 돌아갔는지 (+면 왼쪽). 옛 보정이면 null */
    fun yawDiff(yaw: Double): Double? = yaw0?.let { yaw - it }

    /** 보정할 때보다 몇 cm 멀어졌는지(+) 가까워졌는지(-). 거리 정보가 없는 옛 보정이면 null */
    fun distDiff(v: DoubleArray): Double? = if (v2 && d0 > 0) faceDist(v) - d0 else null

    /** 대략적인 얼굴 거리(cm). 웹 버전 faceDist와 같아요. */
    private fun faceDist(v: DoubleArray): Double {
        val tz = abs(v[18] * 10)
        return if (tz > 5) tz else 2.1 / maxOf(v[21], 1e-3)
    }

    /** 화면 너비·높이에 대한 비율(0~1)로 돌려줘요. */
    fun predict(vAll: DoubleArray): DoubleArray {
        // 옛 보정은 특징 22개, 새 보정은 28개만 써요
        val v0 = if (v2) vAll.copyOf(minOf(nv, vAll.size)) else vAll.copyOf(minOf(22, vAll.size))
        // 웹 버전과 같은 순서: 제곱 항 → 선형 → 점별 오차 보정 → 영점
        val v = if (v2) {
            val ex = (v0[0] + v0[3]) / 2
            val ey = (v0[1] + v0[4]) / 2
            v0.filterIndexed { i, _ -> i != 18 && i != 21 }.toDoubleArray() + doubleArrayOf(ex * ex, ey * ey, ex * ey)
        } else if (quad) {
            val ex = (v0[0] + v0[3]) / 2
            val ey = (v0[1] + v0[4]) / 2
            v0 + doubleArrayOf(ex * ex, ey * ey, ex * ey)
        } else v0
        var x = wx[0]
        var y = wy[0]
        val n = minOf(v.size, mu.size)
        for (i in 0 until n) {
            val z = ((v[i] - mu[i]) / sd[i]).coerceIn(-5.0, 5.0)
            x += wx[i + 1] * z
            y += wy[i + 1] * z
        }
        if (corr.isNotEmpty()) {
            var sw = 0.0; var cx = 0.0; var cy = 0.0
            for (c in corr) {
                val w = 1.0 / ((x - c[0]) * (x - c[0]) + (y - c[1]) * (y - c[1]) + 0.01)
                sw += w; cx += w * c[2]; cy += w * c[3]
            }
            x += cx / sw; y += cy / sw
        }
        if (v2 && d0 > 0) {
            val k = (faceDist(v0) / d0).coerceIn(0.6, 1.6)
            x = 0.5 + (x - 0.5) * k
            y = 0.5 + (y - 0.5) * k
        }
        return doubleArrayOf(x + bias[0], y + bias[1])
    }

    companion object {
        private const val PREFS = "gaze"
        private const val KEY = "model"

        fun save(ctx: Context, json: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
        }

        fun load(ctx: Context): GazeModel? {
            val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
            return try {
                val o = JSONObject(s)
                fun arr(k: String): DoubleArray {
                    val a: JSONArray = o.getJSONArray(k)
                    return DoubleArray(a.length()) { a.getDouble(it) }
                }
                val corr = ArrayList<DoubleArray>()
                o.optJSONArray("corr")?.let { ca ->
                    for (i in 0 until ca.length()) {
                        val c = ca.getJSONArray(i)
                        if (c.length() >= 4) corr.add(DoubleArray(4) { c.getDouble(it) })
                    }
                }
                val bias = o.optJSONArray("bias")?.let { doubleArrayOf(it.optDouble(0, 0.0), it.optDouble(1, 0.0)) }
                    ?: doubleArrayOf(0.0, 0.0)
                val m = GazeModel(arr("mu"), arr("sd"), arr("wx"), arr("wy"), o.optBoolean("quad", false), corr, bias,
                    o.optBoolean("v2", false), o.optDouble("d0", 0.0),
                    if (o.has("yaw0") && !o.isNull("yaw0")) o.optDouble("yaw0") else null,
                    o.optInt("nv", 22))
                if (m.wx.size != m.mu.size + 1 || m.wy.size != m.mu.size + 1) null else m
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** 시선 점 흔들림 줄이기 (웹 버전과 같은 One Euro 필터) */
/* 최근 0.2초 값의 가운데값: 한두 프레임 튀는 값을 걸러요 */
class MedianWin(private val ms: Long = 200) {
    private val buf = ArrayDeque<Pair<Long, Double>>()
    fun f(v: Double, now: Long): Double {
        buf.addLast(now to v)
        while (buf.size > 1 && buf.first().first < now - ms) buf.removeFirst()
        val s = buf.map { it.second }.sorted()
        return s[s.size / 2]
    }
    fun reset() = buf.clear()
}

class OneEuro(private val minCut: Double = 0.6, private val beta: Double = 0.006, private val dCut: Double = 1.0) {
    private var x: Double? = null
    private var dx = 0.0
    private var t = 0L

    fun f(value: Double, nowMs: Long): Double {
        val prev = x
        if (prev == null) {
            x = value; t = nowMs; return value
        }
        val dt = maxOf((nowMs - t) / 1000.0, 1e-3)
        t = nowMs
        fun a(c: Double) = 1.0 / (1.0 + 1.0 / (2 * PI * c * dt))
        dx += a(dCut) * ((value - prev) / dt - dx)
        val nx = prev + a(minCut + beta * abs(dx)) * (value - prev)
        x = nx
        return nx
    }

    fun reset() {
        x = null; dx = 0.0
    }
}
