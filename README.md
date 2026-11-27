# DS Mobile Harness 2.3（构建 b1127-2430）

一个跑在 Android 上的 **DeepSeek API 客户端**（WebView + 原生桥）。
界面与交互参照 DeepSeek 官方免费版 App：欢迎页、深度思考、联网搜索、语音输入、文件上传、浅色/深色主题。

> 非官方客户端。只连接你自己填写的 API，密钥与历史仅保存在本机。
>
> 注意：在 VS Code / 浏览器里直接打开 `index.html` 只能看界面，**联网、语音、文件选择依赖安卓原生桥，必须安装 APK**。设置里的「联网自检」会逐个显示各搜索引擎的 HTTP 状态与解析条数，可用于定位搜索失败原因。

---

## 功能

| 模块 | 说明 |
|---|---|
| 流式对话 | SSE 流式输出，Markdown / 表格 / 代码块（带复制）、引用角标 |
| 深度思考 | 一键切换思考模型；流式展示思考过程，结束后折叠为「已深度思考（用时 N 秒）」；发图片时自动改用对话/图片模型，失败会再自动重试 |
| 联网搜索 | 必应 RSS 优先，并**并行**请求必应 / 百度 / 搜狗 / 360，**合并去重**后按相关度排序，默认取 8 条（可调 4/8/12）；抓取前 8 篇正文；资料直接注入当前用户消息，避免模型声称“没有联网权限”；可选 Tavily / Serper / Bing API |
| 语音输入 | 系统 `SpeechRecognizer`，实时回传中间结果与音量；无识别服务时自动回退系统识别对话框 |
| 文件 | 图片（多选、压缩到 1280px）；txt / md / csv / json / 代码、docx、xlsx、pptx、pdf（尽力提取）。单文件正文上限 6 万字 |
| 朗读 | 系统 TTS（需要中文语音包） |
| 会话 | 按今天 / 昨天 / 7 天内 / 更早分组，重命名、删除、导出 JSON（保存到「下载/DSHarness」） |
| 主题 | 跟随系统 / 浅色 / 深色，状态栏同步切换 |
| 设置 | API Key、Base URL、对话模型、思考模型、图片识别模型、拉取模型列表、查询余额、上下文条数、温度、系统提示词 |

### 与官方 App 的差异

- 联网搜索是**客户端抓取 + 摘要**，不是官方服务；搜索结果可能受反爬影响，可改用搜索 API。
- 图片理解取决于你使用的模型是否支持 vision 输入。
- PDF 文本提取是尽力而为：扫描件、复杂 CID 字体的 PDF 可能提取失败，建议转成 txt/docx。
- 语音识别与 TTS 依赖手机系统服务。

---

## 构建

### 方式 A：不依赖 Gradle（本机已验证，推荐）

只需要 JDK 11、Android SDK（platform 35 + build-tools 34.0.0）。

```powershell
powershell -ExecutionPolicy Bypass -File tools\build_apk.ps1
# 可选：-OutDir <目录>  构建完自动复制
```

产物：`build_manual/DS-Harness.apk`

脚本做的事：`aapt2 compile/link → javac(release 11) → d8 → 写入 classes.dex → zipalign → apksigner`。

两个注意点：

1. **安全软件拦截 aapt2/zipalign**：火绒会按 SDK 路径拦截这两个程序写文件。
   项目 `tools/` 下已放副本（`aapt2.exe`、`zipalign.exe`），脚本优先使用它们。
   换机器后若没被拦截，可自行删除副本并改用 SDK 里的版本。
2. **路径含中文**：PowerShell 5.1 向原生程序传参时会出编码问题。
   建议给项目建一个 ASCII 路径的目录联接再构建：

```powershell
cmd /c mklink /J C:\Users\Lenovo\dsh_build "C:\Users\Lenovo\Desktop\新建文件夹 (3)\ds-mobile-harness"
cd C:\Users\Lenovo\dsh_build
powershell -ExecutionPolicy Bypass -File tools\build_apk.ps1
```

3. d8 8.2 不能处理太新的 JDK 产物，脚本固定使用 JDK 11；可用 `DS_JAVA_HOME` 指定。

### 方式 B：Gradle

AGP 8.5.2 + Gradle 8.9 + JDK 17+：

```bash
./gradlew assembleDebug
```

签名使用 `app/keystore/debug.keystore`（口令 `android`，别名 `androiddebugkey`），可直接侧载。

---

## 目录结构

```
app/src/main/
├── AndroidManifest.xml
├── assets/
│   ├── index.html        # 页面结构（含 SVG 图标与鲸鱼标识）
│   ├── app.css           # 主题与布局
│   └── app.js            # 全部前端逻辑
├── java/com/ds/harness/
│   ├── MainActivity.java # WebView 外壳 + JS 桥（语音/TTS/HTTP/保存）
│   ├── Attachments.java  # docx / xlsx / pptx / pdf / 文本解析
│   └── Http.java         # 原生 HTTP（绕开 file:// 的跨域限制）
└── res/                  # 图标与主题

tools/
├── build_apk.ps1         # 无 Gradle 构建脚本
├── check_ui.py           # 前端静态自检（重复 id / 缺失元素 / 图标）
├── aapt2.exe
└── zipalign.exe
```

