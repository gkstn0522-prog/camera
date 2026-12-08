package com.funapp.gazeheatmap

import android.Manifest
import android.app.AlertDialog
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var engine: GazeEngine
    private var fileCb: ValueCallback<Array<Uri>>? = null

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCb?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileCb = null
    }

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) engine.start() else camError("카메라 권한이 필요해요. 설정에서 카메라를 허용해 주세요.")
    }

    private val notiPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        engine = GazeEngine(this, this,
            onFeatures = { f ->
                val json = f?.toJson() ?: "{\"face\":false}"
                web.post { web.evaluateJavascript("window.__gazeFrame&&window.__gazeFrame($json)", null) }
            },
            onError = { msg -> runOnUiThread { camError(msg) } })

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?,
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                pickImage.launch("image/*")
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "GazeNative")
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/gaze/index.html")
        checkUpdate()
    }

    /* ---------- 새 버전 알림: GitHub에 올라간 최신 번호와 비교해요 ---------- */
    private val apkUrl = "https://github.com/gkstn0522-prog/camera/releases/download/apk-latest/gaze-heatmap.apk"
    private val verUrl = "https://github.com/gkstn0522-prog/camera/releases/download/apk-latest/version.txt"

    private fun currentVersion(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    private fun checkUpdate() {
        Thread {
            try {
                val c = URL(verUrl).openConnection() as HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 5000; c.instanceFollowRedirects = true
                val latest = c.inputStream.bufferedReader().use { it.readText() }.trim().toLong()
                c.disconnect()
                val prefs = getSharedPreferences("gaze", MODE_PRIVATE)
                if (latest > currentVersion() && prefs.getLong("skipVer", 0) != latest) {
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        AlertDialog.Builder(this)
                            .setTitle("새 버전이 있어요 (1.$latest)")
                            .setMessage("지금 받아서 설치할까요? 받은 파일을 누르면 기존 앱 위에 업데이트돼요. 보정 기록은 그대로 남아요.")
                            .setPositiveButton("받기") { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkUrl))) }
                            .setNegativeButton("나중에", null)
                            .setNeutralButton("이 버전 건너뛰기") { _, _ -> prefs.edit().putLong("skipVer", latest).apply() }
                            .show()
                    }
                }
            } catch (_: Exception) {
                // 인터넷이 없거나 아직 올라간 버전이 없으면 조용히 넘어가요
            }
        }.start()
    }

    override fun onDestroy() {
        engine.close()
        web.destroy()
        super.onDestroy()
    }

    private fun camError(msg: String) {
        val q = JSONObject.quote(msg)
        web.evaluateJavascript("window.__gazeCamError&&window.__gazeCamError($q)", null)
    }

    private fun startCamera() {
        // 다른 앱 모드가 켜져 있으면 카메라를 넘겨받기 위해 먼저 꺼요
        if (GazeService.running) stopService(Intent(this, GazeService::class.java))
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            engine.start()
        } else {
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startFloating(showDot: Boolean, dotJson: String) {
        if (GazeModel.load(this) == null) {
            toast("먼저 보정해 주세요.")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast("'다른 앱 위에 표시'를 허용한 뒤, 다시 눌러 주세요.")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            camPerm.launch(Manifest.permission.CAMERA)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notiPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        engine.stop()
        val i = Intent(this, GazeService::class.java).putExtra("dot", showDot).putExtra("dotStyle", dotJson)
        ContextCompat.startForegroundService(this, i)
        toast("떠 있는 👁 버튼을 눌러 기록을 켜고 끄세요.")
        moveTaskToBack(true)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    inner class Bridge {
        @JavascriptInterface
        fun startCamera() = runOnUiThread { this@MainActivity.startCamera() }

        @JavascriptInterface
        fun stopCamera() = runOnUiThread { engine.stop() }

        @JavascriptInterface
        fun saveModel(json: String) = GazeModel.save(this@MainActivity, json)

        @JavascriptInterface
        fun startFloating(showDot: Boolean, dotJson: String) = runOnUiThread { this@MainActivity.startFloating(showDot, dotJson) }
    }
}
