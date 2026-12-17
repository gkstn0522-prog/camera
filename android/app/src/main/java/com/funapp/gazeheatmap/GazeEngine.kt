package com.funapp.gazeheatmap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.hypot

/** 전면 카메라 → 얼굴 인식 → 시선 특징. 웹 버전(gaze/index.html의 extract)과 같은 계산을 해요. */
class GazeEngine(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val onFeatures: (Features?) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var landmarker: FaceLandmarker? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private val exec = Executors.newSingleThreadExecutor()
    private var lastTs = 0L
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        exec.execute {
            if (landmarker == null) {
                try {
                    landmarker = create()
                } catch (e: Throwable) {
                    running = false
                    onError("얼굴 인식 엔진을 켜지 못했어요.")
                }
            }
        }
        val fut = ProcessCameraProvider.getInstance(ctx)
        fut.addListener({
            try {
                if (!running) return@addListener
                val p = fut.get()
                provider = p
                @Suppress("DEPRECATION")
                val a = ImageAnalysis.Builder()
                    .setTargetResolution(Size(480, 640))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                a.setAnalyzer(exec) { img -> analyze(img) }
                analysis?.let { p.unbind(it) }
                analysis = a
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, a)
            } catch (e: Exception) {
                running = false
                onError("카메라를 켤 수 없어요. 다른 앱이 카메라를 쓰고 있는지 확인해 주세요.")
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun stop() {
        running = false
        val p = provider
        val a = analysis
        if (p != null && a != null) {
            try { p.unbind(a) } catch (_: Exception) {}
        }
        analysis = null
    }

    fun close() {
        stop()
        exec.execute {
            landmarker?.close()
            landmarker = null
        }
        exec.shutdown()
    }

    private fun create(): FaceLandmarker {
        fun build(d: Delegate): FaceLandmarker = FaceLandmarker.createFromOptions(
            ctx,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setModelAssetPath("gaze/models/face_landmarker.task")
                        .setDelegate(d)
                        .build()
                )
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .build()
        )
        return try { build(Delegate.GPU) } catch (e: Throwable) { build(Delegate.CPU) }
    }

    private fun analyze(img: ImageProxy) {
        try {
            val lm = landmarker ?: return
            if (!running) return
            val bmp = img.toBitmap()
            val rot = img.imageInfo.rotationDegrees
            val upright = if (rot != 0) {
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot.toFloat()) }, false)
            } else bmp
            var ts = SystemClock.uptimeMillis()
            if (ts <= lastTs) ts = lastTs + 1
            lastTs = ts
            val res = lm.detectForVideo(BitmapImageBuilder(upright).build(), ts)
            onFeatures(Features.extract(res, upright.width.toDouble() / upright.height))
        } catch (_: Throwable) {
        } finally {
            img.close()
        }
    }
}

