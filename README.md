# DS Mobile Harness 3.2.7（构建 b1202-1015）

一个跑在 Android 上的 **DeepSeek API 客户端 + 本机文档知识库**（WebView + 原生桥）。
界面与交互参照 DeepSeek 官方免费版 App：欢迎页、智能联网搜索、会话级模型 / 上下文、文件上传、浅色/深色主题、附件回看；
2.6 起新增**文档库**：PDF / Office 导入 → 章节树 + 切块 + 本机索引 → 阅读器与可跳转引用的问答。

> 非官方客户端。只连接你自己填写的 API，密钥与历史仅保存在本机。
>
> 注意：在 VS Code / 浏览器里直接打开 `index.html` 只能看界面，**联网、文件选择、文档库依赖安卓原生桥，必须安装 APK**。设置里的「联网自检」会逐个显示各搜索引擎的 HTTP 状态与解析条数，可用于定位搜索失败原因。
>
> 已知未做项、范围外项与验收标准见 [`docs/未做清单.md`](docs/未做清单.md)；OCR / 向量检索 / Room 迁移因依赖（AAR / 模型下载 / Gradle）暂缓。

---

## 功能

| 模块 | 说明 |
|---|---|
| 开屏动画 | 两幕冷启动动画：① DeepSeek 标识 + 网格/扫光 + 逐行终端日志与进度条；② **鲸鱼娘**（女仆装、鲸鱼鳍耳、蓝发双马尾、可“睁眼”）从下往上揭出 + 扫描光 + `WHALE-CHAN · ONLINE`，结束两段式揭幕（先淡内容再淡背景）；轻触可跳过，`?noboot` 或系统“减少动态效果”时直接进入。角色为**手绘内联 SVG**，不引入任何外部图片素材 |
| 流式对话 | SSE 流式输出，Markdown / 表格 / 代码块（带复制）、引用角标；每条回复显示 **模型 · ↑输入 ↓输出 · 缓存命中** |
| 会话级模型 | 每个对话单独指定模型（如 `deepseek-v4-pro` 会先思考再答）/ 上下文条数 / 系统提示，空值跟随全局；入口：点标题下的模型名或会话 ⋯ |
| 智能联网 | 对话模型通过 function calling 自主决定是否搜、搜什么词、要几条、读哪几个网页（`web_search` / `read_url`，最多 4 轮）；中文提问时自动把英文检索词换成中文；结果做过相关度过滤（丢日历/词典/节假日页），并在排序时考虑**时效（近 7/30/90 天加分）、官方源（gov/edu/org.cn，含“官方/公告/政策”时加权）、同站最多两条**；编号后供 `[citation:N]` 引用；问“最新/结果”时额外查 Bing 新闻 RSS；可选 Tavily / Serper / Bing API |
| 文件 | 图片（多选、压缩到 1280px）；txt / md / csv / json / 代码。**Office 结构化解析**：docx 保留标题层级（#）/ 项目符号 / 表格（Markdown 管道表、合并单元格标注）；xlsx 按工作表名输出、按单元格地址对齐列、标注合并单元格数、**按样式把日期序列号（45292）还原成 2024-01-01**；pptx 按页输出标题、正文与表格。单文件正文上限 6 万字 |
| 附件回看 | 点自己发的图片全屏预览；点附件条目查看客户端读到的正文并可复制全文；气泡下方可一键复制文字 |
| 文档库 | **本机结构化知识库**：导入 PDF / docx / xlsx / pptx / txt → 按页提取文本 → 章节树 → 结构感知切块 → SQLite FTS4 索引；支持**标签增删改与筛选**（每篇最多 8 个，重启后保留）、全文搜索（按文档/章节/页码分组）、阅读器（页码跳转 / 左右滑动翻页 / 双指缩放 / 目录 / 字号 / 点选段落 / 高亮摘录 / 批注 / **全文摘要** / 导出 MD 与 Word）、批注与摘录随导出保留、容量统计与一键清理；开启「文档」开关后，每轮只把命中的 4–6 段发给模型（多篇时提示逐篇对比），回答里的 `[doc:N]` 可点回原文对应页 |
| 朗读 | 系统 TTS（需要中文语音包） |
| 会话 | 按今天 / 昨天 / 7 天内 / 更早分组，重命名、删除、导出 JSON（保存到「下载/DSHarness」）；**草稿自动保存**（切换会话不丢）；**用户消息可编辑重发**；**生成中可排队**（回车入队，回复完自动发，可一键取消）；对话区左右滑动开关会话列表 |
| 稳定性 | **API Key 存在 AndroidKeyStore 加密**（旧版明文自动迁移并删除）；流式 75 秒无数据自动中断并提示重试，生成中每 2 秒落盘；本地诊断日志（可查看/复制/导出/清空）；加载有骨架屏，不白屏 |
| 主题与字号 | 跟随系统 / 浅色 / 深色，状态栏同步；字号 90/100/110/120% 整页缩放 |
| 设置 | API Key、Base URL、对话模型、图片识别模型、拉取模型列表、查询余额、联网搜索（服务/Key/正文/参考数/智能联网）、上下文条数、温度、系统提示词、字号、缓存上限 |

