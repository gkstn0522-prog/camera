package com.funapp.gazeheatmap

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import kotlin.math.abs

/**
 * 다른 앱을 쓰는 동안 시선을 기록하는 서비스.
 * 화면에 떠 있는 👁 버튼으로 ON/OFF, OFF 하면 그동안 본 곳을 지금 화면 위에 히트맵으로 보여줘요.
 */
class GazeService : LifecycleService() {
    companion object {
        const val ACTION_STOP = "com.funapp.gazeheatmap.STOP"
        private const val CH = "gaze"
        @Volatile var running = false
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var engine: GazeEngine? = null
    private var model: GazeModel? = null

    private var bubble: TextView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var dotView: DotView? = null
    private var heatView: View? = null
    private var warnView: TextView? = null
    private var distEma: Double? = null
    private var warnOn = false
    private var yawEma: Double? = null
    private var yawWarn = false
    private var lostMs = 0f

    private var showDot = true
    private var recording = false
    private val pts = ArrayList<FloatArray>()
    private var total = 0f
    private var lost = 0f
    private var lastT = 0L
    private val fx = OneEuro()
    private val fy = OneEuro()
    private val mx = MedianWin()
    private val my = MedianWin()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate() {
        super.onCreate()
        running = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        model = GazeModel.load(this)
        startFg()
        engine = GazeEngine(this, this,
            onFeatures = { f -> main.post { onFeatures(f) } },
            onError = { msg -> main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); if (recording) setRecording(false) } })
        addDot()
        addBubble()
        addWarn()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent != null) {
            showDot = intent.getBooleanExtra("dot", true)
            intent.getStringExtra("dotStyle")?.let { applyDotStyle(it) }
        }
        model = GazeModel.load(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        engine?.close()
        engine = null
        for (v in listOf(bubble, dotView, heatView, warnView)) v?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        super.onDestroy()
    }

    /* ---------- 알림 (안드로이드 규칙상 꼭 필요) ---------- */
    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH, "시선 기록", NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, GazeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("너 어디 보냐?")
            .setContentText("떠 있는 👁 버튼으로 기록을 켜고 꺼요")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "완전히 끄기", stop)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
        ServiceCompat.startForeground(this, 1, n, type)
    }

    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    /* ---------- 시선 점 (터치는 그대로 아래 앱으로 통과) ---------- */
    private var dotColor = Color.rgb(255, 91, 58)
    private var dotSize = 76f
    private var dotAlpha = 0.42f

    private fun applyDotStyle(json: String) {
        try {
            val o = org.json.JSONObject(json)
            dotColor = Color.parseColor(o.optString("color", "#ff5b3a"))
            dotSize = o.optDouble("size", 76.0).toFloat().coerceIn(16f, 200f)
            dotAlpha = (o.optDouble("alpha", 42.0) / 100.0).toFloat().coerceIn(0.05f, 1f)
        } catch (_: Exception) { return }
        // 새 모양으로 점을 다시 만들어요
        dotView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        dotView = null
        addDot()
        bubble?.let { b -> try { wm.removeView(b); wm.addView(b, bubbleLp) } catch (_: Exception) {} }
    }

    private fun addDot() {
        val v = DotView(this, dotColor, dotSize, dotAlpha)
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        lp.alpha = 0.8f // 안드로이드 12+에서 터치가 아래 앱으로 통과하려면 0.8 이하여야 해요
        wm.addView(v, lp)
        dotView = v
    }

    /* ---------- ON/OFF 버튼 ---------- */
    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val size = dp(64)
        val b = TextView(this)
        b.gravity = Gravity.CENTER
        b.textSize = 13f
        b.setTextColor(Color.WHITE)
        b.elevation = dp(6).toFloat()
        val lp = WindowManager.LayoutParams(
            size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = resources.displayMetrics.widthPixels - size - dp(12)
        lp.y = resources.displayMetrics.heightPixels / 3

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false; var downAt = 0L
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; downAt = SystemClock.uptimeMillis() }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                    if (moved) { lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt(); wm.updateViewLayout(b, lp) }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    // 길게 누르면 완전히 끄기, 짧게 누르면 ON/OFF
                    if (SystemClock.uptimeMillis() - downAt > 800) stopSelf() else setRecording(!recording)
                }
            }
            true
        }
        wm.addView(b, lp)
        bubble = b
        bubbleLp = lp
        updateBubble()
    }

    private fun updateBubble() {
        val b = bubble ?: return
        b.text = if (recording) "👁\n기록중" else "👁\nOFF"
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (recording) Color.parseColor("#E6FF5B3A") else Color.parseColor("#CC17181C"))
            setStroke(dp(2), Color.WHITE)
        }
    }

    private fun setRecording(on: Boolean) {
        if (on == recording) return
        if (on) {
            if (model == null) model = GazeModel.load(this)
            if (model == null) {
                Toast.makeText(this, "앱에서 먼저 보정해 주세요.", Toast.LENGTH_LONG).show(); return
            }
            removeHeat()
            pts.clear(); total = 0f; lost = 0f; lastT = 0L; lostMs = 0f; distEma = null; warnOn = false; yawEma = null; yawWarn = false
            fx.reset(); fy.reset(); mx.reset(); my.reset()
            recording = true
            engine?.start()
        } else {
            recording = false
            engine?.stop()
            setWarn(null)
            dotView?.setGaze(null)
            showHeat()
        }
        updateBubble()
    }

    private fun onFeatures(f: Features?) {
        if (!recording) return
        val now = SystemClock.uptimeMillis()
        val dt = if (lastT == 0L) 0f else minOf(120f, (now - lastT).toFloat())
        lastT = now
        total += dt
        val m = model
        val dv = dotView ?: return
        if (f == null) {
            lostMs += dt
            if (lostMs > 2000) setWarn("👀 얼굴이 안 보여요")
        } else {
            lostMs = 0f
            if (m != null) checkPose(m.distDiff(f.v), m.yawDiff(f.yaw))
        }
        if (f == null || f.blink > 0.5 || m == null || dv.width == 0) {
            lost += dt
            dv.setGaze(null)
            return
        }
        val p = m.predict(f.v)
        val w = dv.width.toDouble(); val h = dv.height.toDouble()
        val x = fx.f(mx.f((p[0] * w).coerceIn(0.0, w), now), now).toFloat()
        val y = fy.f(my.f((p[1] * h).coerceIn(0.0, h), now), now).toFloat()
        pts.add(floatArrayOf(x, y, dt))
        if (showDot) dv.setGaze(floatArrayOf(x, y)) else dv.setGaze(null)
    }

    /* ---------- 기록 중 거리 경고: 너무 멀거나 가까우면 위쪽에 작게 띄워요 ---------- */
    private fun addWarn() {
        val t = TextView(this)
        t.setTextColor(Color.WHITE)
        t.textSize = 14f
        t.setPadding(dp(14), dp(7), dp(14), dp(7))
        t.background = GradientDrawable().apply { setColor(Color.parseColor("#E617181C")); cornerRadius = dp(99).toFloat() }
        t.visibility = View.GONE
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = dp(56)
        lp.alpha = 0.8f
        wm.addView(t, lp)
        warnView = t
    }

    private fun checkPose(diff: Double?, ydiff: Double?) {
        val msgs = ArrayList<String>()
        if (diff != null) {
            val e = distEma?.let { it * 0.85 + diff * 0.15 } ?: diff
            distEma = e
            val a = kotlin.math.abs(e)
            // 4cm 넘으면 띄우고, 3cm 안으로 돌아오면 숨겨요 (깜빡거림 방지)
            warnOn = if (warnOn) a > 3 else a > 4
            val cm = Math.round(a)
            if (warnOn) msgs.add(if (e > 0) "📏 ${cm}cm 멀어요 — 조금 가까이" else "📏 ${cm}cm 가까워요 — 조금 멀리")
        }
        if (ydiff != null) {
            val e = yawEma?.let { it * 0.85 + ydiff * 0.15 } ?: ydiff
            yawEma = e
            val a = kotlin.math.abs(e)
            yawWarn = if (yawWarn) a > 7 else a > 10
            val deg = Math.round(a)
            if (yawWarn) msgs.add(if (e > 0) "↔️ 고개가 왼쪽으로 ${deg}° — 오른쪽으로" else "↔️ 고개가 오른쪽으로 ${deg}° — 왼쪽으로")
        }
        setWarn(if (msgs.isEmpty()) null else msgs.joinToString("\n"))
    }

    private fun setWarn(text: String?) {
        val t = warnView ?: return
        if (text == null) { t.visibility = View.GONE; return }
        if (t.text != text) t.text = text
        t.visibility = View.VISIBLE
    }

    /* ---------- 결과: 지금 화면 위에 히트맵 ---------- */
    private val cellNames = arrayOf("왼쪽 위", "가운데 위", "오른쪽 위", "왼쪽 가운데", "한가운데", "오른쪽 가운데", "왼쪽 아래", "가운데 아래", "오른쪽 아래")

    private fun showHeat() {
        val dv = dotView ?: return
        if (pts.size < 10) {
            Toast.makeText(this, "시선이 거의 기록되지 않았어요. 얼굴이 카메라에 보이게 해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        val w = dv.width.toFloat(); val h = dv.height.toFloat()
        val cells = FloatArray(9); var tot = 0f
        for (p in pts) {
            val c = minOf(2, (p[0] / w * 3).toInt()); val r = minOf(2, (p[1] / h * 3).toInt())
            cells[r * 3 + c] += p[2]; tot += p[2]
        }
        val pct = cells.map { if (tot > 0) Math.round(it / tot * 100) else 0 }
        val top = pct.indices.maxByOrNull { pct[it] } ?: 4
        val sec = Math.round(total / 1000)
        val ok = Math.round((1 - lost / maxOf(total, 1f)) * 100)

        val root = FrameLayout(this)
        root.addView(HeatmapView(this, ArrayList(pts)), FrameLayout.LayoutParams(-1, -1))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(20).toFloat() }
            elevation = dp(8).toFloat()
        }
        card.addView(TextView(this).apply {
            text = "가장 오래 본 곳: ${cellNames[top]} (${pct[top]}%)"
            textSize = 18f; setTextColor(Color.parseColor("#17181C")); setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        val grid = StringBuilder()
        for (r in 0 until 3) {
            grid.append((0 until 3).joinToString("   ") { c -> "%3d%%".format(pct[r * 3 + c]) })
            if (r < 2) grid.append('\n')
        }
        card.addView(TextView(this).apply {
            text = grid.toString(); textSize = 15f; typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.parseColor("#686A72")); setPadding(0, dp(8), 0, dp(8))
        })
        card.addView(TextView(this).apply {
            text = "기록 ${sec}초 · 눈 인식 ${ok}%" + if (ok < 70) " — 얼굴이 자주 안 보였어요" else ""
            textSize = 13f; setTextColor(Color.parseColor("#686A72"))
        })
        card.addView(Button(this).apply {
            text = "닫기"
            setOnClickListener { removeHeat() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        root.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(28))
        })

        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        wm.addView(root, lp)
        heatView = root
        // 버튼이 히트맵 위에 오도록 다시 올려요
        bubble?.let { b -> try { wm.removeView(b); wm.addView(b, bubbleLp) } catch (_: Exception) {} }
    }

    private fun removeHeat() {
        heatView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        heatView = null
    }
}
