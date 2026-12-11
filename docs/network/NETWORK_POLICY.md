# 联网政策（NETWORK POLICY）

> 状态：P0 交付物（A5），2026-12-11
> 依据：`docs\PLAN.md` §2.1（用户决定：GitHub 开源分发，允许联网，**必须注明**）。
> 本文是**唯一权威**的网络行为清单。任何新增域名、新增上报、新增后台请求，**先改本文再改代码**；
> 代码里出现本文没写的网络调用即视为缺陷（§7 给了可执行的检查命令）。

---

## 0. 一句话结论

本项目**默认不联网也能用**（对话 / 语音 / Live2D / 闹钟全部本地）。联网是**为天气这一项功能**开的口子，
外加三个可选项目；所有出网流量必须经过 `NetPolicy` 这一个门，出网内容里**不含任何用户内容**。

| 版本形态 | INTERNET 权限 | 天气 | 版本检查 | 模型下载 | 崩溃上报 |
|---|---|---|---|---|---|
| **默认构建** | 有 | 用户同意后开 | 默认关 | 仅手动 | **不做** |
| **纯离线构建**（`-PlivettsNetwork=none`） | **无** | 无 | 无 | 无 | 无 |

纯离线构建是给"我就是不要任何网络"的用户准备的，也是我们自证"离线可用"的验收形态。
它不需要改代码，只需要去掉权限 + 不挂天气模块（构建开关见 §3.6）。

---

## 1. 全部网络行为总表

编号是一次性分配的，**永不复用**；删掉的功能保留行并标"已废弃"，方便对照旧版披露文案。

| ID | 功能 | 域名 | 是否出网 | 默认 | 可否关闭 | 首次请求时机 |
|---|---|---|---|---|---|---|
| NET-01 | 天气查询（实况） | `api.open-meteo.com` | 是 | 用户同意后开 | 可（设置页单项） | 用户同意披露 **且** 已配置城市 **且** 用户问天气/主动刷新 |
| NET-02 | 城市名 → 坐标 | `geocoding-api.open-meteo.com` | 是 | 同上 | 跟随 NET-01 | 用户在设置里输入城市名并点"查找"时 |
| NET-03 | 版本检查 | `api.github.com` | 是 | **关** | 可 | 用户打开该开关后，启动时最多每 24 小时一次 |
| NET-04 | 模型文件下载 | `huggingface.co`（备用镜像 `hf-mirror.com`） | 是 | **仅手动** | 不触发就不发生 | 用户在导入页点"下载模型" |
| NET-05 | 崩溃上报 | —— | **否** | 不做 | —— | —— |
| NET-06 | 统计 / 广告 / 遥测 SDK | —— | **禁止** | —— | —— | —— |
| NET-07 | 语音识别（可选） | Google 语音服务（系统 `SpeechRecognizer` 决定） | 是（**仅在线路径**） | **需显式同意**；端侧可用时不出网 | 可（设置：仅离线 / 不点麦克风） | 用户点麦克风 且 端侧不可用 且 已同意 |

**为什么只有这几项**：

- NET-01 是用户唯一点名要的功能，也是 Android 相对鸿蒙版的实质增量（鸿蒙侧 `1011900001` 未开放，见 `<assets-dir>\KNOWLEDGE.md` §12）。
- NET-02 是 NET-01 的配套设施：手填城市必须先换成坐标。**但它只在用户主动输入城市时发生**，不是后台行为。
- NET-03 成本极低（一次 GET），但对"用户不知道有新版本"这件事有实际价值；**默认关**是因为它服务的是维护者而不是使用者。
- NET-04 有真实价值（2.4 GB 模型不该逼用户自己找），但工作量大且是**唯一会传大流量的行为**，所以设计成纯手动、可断点、带校验。
- NET-05 **不做**。理由：崩溃上报的价值不足以抵消"一个主打本地的应用却往服务器发东西"的观感风险；真要排查，让用户自己 `adb logcat` 或导出诊断包（本地文件）。
- NET-06 是**红线**：见 §5。

---

## 2. 逐条规格

每条固定七项：**用途 / 域名 / 传输内容 / 触发时机 / 可否关闭 / 失败降级 / 备注**。

### NET-01 天气查询