### 与官方 App 的差异

- 联网搜索是**客户端检索 + 摘要**，不是官方服务；结果质量取决于搜索引擎是否反爬，可改用搜索 API。
- 图片理解取决于你使用的模型是否支持 vision 输入。
- PDF 文本提取：按字体跟踪 ToUnicode / Identity-H 解码，并丢弃乱码；但**扫描件（图片型 PDF）没有文本层**，文档库里会直接渲染页面图供阅读，但**不做 OCR**（需 ML Kit 依赖，见 `docs/未做清单.md` 的 U-01）。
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
2. **路径含中文**：aapt2 / zipalign 是原生程序，PowerShell 5.1 传中文参数会变成乱码。
   2.6 起 `build_apk.ps1` 会先切到项目根目录，并对这两个工具使用**相对 ASCII 路径**，
   因此**直接在中文路径下构建即可**（本机构建已通过），不再需要目录联接。

3. d8 8.2 不能处理太新的 JDK 产物，脚本固定使用 JDK 11；可用 `DS_JAVA_HOME` 指定。

### 方式 B：Gradle（仅同步元数据，不作为出包路径）

仓库内**没有** Gradle Wrapper（`gradlew` / `gradle/wrapper` 均不存在），
`app/build.gradle` 只用于与 `tools/build_apk.ps1` 保持 `versionCode/versionName` 一致；
请勿用 Gradle 出包，否则容易装成旧版本。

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
│   ├── MainActivity.java # WebView 外壳 + JS 桥（HTTP/流/TTS/保存/文档库）
│   ├── Attachments.java  # docx / xlsx / pptx / pdf / 文本解析（PDF 自带 ToUnicode 解码 + 按页提取）
│   ├── DocEngine.java    # 文档结构化内核：清洗 / 章节树 / 结构感知切块 / 检索打分 / 证据装配
│   ├── DocStore.java     # SQLite 文档库：docs/pages/sections/chunks/chunks_fts/annotations/qa
│   ├── DocTags.java      # 文档标签规范化：去空 / 去重 / 数量与长度限制（纯 Java）
│   ├── DocShare.java      # 原件分享的 MIME 与文件名路径边界校验（纯 Java）
│   ├── ShareProvider.java # 只读 content:// 分享通道（无 AndroidX 依赖）
│   ├── DocImporter.java  # 导入流水线：去重 → 存原件 → 按页提文本 → 建库 → 封面/页面图
│   ├── SecurePrefs.java  # API Key 加密存储（AndroidKeyStore AES/GCM）
│   ├── DiagLog.java      # 诊断日志：环形 400 行 + files/dsh.log 轮转
│   └── Http.java         # 原生 HTTP（绕开 file:// 的跨域限制）
└── res/                  # 图标与主题

