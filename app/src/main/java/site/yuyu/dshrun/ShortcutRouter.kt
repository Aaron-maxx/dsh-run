package site.yuyu.dshrun

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build

/**
 * 桌面长按快捷方式：直达「问问」或指定会话。
 *
 * 用动态快捷方式（不需要每条会话一个静态 xml），点开时通过 Intent 带上目标 URL，
 * Activity 的 onNewIntent / onCreate 读 EXTRA_URL 决定打开哪一页。
 */
object ShortcutRouter {

    const val EXTRA_URL = "site.yuyu.dshrun.extra.URL"
    const val ACTION_OPEN_URL = "site.yuyu.dshrun.OPEN_URL"

    fun urlFromIntent(intent: Intent?): String? {
        intent ?: return null
        if (intent.action != ACTION_OPEN_URL) return null
        return intent.getStringExtra(EXTRA_URL)
    }

    /**
     * 注册两条固定快捷方式。
     * 超过 maxShortcutCount 会被系统截断，这里只放两条所以无所谓。
     */
    fun register(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val mgr = ctx.getSystemService(ShortcutManager::class.java) ?: return
        val icon = Icon.createWithResource(ctx, R.mipmap.ic_launcher)

        val ask = ShortcutInfo.Builder(ctx, "ask")
            .setShortLabel("问问")
            .setLongLabel("直接问一句")
            .setIcon(icon)
            .setIntent(
                Intent(ctx, MainActivity::class.java).apply {
                    action = ACTION_OPEN_URL
                    putExtra(EXTRA_URL, Prefs.askUrl(ctx))
                }
            )
            .build()

        val dsh = ShortcutInfo.Builder(ctx, "dsh")
            .setShortLabel("dsh")
            .setLongLabel("回到 dsh 主页")
            .setIcon(icon)
            .setIntent(
                Intent(ctx, MainActivity::class.java).apply {
                    action = ACTION_OPEN_URL
                    putExtra(EXTRA_URL, Prefs.startUrl(ctx))
                }
            )
            .build()

        runCatching { mgr.dynamicShortcuts = listOf(ask, dsh) }
    }
}