| 项 | 内容 |
|---|---|
| 用途 | 拿到实况气温、天气现象码、降水/降雪量，供角色说"今天几度、要不要带伞" |
| 域名 | `https://api.open-meteo.com/v1/forecast`（仅此路径） |
| 传输内容 | `latitude`、`longitude`（**已四舍五入到 0.1 度，约 11 km**）、`current=` 字段白名单、`timezone=auto`。**无**设备标识、无安装 ID、无账号、无 Cookie |
| 触发时机 | 用户问天气时（IntentRouter 命中）或用户在天气卡片点刷新；**缓存 30 分钟内不重复请求**（详见 `docs\weather\WEATHER_SPEC.md` §6） |
| 可否关闭 | 可。设置 -> 网络与隐私 -> 天气。关掉后**不定位、不请求、不读缓存**，被问天气时角色如实说看不见 |
| 失败降级 | 返回上次成功缓存（≤6 小时，标注"旧数据"）；无缓存则不产生任何天气台词，走"看不见外面"台词。**绝不编造温度** |
| 备注 | 服务端无 key、无账号；免费额度非商业用途（本项目符合），必须署名 CC BY 4.0，详见 `docs\release\THIRD_PARTY_NOTICES.md` |

### NET-02 城市名 → 坐标

| 项 | 内容 |
|---|---|
| 用途 | 用户手填城市时换成经纬度（NET-01 只接受坐标） |
| 域名 | `https://geocoding-api.open-meteo.com/v1/search` |
| 传输内容 | `name=`（用户输入的**城市名**）、`count=5`、`format=json`。城市名是用户主动输入的、非敏感内容；**不附带任何其他字段** |
| 触发时机 | 只在用户点"查找城市"时。**不做输入即搜**（避免把每次按键都变成一次请求） |
| 可否关闭 | 跟随 NET-01；另外内置城市表（见 §4）可以完全替代它，用户不填自定义城市就永远不触发 |
| 失败降级 | 提示"没找到，换个写法（建议用罗马字/英文）"并**保持原城市不变**；不静默改城市 |
| 备注 | **实测坑**：该接口对中文/日文汉字城市名返回**空结果**（`東京`/`大阪`/`北京`/`上海` 均为 0 条，`Tokyo` 正常返回 2 条）。所以 UI 必须明确提示"请输入英文/罗马字"，或改用内置城市表。证据见 `docs\weather\WEATHER_SPEC.md` §2.3 |

### NET-03 版本检查

| 项 | 内容 |
|---|---|
| 用途 | 告知有新版本（仅提示，不自动下载、不自动安装） |
| 域名 | `https://api.github.com/repos/<OWNER>/<REPO>/releases/latest`（`<OWNER>/<REPO>` 在发布时定稿） |
| 传输内容 | 无请求体、无标识。GitHub 会看到公网 IP（§5 已披露） |
| 触发时机 | 开关为开时，启动后延迟 5 秒、且距上次检查 ≥24 小时才请求一次。前台才检查，退到后台不检查 |
| 可否关闭 | 可，**默认关** |
| 失败降级 | 静默。**不弹窗、不提示"检查失败"**（用户没主动问，失败噪音是负价值） |
| 备注 | GitHub 匿名 API 限流 60 次/小时/IP，24 小时一次完全够用。HTTP 404（无 release）按"没有新版本"处理 |

### NET-04 模型文件下载引导

| 项 | 内容 |
|---|---|
| 用途 | 帮用户把 2.4 GB 的 GGUF 模型弄到手机上（这是"clone 下来跑不起来"的第一大原因） |
| 域名 | `https://huggingface.co`（备用镜像 `https://hf-mirror.com`，**仅当用户手动切换镜像**） |
| 传输内容 | 只有下载请求本身。**不发送设备指纹、不发送安装 ID** |
| 触发时机 | 只在用户点"下载模型"时开始；默认**只给下载链接与校验值**，不自动开始 |
| 可否关闭 | 不点就不发生。可以整块移除（设置里隐藏入口） |
| 失败降级 | 断点续传（Range）+ 失败可重试；**校验不过直接删除文件并报错**，不允许"文件在但不完整" |
| 备注 | 必须校验 SHA-256（值写在 `docs\release\ASSET_FETCH.md`）；下载中显示真实进度与剩余时间，不显示假进度 |

### NET-07 语音识别（可选，默认需要显式同意）