tools/
├── build_apk.ps1         # 无 Gradle 构建脚本（相对路径调用原生工具）
├── check_ui.py           # 前端静态自检（重复 id / 缺失元素 / 图标 / 版本号 / 原生桥方法）
├── DocEngineCheck.java   # 桌面自检：章节识别 / 切块 / 切词 / 打分 / 证据（纯 Java，无需设备）
├── DocRegression.java    # 检索回归集：4 篇样例文档 × 50 条问答，断言 top-1 文档与章节
├── DocExportCheck.java   # 生成 .docx 样本（可用 python-docx / Word 校验）
├── make_test_xlsx.py     # 生成带日期样式的 xlsx（验证 F-18 日期转换）
├── DocAskCheck.java      # 桌面自检：用同一内核跑“检索 → 证据”，输出样本供真实 API 验证
├── DocTagsCheck.java     # D-01 标签规范化桌面回归（7 项）
├── DocTagsUiCheck.js     # D-01 十篇文档的标签筛选 / 持久化格式 / 删除清理回归
├── DocShareCheck.java    # F-19 分享原件 MIME 与路径边界回归（13 项）
├── PdfCheck.java         # 开发期 PDF 提取自检（反射调用 Attachments.pdfText）
├── OfficeCheck.java      # 开发期 docx / xlsx / pptx 解析自检
├── aapt2.exe
└── zipalign.exe
```

### 上下文策略（b1130-1140）

- 文件正文只写 IndexedDB `docs`，不写进会话历史，也不每轮重发。
- 提问里出现文件名 / 文件名主体，或“它 / 刚才 / 这个文件”+“最后一行 / 第 N 页 / 表格”时，
  客户端从历史附件里挑一个（同名 > 同名主体 > 同类型 > 最近），按需切片：
  最后一行 → 尾部；第 N 页 → 该页；关键词 → 命中窗口（3 段）；否则 → 开头 + 目录 + 结尾，上限 6000 字。
  本轮新上传的文件默认带全文（同样上限）。
- 系统提示固定带：滚动摘要（超过 18 条消息才生成，缓存在会话里）+ 关键词相关的 2 条旧消息。
- 回复上方显示「参考附件：xxx（第 N 页）」，方便确认到底带了什么。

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
| `docPick()` | 选择并导入文档（可多选，PDF / docx / xlsx / pptx / txt） |
| `docList()` / `docGet(id)` | 文档列表 / 文档元数据 + 章节树 |
| `docPage(id, n)` / `docImage(id, n, w)` | 某页文本 / 某页渲染图（扫描件） |
| `docCover(id)` | 封面缩略图（PDF 首页） |
| `docSearch(q, idsJson, limit)` | 本机检索，返回 `{hits, evidence, weak}` |
| `docDelete(id)` / `docRename(id,title)` | 删除（原件+索引+标签+批注）/ 重命名 |
| `docSetTags(id,tags)` | 保存文档标签（逗号分隔，自动去重；每篇最多 8 个、每个最多 20 字符） |
| `docNote(...)` / `docNotes(id)` / `docNoteDelete(...)` | 批注增删查 |
| `docExport(id)` / `docExportDocx(id)` | 导出 Markdown / 导出 Word（手写 OOXML，表格转真表） |
| `docShare(id)` | 打开系统分享面板分享文档原件（只读 content:// 通道） |
| `docChunks(id)` / `docSummarySave(id,text)` | 摘要用的分块正文 / 保存全文摘要 |
| `docStats()` / `docClear()` | 存储统计 / 清空文档库 |
| `docHighlight(id,page,quote)` | 标记摘录（高亮，无备注） |
| `docQa(id, q, a, cites)` | 问答历史入库 |
| `openUrl(url)` | 外部浏览器 |
| `copyText(text)` | 剪贴板 |
| `showKeyboard()` | 主动弹出输入法（语音失败时曾经使用） |
| `setTheme("dark"\|"light")` | 同步状态栏与导航栏 |

JS 回调：`__pickResult`、`__pickDone`、`__http`、`__streamChunk`、`__streamEnd`、`__streamError`、`__tts`、`__saved`、`__back`、`__toastJs`、`__secure`（加密配置回写）、`__log`（诊断日志内容）；
文档库另有 `__docList`、`__docGet`、`__docPage`、`__docImage`、`__docCover`、`__docSearch`、`__docProgress`、`__docImported`、`__docsChanged`、`__docNotes`、`__docStats`
（`__voice` / `__voiceDiag` 仅原生语音接口保留时才会触发，前端已不监听）。

---

## 自检

```powershell
python tools\check_ui.py        # 前端 id/图标/版本/原生桥一致性
node --check app\src\main\assets\app.js
node tools\DocTagsUiCheck.js    # D-01 标签筛选与持久化格式回归

