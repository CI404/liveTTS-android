# GPT 2026-12-26 分支并入记录（v2.1.0 草稿）

> 状态：**已并入 `integrate/gpt-2026-12-26` 分支（基于 main `de722e5`，v2.0.0）**；未 push、未发版、
> 未改 `versionName` / `versionCode`、未在真机或模拟器上验收。
> 本文记录「接受了什么、丢掉了什么、为什么、还差什么」。

## 1. 来源与合并方式

| 项 | 值 |
|---|---|
| 来源仓库（只读参考） | `E:\workspace\LiveTTS-Android`，分支 `android/harmony-ui` |
| 来源提交 | `5369ff5`（Rework Android character, chat and library screens and harden local imports and speech lifecycle）+ `24d4099`（Integrate Android avatar backends, card voices, optional cloud dialogue and per-character companion settings） |
| 来源基线 | `e32ce48`（旧开发树，接近旧 v1.0.1；与主库历史无关） |
| 主库 | `E:\repos\liveTTS-android`，`main` `de722e5`（v2.0.0，已对齐鸿蒙 2.0.1 的合规/引导、记忆/日记、主动关怀、NL 提醒、云端 LLM+工具、人格编辑、能力总览、三开关、气泡同步、外置 Live2D 库+bindings、双语 G2P 等） |
| 工作分支 | `integrate/gpt-2026-12-26` |
| 方式 | 两条 git 历史无关，**不是 git merge**。按能力逐项移植 GPT 独有的新能力，主库现有模块全部保留；`E:\workspace\LiveTTS-Android`、`E:\liveTTS`、`E:\liveTTS-Android` 均未改动（只读参考/取资产） |

分支上的提交（按时间顺序）：

| 提交 | 内容 |
|---|---|
| `11934d1` | `feat(tts): card voice via MindSpore Lite .ms with builtin ONNX fallback` |
| `6992bd2` | `feat(render): multi-engine avatar backends (PMX / glTF / GLB / Spine)` |
| `3bfc408` | `chore(android): adopt GPT icons, speech queries and small hardening fixes` |
| 文档提交 | 本文件 + README + `docs/release/RELEASE_NOTES_v2.1.0.md` |

---

## 2. 接受并并入的内容

### 2.1 A. CardVoice：卡内 MindSpore Lite `.ms` 语音

**新增依赖（本地文件，无新增下载/仓库）**

- `app/libs/mindspore-lite-2.6.0.aar`（4,760,360 B），`app/build.gradle.kts` 里一行
  `implementation(files("libs/mindspore-lite-2.6.0.aar"))`；未改 GPT 的 snapshot/资产 staging 逻辑
  （主库仍从 `-PlivettsSourceRoot=E:/liveTTS` 取内置 ONNX/G2P 资产）。
- AAR 来源：MindSpore Lite 2.6.0 Android 包，下载页
  <https://www.mindspore.cn/lite/docs/en/r2.6.0/use/downloads.html>。
  - 原始包 SHA-256：`b6157014e0c74b49754f88f2574f9956ff3e3eb33f2cc18af58fbd3b4f2b81fc`
  - AAR SHA-256：`466B66DD54D36C4CA025C695D69263AE6AF0191654CFE95C668CEEF7CD6CC21F`
  - 实测内容：`jni/arm64-v8a/`（`libmindspore-lite.so`、`libmindspore-lite-jni.so` 及 train 库）与
    `jni/armeabi-v7a/`，**没有 x86_64 原生库**。
- 许可：MindSpore Lite 为第三方组件，发布前须按 `docs/release/THIRD_PARTY_NOTICES.md` /
  `OPENSOURCE_COMPLIANCE.md` 的流程复核其许可证与再分发条款（本次未改合规清单，需要在发布前补登）。

**移植的代码**

- `tts/CardVoice.kt`（整文件照搬）：`open/encode/decode/close`。用 MindSpore Lite CPU（`MSContext.init(2, 0)` +
  `DT_CPU`）加载卡内 `.ms`：校验 `MSL2` 文件头、大小 > 1 MiB、路径必须在语音目录内、模型输入数为 3。
  - 编码器：只有 **HK416 那一份特定 `text2dur.ms`**（28,114,480 B、`symbols.size == 52`、
    SHA-256 `78C5D6033AC7E14C64951D7B40416F442E645F7F661D6EE7405E00787804BC7`）改用配套的 ONNX 编码器
    （GPT 交接说明：该图在 Lite 的 attention `Where` 算子上失败）；其它模型用 MindSpore 编码器。
    **不会**拿别的角色的权重做替身。
  - 解码器：始终用卡内 `mel2wav.ms`。
- `tts/OnnxTts.kt`：构造参数 `encoderOnly: Boolean = false`（只 materialize/打开 text2dur 会话，不碰内置 mel2wav）；
  `sha256` 从 private 改为 internal。默认 `false`，内置语音路径不变。
- `tts/TtsEngine.kt`：`create(..., voiceDir: File? = null)`（默认值，自检/旧调用不受影响）。
  - `voiceDir != null` → 从 `File(voiceDir, "meta.json")` 读 `VitsMeta`（`fromJson` 主库已有）；保留主库原有的
    `TWO_STAGE`、22050 Hz / hop 256、符号表非空校验；`G2P.loadCard(...)`；`OnnxTts(encoderOnly = true)`；
    `CardVoice(voiceDir, meta, onnx)`。
  - `warmUp()` → `card?.open() ?: onnx.open()`；`close()` → `card?.close()`；
    合成 → `card?.encode(...) ?: onnx.text2Dur(...)`、`card?.decode(...) ?: onnx.mel2Wav(...)`；新增
    `require(frames in 1..4096)`（GPT 同款防呆）。
  - `sampleRate` / 默认配置 / `TtsRuntimeConfig` 未改；`synthesize` 里原有的「按卡语言从卡 meta 读 accent_dict →
    `g2p.configureCard(language, accent)`」逻辑保留。
