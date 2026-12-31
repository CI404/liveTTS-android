# liveTTS-android

> 一个跑在手机上的角色伴侣：Live2D / PMX / glTF / Spine 立绘、端侧语言模型、ONNX 与角色卡内语音、云端对话（可选）。
> 属于 [liveTTS](https://github.com/CI404/liveTTS) 项目的一部分。

**当前主线（v2.2.0，2026-12-26）**：采用 GPT 安卓新版迭代（原 `android/harmony-ui` 分支的 `5369ff5` + `24d4099`，合入 `main` 的合并提交见 git 历史）。
- 鸿蒙风格界面：角色页顶栏（角色库 / 模型 / 对话 / 设置）、分页式设置、角色库与模型馆（宽屏双列）、新对话页。
- 多引擎外观渲染：Live2D（内置 WebView 引擎）+ PMX（`assets/character/pmx.html`）+ glTF / GLB / Spine JSON（`scene.html` + `scene.js`，同一份鸿蒙自研引擎 `engine.bundle.js`）。
- 卡内语音：角色卡 `contents.voice`/`vits` 的 MindSpore Lite `.ms`（arm64，两阶段 22050 Hz / hop 256），加载或推理失败自动回退内置 ONNX 语音；x86_64 无 MindSpore 原生库，直接回退内置语音。
- 设置 → 陪伴：每角色本地长期记忆（「记住：内容」/「记住：内容」可写入，也提示编辑保存）、主动问候（手动开启，22:00–07:00 静默）。
- 设置 → 对话服务：可选云端对话（OpenAI 兼容 `/chat/completions`，SSE/JSON；HTTPS 地址 + 模型 + 可选金鑰；默认关闭、需同意；金鑰只在进程内存，关闭即清）。
- 角色卡 v1/v2/v3、本地模型导入（`LocalImports`，1 MiB 缓冲复制、检查档头）、语音识别健壮性修复（迟到回调身份校验、8 秒超时）。

## 下载与安装
- GitHub Release（latest）：https://github.com/CI404/liveTTS-android/releases/latest
- 本版（v2.2.0）APK 见 release 资产；包名 `com.livetts.android` · versionName `2.2.0` · versionCode `6`。
- 安装前请确认签名：与官方旧版同签名可覆盖升级并保留数据；不同签名请勿卸载重装（会清掉应用私有数据）。

## 你需要自己准备
- **角色卡 `.lcard`**（v1/v2 可带卡内 Live2D；v3 是人格/台词/语音；外观可在角色库中另选 ZIP 或卡内模型）。
- **本地模型 `.gguf`**（设置 → 本地模型导入，或放到 `Android/data/com.livetts.android/files/models/` 等目录）。
- **Live2D / 语音 / 引擎资产**：本仓库不含模型权重、角色素材与 Cubism Core；构建时从 `-PlivettsSourceRoot` 指向的鸿蒙工程（旧版）或 `assets-link/` 的快照（`web/` 含 `model_data.js`、`vits/` 含两个 ONNX + meta + tts 词典）同步。没有这些资产会打成空殼。
- 第三方依赖：详见 `docs/release/THIRD_PARTY_NOTICES.md`（含 MindSpore Lite 2.6.0 AAR，arm64 原生库，Apache-2.0，发布前请复核）。

## 构建
```powershell
$env:JAVA_HOME = '<JDK 21>'
# 资产：把 web / vits 快照放到 assets-link/（见 docs/ANDROID_HANDOFF_2026-12-26.md），或设置 -PlivettsSourceRoot
./gradlew assembleDebug testDebugUnitTest
./gradlew assembleRelease   # 需要 local.properties 的 release.* 签名配置；未配置会回退 debug 签名
```
需要 Android SDK（platforms;android-36、build-tools;36.0.0），NDK 仅重编 JNI 时需要（预编译 `libllama_jni.so` 已在仓库）。

## 文档 / 交接
- 本次交接：[docs/ANDROID_HANDOFF_2026-12-26.md](docs/ANDROID_HANDOFF_2026-12-26.md)、[docs/ANDROID_HANDOFF_2026-12-25.md](docs/ANDROID_HANDOFF_2026-12-25.md)
- 说明与发布记录：[docs/release/RELEASE_NOTES_v2.2.0.md](docs/release/RELEASE_NOTES_v2.2.0.md)、[docs/release/RELEASE_NOTES_v2.1.0.md](docs/release/RELEASE_NOTES_v2.1.0.md)
- 其它：`docs/` 下 ARCH、REPORT、HANDOFF、assets、live2d、tts、reminder、release 等。
- 旧版（v2.0.0 / v2.1.0 的对齐版本）保留在 git tag：`v2.0.0`（对齐鸿蒙 2.0.1 资产/合规/记忆/云等）、`v2.1.0`（对齐版 + GPT 非 UI 能力）。

## 许可
代码以 Apache-2.0 授权（见 `LICENSE`，若缺失以仓库 LICENSE 为准）；Live2D Cubism SDK、角色素材、模型权重不在许可范围内，需自行取得并遵守各自许可。

## 安装常见问题

- **之前装過調試版 / 測試包（簽名不同）→ 無法覆蓋安裝**：GitHub 正式包使用的簽名證書 SHA-256 為
  `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（v1.0.1 / v2.0.0 / v2.1.0 / v2.2.0 相同）。
  若手機上裝過 GPT 測試用的 debug 包（不同簽名）或其它簽名的包，系統會報「簽名不一致 / 應用未安裝」：
  需先卸載舊包再裝正式包（卸載會清應用私有數據，請先備份角色卡/模型/記憶）。
- **設備架構**：APK 只含 `arm64-v8a` 與 `x86_64` 原生庫（與 v1.0.1 起相同），32 位-only 設備無法安裝。
- **下載完整性**：APK 約 229 MB；下載後核對 Release 裡的 `SHA256SUMS.txt`（v2.2.0：`87468c77…bf1c`）。下載中斷會「解析軟件包時出現問題」。
- **允許安裝未知來源**：用系統瀏覽器下載後，在「安裝未知應用」裡允許瀏覽器/文件管理器安裝。
- 仍裝不上：反饋**具體報錯文字、手機型號/Android 版本、之前裝的版本**（含是否裝過 debug/測試包）。

- **「解析软件包时出现问题。(33) packageInfo is null」**（安装包扫描後報錯）：这是系统安装器**解析 APK 失败**，不是应用崩溃。
  - 先核对下载文件大小：以 Release 附带的 `SHA256SUMS.txt` 为准（v2.2.0/v2.2.1 为 240,421,205 字节；v2.3.0 为 240,537,321 字节；v2.3.0 见对应 Release）（23 位；文件管理器可能显示 229.28 MB）。若大小不对 → 下载不完整，换稳定网络 / 用電腦下載後傳到手機，再核對 `SHA256SUMS.txt`；
  - 系統版本需 **Android 8.0+（minSdk 26）**；Android 7 及以下會出現同樣的解析錯誤（無法安裝）；
  - 若文件完整且 Android 8.0+：把手機型號/Android 版本/瀏覽器反饋給維護者，可另出 **v1+v2+v3 簽名兼容包** 或 **arm64 單架構小包** 再試。
