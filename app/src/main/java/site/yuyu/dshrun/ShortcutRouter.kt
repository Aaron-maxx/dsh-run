package site.yuyu.dshrun

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build

/**
 * 桌面长按快捷方式：回到 dsh 主页。
 *
 * 用动态快捷方式（不需要每条会话一个静态 xml），点开时通过 Intent 带上目标 URL，
 * Activity 的 onNewIntent / onCreate 读 EXTRA_URL 决定打开哪一页。
 */
object ShortcutRouter {

    const val EXTRA_URL = "site.yuyu.dshrun.extra.URL"
    const val ACTION_OPEN_URL = "site.yuyu.dshrun.OPEN_URL"
    /** 旧版已下架快捷方式 id，仅用于禁用升级前已经固定在桌面的旧快捷方式。 */
    private const val LEGACY_SHORTCUT_ID = "ask"

    fun urlFromIntent(intent: Intent?): String? {
        intent ?: return null
        if (intent.action != ACTION_OPEN_URL) return null
        return intent.getStringExtra(EXTRA_URL)
    }

    /**
     * 注册 dsh 主页快捷方式，并禁用旧版遗留的快捷方式。
     */
    fun register(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val mgr = ctx.getSystemService(ShortcutManager::class.java) ?: return
        val icon = Icon.createWithResource(ctx, R.mipmap.ic_launcher)

        // 用户升级前可能把旧版快捷方式固定在桌面；App 无法远程删除用户桌面快捷方式，
        // 这里按旧 id 禁用它，系统桌面会提示该快捷方式已停用，避免点到已下架的地址。
        runCatching { mgr.disableShortcuts(listOf(LEGACY_SHORTCUT_ID), "该快捷方式已停用") }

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

        runCatching { mgr.dynamicShortcuts = listOf(dsh) }
    }
}