- `tts/G2P.kt`：新增 `internal fun loadCard(dir, meta, readAsset)`。
  - 卡内假名表 / 重音词典从**卡内语音目录**读（`meta.kanaTable` / `meta.accentDict`，缺省
    `tts/kana_phoneme.json` / `tts/accent_dict.json`；同样做 canonical 路径与大小校验）。
  - `ja_dict` / `zh_dict`（以及两处硬编码假名覆盖规则）仍走主库内置资产（通过 `readAsset` 回调），
    **主库双语 G2P 与 `configureCard` 路由不被覆盖回 GPT 的旧版本**。
  - 与 GPT 不同的加固：卡内词典缺失、为空、越界或 JSON 损坏时抛 `TtsSetupException`/`IllegalArgumentException`
    （GPT 的版本在坏 JSON 时可能静默 `loaded=true` 但产不出音）；上层据此回退内置语音。
- `core/CardStore.kt`：
  - `Card.cardVoiceDir: File?` 计算属性 + `resolveCardVoiceDir(cardDir, voiceDir, hasVoice)`（internal，纯函数）：
    只有 `contents.voice`/`contents.vits` 声明存在、`voiceDir` 是安全相对路径（拒绝 `..`、绝对路径、盘符、反斜杠；
    规范化后仍在卡目录内）且 `<dir>/meta.json` 存在时才返回；`voiceDir` 缺省为 `vits`（与 `TtsEngine` 读
    accent 的默认一致）。
  - `applyActive()` 开头调用 `ConversationController.setVoice(active?.cardVoiceDir)`：冷启恢复、设置页切卡、
    `switchToBuiltin`、人格保存触发的 `applyActive` 都自动带上；内置角色传 `null`。
  - `voiceNote` 文案更新（设置页角色卡列表显示）：有卡内语音 → 「卡内语音：MindSpore Lite（.ms；arm64，两阶段
    22050Hz；不兼容时回退内置 ONNX 语音）」；声明了但没有可用 `meta.json` → 明确说缺 meta.json、沿用宿主声音。
- `core/ConversationController.kt`：
  - 对外 `fun setVoice(dir: File?) = Voice.select(dir)`。
  - `Voice` 新增 `voiceDir` / `selectedVoiceDir`、`select(dir)`、`fallback()`：
    - 同一目标重复 `select` 空操作（不清语气词缓存）；目标变化时 `speechGen++`、清空 `fillerPcm`、同步复位
      `fillerPrefetchStarted`，并在单线程 `worker` 上串行关闭旧引擎、置 `engine = null`、切换 `voiceDir`。
      正在朗读的旧段由原有 `speechGen` 门闩丢弃；引擎在下次 `ensureLocked` 时按新 `voiceDir` 懒创建。
    - `ensureLocked`：带 `voiceDir` 创建或 `warmUp` 抛错 → `fallback()` 后递归用内置引擎重试；内置引擎自身失败照旧抛出。
    - `fallback()`：关闭卡内引擎、`voiceDir = null`、清语气词缓存、`createError = null`，主线程状态行提示
      「角色声音不兼容，已使用内置语音」。
    - `speakSegment`：`synthesize` 抛错且 `voiceDir != null` → 记日志、`fallback()`、`ensureLocked(context)` 用内置
      ONNX **重试本段**；`speak` 循环里后续段改用当前 `engine`（回退后已是内置引擎）。
  - 合规闸门（`ComplianceSession.isAgreed`）、静音（`UserControlsState.voiceMuted`）、首次 AI 语音提示
    `maybePlayVoiceNotice`、`pending`/`awaitIdle`/`speechGen`、气泡 `bubbleSpeechQueued/Ended` 以及
    `speakSegment` 返回 `Boolean` 的语义均未改动；`select` 本身不合成、不播放，因此不绕过任何闸门。
  - 设置页 `switchCard` 在 `CardStore.switchTo...` 之后调用 `ConversationController.warmVoice(context)`：新声音
    提前创建 + 重合成语气词缓存（静音时 `warmVoice` 内部自动跳过）。
- `MainActivity.kt`：设置页角色卡区提示从「卡内 MindSpore 语音（.ms）暂不支持」改为
  「卡内 MindSpore 语音（.ms，arm64）可用；不兼容时回退内置 ONNX 语音」。

**回退边界（需要知道）**

- 触发自动回退的是**抛出的异常**：`TtsEngine.create`（读 meta/G2P/原生库缺失）、`warmUp`（加载/构图失败）、
  `synthesize`（推理失败）。x86_64 设备没有 MindSpore 原生库，会在加载阶段抛错 → 自动回退内置 ONNX。
- 如果卡内 G2P 正常加载但合成**返回空 PCM**（例如音素表不匹配导致 `textToIds` 为空），走的是主库原有
  「没合成出声音（note）」空结果路径，**不会**触发回退（与 GPT 行为一致）。这类卡会被主库的符号检查/空结果日志暴露，
  但用户听到的是静音而不是内置语音——需要真机确认实际卡是否落入这种情形。
- 只支持：日语假名/重音词典路径、两阶段、22050 Hz、hop 256、hidden 192、`sid = 0`、`.ms` 放在卡内语音目录。
  中文专用音素、三段式模型、其它采样率/hidden 均未移植；`meta.json` 不合规时直接回退。
- 卡内语音只在卡目录生效（不读 APK assets 里的 `.ms`）。

**测试**

- `app/src/test/.../core/CardVoiceDirTest.kt`（5 项）：显式目录、缺省 `vits`、嵌套/空白目录、`meta.json` 缺失 /
  未声明语音、安全相对路径（`..`、绝对路径、盘符、反斜杠、`vits/../../outside` 等全部拒绝，卡外合法目录也被拒）。
- `app/src/test/.../tts/G2PLoadCardTest.kt`（6 项）：卡内假名表/重音词典优先于资产词典；`ja_dict` 仍来自资产；
  `configureCard` 仍可覆盖；meta 为空时用默认文件名；词典缺失 / JSON 损坏 / 路径越界均抛错。
- 未做：真机/模拟器上的 MindSpore 加载、推理、音质、延迟、切换体验测试（无 adb，按约定不连设备）。

### 2.2 B. 多引擎渲染后端（PMX / glTF / GLB / Spine）

**新增资产（`app/src/main/assets/character/`）**

