# liveTTS Android 2.2 更新

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `liveTTS-android-2.2.1-full.apk` | 240,421,205 B（229.28 MB） | `f26c90d67539b895c924359b115f5ab25405323f4516dd7d55ea8c879199ff91` |

- GitHub Release: https://github.com/CI404/liveTTS-android/releases/tag/v2.2.1
- 签名证书 SHA-256 `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与旧版相同）

本版（v2.2.1 / versionCode 7）是 GPT 对比度修复：暗色主题下提亮次要文字与最淡文字（`textDim`、`textFaint`），
Miuix 主题内统一设置 `LocalContentColor`（修复部分未显式指定颜色的文字变成默认黑色），
状态栏/导航栏在浅色系统模式下也强制深色透明（`SystemBarStyle.dark`），并让平滑度滑杆、Live2D 加载提示等使用主题调色板。

- 包名 `com.livetts.android` · versionName `2.2.1` · versionCode `7`；签名与 v2.2.0 相同（可覆盖升级）。
- 其余内容与 v2.2.0 相同（GPT 新版：新 UI、多引擎渲染、卡内 MindSpore `.ms` 语音、陪伴/云端对话等）。
- 来源：GPT 于 2026-12-27 在主库 v2.2.0 基础上提供的 `android-contrast.patch`（4,521 B，5 个 Kotlin 文件）。
