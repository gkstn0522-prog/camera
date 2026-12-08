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
) {
    /** 화면 너비·높이에 대한 비율(0~1)로 돌려줘요. */
    fun predict(v: DoubleArray): DoubleArray {
        var x = wx[0]
        var y = wy[0]
        val n = minOf(v.size, mu.size)
        for (i in 0 until n) {
            val z = (v[i] - mu[i]) / sd[i]
            x += wx[i + 1] * z
            y += wy[i + 1] * z
        }
        return doubleArrayOf(x, y)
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
                val m = GazeModel(arr("mu"), arr("sd"), arr("wx"), arr("wy"))
                if (m.wx.size != m.mu.size + 1 || m.wy.size != m.mu.size + 1) null else m
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** 시선 점 흔들림 줄이기 (웹 버전과 같은 One Euro 필터) */
class OneEuro(private val minCut: Double = 0.9, private val beta: Double = 0.004, private val dCut: Double = 1.0) {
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