| 文件 | 来源 | 说明 |
|---|---|---|
| `engine.bundle.js` | GPT 原样复制（1,755,273 B，SHA-256 与 GPT 工作树一致：`19D02933827C7CC4…`） | 鸿蒙自研渲染引擎单文件（含 `ZiYanEngine.GltfAdapter/SpineAdapter/PmxAdapter` 等；主库新增 `scripts/check-avatars.cjs` 可无头校验两个适配器） |
| `pmx.html` | GPT 原样复制（147,704 B，SHA-256 `2455F5BCC5CCA170…` 一致） | PMX 引擎宿主页：自带 `window.ZiYanHost`/`window.vits` 垫片、`#bubble` 气泡；末尾加载 `scene.js` |
| `scene.html` | GPT 的 11 行文件基础上**加气泡样式**（副行/AI 标识） | glTF / GLB / Spine 页：`<canvas>` + `#message` + `engine.bundle.js` + `scene.js` |
| `scene.js` | GPT 103 行版本基础上**做 Android 主库适配**（见下） | 读 `manifest.json` / `__images__`，PMX 走 `pmx.html` 的 `ZiYanHost.loadModel`，否则走 `GltfAdapter`/`SpineAdapter` |

> `assets/character/` 不在 `.gitignore`（主库只忽略 `assets/web`、`onnx`、`vits`、`models`、`*.ms`、`*.onnx` 等），
> 4 个文件可正常提交；`.so`/`.aar` 只有 `app/libs` 下的 AAR 入库。

**`scene.js` 的主库适配（与 GPT 原版的差异）**

1. **气泡跟随 TTS（`window.__bubbleTts`）**
   - glTF / GLB / Spine 页（`#message`）：`sayBi(first, second)` 保持宿主 `Live2DController.say` 的调用顺序
     （主行 = 中文或仅有日文时的日文；副行 = 两行都存在时的日文），渲染为 `.bubble-main` + 可选 `.bubble-sub`，
     并追加与 `assets/web/app.js` / `pmx.html` 相同的 **「AI 生成」** `.bubble-ai` 小字。
     **去掉了 GPT 版 6000ms 自动清空**，不再有任何气泡定时器：隐藏只由宿主 `BubbleSync` →
     `Live2DController.hideBubble()` → `window.__bubbleTts.hide()` 触发（无语音文本兜底、非角色页等由宿主状态机决定）。
     `sayAccum(ja)` 复刻 `app.js` 语义（双语最终态不再累积；否则用全角空格追加）。`say(t)` 也补上了。
     `window.__bubbleTts = { installed: true, version: 1, hide(), visible(), info(), __vits }`，
     `info()` 返回 `{installed, visible, wrapped:['say','sayBi','sayAccum'], shows, swallowed:0, hides}`，与主库
     `assets/live2d/compat.js` 的同名字段兼容。
   - PMX 页（`pmx.html` 的 `#bubble > #bubble-text`）：`pmx.html` 自身 `showBubble()` 里有写死的 4200ms 自动隐藏
     （带「AI 生成」标签）。为不改动 147 KB 的鸿蒙宿主文件，`scene.js` 在**第一个 await 之前**按 `compat.js` 的
     同一策略接管 `window.vits.say / sayBi / sayAccum`：仅在这三个函数同步执行期间吞掉 `setTimeout(fn, 4200)`，
     其它定时器原样透传；并提供 `window.__bubbleTts` 操作同一 `#bubble` DOM（`hide()` 加 `hidden`、清 `data-main`、
     清空 `#bubble-text`，`visible()` 看 `hidden` 类）。这样 PMX 卡的气泡也由主库 `BubbleSync` 收起，而不是 4.2 秒
     后自己消失。
2. **渲染暂停 / 帧率**：`window.androidFps = Number(?fps) || 30`、`window.__probe.setTargetFps(n)`、`pause = b =>
   window.androidPaused = b` 在脚本开头同步设置；PMX 页在第一个 await 之前就把 `pause` 挂到 `window.vits.setRenderPaused`
   （`pmx.html` 宿主循环读 `window.androidPaused` / `window.androidFps`）。主库 `Live2DSink.setRenderPaused` /
   `setTargetFps` / `Live2DController.setRenderPaused` 因此对场景页生效。
3. **未改动的 GPT 逻辑**：`?card=` 校验（`^[a-z0-9_-]{1,32}$`）、资源 URL 必须仍在 `https://livetts.card/<id>/`
   下、`__images__` 清单驱动贴图、PMX 的 `rig/expressions/materials/idleBaked/idleVmd/motionVmd` base64 注入、
   glTF/GLB 的 `buffers` 相对读取、Spine 的 `skeleton/atlas/textures/animation`、帧循环（≥ `1000/min(androidFps,30)` ms
   才更新一次）、口型包络、`canvas.onpointerdown` 触摸分区（上部 44% 为 head，其余 body；500ms 长按→`onLongPress`，
   否则 `onTap`）、`vitsHost.onReady()/onError('角色加载失败：…')`。
4. **已知能力缺口（来自引擎适配器 API，不阻塞渲染）**：`GltfAdapter` / `SpineAdapter` 没有 `setExpression` /
   `playMotion` / `playAnimation` 方法，`scene.js` 用可选链调用，因此 glTF / Spine 页的 `setMood` / `playMotion`
   是 no-op（PMX 走 `pmx.html` 的完整 `window.vits` 垫片）；只有 `setTargetFps` 一个 `__probe` 能力，没有
   `info()/drain()/snapshot()` —— 见下条。

**`core/CardStore.kt`（渲染相关）**

- `Card.avatarType: String? = null`（新增在构造参数末尾，带默认值，旧调用/测试夹具不需要改）：取
  `contents.anim`（优先）或 `contents.avatar` 的 `type`，小写后仅接受 `pmx` / `gltf` / `glb` / `spine`；
  模型/入口路径取 `model`（为空退回 `entry`），必须通过 `zipSlipReason` 且规范化后指向卡目录内**真实存在的文件**，
  否则 `avatarType = null`（不启用场景渲染，避免 scene 页加载不存在文件白屏，也拒绝 `../`、绝对路径、反斜杠）。
  `image`、未知类型、缺文件、不安全路径均为 null。
