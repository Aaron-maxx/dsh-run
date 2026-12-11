package site.yuyu.dshrun

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.content.ActivityNotFoundException
import android.net.Uri
import android.webkit.HttpAuthHandler
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import site.yuyu.dshrun.databinding.ActivityMainBinding

private const val REQ_FILE = 1001

/** 页面过渡动画时长：150~250ms 之间手感最好，长了显慢 */
private const val FADE_MS = 180L

/** 淡出后最迟多久强制淡回，防止加载被取消时页面卡在半透明 */
private const val FADE_RESTORE_MS = 800L

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var web: WebView
    private var keepSplash = true
    /** 等待用户在文件选择器里挑完的回调；必须持有到 onActivityResult */
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    /** 本次进程内版本检测是否已做过，防止清缓存重载后再次触发形成循环 */
    private var versionCheckDone = false
    /** WebView 媒体权限桥（麦克风/摄像头）。2026-12-11 加，此前完全没有。 */
    private lateinit var mediaPerms: MediaPermissionBridge

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super 之前：闪屏一直留到页面首帧出现，避免白屏
        val splash = installSplashScreen()
        splash.setKeepOnScreenCondition { keepSplash }

        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        web = WebHolder.ensure(this)
        mediaPerms = MediaPermissionBridge(this)
        wireWeb()
        attachWeb()
        applyInsets()

        // 返回键只做「后退」：能退就退，退不动就停在原地，不退出 App
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack()
            }
        })

        ShortcutRouter.register(this)

        if (savedInstanceState == null || !WebHolder.isLoaded) {
            val target = ShortcutRouter.urlFromIntent(intent) ?: Prefs.startUrl(this)
            web.loadUrl(target)
        } else {
            keepSplash = false
        }
    }

    private fun attachWeb() {
        (web.parent as? ViewGroup)?.removeView(web)
        binding.webSlot.addView(
            web,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun wireWeb() {
        // WebChromeClient 必须设置：没有它，<input type=file> 点了没反应，
        // 页面里的 confirm()/alert() 也不会弹，dsh 的「中止对话」按钮就点不动。
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                val intent = fileChooserParams?.createIntent() ?: android.content.Intent(
                    android.content.Intent.ACTION_GET_CONTENT
                ).apply { type = "*/*" }
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQ_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    pendingFileCallback = null
                    false
                }
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result ?: return false
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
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
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("好") { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            /**
             * 2026-12-11 加：网页弹输入框。此前没实现，页面会卡住等一个永远不来的结果。
             * 返回值必须是 Boolean（git c063588 修过这个坑）。
             */
            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result ?: return false
                val input = android.widget.EditText(this@MainActivity).apply {
                    setSingleLine()
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                }
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton("确定") { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton("取消") { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            /**
             * 2026-12-11 加：网页请求麦克风/摄像头。
             *
             * 此前完全没实现 —— Manifest 声明了 RECORD_AUDIO 却从没申请运行时权限，
             * WebView 的请求无人应答被静默拒绝，所以语音输入必然用不了。
             */
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                mediaPerms.handle(request)
            }

            /**
             * 2026-12-11 加：定位请求。
             *
             * dsh 不用定位，所以**不申请 ACCESS_FINE_LOCATION**（避免多余隐私声明），
             * 直接优雅拒绝。必须调用 invoke，否则页面会挂起等权限结果。
             */
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }
        }

        web.webViewClient = object : WebViewClient() {
            /**
             * /search 和 /ask 交给独立的 AuxActivity，主 WebView 原地不动。
             *
             * nginx 注入的按钮带 target="_blank"，但主 WebView 没开
             * setSupportMultipleWindows + onCreateWindow，WebView 会把它当同窗口导航，
             * 主界面那 1.9 MB 前端就被卸载了，返回时得重新下载解析。
             * 这里把这两类 URL 吃掉，用 Intent 起独立窗口，主界面完全不参与导航。
             */
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // 只拦主框架导航：子 iframe 里出现 /search 不该把整个窗口顶走
                if (request?.isForMainFrame != true) return false
                val target = request.url?.toString()

                // ① /search、/ask → 独立小窗。这一段是原有行为，一字未改。
                if (AuxActivity.handles(target)) {
                    startActivity(
                        Intent(this@MainActivity, AuxActivity::class.java)
                            .putExtra(AuxActivity.EXTRA_URL, target)
                    )
                    return true
                }

                // ② 自己的域名 → 原地导航（返回 false 让 WebView 自己加载）
                if (UrlRouter.isOwnUrl(target)) return false

                // ③ 其他 http/https 以及 mailto:/tel: 等 → 交给系统。
                //    2026-12-11 加：此前这里直接 return false，外部链接会在
                //    WebView 里原地导航，把 dsh 前端卸载掉，返回时重新下载解析。
                //    openExternal 内部 try/catch，没有应用能处理时返回 false，
                //    此时仍留在 WebView 里，不会「点了没反应」也不会崩。
                return UrlRouter.openExternal(this@MainActivity, target)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.offline.visibility = View.GONE
                // 页面切换过渡：内容淡出到 0.35 再淡回，让人感到「在换页」而不是硬跳。
                // 首屏那次不加：闪屏刚撤就淡入淡出会显得更慢。
                if (WebHolder.isLoaded) {
                    fadeContent(to = 0.35f)
                    // 保险：加载被取消时 onPageFinished 不一定来，800ms 后强制淡回，
                    // 否则页面会一直卡在半透明状态。
                    binding.webSlot.postDelayed(fadeRestore, FADE_RESTORE_MS)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.offline.visibility = View.GONE
                hideOfflineBar()
                WebHolder.markLoaded()
                keepSplash = false
                binding.webSlot.removeCallbacks(fadeRestore)
                fadeContent(to = 1f)
                view?.let { Prefs.setLastUrl(this@MainActivity, it.url ?: "") }
                // 折叠屏展开/收起后补一次沉浸
                applyInsets()
                // 页面加载完成后检查服务器版本，变了就清缓存重载
                checkServerVersion(view)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                handler ?: return
                // nginx basic auth：先试已保存的凭据，没有就问用户
                val saved = Prefs.credentials(this@MainActivity)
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
                // 只在主文档失败时处理，子资源失败不打扰
                if (request?.isForMainFrame != true) return
                keepSplash = false
                fadeContent(to = 1f)
                // 有旧内容 → 只压一条提示条，让用户还能滚动看缓存；
                // 真的空白（首次打开就断网）→ 才整页覆盖
                if (hasRenderableContent()) {
                    showOfflineBar()
                } else {
                    showOffline()
                }
            }

            /**
             * 2026-12-11 加：WebView 渲染进程崩溃。
             *
             * 不处理的话页面就白着，用户必须杀 App 重开。
             *
             * 铁律：**绝对不能碰已经死掉的 WebView**。这里只做三件事——
             * 丢弃单例引用（WebHolder.detach，内部不调 destroy）、
             * 把它从视图树摘掉、重建一个干净的。返回 true 表示已处理，
             * 否则系统会直接杀掉整个进程。
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // 先摘引用：之后任何代码再拿 WebHolder.web 都会得到 null，而不是死对象
                WebHolder.detach()
                runCatching { (view?.parent as? ViewGroup)?.removeView(view) }
                runCatching { binding.webSlot.removeAllViews() }
                keepSplash = false
                DownloadBridge.toast(this@MainActivity, "页面异常，正在恢复…")
                try {
                    val fresh = WebHolder.ensure(this@MainActivity)
                    web = fresh
                    wireWeb()
                    attachWeb()
                    fresh.loadUrl(Prefs.lastUrl(this@MainActivity))
                } catch (t: Throwable) {
                    DownloadBridge.toast(this@MainActivity, "恢复失败，请重开应用")
                }
                return true
            }
        }


    }

    /**
     * 检查服务器版本，变了就清 WebView 的 HTTP 缓存并重载。
     *
     * 为什么需要：App 用 LOAD_CACHE_ELSE_NETWORK，HTML 本身不带缓存头，
     * 但 /dsh/assets/ 现在带了 immutable 长缓存。dsh 升级后旧 HTML 指向的
     * 旧 hash 资源在服务器上已删除，就会白屏。
     *
     * 版本号从页面里取（dsh 会在 HTML 内联 __DSH_BOOT__ 之类的地方带 "version"），
     * 拿不到就静默跳过——断网、页面结构变化都不该阻塞启动。
     *
     * 只清 HTTP 缓存，**不清** cookie、localStorage、basic auth 凭据。
     */
    private fun checkServerVersion(view: WebView?) {
        if (view == null) return
        // 重载后 onPageFinished 会再来一次，防重入避免死循环
        if (versionCheckDone) return
        versionCheckDone = true

        val js = """
            (function(){
              try {
                var m = document.documentElement.innerHTML.match(/"version"\s*:\s*"([^"]+)"/);
                if (m) return m[1];
                if (window.__DSH_BOOT__ && window.__DSH_BOOT__.version) return String(window.__DSH_BOOT__.version);
                return "";
              } catch (e) { return ""; }
            })()
        """.trimIndent()

        view.evaluateJavascript(js) { raw ->
            val v = raw?.trim()?.trim('"')?.takeIf { it.isNotBlank() && it != "null" }
            if (v.isNullOrBlank()) {
                // 拿不到版本（断网、页面结构变化）：静默跳过，下次启动再试
                versionCheckDone = false
                return@evaluateJavascript
            }
            val ctx = this@MainActivity
            val saved = Prefs.serverVersion(ctx)
            when {
                // 首次安装：只记下，不清缓存
                saved == null -> Prefs.setServerVersion(ctx, v)
                // 版本变了：清 HTTP 缓存后重载一次
                saved != v -> {
                    Prefs.setServerVersion(ctx, v)
                    clearHttpCacheAndReload()
                }
                // 没变：什么都不做
            }
        }
    }

    /**
     * 只清 HTTP 缓存，保留登录状态。
     *
     * 清：WebView 的 HTTP 缓存（资源文件）
     * 不清：CookieManager（basic auth 的会话）、WebStorage（localStorage/sessionStorage）、
     *      Prefs 里的 basic auth 账号密码 —— 否则每次升级都要重新输密码。
     */
    private fun clearHttpCacheAndReload() {
        runCatching { web.clearCache(true) }
        // 重载：此时缓存已空，会重新拉取当前版本的资源
        val target = Prefs.lastUrl(this)
        web.loadUrl(target)
    }

    /** basic auth 登录框：账号密码存起来，下次自动用 */
    private fun showLoginDialog(handler: HttpAuthHandler) {
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val user = android.widget.EditText(this).apply {
            hint = "用户名"; setSingleLine()
            setText(Prefs.credentials(this@MainActivity)?.first ?: "")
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

    /**
     * 页面上是否还有能看的东西。
     *
     * 判断依据：WebView 里已经渲染过内容（isLoaded）且当前 URL 不是空白页。
     * 这是「断网时还能看上次内容」的前提——有内容就只提示，不整页覆盖。
     */
    private fun hasRenderableContent(): Boolean {
        if (!WebHolder.isLoaded) return false
        val u = web.url ?: return false
        return !u.startsWith("about:") && u != "data:text/html,"
    }

    /** 页面内容整体淡入淡出，给换页一点过渡感 */
    private fun fadeContent(to: Float) {
        binding.webSlot.animate()
            .alpha(to)
            .setDuration(FADE_MS)
            .start()
    }

    /** 兜底：加载被取消时把透明度拉回 1.0，避免页面停在半透明 */
    private val fadeRestore = Runnable {
        binding.webSlot.animate().cancel()
        binding.webSlot.alpha = 1f
    }

    /** 顶部离线提示条：不遮挡内容，可继续滚动看缓存 */
    private fun showOfflineBar() {
        binding.offlineBar.visibility = View.VISIBLE
        binding.offlineBar.alpha = 0f
        binding.offlineBar.animate().alpha(1f).setDuration(FADE_MS).start()
        binding.offlineBarRetry.setOnClickListener {
            hideOfflineBar()
            web.loadUrl(Prefs.lastUrl(this))
        }
    }

    private fun hideOfflineBar() {
        if (binding.offlineBar.visibility == View.VISIBLE) {
            binding.offlineBar.animate().alpha(0f).setDuration(FADE_MS)
                .withEndAction { binding.offlineBar.visibility = View.GONE }
                .start()
        }
    }

    /** 整页离线页：只在确实没有内容可显示时用 */
    private fun showOffline() {
        binding.offline.visibility = View.VISIBLE
        binding.offlineRetry.setOnClickListener {
            binding.offline.visibility = View.GONE
            web.loadUrl(Prefs.lastUrl(this))
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            // 顶部让出状态栏，底部让出导航条
            binding.webSlot.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        val night = resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    @Deprecated("startActivityForResult 的配套回调，WebView 文件选择器专用")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE) {
            val cb = pendingFileCallback
            pendingFileCallback = null
            if (cb == null) return
            val uris: Array<Uri>? = when {
                resultCode != RESULT_OK || data == null -> null
                data.clipData != null -> {
                    val clip = data.clipData!!
                    Array(clip.itemCount) { clip.getItemAt(it).uri }
                }
                data.data != null -> arrayOf(data.data!!)
                else -> null
            }
            cb.onReceiveValue(uris)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** 2026-12-11 加：把系统权限结果转给媒体桥，由它去 grant/deny WebView 的请求。 */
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
        // 不能留一个永远等不到结果的 pending 请求
        if (::mediaPerms.isInitialized) mediaPerms.release()
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        ShortcutRouter.urlFromIntent(intent)?.let { web.loadUrl(it) }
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
}
