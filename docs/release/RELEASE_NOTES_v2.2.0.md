# liveTTS Android 2.2 更新

- 采用 GPT 安卓新版迭代（原 `android/harmony-ui` `5369ff5` + `24d4099`）并入 `main`：原 GPT 工作副本被主库取代。
- 新 UI：角色页顶栏（角色库/模型/对话/设置）、分页式设置、角色库/模型馆（双列）、新对话页、新图标。
- 多引擎外观：Live2D + PMX / glTF / GLB / Spine JSON（`assets/character/*`，鸿蒙自研引擎）。
- 角色卡 v3：允许人格/台词/语音；外观模型可从卡内或另选 ZIP（`.bound` 绑定）；PMX/glTF/Spine 与 Live2D 卡切换时重建渲染页。
- 卡内 MindSpore Lite `.ms` 语音（arm64，两阶段 22050 Hz）；失败自动回退内置 ONNX；x86_64 回退内置。
- 设置 → 陪伴（每角色本地长期记忆、主动问候）、对话服务（可选云端对话，OpenAI 兼容，金鑰只存内存，默认关闭）、本地模型导入、语音识别健壮性修复。
- 版本：versionName `2.2.0` · versionCode `6` · 包名 `com.livetts.android`。
- 源码：`main` 的合并提交（树 = GPT 新版）；v2.0.0/v2.1.0 留在 git tags。

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| liveTTS-android-2.2.0-full.apk | 240421205 B（229.28 MB） | $sha |

- 签名证书 SHA-256 93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635（与旧版相同，可覆盖升级）。
- GitHub Release: https://github.com/CI404/liveTTS-android/releases/tag/v2.2.0

## 验证
- `gradlew testDebugUnitTest`：166 项 / 0 失败 / 0 跳过（GPT 带入的测试）。
- `gradlew assembleDebug`：BUILD SUCCESSFUL（APK 内含 `assets/web/model_data.js`、两个 ONNX、`assets/character/*`、`libmindspore*`）。
- **未做真机/模拟器验收**（渲染/语音/界面/云端/记忆/问候均需设备上验收）。
- 安全/公开化：脱敏了设备序列号与文档里的本机路径；MindSpore Lite AAR 许可需在上架前复核。
- **已知**：v2.2.0 的 main 树是 GPT 迭代版，不含 v2.0.0 时期的合规闸门/2.0.1 记忆日记/NL 提醒/云工具/外置 Live2D 库等（这些只保留在旧 tag `v2.0.0`/`v2.1.0` 中）。如需合并回主线需另做工作。
