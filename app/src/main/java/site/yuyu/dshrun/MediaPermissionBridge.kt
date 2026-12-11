package site.yuyu.dshrun

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.webkit.PermissionRequest
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * WebView 媒体权限桥。
 *
 * 2026-12-11 加：Manifest 里声明了 RECORD_AUDIO，但代码从没申请过运行时权限，
 * 也没有 onPermissionRequest，所以 dsh 网页里点语音输入时 WebView 的请求无人应答、
 * 被静默拒绝。
 *
 * 顺序必须是：
 *   WebView 请求 → 存住 pending → 申请 Android 运行时权限 → 回调里再 grant/deny
 * 不能直接 grant，否则网页拿到一个没有系统权限的授权，实际还是用不了。
 *
 * 设计：一个 Activity 一个实例，挂在 Activity 里持有，onDestroy 时清掉 pending。
 */
class MediaPermissionBridge(private val activity: Activity) {

    /** 等待系统权限结果的 WebView 请求；同一时刻只处理一个，新的会顶掉旧的并拒绝旧的 */
    private var pending: PermissionRequest? = null

    /** 本次要申请的 Android 权限，与 pending 一一对应 */
    private var pendingPerms: Array<String> = emptyArray()

    /**
     * WebChromeClient.onPermissionRequest 里调用。
     * 返回 true 表示已接管（无论最终 grant 还是 deny），返回 false 表示交给系统默认行为。
     */
    fun handle(request: PermissionRequest): Boolean {
        // 先拒掉上一个没处理完的，避免 WebView 一直等
        pending?.let { runCatching { it.deny() } }
        pending = null
        pendingPerms = emptyArray()

        val wanted = request.resources ?: return false
        val perms = LinkedHashSet<String>()

        // 麦克风：Manifest 已声明 RECORD_AUDIO
        if (wanted.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
            perms.add(Manifest.permission.RECORD_AUDIO)
        }
        // 摄像头：Manifest 当前**没有**声明 CAMERA（dsh 不用摄像头，不为它增加隐私声明）。
        // 所以先查清单里有没有；没有就不去申请，直接让下面的 granted 检查把它拒掉。
        // 这样既不弹一个注定失败的权限框，也不会崩。
        if (wanted.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) && declaresCamera()) {
            perms.add(Manifest.permission.CAMERA)
        }

        if (perms.isEmpty()) {
            // 不认识的能力（如 MIDI），礼貌拒绝，不让页面挂住
            runCatching { request.deny() }
            return true
        }

        val list = perms.toTypedArray()

        // 已经全都有权限 → 直接 grant，不打扰用户
        val allGranted = list.all {
            ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            // 只 grant 我们真有权限的那部分：wanted 里可能还带摄像头（清单没声明），
            // 直接 grant(wanted) 等于把一个用不了的能力报给网页。
            val allow = allowedResources(wanted, list)
            if (allow.isEmpty()) runCatching { request.deny() } else runCatching { request.grant(allow) }
            return true
        }

        pending = request
        pendingPerms = list
        ActivityCompat.requestPermissions(activity, list, REQ_MEDIA)
        return true
    }

    /**
     * Activity.onRequestPermissionsResult 里转发进来。
     * 必须处理：用户点拒绝时也要 deny()，否则 WebView 一直等，页面卡住。
     */
    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQ_MEDIA) return
        val req = pending
        pending = null
        val perms = pendingPerms
        pendingPerms = emptyArray()
        req ?: return

        // 注意：不能写 grantResults.all { granted }。同时申请麦克风+摄像头时，
        // 用户只给麦克风也会被判整体失败，把麦克风一起 deny 掉。
        // 这里按「实际拿到权限的那几个」来算。
        val held = perms.filterIndexed { i, _ ->
            grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

        if (held.isEmpty()) {
            runCatching { req.deny() }
            DownloadBridge.toast(activity, "没有麦克风权限，语音输入用不了")
            return
        }

        val wanted: Array<String> = req.resources ?: emptyArray()
        val allow = allowedResources(wanted, held)
        if (allow.isEmpty()) {
            runCatching { req.deny() }
        } else {
            runCatching { req.grant(allow) }
            // 部分授权时提示一声，避免用户以为语音没反应
            if (allow.size < wanted.size) {
                DownloadBridge.toast(activity, "部分权限被拒绝，相关功能可能不可用")
            }
        }
    }

    /** 从网页请求的资源里挑出我们确实拿到系统权限的那些。 */
    private fun allowedResources(wanted: Array<String>, held: Array<String>): Array<String> =
        wanted.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    held.contains(Manifest.permission.RECORD_AUDIO)
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    held.contains(Manifest.permission.CAMERA)
                else -> false
            }
        }.toTypedArray()

    /** 清单里是否声明了 CAMERA。没声明时不该申请，否则系统直接返回拒绝。 */
    private fun declaresCamera(): Boolean = runCatching {
        val info = activity.packageManager.getPackageInfo(
            activity.packageName,
            PackageManager.GET_PERMISSIONS
        )
        info.requestedPermissions?.contains(Manifest.permission.CAMERA) == true
    }.getOrDefault(false)

    /** Activity 销毁时调用：不能留着一个永远等不到结果的 pending */
    fun release() {
        pending?.let { runCatching { it.deny() } }
        pending = null
        pendingPerms = emptyArray()
    }

    companion object {
        /** 与 REQ_FILE(1001) 错开 */
        const val REQ_MEDIA = 1002
    }
}
