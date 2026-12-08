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

    // ── 服务器版本号 ────────────────────────────────────────
    // 用来判断 dsh/ds-bot 升级后是否需要清 WebView 缓存。
    // 只存版本字符串，不涉及任何凭据。

    fun serverVersion(ctx: Context): String? =
        sp(ctx).getString("server_version", null)

    fun setServerVersion(ctx: Context, v: String) {
        sp(ctx).edit().putString("server_version", v).apply()
    }
    // ── basic auth 凭据 ─────────────────────────────────────
    // 只存在应用私有目录，配合 allowBackup=false 不随备份外流。
    // 站点是自用服务，明文存可接受；要更稳可以接 AndroidKeyStore 加密。

    fun credentials(ctx: Context): Pair<String, String>? {
        val u = sp(ctx).getString("auth_user", null) ?: return null
        val p = sp(ctx).getString("auth_pass", null) ?: return null
        return u to p
    }

    fun setCredentials(ctx: Context, user: String, pass: String) {
        sp(ctx).edit().putString("auth_user", user).putString("auth_pass", pass).apply()
    }

    fun clearCredentials(ctx: Context) {
        sp(ctx).edit().remove("auth_user").remove("auth_pass").apply()
    }
}