| 项 | 内容 |
|---|---|
| 用途 | 让用户"说一句"代替打字（对标鸿蒙 `SpeechInput.ets`）。**端侧优先**：Android System Intelligence 的端侧识别可用时**永不出网** |
| 域名 | `www.google.com` / `speech.googleapis.com` 等由 **Google 语音服务**（系统 `SpeechRecognizer` 提供方）决定；应用本身不直连任何域名 |
| 传输内容 | **用户说出的语音音频**（由系统识别服务上传）。应用不附带设备标识、安装 ID、账号或对话文本 |
| 触发时机 | **只有**用户点了麦克风按钮、且端侧识别不可用、且用户已在同意框点「使用在线识别」时 |
| 可否关闭 | 三档：① 不点麦克风 = 完全不发生；② 同意框点「取消」= 不启用；③ 设置 → 语音输入 → 「仅离线」= **永不走云端**（端侧不可用就直接提示不支持） |
| 失败降级 | 无网络/识别失败 → 中文提示（「端侧识别不可用」「没听清，再说一次？」），不影响文字输入 |
| 备注 | 同意会持久化（`livetts_asr/asr.allowOnline`），可在设置里切「仅离线」撤回；纯离线构建（§3.6）**不声明 INTERNET**，此时语音输入只能走端侧，端侧不可用时提示"此构建为纯离线版" |

**为什么这一条需要单独成条**：它是本项目**唯一会把用户内容（语音）发出去**的功能。
所以：默认不启用、必须显式同意、文案里明写"你的语音会被发送到 Google 的语音服务"、并给「仅离线」开关。

### NET-05 崩溃上报（**决定：不做**）

保留此条是为了**说明为什么不做**，避免以后有人"顺手"加回来：

1. 崩溃栈里可能夹带用户输入（对话文本经常出现在异常消息里）→ 与 §5 红线冲突，除非做脱敏，而脱敏做不对就是泄漏。
2. 一个主打"对话不出本机"的应用，第一个把内容发出去的往往是崩溃 SDK。
3. 替代方案：本地导出诊断包（`logcat` + 自己的 ring buffer），由用户**自己决定**发给谁。

**若将来一定要做**，硬性条件（缺一不可，且必须先改本节）：
默认关闭；只在用户手动勾选后生效；上报前在屏幕上**原文展示将要发送的内容**；只发栈与版本号，不发 logcat 全文；
单独的域名条目；单独的关闭开关。

### NET-06 明确禁止（红线，不可协商）

以下任一出现在依赖里，都算**破坏"离线可用"承诺**，必须在合入前删除：

- 任何统计/归因/推送/广告 SDK（Firebase、Google Analytics、友盟、Bugly、Sentry、Crashlytics 等）。
- Google Play Services 的任何组件（即使只是 `play-services-basement` 间接依赖，也可能带 FCM/统计）。
- 任何在 `Application.onCreate` 或启动路径里发起请求的第三方库。
- WebView 里加载任何远程 URL（Live2D 层必须 100% 本地，见 §5.2 的自证）。

检查方式：`.\gradlew :app:dependencies` 全量过一遍；并在 `docs\release\REPO_CONTENTS.md` 的审查清单里留一条。

---

## 3. `NetPolicy` 模块设计

目标：**一个文件就能看完这个应用会连谁**。所有业务代码不许直接 new HTTP 客户端。

### 3.1 单一出口（形状，不含实现）

```kotlin
// app/src/main/java/com/livetts/android/net/NetPolicy.kt  —— 全项目唯一的出网入口
enum class NetFeature { WEATHER, GEOCODING, UPDATE_CHECK, MODEL_DOWNLOAD }

data class NetRequest(
    val feature: NetFeature,
    val url: String,                       // 必须命中 allowList，否则直接失败
    val timeoutMs: Int = 12_000,
    val maxRetries: Int = 1,
)

sealed interface NetResult {
    data class Ok(val body: ByteArray, val elapsedMs: Long) : NetResult
    data object Disabled : NetResult        // 该功能被用户关闭
    data object NoConsent : NetResult       // 还没过首次披露
    data class Failed(val reason: NetError) : NetResult
}

enum class NetError { TIMEOUT, DNS, TLS, HTTP_4XX, HTTP_5XX, BODY_TOO_LARGE, HOST_NOT_ALLOWED, IO }

object NetPolicy {
    /** 唯一出口。内部强制：host 白名单、UA、超时、重试上限、响应体积上限。 */
    suspend fun execute(req: NetRequest): NetResult

    fun isEnabled(feature: NetFeature): Boolean
    fun setEnabled(feature: NetFeature, on: Boolean)     // 写盘并立即生效

    fun hasConsent(): Boolean
    fun grantConsent()                                    // 首次披露页"同意"时调用
    fun declineAll()                                      // "全部保持离线"

    /** 审计用：返回本次运行中实际发生过的请求摘要（不含内容），设置页"网络日志"可直接显示。 */
    fun auditLog(): List<AuditEntry>
}
```

