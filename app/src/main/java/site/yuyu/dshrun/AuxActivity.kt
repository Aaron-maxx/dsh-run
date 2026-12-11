package site.yuyu.dshrun

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.webkit.HttpAuthHandler
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 「会话搜索」和「问一句」的独立浏览窗口。
 *
 * 为什么单独开一个 Activity 而不是复用主 WebView：
 * nginx 注入的两个按钮带 target="_blank"，而主 WebView 没开
 * setSupportMultipleWindows + onCreateWindow，WebView 会把它当同窗口导航，
 * 主界面那 1.9 MB 前端就被卸载了，返回时必须重新下载解析。
 *
 * 这里自持一个 WebView（**不复用 WebHolder**——那是主界面的进程级单例，
 * 复用会把主界面顶掉），主 WebView 完全不动，返回时原地保留。
 */
class AuxActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "site.yuyu.dshrun.extra.AUX_URL"

        /** 判断一个 URL 是否该交给 AuxActivity 打开（/search 或 /ask） */
        fun handles(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val path = runCatching { java.net.URI(url).path ?: "" }.getOrDefault("")
            return path == "/search" || path.startsWith("/search/") ||
                path == "/ask" || path.startsWith("/ask/")
        }
    }

    private lateinit var web: WebView
    private lateinit var root: android.widget.FrameLayout
    /** WebView 媒体权限桥（麦克风/摄像头）。2026-12-11 加。 */
    private lateinit var mediaPerms: MediaPermissionBridge

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // padding 加在容器上，不加在 WebView 上：给 WebView 加 padding 会让它的
        // 渲染视口和实际显示区域错位，滚动与命中区域会歪。
        root = android.widget.FrameLayout(this)
        web = WebView(this)
        root.addView(
            web,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        applyInsets()
        mediaPerms = MediaPermissionBridge(this)
        wireWeb()

        // 返回键：能后退就后退，退到底回主界面
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        val url = intent.getStringExtra(EXTRA_URL)
        if (savedInstanceState == null) {
            if (url.isNullOrBlank()) {
                finish()
            } else {
                web.loadUrl(url)
            }
            // 进场动画：只在首次创建时播，配置变更重建不重播
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.aux_in, R.anim.hold)
        }
    }

    override fun finish() {
        super.finish()
        // 退场动画：与进场配套，主界面在下面淡入回来
        @Suppress("DEPRECATION")
        overridePendingTransition(R.anim.hold, R.anim.aux_out)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun wireWeb() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString + " DshRun/1.0"
        }
        web.setBackgroundColor(0xFFFFFFFF.toInt())
        web.isVerticalScrollBarEnabled = false
        // 2026-12-11：独立窗口同样挂下载桥，否则 /search、/ask 里的下载仍是死路。
        // 只追加这一行，上面的 WebSettings 一项未动。
        DownloadBridge.attach(web)

        // onJsAlert / onJsConfirm 必须返回 Boolean（写成 Unit 会编译报错）
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result ?: return false
                androidx.appcompat.app.AlertDialog.Builder(this@AuxActivity)
                    .setMessage(message)
                    .setPositiveButton("确定") { _, _ -> result.confirm() }
                    .setNegativeButton("取消") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result ?: return false
                androidx.appcompat.app.AlertDialog.Builder(this@AuxActivity)
                    .setMessage(message)
                    .setPositiveButton("好") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            /** 2026-12-11 加：网页输入框。返回值必须是 Boolean。 */
            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result ?: return false
                val input = android.widget.EditText(this@AuxActivity).apply {
                    setSingleLine()
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                }
                androidx.appcompat.app.AlertDialog.Builder(this@AuxActivity)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton("确定") { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton("取消") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            /** 2026-12-11 加：麦克风/摄像头请求，转给媒体权限桥。 */
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                mediaPerms.handle(request)
            }

            /** 2026-12-11 加：定位直接拒绝（dsh 不用定位，不申请定位权限）。 */
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }
        }

        web.webViewClient = object : WebViewClient() {
            /**
             * 独立窗口里的外部链接也交给系统浏览器。
             *
             * 2026-12-11 加：此前 AuxActivity 完全没有重写这个方法，
             * 所以在 /search 或 /ask 窗口里点外部链接会原地覆盖掉搜索页，
             * 返回时又得重新加载。
             *
             * 这里不再判 /search 与 /ask：已经在独立窗口里了，再开一个没有意义。
             */
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (request?.isForMainFrame != true) return false
                val target = request.url?.toString()
                if (UrlRouter.isOwnUrl(target)) return false
                return UrlRouter.openExternal(this@AuxActivity, target)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {}

            override fun onPageFinished(view: WebView?, url: String?) {}

            /** /search 和 /ask 站点的 basic auth：复用主界面存好的凭据，没有就问 */
            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                handler ?: return
                val saved = Prefs.credentials(this@AuxActivity)
                if (saved != null) {
                    handler.proceed(saved.first, saved.second)
                } else {
                    showLoginDialog(handler)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                // 子资源失败不打扰
            }

            /**
             * 2026-12-11 加：渲染进程崩溃。
             *
             * AuxActivity 的 WebView 是自己持有的、不经过 WebHolder，所以这里直接
             * 丢弃这个实例并重建，不去碰已经死掉的对象。返回 true 表示已处理。
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                runCatching { (view?.parent as? android.view.ViewGroup)?.removeView(view) }
                runCatching { root.removeAllViews() }
                DownloadBridge.toast(this@AuxActivity, "页面异常，正在恢复…")
                val last = view?.url
                try {
                    val fresh = WebView(this@AuxActivity)
                    web = fresh
                    root.addView(
                        fresh,
                        android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                    wireWeb()
                    fresh.loadUrl(last ?: intent.getStringExtra(EXTRA_URL) ?: "about:blank")
                } catch (t: Throwable) {
                    DownloadBridge.toast(this@AuxActivity, "恢复失败，请关闭窗口重开")
                }
                return true
            }
        }
    }

    /** 与主界面同一套 basic auth 登录框，凭据存同一处 */
    private fun showLoginDialog(handler: HttpAuthHandler) {
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val user = android.widget.EditText(this).apply {
            hint = "用户名"; setSingleLine()
            setText(Prefs.credentials(this@AuxActivity)?.first ?: "")
        }
        val pass = android.widget.EditText(this).apply {
            hint = "密码"; setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(user)
        layout.addView(pass)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("需要登录")
            .setMessage("dsh 站点的访问密码")
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton("登录") { _, _ ->
                val u = user.text.toString()
                val p = pass.text.toString()
                Prefs.setCredentials(this, u, p)
                handler.proceed(u, p)
            }
            .setNegativeButton("取消") { _, _ -> handler.cancel() }
            .show()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val night = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        web.resumeTimers()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    /** 2026-12-11 加：把系统权限结果转给媒体桥。 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == MediaPermissionBridge.REQ_MEDIA) {
            mediaPerms.onRequestPermissionsResult(requestCode, grantResults)
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onDestroy() {
        // 先放掉 pending 权限请求，再销毁 WebView
        if (::mediaPerms.isInitialized) mediaPerms.release()
        // 独立 WebView 随 Activity 销毁；主界面那个单例不受影响
        runCatching {
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.stopLoading()
            web.destroy()
        }
        super.onDestroy()
    }
}
