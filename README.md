# liveTTS-Android

> 一个跑在手机上的本地优先角色伴侣：Live2D / PMX / glTF / Spine 立绘、端侧 GGUF 语言模型、角色卡内语音与内置 ONNX 语音，可选云端多模型对话与联网工具。

属于 [liveTTS](https://github.com/CI404/liveTTS) 项目。**当前版本：`3.0.0`（versionCode `9`）** · 包名 `com.livetts.android` · Android 8.0+（minSdk 26）· `arm64-v8a` + `x86_64`。

> **版本对齐说明**：Android `3.0.0` 对齐鸿蒙端 **V3.0.0（3000000）** 基线。鸿蒙端已更新到 **3.1.0（RC3）**，其中统一角色智能与联网、气泡布局、工具直出、打断守卫、PMX 默认姿态等增量**尚未合入 Android**，后续单独更新。

本仓库**不包含**角色模型、角色卡、模型权重、语音模型、G2P 词典、Live2D Cubism Core、证书或密钥。clone 后需要自备资产才能构建出可用的 APK；构建产物会按构建配置打包示例角色与语音模型（构建期从资产源同步，非仓库内容）。

---

## 功能

### 外观渲染（多引擎）

- **Live2D**：WebView 承载（pixi.js + Cubism 4 适配层）；Cubism Core 为专有软件，不随仓库分发，构建期自备并打包进 APK。
- **PMX**：`pmx.html` + 自研 `engine.bundle.js`，含 PMX 生命感（呼吸 / 视线 / 眨眼 / 姿态 / 触碰反应 / 说话包络 / 情绪姿态）。
- **glTF / GLB / Spine JSON**：`scene.html` + `scene.js` + 同一份引擎 bundle。
- 角色卡 **v1 / v2 / v3**：卡内 Live2D、人格、台词库、语音；外观也可另选 ZIP 或卡内模型。切卡会停止旧语音、表情与在途生成。
- 动画流畅度档位（设置 → 角色形象）：30 / 45 / 60 / 90 / 120 fps / 无上限；生成期间不额外限帧，暂停动画或退到后台时暂停渲染。

### 语音

- **卡内语音 `.ms`**：MindSpore Lite 2.6.0（`arm64-v8a`）；加载或推理失败自动回退内置 ONNX 语音；`x86_64` 直接使用内置 ONNX。
- **内置 ONNX 语音**：VITS 两段式（`text2dur` → `mel2wav`，ONNX Runtime 1.32.0，22.05 kHz），由 `assets/vits/` 资产提供（构建期同步）。
- **中文 / 日语 G2P**：中文卡在真实 `.ms` + 中文 G2P + `arm64-v8a` 条件满足时读中文，否则回退日语台词与内置日语声线；词典随构建产物提供。
- **连续对话、打断与口型**：语音输入离线/在线可选（在线识别需显式同意）；连续语音续听、朗读打断、口型包络同步；角色页与对话页常驻「AI 生成」标识，首次朗读前有 AI 语音提示（可在设置关闭）。
- 语音输入使用系统语音识别服务；应用自身不保存麦克风音频。

### 本地语言模型（GGUF）

- llama.cpp JNI；预编译 `libllama_jni.so` 位于 `app/src/main/jniLibs/{arm64-v8a,x86_64}`，重编见 `scripts/build-llama.ps1`。
- 用户自备 `.gguf`：设置 → 本地模型导入 / 扫描，或放到应用可读取的模型目录；模型文件不进 assets、不进仓库。

### 云端对话与联网工具

- OpenAI 兼容 `/chat/completions`（HTTPS，流式 SSE / JSON）；**默认关闭**，需用户显式配置并同意后启用，可随时切回本地。
- **多模型 Profile**：新增 / 编辑 / 删除 / 命名 / 切换 / 连接测试 / 仅本次 / 清除；兼容旧配置无损迁移。
- **密钥安全**：云端 API Key 经 Android Keystore AES-GCM 加密后存 `noBackupFilesDir`，不进系统备份、应用导出与日志，界面不回显。
- **联网工具**：天气、时间、百科、汇率、算式、单位换算；默认关闭，逐项开关与隐私同意；来源偏好可选自动 / 仅国内 / 仅海外。完整域名清单、默认值与审计方法见 [`docs/network/NETWORK_POLICY.md`](docs/network/NETWORK_POLICY.md)。

### 陪伴与空间

- **陪伴**：按角色的长期记忆、日记、最近对话、人设覆盖（仅本机）、今日简报；情绪跟随（关键词映射，默认关闭）；任务跟进（显式授权后才生效）；主动关怀（时段问候、随机小事件、特殊日、久未互动、安静时段、冷却与每日上限）。
- **空间**：计划 / 专注 / 记忆 / 相册 / 角色 / 迁移六个页签；桌面小组件（计划 / 专注）。
- **提醒与通知**：AlarmManager 精确提醒 + 通知渠道；自然语言时间解析；重复类型支持仅一次 / 每天 / 每周（多选星期）/ 工作日 / 周末 / 每月；开机、时区或系统时间变化后自动重排。
- **首次引导与隐私**：首启三步引导（欢迎 → 隐私提示与协议全文 → 选择运行方式）；未同意仅本地模式可用；政策版本升级需重新确认；支持撤回同意、重看引导。

---

## 下载与安装

- GitHub Releases（latest）：<https://github.com/CI404/liveTTS-android/releases/latest>
- 预编译 APK 随 GitHub Release 发布，源码仓库不含 APK；版本号、大小与校验值请以 Release 页面及随附的 `SHA256SUMS.txt` 为准。
- 同签名、同 `versionCode`、同包名可直接覆盖升级并保留应用数据；**不同签名必须卸载旧包**（会清除应用私有数据，请先备份角色卡/模型/记忆）。
- 请从 Release 页下载，不要使用来源不明的安装包。

## 你需要自己准备

以下内容**不随仓库分发**，需要自行获取并确认其许可：

| 资产 | 说明 |
|---|---|
| Live2D Cubism Core | `live2dcubismcore.min.js` 与 `cubism4.min.js`（专有许可，需自行确认分发/使用条款） |
| 角色素材 | Live2D 模型（`.moc3`、贴图、`model_data.js`）、PMX / glTF / Spine 模型与贴图、角色卡（`.lcard`） |
| 语音模型 | 与角色卡配套的 `.ms`，或内置 VITS 的 ONNX 资产（`vits/onnx/v2/*.onnx`） |
| G2P 词典 | `accent_dict.json`、`kana_phoneme.json`、`zh_dict.json`（由构建期从资产源同步） |
| 语言模型 | 任意兼容的 GGUF 模型，安装后由用户在 App 内导入 |
| 签名凭据 | 正式发布用的 keystore；仓库不提供任何证书、密码或签名配置 |

**构建期资产同步**：`app/build.gradle.kts` 的 `stageExternalAssets` 任务会从 `-PlivettsSourceRoot=<路径>`（或环境变量 `LIVETTS_SRC`）指向的鸿蒙工程同步 `web/`、`vits/`、G2P 词典与卡片元数据，也可以改用仓库根 `assets-link/` 快照目录（`assets-link/` 被 git 忽略）。找不到资产时仍可构建，但产出的是不含立绘与语音资产的 shell APK，**无法正常显示角色或出声**。资产布局与来源见 [`docs/ASSET_MAP.md`](docs/ASSET_MAP.md)。

## 构建

**环境要求**

- JDK 21（AGP 8.9.1 / Gradle 8.11.1）
- Android SDK：`platforms;android-36`、`build-tools;36.0.0`
- Gradle 8.11.1（随 wrapper 提供）
- Kotlin 2.3.20、Compose BOM 2026.03.00、Miuix 0.8.8（已在 Gradle 配置中固定）
- NDK 仅重编 JNI 时需要；预编译的 `libllama_jni.so` 已随仓库提供

```bash
# 调试构建 + 单元测试
./gradlew assembleDebug testDebugUnitTest

# 发布构建（需要资产源）
./gradlew assembleRelease -PlivettsSourceRoot=<path-to-liveTTS>

# 只构建不含资产的调试包
./gradlew assembleDebug -PlivettsExternalAssets=false
```

Windows 下也可以使用封装脚本（自动定位本机 JDK 与 Android SDK）：

```powershell
powershell -File scripts\build-apk.ps1
powershell -File scripts\build-apk.ps1 -Task assembleRelease
powershell -File scripts\build-apk.ps1 -NoExternalAssets
```

**发布签名**：在 `local.properties`（git 忽略）中配置 `release.keystore`、`release.storePassword`、`release.keyAlias`、`release.keyPassword`，或通过环境变量 `LIVETTS_KEYSTORE`、`LIVETTS_STOREPASS`、`LIVETTS_KEYPASS` 提供。未配置 release 签名时 release 构建会回退 debug 签名，**不能作为正式发布包**。`local.properties` 还需提供本机 `sdk.dir`。

**JNI 重编**：修改 `native/llama_jni.cpp` 或升级 `llama.cpp` 后使用 `scripts/build-llama.ps1`（需要 NDK 与只读的 llama.cpp 源码树）。

## 已知限制

- **3.1.0 尚未移植**：鸿蒙端 3.1.0 的统一角色智能、联网工具直出、气泡布局、打断守卫与 PMX 默认姿态等增量不在本版本内。
- **需要自备资产**：仓库不含角色、模型与权重；构建默认产出 shell APK，必须提供资产源才能得到完整安装包。
- **平台差异**：卡内 `.ms` 语音仅 `arm64-v8a` 可用（`x86_64` 走 ONNX 回退）；仅支持 64 位设备。
- **验证范围**：真机上的听感、连续语音续听、中文实际出声、高帧率耗电/温升与部分系统通知行为仍有未逐项覆盖的场景；模拟器性能不代表真机。
- **纯离线构建开关**（`-PlivettsNetwork=none`）尚未实现；当前构建默认声明 `INTERNET`，但云端对话、联网工具与在线语音识别均默认关闭并需用户显式同意。
- **Live2D 许可**：Cubism Core 为 Live2D 专有软件，不在本项目 Apache-2.0 范围内；再分发 APK 前须自行确认 Live2D 条款。内置示例角色与语音模型的权利同样不属于本项目许可。
- 部分第三方词典与运行时资产的许可条款仍待确认，详见 [`docs/release/THIRD_PARTY_NOTICES.md`](docs/release/THIRD_PARTY_NOTICES.md)。

## 隐私说明

- 默认本地运行：对话、语音合成、立绘渲染与提醒都在本机完成，不联网也能使用核心功能。
- 云端对话与联网工具**默认关闭**；仅在用户明确同意并配置后才启用，可随时切回本地模式。
- 不接入崩溃上报、统计、广告或推送 SDK；联网工具只发送完成查询所需的最小字段，完整清单与“红线”见 [`docs/network/NETWORK_POLICY.md`](docs/network/NETWORK_POLICY.md)。
- 应用内《隐私政策》《用户协议》正文在 `app/src/main/assets/legal/`；`INTERNET` 等权限的用途以应用内说明与网络策略文档为准。

## 许可

- 本项目源码以 **Apache-2.0** 发布，全文见 [`LICENSE`](LICENSE)。
- 第三方组件、运行时调用的数据源与许可声明见 [`docs/release/THIRD_PARTY_NOTICES.md`](docs/release/THIRD_PARTY_NOTICES.md)。
- Live2D Cubism Core、角色素材、模型权重、语音模型与 G2P 词典不适用 Apache-2.0，其权利归各自权利人，详见第三方声明。

## 文档

其余技术文档（架构、资产映射、角色卡规范、Live2D 桥、LLM/TTS 参数、人格移植、网络策略、许可）见 [`docs/README.md`](docs/README.md)。

## 相关仓库

| 仓库 | 说明 |
|---|---|
| [liveTTS](https://github.com/CI404/liveTTS) | 项目总览与索引 |
| [liveTTS-harmony](https://github.com/CI404/liveTTS-harmony) | 鸿蒙端（ArkTS + NAPI/C++，当前源码 3.1.0 / RC3） |
| [liveTTS-android](https://github.com/CI404/liveTTS-android) | 本仓库，Android 端（Kotlin + Compose，当前 3.0.0） |
| [liveTTS-cardstudio](https://github.com/CI404/liveTTS-cardstudio) | 角色卡打包工具（Windows，v2.3.0） |

问题反馈与建议请通过 [GitHub Issues](https://github.com/CI404/liveTTS-android/issues) 提交。
