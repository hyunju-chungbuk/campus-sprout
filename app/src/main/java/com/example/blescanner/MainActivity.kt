package com.example.blescanner

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.webkit.WebViewAssetLoader
import com.example.blescanner.bridge.BridgeHost
import com.example.blescanner.bridge.CollectionError
import com.example.blescanner.bridge.JsCallbacks
import com.example.blescanner.bridge.JsSink
import com.example.blescanner.bridge.WebAppBridge
import com.example.blescanner.collection.CollectionViewModel
import com.example.blescanner.location.CollectionPermissions

/**
 * WebView 게임을 띄운다. 수집은 [CollectionViewModel] 에 있으므로 이 Activity 안에서 페이지를
 * 옮겨도 수집이 이어지고, Activity 가 끝나면(앱 종료) 멈춘다 (NFR-01, NFR-02).
 */
class MainActivity : AppCompatActivity(), BridgeHost {

    private val model: CollectionViewModel by viewModels()
    private lateinit var webView: WebView
    private lateinit var jsSink: JsSink

    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .setDomain(AppConfig.ASSET_HOST)
            .setHttpAllowed(true)
            .addPathHandler(AppConfig.ASSET_PATH, WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasScanPermission()) {
            startIfBluetoothReady()
        } else {
            model.controller.reportStartError(CollectionError.PERMISSION_DENIED)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        applySystemBarInsets(findViewById(R.id.webContainer))
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.webViewClient = GameWebViewClient()
        webView.addJavascriptInterface(
            WebAppBridge(this, model.controller, model.clientIds::get),
            WebAppBridge.NAME
        )

        jsSink = JsSink { script -> runOnUiThread { webView.evaluateJavascript(script, null) } }
        model.controller.js = jsSink

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isHomePage(webView.url)) {
                    webView.evaluateJavascript("typeof window.dismissHomeSheet === 'function' && window.dismissHomeSheet()") { handled ->
                        if (handled != "true") navigateBack()
                    }
                } else {
                    navigateBack()
                }
            }

            private fun navigateBack() {
                if (isFinishing || isDestroyed) return
                if (webView.canGoBack()) webView.goBack()
                else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            loadStartPage()
        }
    }

    private fun applySystemBarInsets(container: View) {
        WindowCompat.getInsetsController(window, container).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val handled = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safe = insets.getInsets(handled)
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsetsCompat.Builder(insets).setInsets(handled, Insets.NONE).build()
        }
        ViewCompat.requestApplyInsets(container)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        // 화면 회전 등으로 다시 만들어질 때는 수집을 유지하고, 앱을 끝낼 때만 멈춘다.
        if (isFinishing) model.controller.shutdown()
        if (model.controller.js === jsSink) {
            model.controller.setBleDiagnosticsVisible(false)
            model.controller.js = null
        }
        webView.removeJavascriptInterface(WebAppBridge.NAME)
        webView.destroy()
        super.onDestroy()
    }

    // ---- BridgeHost ----

    override fun requestStartCollection() {
        if (model.controller.isCollecting) {
            model.controller.start() // 현재 상태를 다시 알린다
            return
        }
        if (hasScanPermission()) {
            startIfBluetoothReady()
        } else {
            val permissions = (scanPermissions() + CollectionPermissions.location).distinct()
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    override fun hasPage(page: String): Boolean = assetExists(page)

    override fun openPage(page: String) {
        if (page == AppConfig.HOME_PAGE) {
            val history = webView.copyBackForwardList()
            val previousHome = (history.currentIndex downTo 0).firstOrNull { index ->
                isHomePage(history.getItemAtIndex(index).url)
            }
            if (previousHome != null) {
                val steps = previousHome - history.currentIndex
                if (steps != 0) webView.goBackOrForward(steps)
                return
            }
        }
        webView.loadUrl(assetUrl(page))
    }

    override fun finishScreen() {
        if (webView.canGoBack()) webView.goBack() else webView.loadUrl(assetUrl(AppConfig.HOME_PAGE))
    }

    override fun showNotice(text: String) {
        jsSink.run(JsCallbacks.setNoticeScript(text))
    }

    override fun onResume() {
        super.onResume()
        // 다른 앱(설정, 블루투스 켜기 등)에서 돌아왔을 때 홈 화면이면 서버 데이터를 다시 읽게 한다.
        if (isHomePage(webView.url)) jsSink.run(JsCallbacks.refreshAllScript())
    }

    // ---- 보조 함수 ----

    // hasScanPermission() 으로 BLUETOOTH_CONNECT(S 이상) 를 확인한 뒤에만 호출되고, SecurityException 도 처리한다.
    @SuppressLint("MissingPermission")
    private fun startIfBluetoothReady() {
        val enabled = try {
            getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        } catch (_: SecurityException) {
            model.controller.reportStartError(CollectionError.PERMISSION_DENIED)
            return
        }
        if (!enabled) {
            model.controller.reportStartError(CollectionError.BLUETOOTH_OFF)
            try {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: SecurityException) {
                // 권한이 없음. JS 에는 이미 BLUETOOTH_OFF 를 알렸다.
            } catch (_: android.content.ActivityNotFoundException) {
                // 시스템 대화상자가 없음. JS 에는 이미 BLUETOOTH_OFF 를 알렸다.
            }
            return
        }
        model.controller.start()
    }

    private fun loadStartPage() {
        val start = AppConfig.webStartUrl
        val uri = Uri.parse(start)
        val assetPrefix = AppConfig.ASSET_PATH
        if (uri.host == AppConfig.ASSET_HOST && uri.path?.startsWith(assetPrefix) == true &&
            !assetExists(uri.path!!.removePrefix(assetPrefix))
        ) {
            webView.loadDataWithBaseURL(
                null,
                "<html><body style='font-family:sans-serif;padding:24px'>" +
                    "<h3>web/ 게임 파일이 없습니다</h3><p>${uri.path} 를 web/ 폴더에 추가하세요.</p>" +
                    "</body></html>",
                "text/html", "utf-8", null
            )
            return
        }
        webView.loadUrl(start)
    }

    private fun assetUrl(page: String) = "http://${AppConfig.ASSET_HOST}${AppConfig.ASSET_PATH}$page"

    private fun isHomePage(url: String?): Boolean {
        val uri = url?.let(Uri::parse) ?: return false
        return uri.lastPathSegment == AppConfig.HOME_PAGE ||
            url.substringBefore('#').substringBefore('?') == AppConfig.webStartUrl
    }

    private fun assetExists(path: String): Boolean = try {
        assets.open(path).close()
        true
    } catch (_: java.io.IOException) {
        false
    }

    private fun scanPermissions(): List<String> = CollectionPermissions.scan(Build.VERSION.SDK_INT)

    private fun hasScanPermission(): Boolean = scanPermissions().all {
        ActivityCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    /** 번들된 web/ 파일을 제공하고, 페이지(와 JS 브리지)를 신뢰할 수 있는 주소에만 머물게 한다. */
    private inner class GameWebViewClient : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            model.controller.setBleDiagnosticsVisible(false)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            // 홈 화면으로 돌아왔을 때 화면이 미션·식물 상태를 다시 읽게 한다.
            if (isHomePage(url)) jsSink.run(JsCallbacks.refreshAllScript())
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            assetLoader.shouldInterceptRequest(request.url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val host = request.url.host
            val trusted = host == AppConfig.ASSET_HOST || host == Uri.parse(AppConfig.serverBaseUrl).host ||
                host == Uri.parse(AppConfig.webStartUrl).host
            return !trusted
        }
    }
}
