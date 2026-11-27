# DS Mobile Harness 2.3（构建 b1127-2510）

一个跑在 Android 上的 **DeepSeek API 客户端**（WebView + 原生桥）。
界面与交互参照 DeepSeek 官方免费版 App：欢迎页、智能联网搜索、会话级模型 / 上下文、文件上传、浅色/深色主题、附件回看。

> 非官方客户端。只连接你自己填写的 API，密钥与历史仅保存在本机。
>
> 注意：在 VS Code / 浏览器里直接打开 `index.html` 只能看界面，**联网、文件选择依赖安卓原生桥，必须安装 APK**。设置里的「联网自检」会逐个显示各搜索引擎的 HTTP 状态与解析条数，可用于定位搜索失败原因。

---

## 功能

| 模块 | 说明 |
|---|---|
| 流式对话 | SSE 流式输出，Markdown / 表格 / 代码块（带复制）、引用角标 |
| 会话级模型 | 每个对话单独指定模型（如 `deepseek-v4-pro` 会先思考再答）/ 上下文条数 / 系统提示，空值跟随全局；入口：点标题下的模型名或会话 ⋯ |
| 智能联网 | 对话模型通过 function calling 自主决定是否搜、搜什么词、要几条、读哪几个网页（`web_search` / `read_url`，最多 4 轮）；中文提问时自动把英文检索词换成中文；结果做过相关度过滤（丢日历/词典/节假日页）并编号供 `[citation:N]` 引用；问“最新/结果”时额外查 Bing 新闻 RSS；可选 Tavily / Serper / Bing API；不支持 tools 的接口自动退回固定检索流程 |
| 文件 | 图片（多选、压缩到 1280px）；txt / md / csv / json / 代码、docx、xlsx、pptx、pdf。单文件正文上限 6 万字 |
| 附件回看 | 点自己发的图片全屏预览；点附件条目查看客户端读到的正文并可复制全文；气泡下方可一键复制文字 |
| 朗读 | 系统 TTS（需要中文语音包） |
| 会话 | 按今天 / 昨天 / 7 天内 / 更早分组，重命名、删除、导出 JSON（保存到「下载/DSHarness」）；对话区左右滑动开关会话列表 |
| 主题 | 跟随系统 / 浅色 / 深色，状态栏同步切换 |
| 设置 | API Key、Base URL、对话模型、图片识别模型、拉取模型列表、查询余额、联网搜索（服务/Key/正文/参考数/智能联网）、上下文条数、温度、系统提示词 |

### 与官方 App 的差异

- 联网搜索是**客户端检索 + 摘要**，不是官方服务；结果质量取决于搜索引擎是否反爬，可改用搜索 API。
- 图片理解取决于你使用的模型是否支持 vision 输入。
- PDF 文本提取：按字体跟踪 ToUnicode / Identity-H 解码，并丢弃乱码；但**扫描件（图片型 PDF）仍读不出**，需先转成文字版或 txt。
- 2.3 起已移除语音输入（依赖系统 `RecognitionService`，多数国产 ROM 没有），保留 TTS 朗读。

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
│   ├── MainActivity.java # WebView 外壳 + JS 桥（HTTP/流/TTS/保存；语音接口保留但 2.3 起无界面入口）
│   ├── Attachments.java  # docx / xlsx / pptx / pdf / 文本解析（PDF 自带 ToUnicode 解码）
│   └── Http.java         # 原生 HTTP（绕开 file:// 的跨域限制）
└── res/                  # 图标与主题

tools/
├── build_apk.ps1         # 无 Gradle 构建脚本
├── check_ui.py           # 前端静态自检（重复 id / 缺失元素 / 图标 / 版本号）
├── PdfCheck.java         # 开发期 PDF 提取自检（反射调用 Attachments.pdfText）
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
| `startVoice()` / `stopVoice()` / `cancelVoice()` | 语音输入（**2.3 起前端已无入口**，保留接口备用） |
| `speak(text)` / `stopSpeak()` | 系统 TTS 朗读 |
| `httpStream(id, url, headers, body)` / `cancelStream(id)` | 原生 SSE 流式对话（避开 WebView 跨域）；回调 `__streamChunk` / `__streamEnd` / `__streamError` |
| `httpFetch(id, url, optsJson)` | 原生 GET/POST，供联网搜索、模型列表、余额使用 |
| `saveText(name, text)` | 写入「下载/DSHarness」 |
| `openUrl(url)` | 外部浏览器 |
| `copyText(text)` | 剪贴板 |
| `showKeyboard()` | 主动弹出输入法（语音失败时曾经使用） |
| `setTheme("dark"\|"light")` | 同步状态栏与导航栏 |

JS 回调：`__pickResult`、`__pickDone`、`__http`、`__streamChunk`、`__streamEnd`、`__streamError`、`__tts`、`__saved`、`__back`、`__toastJs`（`__voice` / `__voiceDiag` 仅原生语音接口保留时才会触发，前端已不监听）。

---

## 自检

```powershell
python tools\check_ui.py        # 前端 id/图标/版本一致性
```

Android 端建议手动验证：

1. 设置里填 Key → 发一条消息，看到流式输出与 token 用量。
2. 点标题下的模型名 → 会话设置改成 `deepseek-v4-pro` → 下一条会先思考再答（思考过程可展开）。
3. 打开「联网搜索」→ 问一个需要最新信息的问题，来源卡片出现「检索 N 次 · 已阅读 M 个网页」，正文里有 `[citation:N]` 角标；点开可看检索引擎轨迹。
4. 附件 → 选一张图片 + 一个 docx / pdf，发送后点图预览、点文件条目看正文，确认模型读到了内容。
5. 对话区左右滑动 → 会话列表打开 / 关闭；⋯ 里可重命名、删除、改本对话模型与上下文。
6. 导出 JSON 到下载目录；切换主题确认状态栏同步。

---

## 版本历史

| 版本 | 内容 |
|---|---|
| **2.3** | 当前构建 b1127-2510：移除「深度思考」开关与语音输入（依赖系统识别服务，多数手机没有）；新增**会话级设置**——每个对话可单独指定模型 / 上下文条数 / 系统提示（点标题下的模型名或会话 ⋯ 打开）；对话区左右滑动可打开、关闭会话列表；智能联网（function calling）+ 检索词语言守卫 + 垃圾结果过滤 + 新闻源；**PDF 文本提取重写**：按字体跟踪 ToUnicode / Identity-H、支持 bfrange 数组与 TJ 词间距，并有整篇乱码判定（乱码直接提示，不再喂给模型）；**用户消息可回看**：点图片全屏预览、点附件看客户端读到的正文并可复制全文、气泡下方可一键复制文字 |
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
