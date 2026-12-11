package site.yuyu.dshrun

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * WebView 的进程级单例。
 *
 * 这是「快」的核心：Activity 因旋转、折叠屏展开、切后台被销毁重建时，
 * WebView 本身不销毁，页面状态与 JS 上下文原地保留，回到前台立刻可用，
 * 不重新下载解析那 1.9 MB 前端。
 *
 * 代价：WebView 持有 Activity 的 Context 会泄漏 Activity，所以这里用
 * applicationContext 创建，并显式关闭需要 Activity 的功能。
 */
object WebHolder {

    var web: WebView? = null
        private set

    @Volatile
    var isLoaded = false
        private set

    /** 首次加载完成前撤掉闪屏 */
    @Volatile
    var firstPaintDone = false
        private set

    fun ensure(context: Context): WebView {
        web?.let { return it }
        synchronized(this) {
            web?.let { return it }
            val w = WebView(context.applicationContext)
            configure(w)
            web = w
            return w
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(w: WebView) {
        with(w.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // 断网优先用缓存：离线时能把上次渲染过的外壳与资源拉出来。
            // 注意这只影响「用不用过期缓存」，能不能拿到内容仍取决于服务端
            // 返回的 Cache-Control——dsh 上游对 JS 返回 no-cache，见 README 说明。
            cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            // 允许混合内容，某些资源可能还是 http
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString + " DshRun/1.0"
        }
        w.setBackgroundColor(0xFF0E3A5F.toInt())
        w.isVerticalScrollBarEnabled = false
        w.overScrollMode = WebView.OVER_SCROLL_NEVER
        // 2026-12-11：此前没有 DownloadListener，页面里所有下载被 WebView 静默忽略。
        // 只追加这一行挂载，上面 11 项配置一项未动。
        DownloadBridge.attach(w)
    }

    fun markLoaded() { isLoaded = true; firstPaintDone = true }

    fun reset() { isLoaded = false; firstPaintDone = false }

    /**
     * 2026-12-11 加：渲染进程崩溃后丢弃这个 WebView。
     *
     * 死掉的 WebView 不能再用——任何调用（loadUrl / destroy / 甚至 getUrl）都会再崩。
     * 所以这里只把引用置空并重置状态位，**不调用 destroy()**（对已死的实例调 destroy
     * 本身就是那次崩溃的常见二次触发点）。下次 ensure() 会新建一个干净的。
     */
    fun detach() {
        synchronized(this) {
            web = null
            isLoaded = false
            firstPaintDone = false
        }
    }
}
