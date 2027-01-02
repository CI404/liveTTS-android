# 文档索引

本目录只保留面向使用者与贡献者的技术与合规文档。开发期的交接记录、计划、验收报告、真机/模拟器截图与日志、UI dump 与调试探针等过程材料**不随仓库分发**；需要了解当前状态以根 [`README.md`](../README.md) 为准。

> 当前源码：`3.0.0` / `versionCode 9`，包名 `com.livetts.android`。对齐鸿蒙端 **V3.0.0（3000000）** 基线；鸿蒙端已更新到 `3.1.0`，其增量尚未合入 Android。

| 文档 | 内容 |
|---|---|
| [`ARCH.md`](ARCH.md) | 架构决策记录（Live2D WebView、llama.cpp JNI、ONNX TTS、资产挂载、AlarmManager、AudioTrack、Miuix UI） |
| [`ASSET_MAP.md`](ASSET_MAP.md) | 需自备的资产清单与复用映射（GGUF / ONNX 两段式与三段式管线 / Live2D 前端 / `.lcard`） |
| [`assets/LCARD_SPEC.md`](assets/LCARD_SPEC.md) | `.lcard` 角色卡格式规范与 Android 侧解析/导入行为 |
| [`assets/LIVE2D_BRIDGE.md`](assets/LIVE2D_BRIDGE.md) | JS ⇄ 原生 Live2D 桥协议与已知坑 |
| [`assets/PARAMS_INHERIT.md`](assets/PARAMS_INHERIT.md) | 从鸿蒙端继承的 LLM / TTS 参数与内存实测 |
| [`assets/PERSONA_PORT.md`](assets/PERSONA_PORT.md) | 人格、提示词、台词解析与提醒台词的移植规格 |
| [`live2d/WEBVIEW_BRIDGE.md`](live2d/WEBVIEW_BRIDGE.md) | Android Live2D 的 WebView 承载、合成黑屏修复、取景与气泡位置 |
| [`network/NETWORK_POLICY.md`](network/NETWORK_POLICY.md) | 网络行为清单、默认值、隐私红线与审计方法 |
| [`release/THIRD_PARTY_NOTICES.md`](release/THIRD_PARTY_NOTICES.md) | 第三方组件、数据源与许可声明（含 Live2D 专有条款） |

## 文档阅读约定

- `<local-path>`：开发机/原工程中的本地路径占位符（已脱敏）。文中的 `E:\...`、`<owner>` 等路径与地址只作历史/示意说明，不代表随仓库提供的文件。
- `<device>`：设备占位符，不是序列号。
- 文档中的代码位置（如 `napi_init.cpp:184`）指对应源码中的行号，随版本演进可能偏移；以当前代码为准。
- 部分文档记录了移植期的实测数字与历史实现细节，当前行为以源码为准。
- 角色模型、模型权重、语音模型、Live2D Cubism Core 与 G2P 词典**不在仓库中**；如何自备见根 [`README.md`](../README.md) 的「你需要自己准备」。
