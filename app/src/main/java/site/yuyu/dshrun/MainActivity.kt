package site.yuyu.dshrun

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import site.yuyu.dshrun.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var web: WebView
    private var keepSplash = true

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

        binding.swipe.setColorSchemeColors(0xFF2E7FC1.toInt())
        binding.swipe.setOnRefreshListener { web.reload() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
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
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                binding.swipe.isRefreshing = true
                binding.offline.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.swipe.isRefreshing = false
                binding.offline.visibility = View.GONE
                WebHolder.markLoaded()
                keepSplash = false
                view?.let { Prefs.setLastUrl(this@MainActivity, it.url ?: "") }
                // 折叠屏展开/收起后补一次沉浸
                applyInsets()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                // 只在主文档失败时显示离线页，子资源失败不打扰
                if (request?.isForMainFrame != true) return
                binding.swipe.isRefreshing = false
                keepSplash = false
                showOffline()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.swipe.isRefreshing = newProgress in 1..99
            }
        }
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