- `ManifestInfo` 增加 `avatarType` / `avatarPath`（parse 时计算）；`list()` 与 `import()` 的最终 `Card` 都赋值。
- **未改** 主库的 `live2dPath` 解析规则和 v3 策略：卡内 Live2D 仍按原逻辑解析；`MainActivity` 里只有
  `live2dEntry == null && avatarType != null` 才当场景卡（**卡内嵌 Live2D 优先**）。主库允许 v3 卡内 Live2D 的
  行为保持不变（没有引入 GPT 的「v3 禁止卡内 Live2D」策略）。

**`live2d/Live2DView.kt`**

- 形参新增 `scene: CardStore.Card? = null`（放在 `targetFps` 之后；旧调用按位置传参的只有 `modifier/hint/...`，
  测试/其他调用均为命名参数）。
- `pageUrl`：`scene == null` 时保持原 `index.html?hint=…&fps=…`；否则
  `file:///android_asset/character/{pmx|scene}.html?card=<scene.id>&fps=<fps>`（`avatarType == "pmx"` → `pmx.html`，
  其余 glTF/GLB/Spine → `scene.html`）。
- 场景页跳过 `hasWebAssets(ctx)` 门禁（`assets/character/*` 随 APK 打包，不依赖 `assets/web/app.js`；瘦包也能渲染场景卡）。
- `onReady`：`scene != null` 时**不** `probeInfo` + `runSelfCheck`（也没有 2s 的延迟探针），直接
  `setPhase(READY, "场景角色就绪（<type>） …ms")`；Live2D 页的息屏 `PowerManager` 判断与自检逻辑原样保留。
- `shouldInterceptRequest`（`https://livetts.card/...` 分支，原有 canonical 防穿越校验之后）新增：
  - `scene != null && scene.id != cardId` → 404 `wrong card`（场景页只能读 URL 指定的那张卡）；
  - `scene != null && relSegments == ["__images__"]` → 返回该卡目录下所有图片（`.png/.jpeg/.jpg/.webp/.bmp`，
    相对卡根、`/` 分隔、`walkTopDown`）路径的 JSON 数组，`application/json; utf-8`、200、`Access-Control-Allow-Origin: *`、
    `Cache-Control: no-store`；空数组也是合法结果。注意现有 `mimeFor` 没变（`.json`→`application/json`、`.moc3`→
    `application/octet-stream`、其余二进制 octet-stream）。
  - 主库的 `livetts.live2d` 外置库分支、`serveExternalModel`、`live2dLibraryRoot`、canonical 校验全部保留。
- `setPhase` 增加 `destroyed` 守卫；`tapCb`/`longPressCb` 增加 `destroyed` 守卫（GPT 同款）；加载中/就绪文案区分
  场景页与 Live2D 页。`LaunchedEffect(fps)`、调试广播、超时看门狗、destroy 链不变。
- `window.__probe.info()/drain()/snapshot()` 在场景页不存在：`Live2DController.probeInfo/drainLipTrace/snapshot` 仍会
  eval（`window.__probe ? window.__probe.x() : null`），但场景页已在 `Live2DView` 侧跳过自检；debug 构建每 2s 的
  `LIPTRACE` 在场景页会得到空回调，不影响功能。`applyViewHint` / `reset` / `setScale` 等 Live2D 专属方法在场景页
  由原有 `window.vits && window.vits.x(…)` 守卫/（缺失时）JS 异常吞掉，不会被业务路径调用。

**`live2d/Live2DController.kt`**

- `reloadModelFromCard`：入口相对路径改为 `android.net.Uri.encode(rel, "/")`（GPT 的唯一 controller 改动；处理带空格/
  非 ASCII 的卡内入口路径），拦截器 `url.pathSegments` 会解码。

**`live2d/AvatarLoader.kt`**

- `applyBlocking` 开头先读 `CardStore.active(app)`：若当前卡是场景卡（`live2dEntry == null && avatarType != null`）
  → 记日志 `scene card: skip live2d loader (reason=… card=… type=…)`，返回 `ApplyResult(target = None, reloaded = false,
  reason = "<reason> (scene card: skipped)")`，**不** `AvatarLibrary.sync`、**不**调 `reloadModel*` / `reloadBuiltinModel`。
  这样 boot、binding changed、debug.card 等所有旁路调用都不会把 Live2D 重载打进场景页，也不算失败。
  非场景卡的 `Embedded > External > None` 逻辑与「None 时只有之前加载过模型才 reload 整页」不变。
- 外置 Live2D 绑定对场景卡不生效（场景外观优先）；`Live2DModelsScreen` 仍允许给场景卡选绑定，但切到该卡时不会加载，
  这是已知的产品层面小缺口（见 §5）。

**`MainActivity.kt`**

- 新增 Activity 级 `private val activeCardState = mutableStateOf<CardStore.Card?>(null)`：
  - `startAfterConsent()` 里 `CardStore.applyActive(this)` 后写入 `restoredCard`（冷启恢复；startAfterConsent 在进入
    MAIN 之前一定先跑，故 `MainShell` 首次组合时状态已就绪）；
  - `SettingsScreen.switchCard` 通过新增回调 `onActiveCardChanged: (CardStore.Card?) -> Unit` 回写（传
    `CardStore.switchTo*` 的返回值；builtin 传 null）；
  - `debug.card=<id>` 写入 `CardStore.switchTo` 的返回值；`debug.card=builtin` 写入 null。
