package site.yuyu.dshrun

import android.content.Context
import android.content.SharedPreferences

/** 最小的偏好设置：起始地址、上次地址 */
object Prefs {

    const val DEFAULT_URL = "https://deepseek-harness-yuyu.site/dsh/"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("dshrun", Context.MODE_PRIVATE)

    fun startUrl(ctx: Context): String =
        sp(ctx).getString("start_url", DEFAULT_URL) ?: DEFAULT_URL

    fun setStartUrl(ctx: Context, url: String) {
        sp(ctx).edit().putString("start_url", url).apply()
    }

    fun lastUrl(ctx: Context): String =
        sp(ctx).getString("last_url", DEFAULT_URL) ?: DEFAULT_URL

    fun setLastUrl(ctx: Context, url: String) {
        if (url.startsWith("http")) {
            sp(ctx).edit().putString("last_url", url).apply()
        }
    }

    fun askUrl(ctx: Context): String {
        val base = startUrl(ctx)
        val origin = runCatching {
            java.net.URI(base).let { "${it.scheme}://${it.authority}" }
        }.getOrDefault("https://deepseek-harness-yuyu.site")
        return "$origin/ask"
    }
}
