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
import android.webkit.JsResult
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var web: WebView
    private var keepSplash = true
    /** 等待用户在文件选择器里挑完的回调；必须持有到 onActivityResult */
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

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
                if (!AuxActivity.handles(target)) return false
                startActivity(
                    Intent(this@MainActivity, AuxActivity::class.java)
                        .putExtra(AuxActivity.EXTRA_URL, target)
                )
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.offline.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.offline.visibility = View.GONE
                WebHolder.markLoaded()
                keepSplash = false
                view?.let { Prefs.setLastUrl(this@MainActivity, it.url ?: "") }
                // 折叠屏展开/收起后补一次沉浸
                applyInsets()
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
                // 只在主文档失败时显示离线页，子资源失败不打扰
                if (request?.isForMainFrame != true) return
                keepSplash = false
                showOffline()
            }
        }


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

    /** 断开网络时的友好页：先尝试重试，再不行给说明 */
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