- `MainShell`：`val activeCard = activeCardState.value`；
  `val scene = activeCard?.takeIf { it.live2dEntry == null && it.avatarType != null }`；
  `key(activeCard?.id, scene?.avatarType) { Live2DView(scene = scene, …) }`（`androidx.compose.runtime.key` 导入）。
  - `onController`：照旧 `live2d = c; live2dController = c`；只有 `scene == null` 才
    `AvatarLoader.applyForActive(context, c, "boot")`，场景卡只记一条 `AvatarLog.i("scene card: skip live2d loader (boot) …")`。
  - `onPhase`：当 `p == Live2DPhase.READY` 时调用新增的 `ConversationController.applyRenderMode(force = true)`，
    把当前渲染模式（非角色页 `PAUSED` / 生成中 `GEN_FPS` / 空闲）重新下发给新页面——否则切卡重建 WebView 后新页面
    不知道当前模式，会在后台满帧空转。
  - `onTapZone` / `onLongPressZone`（含 `UserControlsState.touchInteraction` 门控、`tapSpeak`/`longPressReaction`）
    原样保留在 `Live2DView` 调用里；`SettingsScreen(... onActiveCardChanged = { activeCardState.value = it })` 传入回调；
    `Live2DModelsScreen.onAvatarChanged` 在 `scene != null` 时只记日志跳过 `AvatarLoader`。
- `SettingsScreen.switchCard`：`CardStore.switchTo*/switchToBuiltin` 之后 `ConversationController.warmVoice(context)`、
  `refreshCards()`、`onActiveCardChanged(applied)`；**不再**对旧控制器调用 `AvatarLoader.applyForActive`（那个 WebView
  马上被 `key` 重建；新 Live2D 页在 `onController` 里走 boot，场景卡走自己的页面）。状态行文案更新为：
  场景卡 → 「形象由场景渲染（<type>）加载中…」；built-in → 「已切回默认…形象已清空。」；卡内 Live2D → 「形象加载中
  （卡内 Live2D）」；其余 → 「形象加载中（绑定的外置 Live2D，若无绑定则内置）」；都附带原有的 warm 快照提示。
- 移除 `MainActivity` 里不再使用的 `AvatarTarget` 导入。

**`core/ConversationController.kt`（渲染相关）**

- `applyRenderMode` 从 `private fun applyRenderMode()` 改为 `fun applyRenderMode(force: Boolean = false)`：
  `if (appliedMode.getAndSet(mode) == mode && !force) return`；其余逻辑（PAUSED→`setRenderPaused(true)`，
  GEN_FPS→先恢复再 `setTargetFps(20)`，IDLE→恢复 + `setTargetFps(0)`）不变。`force = true` 只由 `MainActivity.onPhase(READY)`
  使用。`appliedMode` 仍记录「最近一次下发」，不改变生成/页面切换路径的原有调用。

**测试**

- `core/CardManifestTest` 新增 1 项：`anim/avatar` 的 `PMX`/`gltf`/`spine`/`glb` 解析、`model`/`entry` 取值、
  普通 Live2D 卡（v1/v2）不受影响、`image`/未知类型为 null、`../` 路径的 `avatarPath` 为 null。
- `core/CardSceneAvatarTest` 新增 2 项：类型受支持且模型文件真实存在于卡内才启用；缺失文件/目录/未知类型为 null；
  越界路径（`../`、`a/../../`、绝对路径、反斜杠、`/x`、`.`）拒绝。

**本次对同目录 `scene.js` 做的额外 PC 侧校验（不是设备验收）**

- `node --check app/src/main/assets/character/scene.js` → 通过。
- `node scripts/check-avatars.cjs` → `GltfAdapter OK`、`SpineAdapter OK`（无头合成 glTF/Spine 样本走
  `init/load/resize/update/dispose`）。
- `node scripts/check-avatars.cjs "E:\liveTTS\_device_backup\20261219\files\cards\pmx_hk416_v3\pmx\HK416_V081.pmx"`
  （设备备份里的真实 PMX，3,741,230 B，只读）→ `GltfAdapter OK`、`SpineAdapter OK`、`PmxAdapter OK`：
  **仅解析/逻辑更新通过，不涉及 WebView / WebGL / 贴图 / 画面**。
- `node scripts/check-scene-bubble.cjs`（本次新增的离线校验脚本，Node `vm` + 最小 DOM/stub 适配器，跑的是真实的
  `scene.js`）→ 输出 `gltf/spine #message bubble contract OK`、`pmx #bubble takeover contract OK`：覆盖
  `sayBi`（主/副行 + 「AI 生成」标识）、`sayAccum`（累积/双语终态不累积）、`hide()/visible()/info()`、
  glTF/Spine 页不排任何气泡定时器、PMX 页 `window.vits.say*` 被包装且只吞 4200ms 定时器（其它定时器照常触发）、
  `setRenderPaused`/`__probe.setTargetFps` 生效、触摸分区 `head/body` 单击与 500ms 长按。**不涉及 WebView / 真机**。

### 2.3 C. 小项

