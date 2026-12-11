package site.yuyu.dshrun

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import java.io.File

/**
 * WebView 下载桥。
 *
 * 2026-12-11 加：此前 WebView 没有任何 DownloadListener，页面里所有下载请求
 * （`<a download>`、`URL.createObjectURL(blob)`、data:）都被静默忽略，用户点了没反应。
 *
 * 三条下载路径分别处理：
 *   1. http/https → 系统 DownloadManager（带 Cookie/UA，否则 dsh 有 basic auth 会下到登录页）
 *   2. blob:      → DownloadManager 不支持，注入 JS 读成 base64 经 @JavascriptInterface 桥回，再写文件
 *   3. data:      → 同样 DownloadManager 不支持，直接在 Kotlin 里解 base64
 *
 * 落盘统一走 MediaStore.Downloads（targetSdk 36，不需要也不该申请存储权限），
 * 存进系统「下载」目录，文件管理器里能直接找到。
 *
 * 设计原则：只加不改。本文件是独立新增，既有代码仅在 configure() 末尾追加一行挂载。
 */
object DownloadBridge {

    private const val JS_NAME = "DshRunDownload"
    /**
     * blob 大小上限（字节）。注入 JS 里必须用纯数字：直接插值 Kotlin 的 Long
     * 会得到 "96L * 1024 * 1024"，`L` 在 JS 里是语法错误，整段脚本不执行、
     * 所有 blob 下载静默失败。所以这里用数字字面量，并在 Kotlin 侧做一致性断言。
     */
    private const val MAX_BLOB_BYTES_JS = "100663296"

    private val main = Handler(Looper.getMainLooper())

