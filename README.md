# DS Mobile Harness

一个跑在 Android 上的 **DeepSeek API 客户端 + 本地 Agent 框架（Harness）**。

不是简单的聊天套壳——它在模型外面加了一层「工具 + 文件管道」，让模型能自己检索本地文档，从而绕开 API 的上下文长度限制。

---

## 核心思路

```mermaid
flowchart LR
    A[你提问] --> B[模型判断是否需要资料]
    B -->|需要| C[调用 search_docs]
    C --> D[本地 IndexedDB 检索<br/>返回最相关段落]
    D --> E[模型读这几段]
    E --> B
    B -->|够了| F[回答]
```

**文档不常驻上下文，用的时候才检索进来**，所以导入 10 MB 文档也不会撑爆 token。

---

## 功能

| 模块 | 说明 |
|---|---|
| 纯聊天 | 无预置提示词，可选填系统提示词 |
| 多会话 | 新建 / 切换 / 重命名 / 删除，本地持久化 |
| 文档库 | 导入 txt / md / docx（≤10MB）→ 自动切片 → 存 IndexedDB |
| 工具调用 | `list_docs` / `search_docs` / `read_chunk` / `calc` |
| 执行轨迹 | 界面显示每次工具调用的参数与结果摘要 |
| 上下文可视化 | 消息条数、token 估算、逐条删除 |
| 图片 | 原生选择器 + 压缩后以 OpenAI 多模态格式发送 |
| 余额查询 | 调用 `GET /user/balance` |
| 模型自定义 | 支持手填 model id，或一键拉取 `/models` 列表 |
| UI | 蓝黑配色 + DeepSeek 蓝，含背景光晕、消息入场、脉冲按钮等动效 |

---

## 环境要求

| 组件 | 版本 |
|---|---|
| JDK | 17 或以上（本项目在 21 上验证） |
| Android SDK | platform 35 + build-tools 34.0.0 |
| Gradle | 8.9 |
| AGP | 8.5.2 |

### 构建

```bash
# 1. 复制 local.properties 模板并填入你的 SDK 路径
echo "sdk.dir=/path/to/Android/Sdk" > local.properties

# 2. 构建 debug 包
./gradlew assembleDebug
# 或者用本地 gradle：
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

---

## 目录结构

```
.
├── app/
│   ├── build.gradle
│   ├── keystore/debug.keystore      # 固定调试签名（密码 android）
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/index.html        # 整个前端（HTML+CSS+JS 单文件）
│       ├── java/com/ds/harness/
│       │   └── MainActivity.java    # WebView 壳 + 原生桥
│       └── res/                     # 主题与图标
├── build.gradle
├── settings.gradle
├── gradle.properties
└── local.properties                 # 本机 SDK 路径（不入库）
```

前端是**单文件** `assets/index.html`，全部逻辑都在里面，改 UI 只需动这一个文件。

---

## 原生桥接接口

`MainActivity` 通过 `addJavascriptInterface` 暴露：

| 方法 | 作用 |
|---|---|
| `pickImage()` | 系统选图 → 解码压缩 → 回传 data URL |
| `pickFile()` | 选文件 → 提取文本（txt/md/docx，限 4 万字） |
| `pickDocument()` | 文档库导入 → 全文回传（≤10MB） |
| `openUrl(url)` | 调系统浏览器 |
| `copyText(text)` | 写剪贴板 |

JS 侧回调：`window.__pickResult(obj)`、`window.__docResult(obj)`

---

## 已知问题

### ⚠️ 安全软件会拦截 aapt2（已定位并解决）

**症状**：构建报错

```
AAPT: ...\stable_resource_ids_file\...\stableIds.txt: error: failed to open: 数据无效 (13)
AAPT: ic_launcher.png: error: file failed to compile
```

**实测结论**（火绒 5.x）

| 条件 | 结果 |
|---|---|
| `build-tools/34.0.0/aapt2.exe` 原地运行 | ❌ 无法创建任何文件 |
| 同目录改名 `aapt2x.exe` | ❌ 仍失败（按路径拦截） |
| 整个 build-tools 目录加入信任区 | ❌ 未生效 |
| 把 aapt2 复制到**已信任的项目目录**内 | ✅ 正常 |

**原因**：HIPS 按 **SDK build-tools 路径** 拦截 `aapt2.exe` 的写文件行为，与文件名/内容无关。

**解决办法**（本项目已内置）：把 aapt2 副本放进项目 `tools/`，并指向它。

```powershell
$b = "C:\path\to\sdk\build-tools\34.0.0"
New-Item -ItemType Directory -Path ".\tools" -Force | Out-Null
Copy-Item "$b\aapt2.exe" ".\tools\aapt2.exe" -Force
```

```properties
# gradle.properties
android.aapt2FromMavenOverride=<项目绝对路径>/tools/aapt2.exe
```

> ⚠️ **关键坑**：`gradle.properties` 按 ISO-8859-1 解析，**路径含中文必须写成 `\uXXXX` 转义**，
> 否则会报 `Specified AAPT2 executable does not exist` 且路径显示为乱码。
>
> 生成转义串：
> ```powershell
> $p = "C:/Users/you/我的项目/tools/aapt2.exe"
> -join ($p.ToCharArray() | % { if([int]$_ -gt 127){ '\u' + ([int]$_).ToString('x4') } else { $_ } })
> ```

> 别人 clone 后：如果没被安全软件拦截，**直接删除这一行**即可。



---

## 版本历史

| 版本 | 内容 |
|---|---|
| 1.8 | 开屏换成 AI 生成立绘（`assets/boot.jpg`，可自行替换），带径向遮罩融合 |
| 1.7 | 开屏支持外部图片（`boot.jpg`/`boot.png`），缺失时自动回退内置 SVG |
| 1.6 | 开屏改为 Q 版鲸鱼娘 SVG（蓝发 / 耳鳍 / 尾鳍 / 女仆装 / 呆毛） |
| 1.5 | **每个会话独立参数**：模型 / 思考模式 / 温度 / 上下文条数 / token 预算 |
| 1.4 | 开屏动画、思考模式、上下文预算、定价标注、默认模型改为 `deepseek-flash` |
| 1.3 | UI 全面重做：蓝黑配色、背景光晕动效、气泡渐变、脉冲按钮、鲸鱼空状态、快捷提问 |
| 1.2 | 修复图片未发送（`buildApiMessages` 丢失多模态分支） |
| 1.1 | 模型可自定义 + 拉取 `/models` + 回显真实 model 字段 |
| 1.0 | 首个版本：文档库 + 4 个工具 + Agent 循环 |

---

## 说明

- API Key 仅保存在设备本地（localStorage），不上传任何第三方服务器
- 对话历史存 WebView localStorage，卸载即丢失
- 文档存 IndexedDB（`ds_harness`），仅本机
- 本项目使用 debug 签名，仅供个人侧载使用