| 项 | 处理 |
|---|---|
| 图标 | 从 GPT `app/src/main/res/drawable-nodpi/` 复制 `app_icon.png`（798,886 B）、`icon_chat.png`（7,904 B）、`icon_model.png`（6,646 B），SHA-256 与 GPT 一致；`AndroidManifest.xml` 的 `<application>` 加 `android:icon="@drawable/app_icon"` 与 `android:roundIcon="@drawable/app_icon"`（主库此前没有 icon 属性，沿用系统默认）。`icon_chat` / `icon_model` 主库 UI 暂未引用（GPT 的新 UI 用了它们；主库保留自己的 UI），只是随资源打包。**未改** `strings.xml` 的 `app_name`（仍是主库的 `liveTTS Android`，不采纳 GPT 改的 `LiveTTS`）。 |
| Manifest `<queries>` | 新增 `<queries><intent><action android:name="android.speech.RecognitionService" /></intent></queries>`（Android 11+ 包可见性，供 `SpeechInput` 发现系统识别服务；主库此前没有）。 |
| `core/SpeechInput.kt` | 对比后主库已有 GPT 同款的「端侧候选 tag 逐个重试 + 已同意在线时自动回退云端」流程，逐块移植 GPT 的健壮性修复并适配主库的 `cb` 字段结构：① `begin` 加 `@RequiresApi(S)`；② `done()` 只认当前识别器 `r`（迟到回调直接丢弃），清空 `recognizer`/`cb`、`r.destroy()`、`listening=false`，并用捕获的 `callbacks` 回调 `onState(false)`；③ `onError` / `onResults` / `onPartialResults` 开头校验 `recognizer === r`，回调改用捕获的 `callbacks`（`done()` 清空 `cb` 后仍能送达）；④ `begin` 的 `startListening` 异常分支：同一识别器才处理，`destroy()` 后如实报「启动识别失败」；⑤ `stop()`：`stopListening()` 抛错 → 同一识别器则 `destroy()` + `onState(false)` + 「停止识别失败，请重试」；另设 8 秒定时器，若仍停留在同一识别器 → `destroy()` + `onState(false)` + 「识别超时，请重试」（不误伤已切换的新会话）。**在线识别同意流程（`onNeedConsent` / `allowOnline` / `offlineOnly` / `setAllowOnline`）和原有错误文案未改**；未新增/修改相关单测（主库没有 SpeechInput 的 JVM 测试，SpeechRecognizer 依赖 Android 框架）。 |
| `core/LlmSession.kt` | 移植 GPT 的 +2/−2：切模型失败且**回滚成功**时 `error = null`、`hint = "新模型加载失败，已恢复原模型：$err"`（状态仍 READY，可继续生成；设置页把 hint 以红字显示，`ChatScreen` 不再把 READY 当 error 强制重载）；回滚也失败时 `error = "切换失败: $err，恢复失败: $rollbackErr"`、`hint = ""`。与主库 `Status(error: String?, hint: String)` 及 UI 用法核对过适用。 |
| `scripts/check-avatars.cjs` | 从 GPT 复制（29 行，Node 无头校验 GltfAdapter/SpineAdapter，可带一个 `.pmx` 路径校验 PmxAdapter）。仅开发脚本，不进 APK。 |
| `LineBank.kt`（GPT 的 +1 行） | 未移植：GPT 新增「`lines` 直接指向 `.json` 文件」读取分支；主库 `CardStore.applyActive` 传的是**卡目录**（`LineBank.configure(active.dir.absolutePath)`），目录内 `lines.json` 已由现有分支支持，主库当前卡格式不需要该分支。 |

---

## 3. 没有并入的内容及原因

| GPT 的模块/改动 | 未并入原因 |
|---|---|
| `CharacterOverlay.kt`、`SettingsScreen.kt`、`LibraryPanels.kt`、`CompanionPanel.kt`（新 UI 重构） | 与主库 UI 冲突；主库保留自己的 `MainActivity`/`Companion`/`SettingsScreen`/能力总览/人格编辑/合规页面（已对齐鸿蒙 2.0.1 的合规闸门、引导页、法律全文、首次 AI 语音提示、气泡状态机等，GPT 的新 UI 没有这些或更少）。 |
| `core/Companion.kt`、`core/Dialogue.kt`、`core/CloudChat.kt`、`core/LocalImports.kt` | 主库已有更完整的对应模块：记忆/日记/关系状态（`core/memory`）、主动关怀（`core/proactive`）、云端 LLM（OpenAI 兼容端点 + Keystore 存密钥 + 同意/门控/SSE/取消/超时 + 联网智能工具）、本地模型导入（`LlmSession`）等。GPT 的是较简化的另一份实现，不重复引入。 |
| GPT 的 `MainActivity.kt` / `ChatScreen.kt` / `ConversationController.kt` 整体重写 | 主库版本包含更多 2.0.0 功能（合规闸门、云端工具、记忆注入、气泡同步、静音/触摸/启动恢复三开关、首启引导等）。只**逐段**移植 CardVoice 接线、场景 `key` 重建、`applyRenderMode(force)`；未采用 GPT 的 `submit(): Boolean` 签名、`greet()`、`CloudChat` 分支等。 |
| GPT 的 `app/build.gradle.kts` snapshot / `assets-link` 逻辑 | 主库仍从 `-PlivettsSourceRoot=E:/liveTTS` 取 web/ONNX/G2P 资产（主库自己的 staging 正常工作），只新增一行本地 AAR 依赖；不引入第二套资产回退规则。 |
| GPT `CardStore` 的 `.bound/entry.txt` 外观 zip 绑定、`import` 的 `.bound`/v3 模型拦截、`LocalImports.replaceDirectory`、清单大小/路径加固、`list(only)`、`importUri` 临时文件改造等 | 主库已有更完整的外置 Live2D 模型库 + 卡↔模型绑定机制（`core/live2d`、`AvatarLibrary`/`AvatarLoader`、`bindings.json`/`forCard.txt`）；GPT 的 `.bound` 是另一套并存的绑定方案，合并会打架，故不采纳。主库 CardStore 的导入/路径安全逻辑维持现状（本次仅新增语音目录与场景外观的类型/路径解析校验）。 |
| 「v3 卡禁止卡内 Live2D」策略 | 与主库行为冲突。主库允许卡内 Live2D 且优先级最高（卡内嵌 > 绑定外置 > 无）；本次保留。v3 若同时声明 `live2d` 与 `anim(PMX)`，仍按卡内 Live2D 渲染。 |
| GPT `strings.xml` 的 `app_name` 改为 `LiveTTS` | 非本次范围；应用名由发布方决定，保持主库 `liveTTS Android`。 |
| GPT 的 `CompanionTest.kt` / `HarmonyParityTest.kt` | 对应被替代/未移植的 GPT 模块（Companion/CloudChat/Dialogue/UI 等），不适用主库，不引入。 |
| GPT `LineBank` 直读 `.json` 文件分支 | 见 §2.3 最后一行：主库传卡目录，不需要。 |
| GPT `docs/ANDROID_HANDOFF_2026-12-25.md` / `2026-12-26.md` | 是 GPT 分支的交接记录，不复制进主库；本文件是主库的并入记录。 |

主库原有、**未被替换/降级** 的能力（核对清单）：合规闸门 + 引导 + 法律全文 + 首次 AI 语音提示；记忆/关系/日记；
主动关怀（时段问候、随机事件、安静时段）；自然语言提醒 + 系统闹钟；云端 LLM（Keystore、SSE、同意/门控）+ 联网工具；
人格编辑/能力总览/静音·触摸互动·启动恢复三开关；气泡跟随 TTS（`BubbleSync` + `compat.js`）；外置 Live2D 模型库 + 卡↔模型
绑定；卡内 Live2D（v1/v2/v3）；双语 G2P（日/中词典、`loadDictionaries`、`configureCard`）；`TtsEngine` 内置 ONNX 管线与
自检（`TtsSelfTest`/`TtsDeviceSelfTest` 的调用因 `voiceDir` 有默认值不受影响）。