---

## 原生桥接

`MainActivity.Bridge` 通过 `addJavascriptInterface(..., "AndroidNative")` 暴露：

| 方法 | 作用 |
|---|---|
| `pickImages()` | 系统多选图片 → 压缩 → 回传 data URL |
| `pickFiles()` | 多选文件 → 解析为文本（docx/xlsx/pptx/pdf/txt…） |
| `startVoice()` / `stopVoice()` / `cancelVoice()` | 语音输入（首次会申请麦克风权限） |
| `speak(text)` / `stopSpeak()` | 系统 TTS 朗读 |
| `httpStream(id, url, headers, body)` / `cancelStream(id)` | 原生 SSE 流式对话（避开 WebView 跨域）；回调 `__streamChunk` / `__streamEnd` / `__streamError` |
| `httpFetch(id, url, optsJson)` | 原生 GET/POST，供联网搜索、模型列表、余额使用 |
| `saveText(name, text)` | 写入「下载/DSHarness」 |
| `openUrl(url)` | 外部浏览器 |
| `copyText(text)` | 剪贴板 |
| `setTheme("dark"\|"light")` | 同步状态栏与导航栏 |

JS 回调：`__pickResult`、`__pickDone`、`__http`、`__streamChunk`、`__streamEnd`、`__streamError`、`__voice`、`__tts`、`__saved`、`__back`、`__toastJs`。

---

## 自检

```powershell
python tools\check_ui.py        # 前端 id/图标/版本一致性
```

Android 端建议手动验证：

1. 设置里填 Key → 发一条消息，看到流式输出与 token 用量。
2. 打开「深度思考」→ 出现思考卡片与用时。
3. 打开「联网搜索」→ 出现「已阅读 N 个网页」，正文里有 `[citation:N]` 角标。
4. 点麦克风 → 授权后说话，文字进入输入框。
5. 附件 → 选一张图片和一个 docx，发送后确认模型读到了内容。
6. 长按/⋯ 重命名、删除会话；导出 JSON 到下载目录。

---

## 版本历史

| 版本 | 内容 |
|---|---|
| **2.3** | 当前构建 b1127-2450：移除「深度思考」开关与语音输入（依赖系统识别服务，多数手机没有）；新增**会话级设置**——每个对话可单独指定模型 / 上下文条数 / 系统提示（点标题下的模型名或会话 ⋯ 打开）；对话区左右滑动可打开、关闭会话列表；智能联网（function calling）+ 检索词语言守卫 + 垃圾结果过滤 + 新闻源；**PDF 文本提取重写**：按字体跟踪 ToUnicode / Identity-H、支持 bfrange 数组与 TJ 词间距，并有整篇乱码判定（乱码直接提示，不再喂给模型）；**用户消息可回看**：点图片全屏预览、点附件看客户端读到的正文并可复制全文、气泡下方可一键复制文字 |
| **2.2** | 构建 b1127-2350：官方风格界面；图片自动走对话/图片模型并失败回退；新增「智能联网」——由对话模型通过 function calling 自己决定是否搜索、检索词、条数与要读的网页（`web_search` / `read_url` 两个工具，最多 4 轮），保留旧的固定流程作为兜底；检索结果编号后交给模型（思考模型则交给它总结），支持 `[citation:N]` 与检索轨迹展开；多引擎合并（必应 RSS / 百度 / 搜狗 / 360 / Jina / Mojeek），可选 Tavily / Serper / Bing API；模型声称“没有联网权限”时自动换模型重试；原生 HTTP 支持 Cookie 与手动 302；「联网自检」「语音自检」与浏览器预览提示 |
| **2.1** | 全新界面（参照官方 App）；深度思考 / 联网搜索 / 语音输入 / 文件上传 / 朗读 / 深浅主题；移除旧文档库与全部演示数据 |
| 1.8 | 开屏换成 AI 生成立绘 |
| 1.7 | 开屏支持外部图片 |
| 1.6 | 开屏改为 Q 版鲸鱼娘 SVG |
| 1.5 | 每个会话独立参数 |
| 1.4 | 开屏动画、思考模式、上下文预算、定价标注 |
| 1.3 | UI 重做：蓝黑配色、背景光晕、脉冲按钮 |
| 1.2 | 修复图片未发送 |
| 1.1 | 模型可自定义 + 拉取 `/models` |
| 1.0 | 文档库 + 4 个工具 + Agent 循环 |

---

## 说明

- API Key 只存在 WebView 的 localStorage，不会上传任何第三方服务器。
- 会话历史存 localStorage；图片原图存 IndexedDB（`ds_harness_v2`）。
- 卸载应用即清空全部本地数据。
- 本项目使用 debug 签名，仅供个人侧载。