# 文档内核（纯 Java，桌面可跑）
$aj = "<sdk>\platforms\android-35\android.jar"
javac -encoding UTF-8 -cp $aj -d build_manual\desktop_check `
  app\src\main\java\com\ds\harness\DocEngine.java tools\DocEngineCheck.java tools\DocAskCheck.java
java -cp build_manual\desktop_check com.ds.harness.DocEngineCheck   # 64 项断言
java -cp build_manual\desktop_check com.ds.harness.DocRegression    # 50 条检索回归（top-1 命中率）
java -cp build_manual\desktop_check com.ds.harness.DocExportCheck   # 生成 build_manual\export_sample.docx
java -cp build_manual\desktop_check com.ds.harness.DocAskCheck      # 输出证据样本（build_manual\evidence_*.txt）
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
| **3.1** | 构建 b1201-1458 / versionCode 49：**全量收束版**。统一版本源与脚本构建链；补齐 F-02 崩溃恢复、F-06 加密备份恢复、F-19 三处分享、F-40/F-41/F-43 系统 入口、D-12 跨文档对比；修复密钥迁移、发送并发、检索回调串线、数据库删除一致性、WebView 权限面、动态 HTML 转义、FTS 关键字、docImage 类型、思考模型判定等已知问题；重建检查脚本与功能事实审计；补齐历史 `待核验` 功能；收尾加固：通知切主线程、删除事务一致性（含 `qa`）、WebView 调试开关与文件访问收紧、移除录音权限、FTS 关键字转义、`docImage` 真实类型、搜索缓存落 IndexedDB、对话区双击切顶/底、无障碍与设计令牌全量替换。搜索链路改造（3.1 收尾）：引擎池扩到 10 个（Bing RSS ×2 / Bing HTML / 百度 PC+移动 / 搜狗 PC+移动 / 360 / DuckDuckGo HTML / Mojeek，带权重并行、取消「满 3 个就收工」、单引擎 5s/整轮 8s 超时）、结果按 URL+标题转载去重加权合并、单次返回 10–40 条、证据名额提到 40 条。本轮再改：**检索时长改为「收口」而非中止**（45 秒气泡内出现「立即回答」按钮，不弹窗不中断；时间用尽后静默基于已有资料作答，零结果也必给回答，不再出现「（已停止）」气泡）；**并发会话**（会话级任务表 `TASKS`、会话级队列/附件/草稿、渲染不持 DOM 引用、抽屉条目显示「生成中」、设置项「并行会话数」1/3/5）、原生 `httpFetch` 与 SSE 拆为双线程池（16/5），避免 10 个引擎被长连接饿死。新增自检：`tools/parallel_smoke.py`、`tools/wrapup_smoke.py`、`tools/timeout_smoke.py`。真机/真实 API 系统验收因当前环境无设备且不读取密钥，仍属未完成验收项（见 `docs/未做清单.md`） |
| **2.12** | 构建 b1130-2322：**F-19 分享原件 + F-14 分享接收**。阅读器新增「分享原件」按钮，通过只读 `content://` 通道（`ShareProvider`，无 AndroidX 依赖）调起系统分享面板；其他 App（系统分享面板、文件管理器）可直接「分享到 DS Harness」把单篇或多篇 PDF / docx / xlsx / pptx / txt / csv / json 送入本机文档库，支持冷启动队列（WebView 就绪后自动处理），PDF 走导入器、Office/文本走附件解析 |
| **2.11** | 构建 b1130-2219：**D-01 文档标签**。每篇文档可增删改标签（最多 8 个、每个最多 20 字符，自动去空与大小写去重）；文档库新增标签筛选条，跨文档同名标签合并；标签存于 SQLite `docs.tags`，重启后保留，删除文档时随原件、索引和批注一并清理；标签按钮支持 44px 触控与无障碍状态，按钮内键盘事件不再误开阅读器 |
| **2.10** | 构建 b1130-2145：**安全与体验补强**。API Key 改存 **AndroidKeyStore 加密**（旧版明文自动迁移并删除，localStorage 不再出现 Key）；流式 **75 秒无数据自动中断** + 生成中每 2 秒落盘；生成中按回车**排队**（顶部显示条数、可取消，回复完自动发）；**诊断日志**（环形 400 行 + 落盘轮转，可查看/复制/导出/清空）；缓存上限可配（0/300/500/800 MB）与超限提醒；缩略图改存独立 `doc_cover` 表；**字号缩放**（90–120%）；文档列表/阅读器**骨架屏**；无障碍：焦点环、`aria-live`、文档条目可键盘打开；新增设计令牌 |
| **2.9** | 构建 b1130-2139：**表格与聊天体验**。xlsx 按 `styles.xml` 识别日期样式，把 45292 这类序列号显示成 `2024-01-01`（带时间则到分钟）；文档搜索命中后**在正文内高亮关键词**；输入框**按会话保存草稿**；用户消息可**编辑重发**（截断其后内容）；回复元信息改为 `↑输入 ↓输出 · 缓存命中` |
| **2.8** | 构建 b1130-2135：**文档问答与治理补齐**。新增**全文摘要**（按 6000 字分块 → 每块要点 → 合并成 300 字摘要，结果存库可重算）；**跨文档对比**（命中多篇时提示逐篇标注来源与差异）；**容量统计与阈值提醒**（>500 MB 提示）+ 文档库一键清理；检索改进：块文本带**父级标题链**（“第二章 考勤 / 2.1 工作时间”，使只有标题的章也能被检索）、查询中属于文档名的词不参与区分；回归集扩到 **50 条**（新增员工手册文档） |
| **2.7** | 构建 b1130-2128：文档主线收尾。阅读器支持**左右滑动翻页 + 双指缩放**；新增**高亮摘录**（正文内联 `mark` 高亮、按页列出、点击复制）与 **导出 Word**（纯 Java 手写 OOXML：Heading1–3、Markdown 管道表→真表格、批注附录，已用 python-docx 校验）；导出内容与批注一并保留；新增 **20 条检索回归集**（`tools/DocRegression`）并修复「一、二、三」作为顶层编号时章节号误算为 1.x 的问题 |
| **2.6** | 构建 b1130-2123：**本机文档知识库**。新增 `DocEngine`（清洗 / 章节树 / 结构感知切块 / 二元组切词 / 打分 / 证据装配）、`DocStore`（SQLite + FTS4，docs/pages/sections/chunks/annotations/qa）、`DocImporter`（SHA-256 去重、原件保存、PDF 按页面树逐页取文本、Office 逻辑分页、封面与扫描页渲染）；`Attachments` 新增按 `/Pages /Kids` 顺序的分页提取；前端新增文档库、阅读器（目录 / 页码 / 字号 / 点选段落 / 批注 / 导出 MD）、全文搜索、`[doc:N]` 可跳转引用与“本轮依据了哪几段”；无命中时给最接近的 3 段并明确告知模型。同时修复：中文路径下 aapt2/zipalign 参数乱码（改用相对路径）、询问框被阅读器遮挡（层级） |
| **2.5** | 构建 b1130-1140：**附件改为按需带入**（正文只存本机 IndexedDB，只有提问里点了文件、说了“它 / 刚才的表格 / 最后一行 / 第 N 页”才把它切片发出去，其余时候不带任何文件正文）；上下文改为**三段式**（滚动摘要 + 关键词相关的2条旧消息 + 最近若干轮），不再无脑发最近 20 条；回复上方会显示本轮实际参考了哪个附件的哪一部分；沿用 2.5 早前的 Office 结构化解析、联网排序升级 |
| **2.4** | 构建 b1127-2620：两幕开屏动画（DeepSeek 标 + 终端日志 → 鲸鱼娘 SVG），全站鲸鱼图标统一为 `#i-whale`，界面手感优化 |
| **2.3** | 构建 b1127-2510：移除「深度思考」开关与语音输入（依赖系统识别服务，多数手机没有）；新增**会话级设置**——每个对话可单独指定模型 / 上下文条数 / 系统提示（点标题下的模型名或会话 ⋯ 打开）；对话区左右滑动可打开、关闭会话列表；智能联网（function calling）+ 检索词语言守卫 + 垃圾结果过滤 + 新闻源；**PDF 文本提取重写**：按字体跟踪 ToUnicode / Identity-H、支持 bfrange 数组与 TJ 词间距，并有整篇乱码判定（乱码直接提示，不再喂给模型）；**用户消息可回看**：点图片全屏预览、点附件看客户端读到的正文并可复制全文、气泡下方可一键复制文字 |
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

- API Key 由 AndroidKeyStore AES/GCM 加密后保存在 App 私有目录；localStorage 不再保存明文密钥，也不会上传任何第三方服务器。
- 会话历史存 localStorage；图片原图存 IndexedDB（`ds_harness_v2`）。
- 文档库存在 App 私有目录：`files/docs/dsh_docs.db`（索引/章节/块/批注）与 `files/docs/<sha256>.pdf` 等原件；卸载即清理。
- 卸载应用即清空全部本地数据。
- 本项目使用 debug 签名，仅供个人侧载。