class Features(
    val v: DoubleArray,
    val yaw: Double,
    val bl: Double,
    val br: Double,
    val blink: Double,
    val eyeW: Double,
    val cx: Double,
    val cy: Double,
) {
    fun toJson(): String = JSONObject().apply {
        put("face", true)
        put("v", JSONArray().apply { v.forEach { put(it) } })
        put("yaw", yaw)
        put("bl", bl)
        put("br", br)
        put("blink", blink)
        put("eyeW", eyeW)
        put("cx", cx)
        put("cy", cy)
    }.toString()

    companion object {
        private class Eye(val x: Double, val y: Double, val open: Double, val w: Double)

        private fun fin(d: Double) = if (d.isFinite()) d else 0.0

        fun extract(r: FaceLandmarkerResult, asp: Double): Features? {
            val faces = r.faceLandmarks()
            if (faces.isEmpty()) return null
            val l = faces[0]
            if (l.size < 478) return null
            fun px(i: Int) = l[i].x() * asp
            fun py(i: Int) = l[i].y().toDouble()

            fun eye(ir: Int, a: Int, b: Int, t: Int, d: Int): Eye {
                val ux = px(b) - px(a)
                val uy = py(b) - py(a)
                val w = hypot(ux, uy).let { if (it < 1e-6) 1e-6 else it }
                val nx = -uy / w
                val ny = ux / w
                val rx = px(ir) - (px(a) + px(b)) / 2
                val ry = py(ir) - (py(a) + py(b)) / 2
                return Eye(
                    (rx * ux + ry * uy) / (w * w),
                    (rx * nx + ry * ny) / w,
                    hypot(px(t) - px(d), py(t) - py(d)) / w,
                    w,
                )
            }

            val re = eye(468, 33, 133, 159, 145)
            val le = eye(473, 362, 263, 386, 374)

            val bs = HashMap<String, Double>()
            val shapes = r.faceBlendshapes().orElse(null)
            if (shapes != null && shapes.isNotEmpty()) {
                for (c in shapes[0]) bs[c.categoryName()] = c.score().toDouble()
            }
            fun b(n: String) = bs[n] ?: 0.0

            val m = r.facialTransformationMatrixes().orElse(null)?.firstOrNull()
            val head = if (m != null && m.size >= 16) {
                doubleArrayOf(m[8].toDouble(), m[9].toDouble(), m[12] / 10.0, m[13] / 10.0, m[14] / 10.0)
            } else DoubleArray(5)

            // 고개를 돌려도 덜 흔들리게: 눈동자 위치를 '얼굴 기준 축'으로 다시 재요 (웹 fit.js와 같은 계산)
            fun p3(i: Int) = doubleArrayOf(l[i].x() * asp, l[i].y().toDouble(), l[i].z() * asp)
            fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
            fun dot3(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
            fun nrm(a: DoubleArray): DoubleArray {
                val n = kotlin.math.sqrt(dot3(a, a)).let { if (it < 1e-9) 1e-9 else it }
                return doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
            }
            val hx = nrm(sub(p3(263), p3(33)))
            val dd = sub(p3(152), p3(10))
            val kk = dot3(dd, hx)
            val hy = nrm(doubleArrayOf(dd[0] - kk * hx[0], dd[1] - kk * hx[1], dd[2] - kk * hx[2]))
            val hz = doubleArrayOf(hx[1] * hy[2] - hx[2] * hy[1], hx[2] * hy[0] - hx[0] * hy[2], hx[0] * hy[1] - hx[1] * hy[0])
            fun he(ir: Int, a: Int, b: Int): DoubleArray {
                val pa = p3(a); val pb = p3(b)
                val w = kotlin.math.sqrt(dot3(sub(pb, pa), sub(pb, pa))).let { if (it < 1e-6) 1e-6 else it }
                val r = sub(p3(ir), doubleArrayOf((pa[0] + pb[0]) / 2, (pa[1] + pb[1]) / 2, (pa[2] + pb[2]) / 2))
                return doubleArrayOf(dot3(r, hx) / w, dot3(r, hy) / w)
            }
            val hr = he(468, 33, 133)
            val hl = he(473, 362, 263)

            val v = doubleArrayOf(
                re.x, re.y, re.open, le.x, le.y, le.open,
                b("eyeLookUpLeft"), b("eyeLookDownLeft"), b("eyeLookInLeft"), b("eyeLookOutLeft"),
                b("eyeLookUpRight"), b("eyeLookDownRight"), b("eyeLookInRight"), b("eyeLookOutRight"),
                head[0], head[1], head[2], head[3], head[4],
                px(1), py(1), (re.w + le.w) / 2,
                hr[0], hr[1], hl[0], hl[1], hz[0], hz[1],
            ).map { fin(it) }.toDoubleArray()

            // 고개 좌우 각도(대략, 도) — 웹 버전과 같은 계산
            val eax = px(33); val eay = py(33); val ebx = px(263); val eby = py(263)
            val ux = ebx - eax; val uy = eby - eay
            val span2 = (ux * ux + uy * uy).let { if (it < 1e-6) 1e-6 else it }
            val yp = ((px(1) - (eax + ebx) / 2) * ux + (py(1) - (eay + eby) / 2) * uy) / span2
            val yaw = Math.toDegrees(kotlin.math.asin((yp / 0.3).coerceIn(-1.0, 1.0)))

            return Features(
                v,
                fin(yaw),
                fin(b("eyeBlinkLeft")),
                fin(b("eyeBlinkRight")),
                fin((b("eyeBlinkLeft") + b("eyeBlinkRight")) / 2),
                fin((re.w + le.w) / 2),
                l[1].x().toDouble(),
                l[1].y().toDouble(),
            )
        }
    }
}
