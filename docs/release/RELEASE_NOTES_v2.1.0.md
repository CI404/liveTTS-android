# liveTTS Android v2.1.0

> 发布：2026-12-26（git tag `v2.1.0`）。详细并入记录见
> [`docs/GPT_2026_12_26_INTEGRATION.md`](../GPT_2026_12_26_INTEGRATION.md)。

## 安装

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `liveTTS-android-2.1.0-full.apk` | 229,156,210 B（218.54 MB） | `e6df8bb55f112ec01b2e5fe2af962e88e0f1dafc9ff06514a798830df9b7429e` |

- 包名 `com.livetts.android` · versionName `2.1.0` · versionCode `5` · minSdk 26 · targetSdk 36
- 签名证书 SHA-256 `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与 v1.0.1 / v2.0.0 相同，可直接覆盖升级）
- 安装包内含构建时从鸿蒙工程同步的 Live2D 前端库、VITS ONNX、G2P 词典，以及多引擎引擎文件（`assets/character/*`）。
  仍不含角色卡、GGUF 模型、角色素材。
- 覆盖安装即可保留数据；无需卸载。

本次版本把 GPT 开发线（分支 `android/harmony-ui` 的 `5369ff5` + `24d4099`，
基于旧 v1.0.1 线）中**主库还没有的新能力**移植进 v2.0.0 主库；主库原有的合规/引导、记忆/日记、主动关怀、
自然语言提醒、云端对话与联网工具、人格编辑/能力总览/三开关、气泡同步、外置 Live2D 模型库+绑定、双语 G2P 全部保留。
两条历史无关，因此是逐项移植而非 git merge。

## 新功能

### 卡内 MindSpore Lite 语音（CardVoice）

- 角色卡 `contents.voice` / `contents.vits` 指向的卡内语音目录（默认 `vits`，需含 `meta.json`）现在会被使用：
  用本地引入的 **MindSpore Lite 2.6.0**（Android CPU，arm64）跑卡内 `.ms`（`text2dur.ms` + `mel2wav.ms`），
  假名表/重音词典取自卡内语音目录，日/中 `ja_dict`/`zh_dict` 与双语路由仍走主库资产与逻辑。
- HK416 那份在 Lite 的 attention `Where` 算子上失败的特定 `text2dur.ms`（按文件大小 + 符号数 + SHA-256 三项精确匹配）
  改用配套 ONNX 编码器，解码仍用卡内 `mel2wav.ms`；不会拿别的角色权重替代。
- **失败自动回退**：卡内声音加载、预热或合成抛错时，关闭卡内引擎、清空旧声音的语气词缓存，状态行提示
  「角色声音不兼容，已使用内置语音」，并用内置 ONNX 语音重试当前句；之后沿用内置语音（同一会话内不会反复重试同一失败卡）。
- 切换角色卡时声音随卡切换（冷启恢复 / 设置页切卡 / 切回内置 / `debug.card`）；`switchCard` 会顺手预热新声音并重合成语气词，
  静音时跳过。静音、合规闸门、首次 AI 语音提示、气泡状态机语义不变。
- 限制：仅 arm64（x86_64 无 MindSpore 原生库 → 自动回退内置 ONNX）；仅日语词典、两阶段、22050 Hz / hop 256 /
  hidden 192 / sid 0；中文专用音素、三段式、其它采样率未支持。

### 多引擎外观渲染（PMX / glTF / GLB / Spine JSON）

- `app/src/main/assets/character/` 随 APK 打包鸿蒙自研引擎（`engine.bundle.js`、`pmx.html`、`scene.html`、`scene.js`）：
  - `contents.anim`（优先）或 `contents.avatar` 的 `type` 为 `pmx` → `pmx.html` 渲染 PMX；
  - `gltf` / `glb` / `spine` → `scene.html`，glTF/GLB 走 `GltfAdapter`，Spine JSON 走 `SpineAdapter`（不含二进制 `.skel`）。
- 卡内 Live2D 仍优先：只有 `live2dEntry == null && avatarType != null`（且模型/入口文件真实存在、路径安全）才当场景卡；
  场景卡跳过 `AvatarLoader` 与 Live2D 重载（boot、binding changed、debug.card 等所有旁路都经同守卫）。
- 每次换卡按 `key(activeCard?.id, scene?.avatarType)` 重建渲染页；新页面 READY 后强制重发当前渲染模式
  （非角色页暂停 / 生成中降帧），避免切卡后后台满帧空转。
- 场景页气泡与主库气泡状态机对齐：glTF/Spine 的 `#message` 与 PMX 的 `#bubble` 都暴露 `window.__bubbleTts`
  （`hide/visible/info`），**不再使用固定 6 秒 / 4.2 秒自动隐藏**，由 `BubbleSync` 在语音真正播完（或无语音兜底、
  非角色页）时收起；场景气泡同样带「AI 生成」标识。`sayBi` 参数顺序与主库 `Live2DController.say` 保持一致。
- 场景页支持运行时 `fps` 上限与暂停（`window.androidFps` / `window.androidPaused`）。

### 小项

- 应用图标：`res/drawable-nodpi/app_icon.png`（`android:icon` + `android:roundIcon`），另带 `icon_chat.png` / `icon_model.png`
  （主库当前 UI 未引用，资源已打包）。
- Manifest 新增 Android 11+ `<queries>`：`android.speech.RecognitionService`。
- `SpeechInput` 健壮性：迟到回调校验识别器身份；完成/失败时释放识别器并清空回调；`stopListening` 失败处理；
  手动停止后 8 秒仍无结果 → 销毁并提示「识别超时，请重试」。原有端侧优先、候选 tag 重试、已同意在线时自动回退云端、
  在线识别同意弹窗流程保持不变。
- `LlmSession`：模型切换失败但成功回滚到原模型时，状态仍为 READY 可继续生成，失败原因放在 `hint` 而不是 `error`。
- 新增 `scripts/check-avatars.cjs`（Node 无头校验 Gltf/Spine/Pmx 适配器，开发用，不进 APK）。

## 未采纳（不进入本版本）

GPT 的新 UI（`CharacterOverlay.kt` / `SettingsScreen.kt` / `LibraryPanels.kt` / `CompanionPanel.kt`）、
`core/Companion.kt` / `Dialogue.kt` / `CloudChat.kt` / `LocalImports.kt`，以及 GPT 的 `MainActivity.kt` /
`ChatScreen.kt` / `ConversationController.kt` 整体重写、`build.gradle.kts` 的 snapshot/`assets-link` 逻辑、
CardStore 的 `.bound` 外观 zip 绑定与「v3 禁止卡内 Live2D」策略、`strings.xml` 应用名修改、`LineBank` 直读 `.json` 分支。
原因：主库已有更完整或更贴合 2.0.0 合规要求的对应模块，或与主库既有行为冲突。逐项说明见并入记录 §3。

## 新增依赖

| 文件 | 来源 | 哈希 |
|---|---|---|
| `app/libs/mindspore-lite-2.6.0.aar`（4,760,360 B，本地文件依赖） | MindSpore Lite 2.6.0 Android 包：<https://www.mindspore.cn/lite/docs/en/r2.6.0/use/downloads.html> | AAR SHA-256 `466B66DD54D36C4CA025C695D69263AE6AF0191654CFE95C668CEEF7CD6CC21F`；原始包 SHA-256 `b6157014e0c74b49754f88f2574f9956ff3e3eb33f2cc18af58fbd3b4f2b81fc` |

- AAR 内只有 `arm64-v8a` 与 `armeabi-v7a` 原生库（另含 train 系列 `.so`），**无 x86_64**；构建不联网下载依赖。
- **许可证注意**：MindSpore Lite 是第三方组件，发布前须复核许可证/再分发条款，并把该 AAR（以及随包新增的
  `assets/character/*` 引擎文件）补登到 `docs/release/THIRD_PARTY_NOTICES.md` / `OPENSOURCE_COMPLIANCE.md`
  （本次分支未改这两份合规清单）。
- 体积：debug APK 中 4 个 `lib/arm64-v8a/libmindspore*` 条目共 8,544,608 B（未压缩存储），
  `assets/character/*` 压缩后 670,816 B。

## 验证记录（本分支）

- `gradlew test --console=plain`：**每变体 549 项 / 0 失败 / 0 错误 / 1 跳过（debug 与 release 各 1，共 2 跳过）**，
  合计 1098 项；基线为每变体 535 项（合计 1070）。新增 14 个测试方法：
  `CardVoiceDirTest`（5）、`G2PLoadCardTest`（6）、`CardManifestTest` +1、`CardSceneAvatarTest`（2）。
- `gradlew assembleDebug -PlivettsSourceRoot=<鸿蒙 2.0.1 工程> --console=plain`：**BUILD SUCCESSFUL**；
  `app/build/outputs/apk/debug/app-debug.apk` 269,516,401 B（257.03 MiB），
  SHA-256 `168048366340F54AB6A7F5FC82DC4443539E44E0310C463CAFD5F2A234732718`
  （本机 debug 签名，**不是发布包**，仅用于本次构建复核）。
- APK 抽查：`assets/character/*` 四个文件、`drawable-nodpi-v4` 三个图标、`lib/arm64-v8a/libmindspore*.so` 均在；
  无 `lib/x86_64/libmindspore*.so`。
- 无新增 Kotlin 编译警告（输出中的警告均为基线已有）。
- 发布复核（lead）：重新运行 `gradlew test` → 1098 项 / 0 失败 / 2 跳过；`assembleDebug` 与 `assembleRelease` 均 BUILD SUCCESSFUL；release APK 见本文件顶部「安装」。
- `node --check app/src/main/assets/character/scene.js` 通过；`node scripts/check-avatars.cjs` 输出
  `GltfAdapter OK` / `SpineAdapter OK`；对设备备份中的真实 PMX（`HK416_V081.pmx`）追加 `PmxAdapter OK`
  （仅 Node 无头解析，不渲染画面）。
- `node scripts/check-scene-bubble.cjs` 通过（Node vm + 最小 DOM/stub 适配器跑真实 `scene.js`）：
  `gltf/spine #message bubble contract OK`、`pmx #bubble takeover contract OK`（主/副行 + 「AI 生成」标识、
  `hide/visible/info`、无固定气泡定时器、PMX 只吞 4200ms 定时器、暂停/帧率/触摸分区）；不涉及 WebView。
  该离线校验脚本随仓库提供（`scripts/check-scene-bubble.cjs`，开发用，不进 APK）。
- **未做真机/模拟器验收**（按约定无 adb、不连设备）：PMX/glTF/GLB/Spine 实际 WebView 渲染、贴图与性能，
  场景气泡与 `BubbleSync` 的实机时序，卡内 `.ms` 的实际加载/推理/音质/延迟/回退日志，全部待设备确认。
- lint：尝试 `gradlew lintDebug` 时在主库既有的 `:app:stageExternalAssets` 与 `generateDebugLintReportModel` 的 Gradle
  隐式依赖校验处失败（lint 未实际执行，与本次改动无关，未改构建逻辑）；发布前如需 lint 复核，需要 lead 先处理该构建配置。

## 升级 / 兼容注意

- 仍是单 APK，包名 `com.livetts.android` 不变；版本 2.1.0 / versionCode 5。与 v2.0.0 同签名，覆盖安装可保留数据。
- 已有角色卡、Live2D 库与绑定、记忆/日记、提醒、云端配置不受影响；卡内 Live2D、外置模型库、`AvatarLoader` 行为保持。
- 带 `contents.anim.type = pmx/gltf/glb/spine` 且模型文件在卡内的卡会从「无外观 / 外置 Live2D」改为走场景页渲染
  （卡内 Live2D 若同时存在仍优先）。回退到旧版时这类卡会回到旧行为（忽略 `contents.anim`）。
- x86_64 模拟器/设备不会加载 MindSpore，卡内语音自动回退内置 ONNX 语音。

## 发布前检查 / 已知未验证

- [x] 版本号 `2.1.0` / versionCode `5`；发布包与签名见「安装」。
- [x] 单测 1098 项 / 0 失败 / 2 跳过；`assembleDebug`、`assembleRelease` 构建成功；`scripts/check-avatars.cjs`、`scripts/check-scene-bubble.cjs` 离线校验通过。
- [ ] **真机验收（尚未做）**：PMX / glTF / GLB / Spine 渲染与贴图、触摸分区、切卡重建与返回、口型、气泡显示时长与隐藏、「AI 生成」标识、卡内 `.ms` 播放、不兼容 `.ms` / x86_64 回退提示、SpeechInput 在线同意与超时、模型切换失败回滚。
- [x] 已在 `docs/release/THIRD_PARTY_NOTICES.md` 补登 MindSpore Lite 与 `assets/character/*`；正式分发前仍请复核 MindSpore Lite AAR 的许可/再分发条款。
- [ ] `Live2DModelsScreen` 对场景卡的绑定入口当前仍允许选择但不会生效（待后续 UI 禁用/标注）。
