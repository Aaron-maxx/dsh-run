# DSH Run 维护日志

交接于 2026-12-08，由程序鱼接手维护。

- 2026-12-08 21:4x 程序鱼核验：交接文档与代码一致性检查完成。

## 2026-12-11 修复：无法下载附件

**现象**：主人报「dsh run 无法下载附件」，点了没反应，也没有任何提示。

**根因**：整个工程里没有任何 `DownloadListener`。WebView 未设置下载监听时，页面上
所有下载请求（`<a download>`、`URL.createObjectURL(blob)`、`data:`）都被静默忽略。
`WebHolder.configure()` 配了 JS/domStorage/database/cacheMode/UA 等 11 项，唯独没有下载处理。

**实测确认下载协议**（不是猜的）：

- `ds-bot/client.js` 的导出：`URL.createObjectURL(blob)` + `anchor.download` → **blob:**
- `dsh-client-ui-file-actions/lib/client.js` 的保存：
  `const url=URL.createObjectURL(blob); anchor.href=url; anchor.download=name; anchor.click()` → **blob:**
- 所以只做 http/https 不够，**blob: 是主路径**，必须实现。

**改动**（只加不改）：

| 文件 | 改动 |
|---|---|
| `DownloadBridge.kt` | **新增** 393 行，独立文件 |
| `WebHolder.kt` | 末尾追加 3 行（2 注释 + `DownloadBridge.attach(w)`） |
| `AuxActivity.kt` | 同上追加 3 行（独立窗口也要能下载） |

`WebHolder.configure()` 原有 11 项配置**一项未动**；`WebChromeClient`（含
`onShowFileChooser` / `onJsConfirm` / `onJsAlert`）**完整保留**；`MainActivity` 未改。

**三条下载路径**：

1. http/https → 系统 `DownloadManager`，带 `Cookie`（dsh 有 basic auth，不带会下到登录页）与 UA
2. blob: → 注入 JS 读成 dataURL，经 `@JavascriptInterface` 桥回 Kotlin 写文件
3. data: → 直接在 Kotlin 解 base64

落盘统一走 `MediaStore.Downloads`（targetSdk 36，不申请存储权限），存系统「下载」目录。
`minSdk 26` 分支保留旧公共目录写法。

**过程中抓到并修掉的两个真 bug**：

1. **`$MAX_BLOB_BYTES` 插值进 JS 会生成 `96L * 1024 * 1024`**，`L` 在 JS 里是语法错误，
   整段注入脚本不执行 → **所有 blob 下载静默失败**。改用纯数字常量 `"100663296"`，
   并用 node --check 验证生成的 JS。
2. **`Bridge` 是嵌套类，不能裸调外层 object 的成员**，必须写 `DownloadBridge.xxx`，
   否则编译不过。

**验证**：

- 无本地 Java/SDK/gradle，**不能本地编译 APK**，只能靠 CI
- 已做：括号配平（{}/()/[] 全平）、import 全有使用、原有 11 项配置逐项核对、
  `WebChromeClient` 三个回调都在、生成的 JS 用 `node --check` 通过、
  blob 流程在真实 Chromium 里跑通（base64 正确、mime/hint 正确传递）、
  base64 中文往返一致
- **未做**：真机下载测试、Kotlin 实际编译——本机做不到

**真机验证步骤**（交给主人）：

1. 装新 APK（CI 构建，release 签名可覆盖安装）
2. 打开会话页，找一条带附件的消息，点附件下载按钮
3. 期望：弹出 Toast「开始下载 xxx」或「已保存到下载：xxx」
4. 到系统「文件」App → Downloads 目录确认文件存在、能打开
5. 再点一次同一附件：应保存为 `xxx(1).ext`，不报错
6. 导出类按钮（如导出对话、导出表格）：应走 blob 路径，同样有 Toast 且文件落地
7. 回归：附件上传、confirm/alert 弹窗、页面导航、侧边栏 —— 应全部不变

## 2026-12-11 补齐 WebView 缺失能力

主人 review 后拍板「全部补上」。原则仍是只加不改。

**补了四项 + 一项健壮性**（两个 Activity 都覆盖）：

| 能力 | MainActivity | AuxActivity |
|---|---|---|
| `onPermissionRequest`（麦克风/摄像头） | 新增 | 新增 |
| `onJsPrompt`（网页输入框） | 新增 | 新增 |
| `onGeolocationPermissionsShowPrompt`（定位，直接拒绝） | 新增 | 新增 |
| `onRenderProcessGone`（渲染进程崩溃恢复） | 新增 | 新增 |
| `onRequestPermissionsResult`（权限结果转发） | 新增 | 新增 |

**新文件**：`MediaPermissionBridge.kt`（152 行）—— 两个 Activity 共用一套媒体权限逻辑。

**根因**：Manifest 声明了 `RECORD_AUDIO`，但全项目 `requestPermissions` 0 次、
`onPermissionRequest` 0 次。WebView 请求麦克风时无人应答被静默拒绝，
所以 dsh 网页的语音输入必然用不了。

**权限顺序**（必须按这个来，否则网页拿到的是没有系统权限的空授权）：
WebView 请求 → 存 pending → 申请 Android 运行时权限 → 回调里再 grant/deny。

**几个刻意的决定**：

- **不申请 CAMERA 权限**：dsh 不用摄像头，不为它增加隐私声明。代码先查清单有没有
  声明，没有就优雅拒绝（`declaresCamera()`）。
- **不申请定位权限**：`onGeolocationPermissionsShowPrompt` 直接 `invoke(origin,false,false)`，
  避免页面挂起等权限。
- **`WebHolder.detach()`**：新增，只把 `web` 引用置空 + 重置状态位，**不调 destroy()**
  —— 对已死的 WebView 调 destroy 本身就是二次崩溃的常见触发点。
- **`grantResults` 不能写 `.all { granted }`**：同时申请麦克风+摄像头时，用户只给麦克风
  也会被判整体失败、把麦克风一起 deny。改成按单个权限算 `held`。

**改动的唯一一行既有代码**：`DownloadBridge.toast` 从 `private` 改 `internal`
（让权限桥复用同一个 Toast，不各写一套）。行为不变。

**验证**：本机无 Java/SDK/gradle，只能靠 CI 编译。已做静态检查：括号全平、
原有能力逐项清点（`onShowFileChooser`/`onJsConfirm`/`onJsAlert`/
`onReceivedHttpAuthRequest`/`onReceivedError`/返回键/target=_blank/DownloadBridge 全在）、
零删除（除 toast 可见性）。

**未验证**：真机权限弹窗、语音输入是否真能用、白屏恢复——只能主人验。

## 2026-12-23 移除「问问」入口

服务端「问问」已全面下架，App 侧清理对应入口：

- `ShortcutRouter` 不再注册「问问」快捷方式，只保留 dsh 主页快捷方式；同时按旧 id 禁用升级前可能已固定在桌面的旧快捷方式（App 无法远程删除用户桌面快捷方式，系统桌面会提示已停用）。
- 删除 `Prefs.askUrl`。
- `AuxActivity` 实际同时承载 `/search` 与 `/ask`，为保留会话搜索，将其收窄为只服务 `/search` 并改名为 `SearchActivity`；`/ask` 路由与相关注释已全部移除。
- `MainActivity` 只把 `/search` 交给独立窗口；`AndroidManifest.xml`、`UrlRouter`、发布说明同步清理。
- 会话搜索、dsh 主页快捷方式及其他功能保持不变。