要点：

- `execute()` 之外**没有**别的请求方法。业务层拿到的只能是 `NetResult`，拿不到 `OkHttpClient`。
- 失败分类进 `NetError`，便于 UI 给**人话**（"连不上，可能没网" vs "对方服务器出问题了"），也便于日志脱敏。
- `auditLog()` 只记 `feature / host / status / elapsedMs / 时间`，**不记 URL 的 query**（query 里有坐标）。

### 3.2 host 白名单（编译期常量）

```kotlin
private val ALLOWED_HOSTS = setOf(
    "api.open-meteo.com",
    "geocoding-api.open-meteo.com",
    "api.github.com",
    "huggingface.co",
    "hf-mirror.com",
)
```

不在表里的 host → 直接返回 `HOST_NOT_ALLOWED`，**不发包**。要加域名必须同时改本文（§1 表）与这个常量，
两处不一致则 code review 不通过。

### 3.3 超时与重试

| 请求 | connect | read | 总上限 | 重试 | 说明 |
|---|---|---|---|---|---|
| 天气 / 城市 | 5 s | 8 s | 12 s | 1 次（间隔 800 ms） | 用户在前台等结果，不能等 30 秒 |
| 版本检查 | 5 s | 8 s | 10 s | 0 次 | 后台操作，失败就静默 |
| 模型下载 | 10 s | 30 s（每块） | 无总上限 | 分段重试（最多 5 次） | 需要续传，不能一个超时弃掉整个文件 |

- 只对 `TIMEOUT` / `DNS` / `IO` 重试；**4xx 一律不重试**（重试 4xx 只是浪费对方资源）。
- 重试次数是**上限**，不是承诺；总耗时不能超过上表总上限。

### 3.4 User-Agent（对方统计用）

```
liveTTS-Android/0.1.0 (+https://github.com/<OWNER>/<REPO>)
```

- 格式：`<项目名>/<versionName> (+<仓库地址>)`。版本号取自 `BuildConfig.VERSION_NAME`，不写死。
- **不含**机型、系统版本、语言、安装 ID。理由：对方只需要知道"是哪个项目、哪个版本"来做流量归因，
  这与 PLAN §2.1"注明就行"的精神一致。

### 3.5 默认不上报任何用户数据（技术保障）

| 措施 | 为什么 |
|---|---|
| `CookieJar.NO_COOKIES`，不持久化任何 Cookie | 防止被当成跨会话标识 |
| 不做设备指纹（不读 `ANDROID_ID` / IMEI / MAC / 序列号） | 这些字段一旦出现在请求里就是标识 |
| 坐标**先四舍五入到 0.1 度**再拼进 URL | 0.1 度约 11 km，只够天气，不够定位到人 |
| TLS only：`android:usesCleartextTraffic="false"` + 网络配置文件 | 明文一律拒绝 |
| 响应体积上限 64 KB（天气/城市）、1 MB（版本） | 防止对方回一个巨大 body 把我们拖死 |
| 请求只允许 GET | 没有 body 就没有"顺手塞进去的东西" |
| 请求头白名单：只放 `User-Agent`、`Accept` | 不继承系统默认头里的可疑字段 |
| 所有 URL 常量集中在一个 `NetEndpoints.kt` | 改域名时不会漏 |

### 3.6 纯离线构建开关

`app/build.gradle.kts` 增加一个属性（**A1 尚未实现，这里只定契约**）：

- `-PlivettsNetwork=none`：不声明 `INTERNET` 权限，`NetFeature` 全部强制 `Disabled`，天气卡片在设置里显示"此构建为纯离线版"。
- `-PlivettsNetwork=weather`（默认）：只有 NET-01 / NET-02 可能发生。

验收方式：`aapt dump permissions app-debug.apk` 里**没有** `android.permission.INTERNET` 即通过。

---

## 4. 首次启动披露文案（可直接用）

要求（PLAN §2.1）：**一次、不可跳过、但在首次网络请求之前**。落地形态：首次启动后第一屏，点完才进主界面；
文案与按钮**逐字**照抄本节。

### 4.1 披露页文案

