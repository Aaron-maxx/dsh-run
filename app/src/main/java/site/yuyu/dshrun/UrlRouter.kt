package site.yuyu.dshrun

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * 主框架导航的 URL 路由判定。
 *
 * 2026-12-11 新增。此前只有 `/search` 与 `/ask` 被拦到独立小窗，
 * 其余链接一律在 WebView 里原地导航——点一个外部链接（GitHub、新闻站）
 * 就把 dsh 那 1.9 MB 前端卸载掉，按返回要重新下载解析渲染，等好几秒。
 *
 * 现在分三层：
 *   ① `/search`、`/ask` → 独立小窗（保持原行为，由调用方判断）
 *   ② 自己的域名       → 原地导航（返回 false）
 *   ③ 其他一律         → 交给系统浏览器 / 系统应用（返回 true）
 *
 * 抽成 object 是为了让 MainActivity 与 AuxActivity 用同一份实现，
 * 避免两处复制粘贴后慢慢长歪。
 */
object UrlRouter {

    /**
     * 部署域名。与证书 SAN 一致，只有这两个。
     *
     * 用严格 `==` 比较 host，**绝不能用 endsWith / contains**：
     * `evil-deepseek-harness-yuyu.site.attacker.com` 这种如果按后缀匹配
     * 会被误判成「自己的地址」而原地导航，等于把外部页面塞进 dsh 的壳里。
     */
    private val OWN_HOSTS = setOf(
        "deepseek-harness-yuyu.site",
        "www.deepseek-harness-yuyu.site",
    )

    /**
     * 是否是「我们自己的页面」——是则应当原地导航。
     *
     * 只认 http/https 且 host 精确命中 OWN_HOSTS。
     * 解析失败、scheme 为空、host 为空，一律当作「不是自己的」，交给外部。
     */
    fun isOwnUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val scheme = u.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = u.host?.lowercase() ?: return false
        return OWN_HOSTS.contains(host)
    }

    /**
     * 把 URL 交给系统处理（浏览器 / 邮件 / 电话 / 应用市场等）。
     *
     * 返回 true 表示已成功发出 Intent，WebView 应当放弃这次导航。
     * 返回 false 表示没有应用能处理或发生异常——此时让 WebView 自己处理，
     * 总比「点了完全没反应」好。**任何情况下都不许抛出去让 App 崩。**
     */
    fun openExternal(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            // 包括 ActivityNotFoundException（没有浏览器）、
            // SecurityException、以及某些畸形 URI 抛的运行时异常。
            false
        }
    }
}