---

## 4. 验证记录

环境：`JAVA_HOME=E:\liveTTS-Android\jdk\jdk-21`，工作目录 `E:\repos\liveTTS-android`，`integrate/gpt-2026-12-26`
（`6992bd2` / `3bfc408` 之后执行；文档改动不影响构建产物）。无 adb、无真机、无模拟器、无真实网络请求；所有 Gradle 依赖
均来自本机缓存（未新增下载依赖；唯一新增是仓库内本地 AAR）。

| 检查 | 结果 |
|---|---|
| 基线（改动前 `gradlew test`） | 每变体 535 项，合计 1070；0 失败；debug/release 各 1 跳过（共 2） |
| `gradlew test --console=plain`（最终） | **每变体 549 项（42 个测试类），合计 1098 项；0 失败；0 错误；debug/release 各 1 跳过（共 2）**。较基线 +14 个测试方法（`CardVoiceDirTest` 5、`G2PLoadCardTest` 6、`CardManifestTest` +1、`CardSceneAvatarTest` 2） |
| 新增测试是否全绿 | 是（`CardVoiceDirTest`、`G2PLoadCardTest`、`CardManifestTest`、`CardSceneAvatarTest` 均通过） |
| `gradlew assembleDebug -PlivettsSourceRoot=E:/liveTTS --console=plain` | **BUILD SUCCESSFUL**；产物 `app/build/outputs/apk/debug/app-debug.apk`，269,516,401 B（257.03 MiB），SHA-256 `168048366340F54AB6A7F5FC82DC4443539E44E0310C463CAFD5F2A234732718`（本机 debug 签名，**不是发布包**，hash 仅供本次复核）。APK 内新增条目的实测体积：4 个 `lib/arm64-v8a/libmindspore*` 共 8,544,608 B（8.15 MiB，**未压缩存储**：`libmindspore-lite.so` 6,945,120 B + jni 137,040 B + train 两个 1,462,448 B）；`assets/character/*` 4 个文件未压缩 1,913,510 B、压缩后 670,816 B（0.64 MiB）。本次没有单独留档改动前的 debug APK 字节数；仓库 v2.0.0 发布包为 219,458,319 B，两者构建配置/签名/打包环境不同，不能直接相减当作增量。 |
| APK 内容抽查 | `assets/character/{engine.bundle.js,pmx.html,scene.html,scene.js}` 均在；`res/drawable-nodpi-v4/{app_icon,icon_chat,icon_model}.png` 在；`lib/arm64-v8a/libmindspore-lite*.so`、`lib/arm64-v8a/libonnxruntime*.so` 在；**没有** `lib/x86_64/libmindspore-lite*.so`（x86_64 只有 onnxruntime/llama/androidx） |
| 编译警告 | `test`/`assembleDebug` 编译输出里的 Kotlin 警告全部是基线已有的（`LlmSession.kt:401/407` `!!`、`SpeechInput.kt:304` `!!`、`MainActivity.kt:1353` `Callbacks.listening` 参数名、`ConversationController.kt:1713` `Object()`、`OnnxTts.kt:468` 多余 cast）；本次新增/修改的代码未引入新警告 |
| `node --check scene.js` | 通过 |
| `node scripts/check-avatars.cjs` | `GltfAdapter OK`、`SpineAdapter OK`（合成样本，无头解析/更新/释放） |
| `node scripts/check-avatars.cjs <真实 PMX>` | 用设备备份中的 `pmx_hk416_v3/pmx/HK416_V081.pmx`（3,741,230 B，只读）→ `PmxAdapter OK`；仅解析，不渲染画面 |
| `node scripts/check-scene-bubble.cjs` | 通过：`gltf/spine #message bubble contract OK`、`pmx #bubble takeover contract OK`（Node vm + 最小 DOM/stub 适配器跑真实 `scene.js`，验证气泡契约与渲染暂停/帧率/触摸分区；不涉及 WebView） |
| 真机 / 模拟器 | **未做**（按约定不连设备、无 adb）；未安装 APK、未验证任何画面/音频/触摸/切卡体验 |
| lint | 尝试 `gradlew lintDebug`：在 `:app:stageExternalAssets` 处因主库**既有**的 Gradle 隐式依赖校验失败（`generateDebugLintReportModel` 使用了 `stageExternalAssets` 的输出但未声明依赖），lint 任务未实际执行；未改构建逻辑（不在本次范围）。AAR 的 manifest 合并已被 `assembleDebug` 验证可打包，但 lint 规则复核留待 lead |

---

## 5. 风险、未验证项与后续待办

**必须真机（或至少 Android WebView）验收后才能说「多引擎渲染可用」**

1. **PMX / glTF / GLB / Spine 在 Android WebView 的实际渲染完全未验收**：本次只做了构建、JVM 单测、`node --check`、
   以及 Node 下三个适配器的无头解析（真实 PMX 只过了 `PmxAdapter` 解析/更新）。WebGL / WebGL2 上下文、贴图解码与
   降采样、PMX 材质/遮罩、`FileReader`+`fetch` 的 base64 注入、字体/DPR、触摸分区、30fps 上限、长时内存与发热都需真机确认。
2. **场景页的气泡语义只做了代码审查 + 语法校验**：`__bubbleTts` 对 glTF/Spine 的 `#message` 与 PMX 的 `#bubble`
   均已实现，但真实与 `BubbleSync` 的时序（`say` → `hideBubble` → 无语音兜底 → 非角色页 `setUiHidden` → 切卡销毁
   WebView）未上设备跑过；PMX 页的「吞 4200ms 定时器」基于对 `pmx.html` 源码的静态核对，若宿主其它路径直接调
   `showBubble` 或页面版本更新会失效（届时需要改 `pmx.html` 或更新 `scene.js` 的接管逻辑）。