```
首次启动须知

这是一个主要在本机运行的角色伴侣应用。对话、语音、立绘都在手机里完成，
不联网也能用。下面这些是它可能联网做的事，请你知情后再决定。

会联网做的事（只有这四项）

1. 查天气
   访问 api.open-meteo.com，发送一个「城市级」坐标（已四舍五入到 0.1 度，
   大约 11 公里），换回温度、天气现象、是否下雨下雪。默认 30 分钟内最多一次。

2. 把城市名换成坐标
   你在设置里输入城市名并点「查找」时，访问 geocoding-api.open-meteo.com。
   只发送你输入的城市名，不发送别的东西。

3. 版本检查（默认关闭，需要你打开）
   打开后访问 api.github.com，读取本项目的最新版本号，最多 24 小时一次。

4. 下载模型文件（只在你手动点「下载」时）
   下载 GGUF 模型时访问 huggingface.co。这是唯一会传大量数据的行为，
   不点就不会发生。

永远不会离开这台手机的

- 你和角色的全部对话内容
- 你的语音、语音模型、角色卡内容
- 精确位置：GPS 坐标只在手机内换算成 0.1 度后才可能随天气请求发出；
  不开启天气就一次都不会发出去
- 通讯录、照片、剪贴板、应用列表、设备标识（我们根本不读这些）

必须说清的一件事

任何联网请求，对方都能看到你的公网 IP。这是网络的基本事实，我们不假装它不存在。
除此之外，我们不额外发送任何能指向你这个人的信息。

随时可以关

设置 -> 网络与隐私：天气、版本检查各自独立开关。
全部关掉之后，这个应用就回到纯离线状态，能力和第一次装上时一样（对话、语音、立绘、闹钟都还在）。
[ 同意并继续（同时开启天气） ]     [ 全部保持离线 ]
```

按钮语义（必须固定）：

- **同意并继续** -> `NetPolicy.grantConsent()` + 开启 NET-01/NET-02，进主界面。只写一个布尔值 + 版本号，设备上不存别的东西。
- **全部保持离线** -> `NetPolicy.declineAll()`，所有功能 `Disabled`，天气卡片显示"未开启"，被问天气时走"看不见外面"台词。

### 4.2 入口常驻（不能只有一次）

设置页必须有一节 **"网络与隐私"**，内容与披露页一一对应：

| 设置项 | 副标题（照抄） |
|---|---|
| 天气 | 开：允许查询实况天气（发城市级坐标给 Open-Meteo）／关：不定位、不查天气，被问到时角色说看不见外面 |
| 版本检查 | 开：每天最多一次检查新版本／关：完全不连 GitHub |
| 查看本机网络日志 | 打开后列出本次运行发生过的请求（只有域名、状态、耗时，没有内容） |
| **纯离线模式** | 开：以上全部关闭，并且不再发起任何请求（重启后仍然生效） |

### 4.3 文案纪律

- 不能写"我们不会收集你的数据"这类笼统保证 —— 要写**具体不发什么**。
- 不能写"匿名"（IP 就是可追的）—— 要说"我们不额外发送身份信息，但对方能看到 IP"。
- 域名必须是字面量，不能写"第三方天气服务"这种模糊说法。
- 发现文案与代码不一致时，**以本文为准改代码**。

---

## 5. 红线：这些内容一律不得外传

### 5.1 清单（任何一条外传都算 P0 事故）

| 类别 | 具体内容 | 保障 |
|---|---|---|
| 对话内容 | 用户输入、模型输出、历史上下文、prompt 全文 | 全流程不经过网络模块；LLM 在 JNI 内本地推理 |
| 语音 | 麦克风 PCM、TTS 输出的 PCM/WAV、TTS 模型与声线特征 | 录音与合成都在本地；`SpeechInput`（若移植）不落盘不外发 |
| 卡内容 | `.lcard` 内的人格文本、台词库、`persona.txt`、`lines.json` | 只在本地解析 |
| 图像 | Live2D 贴图、截图、用户上传图 | 无上传路径；无水印/遥测 |
| **精确坐标** | 比"城市级"更细的任何位置（>0.1 度精度、WGS-84 原始值、街道/POI） | 出网前四舍五入到 0.1 度；GPS 原始值只在内存；**不落盘**（也就能保证不会被第二个请求带出去） |
| 设备标识 | `ANDROID_ID`、IMEI、序列号、MAC、广告 ID、已安装应用列表 | 不读、不发；`NET-06` 禁止任何会自动联网的 SDK |
| 文件系统 | 用户选择的目录路径、卡包路径、模型路径 | URL 里只放必需的 query；不放本地路径 |