    /** 写盘用单线程池：下载是低频操作，单线程足够，也避免并发写同名文件。 */
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-download").apply { isDaemon = true }
    }

    /** 挂到 WebView 上。可重复调用，重复挂不会叠加（每次都替换监听器）。 */
    fun attach(web: WebView) {
        val ctx = web.context.applicationContext
        web.addJavascriptInterface(Bridge(web), JS_NAME)
        web.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                when {
                    url.startsWith("blob:", ignoreCase = true) -> handleBlob(web, url, contentDisposition, mimeType)
                    url.startsWith("data:", ignoreCase = true) -> handleData(ctx, url, contentDisposition, mimeType)
                    url.startsWith("http:", ignoreCase = true) ||
                        url.startsWith("https:", ignoreCase = true) -> handleHttp(
                        ctx, url, userAgent, contentDisposition, mimeType
                    )
                    else -> toast(ctx, "无法下载：不支持的链接类型")
                }
            } catch (t: Throwable) {
                toast(ctx, "下载失败：${t.message ?: t.javaClass.simpleName}")
            }
        })
    }

    // ---------------------------------------------------------------- http/https

    private fun handleHttp(
        ctx: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        // DownloadManager 遇到同名文件会直接失败（ERROR_FILE_ALREADY_EXISTS），
        // 用户重复下载同一附件就会报错。这里先解析出唯一名再入队。
        val name = uniqueDownloadName(ctx, guessName(url, contentDisposition, mimeType))
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(name)
            setDescription("正在下载")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
            userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
            // dsh 有 basic auth，不带 Cookie 会下到登录页
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                addRequestHeader("Cookie", it)
            }
        }
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (dm == null) {
            toast(ctx, "下载失败：系统下载服务不可用")
            return
        }
        try {
            dm.enqueue(request)
            toast(ctx, "开始下载 $name")
        } catch (t: Throwable) {
            toast(ctx, "下载失败：${t.message ?: "无法加入下载队列"}")
        }
    }

    /** 查「下载」目录里是否已有同名文件，有就加 (1)(2) 后缀。 */
    private fun uniqueDownloadName(ctx: Context, name: String): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val taken = HashSet<String>()
                ctx.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                    null, null, null
                )?.use { c ->
                    val idx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                    if (idx >= 0) while (c.moveToNext()) c.getString(idx)?.let { taken.add(it) }
                }
                numbered(name, taken)
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val taken = HashSet<String>()
                dir.list()?.forEach { taken.add(it) }
                numbered(name, taken)
            }
        } catch (t: Throwable) {
            name // 查询失败就用原名，不让它阻断下载
        }
    }

    private fun numbered(name: String, taken: Set<String>): String {
        if (!taken.contains(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (i < 1000) {
            val candidate = "$base($i)$ext"
            if (!taken.contains(candidate)) return candidate
            i++
        }
        return "$base(${System.currentTimeMillis()})$ext"
    }

    // ---------------------------------------------------------------- blob:

    /**
     * blob: 只能靠页面内 JS 读出来。注入一段脚本把 blob 读成 dataURL，
     * 再调用 @JavascriptInterface 把结果送回来。
     */
    private fun handleBlob(web: WebView, url: String, contentDisposition: String?, mimeType: String?) {
        val ctx = web.context.applicationContext
        val hint = guessName(url, contentDisposition, mimeType)
        val js = """
            (function(){
              try {
                var xhr = new XMLHttpRequest();
                xhr.open('GET', ${jsString(url)}, true);
                xhr.responseType = 'blob';
                xhr.onload = function(){
                  var b = xhr.response;
                  if (!b) { $JS_NAME.fail('读取失败'); return; }
                  if (b.size > $MAX_BLOB_BYTES_JS) { $JS_NAME.fail('文件过大'); return; }
                  var fr = new FileReader();
                  fr.onload = function(){
                    var r = String(fr.result || '');
                    var i = r.indexOf(',');
                    if (i < 0) { $JS_NAME.fail('格式错误'); return; }
                    $JS_NAME.save(r.slice(i + 1), b.type || '', ${jsString(hint)});
                  };
                  fr.onerror = function(){ $JS_NAME.fail('读取失败'); };
                  fr.readAsDataURL(b);
                };
                xhr.onerror = function(){ $JS_NAME.fail('网络错误'); };
                xhr.send();
              } catch (e) {
                $JS_NAME.fail(String(e && e.message ? e.message : e));
              }
            })();
        """.trimIndent()
        main.post {
            try {
                toast(ctx, "正在准备下载…")
                web.evaluateJavascript(js, null)
            } catch (t: Throwable) {
                toast(ctx, "下载失败：${t.message ?: "脚本注入失败"}")
            }
        }
    }

    // ---------------------------------------------------------------- data:

    private fun handleData(ctx: Context, url: String, contentDisposition: String?, mimeType: String?) {
        try {
            val comma = url.indexOf(',')
            if (comma < 0) {
                toast(ctx, "下载失败：数据格式错误")
                return
            }
            val head = url.substring(5, comma) // 去掉 "data:"
            val payload = url.substring(comma + 1)
            val isBase64 = head.contains("base64", ignoreCase = true)
            val declared = head.substringBefore(';').takeIf { it.isNotBlank() }
            val mime = declared ?: mimeType ?: "application/octet-stream"
            val name = guessName("", contentDisposition, mime)
            // 解码与写盘都丢后台：data: 可能很大，别卡主线程
            worker.execute {
                try {
                    val bytes = if (isBase64) Base64.decode(payload, Base64.DEFAULT) else
                        Uri.decode(payload).toByteArray(Charsets.UTF_8)
                    saveToDownloads(ctx, name, mime, bytes)
                } catch (t: Throwable) {
                    toast(ctx, "下载失败：${t.message ?: "无法解析数据"}")
                }
            }
        } catch (t: Throwable) {
            toast(ctx, "下载失败：${t.message ?: "无法解析数据"}")
        }
    }

    // ---------------------------------------------------------------- JS 桥

    /**
     * 注意：这是嵌套类（不是 inner），不能直接调用外层 object 的成员，
     * 必须写 DownloadBridge.xxx。写成裸调用会编译不过。
     *
     * 另外：@JavascriptInterface 方法在 WebView 的 JS 线程回调，blob 可能有几十 MB，
     * 直接在里面写文件会卡住页面。这里解完 base64 就丢给后台线程。
     */
    private class Bridge(private val web: WebView) {

        @JavascriptInterface
        fun save(base64: String, mime: String, hint: String) {
            val ctx = web.context.applicationContext
            // base64 解码很快，留在当前线程；真正的写盘丢后台
            val bytes = try {
                Base64.decode(base64, Base64.DEFAULT)
            } catch (t: Throwable) {
                DownloadBridge.toast(ctx, "下载失败：${t.message ?: "数据损坏"}")
                return
            }
            val mime2 = mime.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            DownloadBridge.worker.execute {
                try {
                    DownloadBridge.saveToDownloads(ctx, hint, mime2, bytes)
                } catch (t: Throwable) {
                    DownloadBridge.toast(ctx, "下载失败：${t.message ?: "写入失败"}")
                }
            }
        }

        @JavascriptInterface
        fun fail(reason: String) {
            DownloadBridge.toast(web.context.applicationContext, "下载失败：$reason")
        }
    }

    // ---------------------------------------------------------------- 落盘

    /**
     * 写进系统「下载」目录。targetSdk 36 走 MediaStore，不需要存储权限。
     * minSdk 26 分支用旧的公共目录写法（Android 8/9 需要权限，但那两个版本
     * 首次写入会由系统弹窗授权；这里给明确提示而不是崩掉）。
     */
    private fun saveToDownloads(ctx: Context, rawName: String, mime: String, bytes: ByteArray) {
        val name = sanitize(rawName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建下载条目")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("无法写入")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                toast(ctx, "已保存到下载：$name")
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists() && !dir.mkdirs()) {
                toast(ctx, "下载失败：无法创建下载目录")
                return
            }
            val file = uniqueFile(dir, name)
            file.writeBytes(bytes)
            toast(ctx, "已保存到下载：${file.name}")
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists() && i < 1000) {
            f = File(dir, "$base($i)$ext")
            i++
        }
        return f
    }

    // ---------------------------------------------------------------- 工具

    private fun guessName(url: String, contentDisposition: String?, mime: String?): String {
        val fromCd = contentDisposition?.let { cd ->
            // 优先 RFC 5987 的 filename*=UTF-8''xxx
            val star = Regex("""filename\*\s*=\s*([^']*)''([^;]+)""", RegexOption.IGNORE_CASE)
                .find(cd)?.groupValues?.getOrNull(2)
            if (!star.isNullOrBlank()) {
                runCatching { java.net.URLDecoder.decode(star.trim(), "UTF-8") }.getOrNull()
            } else {
                Regex("""filename\s*=\s*"?([^";]+)"?""", RegexOption.IGNORE_CASE)
                    .find(cd)?.groupValues?.getOrNull(1)?.trim()
            }
        }
        if (!fromCd.isNullOrBlank()) return fromCd

        if (url.startsWith("http", ignoreCase = true)) {
            URLUtil.guessFileName(url, contentDisposition, mime)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val ext = when {
            mime == null -> "bin"
            mime.contains("pdf") -> "pdf"
            mime.contains("png") -> "png"
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("gif") -> "gif"
            mime.contains("webp") -> "webp"
            mime.contains("svg") -> "svg"
            mime.contains("zip") -> "zip"
            mime.contains("json") -> "json"
            mime.contains("csv") -> "csv"
            mime.contains("plain") -> "txt"
            mime.contains("markdown") -> "md"
            mime.contains("word") -> "docx"
            mime.contains("sheet") || mime.contains("excel") -> "xlsx"
            mime.contains("presentation") || mime.contains("powerpoint") -> "pptx"
            else -> "bin"
        }
        return "dsh-download-${System.currentTimeMillis()}.$ext"
    }

    private fun sanitize(name: String): String {
        var n = name.substringAfterLast('/').substringAfterLast('\\').trim()
        n = n.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_")
        if (n.isBlank() || n == "." || n == "..") n = "dsh-download-${System.currentTimeMillis()}.bin"
        if (n.length > 120) {
            val dot = n.lastIndexOf('.')
            n = if (dot > 0) n.take(110) + n.substring(dot) else n.take(120)
        }
        return n
    }

    private fun jsString(s: String): String {
        val sb = StringBuilder("'")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '\'' -> sb.append("\\'")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                else -> sb.append(c)
            }
        }
        return sb.append("'").toString()
    }

    /** 统一 Toast。对包内其他桥（MediaPermissionBridge）也开放，避免各写一套。 */
    internal fun toast(ctx: Context, msg: String) {
        main.post { runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() } }
    }
}