3. **场景卡与主库 Live2D 生态的交互**：场景卡按设计**不**走 `AvatarLoader` / 外置绑定 / `reloadModelFromCard`；
   `Live2DModelsScreen` 仍允许给场景卡选外置绑定但不会生效（后续可在 UI 上禁用或标注「场景卡由卡内 3D 外观渲染」）。
   卡同时声明卡内 Live2D 与 `anim(PMX)` 时按主库规则走 Live2D。`Live2DModelsScreen` 的绑定变更、`debug.card` 等旁路
   经 `AvatarLoader` 的场景守卫安全跳过，但未真机走查。
4. **切卡重建 WebView 的开销与状态**：现在任何换卡（id 变化）都会销毁并重建 `Live2DView`（按 lead 指定用
   `key(activeCard?.id, scene?.avatarType)`）；Live2D 页会重新解析 `model_data.js`（约 2–3 s，GPT 版行为），不再是旧实现
   的原地 `reloadModelFromCard`。新页面 READY 后会强制重发渲染模式，但「切卡瞬间正在生成 / 正在播报」「旧控制器上排队的
   命令」「`AvatarLoader.lastLoadedKey` 跨页面残留导致 builtin 页多一次 reload」等边角未真机验证。
5. **glTF / Spine 后端的功能缺口**：适配器没有表情/动作接口，`setMood`/`playMotion` 对它们 no-op；Spine 仅 JSON 骨架
   （不处理二进制 `.skel`）；`__probe.info()/drain()` 不存在，场景页跳过口型自检，debug 的 `LIPTRACE` 在场景页为空。

**CardVoice / 语音**

6. **未在 Android 真机验收卡内 `.ms`**：无真实 `MindSpore Lite` 加载/推理的耗时、内存（RSS）、音质、AudioTrack 播放、
   切声后首次合成延迟数据。HK416 特定编码器替换依赖文件 SHA-256/大小/符号数三项同时命中；其它 `.ms` 走 MindSpore 编码器，
   是否都能在 2.6.0 CPU 上成功构图/推理未知（失败会自动回退内置 ONNX，但需真机确认回退路径的状态提示与恢复）。
7. **x86_64 无 MindSpore 原生库**：模拟器 / x86_64 设备上卡内语音必然加载失败 → `fallback()` → 内置 ONNX；
   这条路径只有代码审查，无实机日志验证。AAR 里还带了 armeabi-v7a 与 train 系列 `.so`，在 arm64 设备上不会被使用，
   会让 APK 增大（发布前可考虑裁剪 AAR 或另做 issue，本次按 GPT 原样引入）。
8. **回退只覆盖「抛异常」**：G2P 符号不匹配导致 `synthesize` 返回空 PCM 时不会回退，只会走「没合成出声音」提示
   （详见 §2.1 回退边界）。若实际卡出现这种情况，需要在 `Voice.speakSegment` 里把「卡内语音的空结果」也视作不兼容
   并回退（本次为保持与 GPT 行为一致未自行扩大）。
9. **卡内词典加固比 GPT 严格**：缺 `meta.json`、缺 kana/accent 文件、JSON 坏、路径越界都会在 `create` 阶段抛错回退；
   对格式正确但内容为空的词典没有额外启发式检查（可能落入第 8 条的空结果情形）。
10. **许可证 / 合规**：MindSpore Lite AAR 的来源与 SHA-256 已记录，但第三方许可清单（`THIRD_PARTY_NOTICES.md` /
    `OPENSOURCE_COMPLIANCE.md`）未在本分支更新；发布前须复核 MindSpore Lite 的许可证与分发要求，以及随包新增的
    `engine.bundle.js` / `pmx.html`（来自鸿蒙工程自研引擎，按主库对角色素材/第三方资产的一贯要求处理）。
11. 场景卡加载的 `__images__` 清单是全卡目录递归扫描图片扩展名（可能包含与模型无关的图片，如头像/表情图）；只影响贴图
    集合大小，不构成安全问题（仍限制在卡目录内且 URL 只读当前卡）。若某卡目录很大，首次加载会有一次遍历成本。

**未做（范围外）**：版本号 / APK 发布 / 签名由 lead 决定；没有改 `versionName`/`versionCode`；没有改
`E:\workspace\LiveTTS-Android`、`E:\liveTTS`、`E:\liveTTS-Android`；没有 push。

---

## 6. 变更文件一览（相对 `de722e5`）

**新增**

- `app/libs/mindspore-lite-2.6.0.aar`
- `app/src/main/java/com/livetts/android/tts/CardVoice.kt`
- `app/src/main/assets/character/engine.bundle.js`、`pmx.html`、`scene.html`、`scene.js`
- `app/src/main/res/drawable-nodpi/app_icon.png`、`icon_chat.png`、`icon_model.png`
- `app/src/test/java/com/livetts/android/core/CardVoiceDirTest.kt`
- `app/src/test/java/com/livetts/android/tts/G2PLoadCardTest.kt`
- `app/src/test/java/com/livetts/android/core/CardSceneAvatarTest.kt`
- `scripts/check-avatars.cjs`
- `scripts/check-scene-bubble.cjs`（离线校验 `scene.js` 气泡契约）
- `docs/GPT_2026_12_26_INTEGRATION.md`（本文件）
- `docs/release/RELEASE_NOTES_v2.1.0.md`（草稿）

**修改**

- `app/build.gradle.kts`（仅新增本地 AAR 依赖 + 注释）
- `app/src/main/AndroidManifest.xml`（`<queries>`、`android:icon`、`android:roundIcon`）
- `app/src/main/java/com/livetts/android/tts/OnnxTts.kt`、`TtsEngine.kt`、`G2P.kt`
- `app/src/main/java/com/livetts/android/core/CardStore.kt`、`ConversationController.kt`、`SpeechInput.kt`、`LlmSession.kt`
- `app/src/main/java/com/livetts/android/live2d/Live2DView.kt`、`Live2DController.kt`、`AvatarLoader.kt`
- `app/src/main/java/com/livetts/android/MainActivity.kt`
- `app/src/test/java/com/livetts/android/core/CardManifestTest.kt`
- `README.md`（功能表、已知限制、文档索引）