### 5.2 怎么自证（不是嘴上说）

1. **静态**：`grep -rn "open-meteo\|github.com\|huggingface" app/src/main/java` 应当只命中 `net/NetEndpoints.kt` 与 `net/NetPolicy.kt`。
2. **静态**：除 `net/` 包外，源码里不得出现 `OkHttpClient`、`HttpURLConnection`、`URL(`、`Socket(`。
3. **运行**：设置页"网络日志"在不开天气时应当是空列表。
4. **运行**：纯离线构建（`-PlivettsNetwork=none`）的 APK 里没有 `INTERNET` 权限。
5. **WebView**：Live2D 层必须零网络。现状已满足 —— 实测 `assets/web/index.html` 只加载本地脚本，
   且 `model_data.js` 把 moc3/贴图/动作全部内联成 `data:` URL（原文注释："加载零网络请求"）。
   **仍要加防御**：`WebViewClient.shouldInterceptRequest` 里拒绝任何 `http(s)` 请求并记一条本地日志，
   这样将来谁往 web 层塞了个 CDN 链接，也不会真的发出去。
6. **抓包**：真机 `adb shell settings put global http_proxy` 或路由器侧观察，跑一轮完整对话 + 问一次天气，除上表内容外不应出现其他域名。

---

## 6. 与产品行为的关系（避免"关了功能就废了"）

关闭任何联网项之后，应用必须**仍然是完整的角色伴侣**：

| 场景 | 关掉之后的表现 |
|---|---|
| 用户问天气 | 命中 IntentRouter 的天气意图，直接回"看不见外面"（沿用鸿蒙版台词，见 §6.1），**不进 LLM**（模型会编温度） |
| 问候语里想提天气 | persona 上下文注入 `外の天気は見えない。`，提示模型不要编 |
| 图片/语音/对话 | 完全不受影响 |
| 闹钟/提醒 | 完全不受影响 |

### 6.1 失败/关闭时的固定台词（继承 `<assets-dir>\entry\src\main\ets\services\IntentRouter.ets` L159-167）

```
ja: 外の様子は見えないのよ。窓の外、自分で見てきなさい。
zh: 我看不见外面呢。你自己去窗边看一眼吧。
```

---

## 7. 审计与变更流程

### 7.1 合入前检查（照抄到 PR 模板）

```powershell
# 1) 出网调用是否只在 net/ 包
Get-ChildItem app\src\main\java -Recurse -Filter *.kt |
  Select-String -Pattern 'OkHttpClient|HttpURLConnection|URLConnection|Socket\(' |
  Where-Object { $_.Path -notmatch '\\net\\' }
# 期望：无输出

# 2) 域名是否只出现在 NetEndpoints.kt
Get-ChildItem app\src\main\java -Recurse -Filter *.kt |
  Select-String -Pattern 'https?://'
# 期望：只命中 net\NetEndpoints.kt（注释除外）

# 3) 有没有偷偷引入自动联网的依赖
.\gradlew :app:dependencies --configuration debugRuntimeClasspath |
  Select-String -Pattern 'firebase|crashlytics|sentry|analytics|play-services'
# 期望：无输出
```

### 7.2 变更规则

1. **新增一个域名** = 新增一条网络行为 = 必须同时改：本文 §1 表 + §4 披露文案 + `NetEndpoints.kt` + `ALLOWED_HOSTS` + `README.md` 网络行为节。
2. **新增一个上报类功能** = 重大变更，需要单独评审，且默认必须是关的、必须能在屏幕上看到将发送的内容。
3. 任何人把请求写在 `net/` 之外，视为缺陷而不是风格问题。

---

## 8. 未决事项（需用户确认）

| 事项 | 现状 | 需要谁定 |
|---|---|---|
| GitHub 仓库地址（`<OWNER>/<REPO>`） | 未定 | 用户，决定后回填 UA 与 NET-03 的 URL |
| 是否提供"纯离线构建"的官方发布包 | 提议有，未实现 | 用户 + A1 |
| 版本检查默认开还是默认关 | 本文定**默认关** | 用户可否决 |
| 是否加内置城市表（替代 NET-02） | 提议加，见 `docs\weather\WEATHER_SPEC.md` §5 | 用户 |
