# liveTTS Android 2.3 更新

本版并入 GPT 的 parity 调试版（对照鸿蒙 V3 的空间/记忆/云端配置对齐），在 v2.2.1 对比度修复基础上新增：

## 下载

| 文件 | 大小 | SHA-256 |
|---|---:|---|
| `liveTTS-android-2.3.0-full.apk` | 240,537,321 B（229.39 MB） | `e2fd6dc8c3bf114f7f887f3cf6098fee14a7b93aa3155181e8057e2a7c996e64` |

- 包名 `com.livetts.android` · versionName `2.3.0` · versionCode `8`（v2.2.1 可直接覆盖升级）
- 签名证书 SHA-256 `93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`（与旧版相同）
- GitHub Release: https://github.com/CI404/liveTTS-android/releases/tag/v2.3.0

## 新增 / 变更

- **空间（Space）**：主界面入口；计划/待办（今日、全部待办、已完成、笔记四个筛选，支持搜索、日期选择、新增/编辑、专注计时与结算）、记忆（按角色的事实/日记管理、锁定、删除/清空）、相册（图片文件）等；数据仅存本机。
- **桌面小组件 SpaceWidget**：桌面添加入口（计划 / 专注），点击回到 App；Manifest 注册了小组件 receiver。
- **云端配置加密保存（CloudProfile）**：Android Keystore（AES-GCM）保存云端连接配置，仅显式保存后生效，跨进程保留；更换端点需显式重填金鑰；不进入备份/日志。
- **陪伴/对话增强**：Companion 增强、记忆 Fact 的新增/删除/敏感信息（密码、验证码、卡号、证件号、手机号等）不进入可携带记忆；角色页/对话页/陪伴面板相应调整。
- 词条安全校验、日期/计划解析（农历/重复/过期）、专注只结算一次等，新增 `ParityTest` 7 项测试。对比度修复（v2.2.1）保留。
- 来源：GPT 的 `LiveTTS-android-parity` 工作区补丁（86.7 KB，22 文件，+1268/−52，含 `space/` 新包与 `ParityTest`），由 lead 应用到 `main` 并升版。

## 验证

- `gradlew testDebugUnitTest`：**173 项 / 0 失败 / 0 跳过**（v2.2.1 的 166 + ParityTest 7）。
- `gradlew assembleRelease`：BUILD SUCCESSFUL；签名证书与旧版相同；APK 内含 `assets/character/*`、`assets/web/model_data.js`、ONNX 与 `libmindspore*`。
- **未做真机/模拟器验收**：空间 UI、专注计时、相册、小组件、云端配置加密、记忆安全校验等需真机确认（本次仅构建 + 单测）。
- 公开化：新代码未含本机绝对路径/设备序列号（lead 复核）。
