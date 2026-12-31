# liveTTS Android 3.0 更新

与鸿蒙端 **V3.0.0（3000000）** 对齐的版本同步。包名 `com.livetts.android` · versionName `3.0.0` · versionCode `9` · 签名证书与旧版相同（可覆盖升级）。

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `liveTTS-android-3.0.0-full.apk` | 240,537,321 B（229.39 MB） | `452342f79df645dafa6dac5c30fa5a6c621b0d1cc05e68f6bc09c2e130535b66` |

- GitHub Release: https://github.com/CI404/liveTTS-android/releases/tag/v3.0.0

## 对齐鸿蒙 V3.0.0 的内容

- **版本与口径**：Android 版本号提升为 3.0.0 / 9，与鸿蒙 V3.0.0/3000000 对齐；文档与功能口径同步。
- **空间与陪伴**：空间（今日/全部待办/已完成/笔记筛选、搜索、日期选择、专注计时与只结算一次、相册/图片文件）、桌面小组件 SpaceWidget（计划/专注）、按角色本地长期记忆与日记、敏感信息过滤、主动问候。
- **云端配置加密**：CloudProfile（Android Keystore AES-GCM），仅显式保存生效、换端点需显式重填金鑰、不进备份/日志。
- **多引擎外观与语音**：Live2D + PMX / glTF / GLB / Spine JSON（assets/character，鸿蒙自研引擎）；卡内 MindSpore Lite `.ms` 语音（arm64，失败回退内置 ONNX）；v2.2.1 暗色主题对比度修复保留。
- **同步鸿蒙 joint-01 三项语义**（12-31 最新联合候选）：
  1. 完整标题判定支持成对『』（`Facts.isCompleteTitle`），与《》、「」、“” 一致；
  2. 日期/日记容错：拒绝越界时间戳与 1970 前日期、严格校验日历日期（如 2026-02-30），避免损坏数据导致崩溃；
  3. 日记空态文案与清空确认描述：明确「只清空所选角色的日记，记忆/对话/计划/提醒保留」。
- 新增 `ParityTest` 2 项（共 9 项），覆盖成对『』标题与越界/非法日期容错。

## 验证

- `gradlew testDebugUnitTest`：175 项 / 0 失败 / 0 跳过（v2.3.0 的 173 + 2）。
- `gradlew assembleRelease`：BUILD SUCCESSFUL；签名证书与旧版相同。
- **未做真机/模拟器验收**：空间 UI、专注、相册、小组件、云端配置加密、记忆安全与日期容错、多引擎渲染与语音需在设备上确认。

## 与鸿蒙端的差异（诚实说明）

- 鸿蒙 V3.0.0 的 ArkTS 专项（HomeTopBar 原生布局、ArkWeb 后台/PMX/TTS 时间轴、`libllama_ohos.so`、系统通知/E1、B2/B3 包外原型）与 Android 实现不同，未逐文件搬移；Android 侧以等价能力与语义对齐为准。
- 鸿蒙 joint-01 验收 29/30（仅历史 U1）、模拟器通过、真机未授权；Android 本轮仅构建 + 单测，未做设备验收。
