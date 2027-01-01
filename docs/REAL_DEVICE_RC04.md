# DS-19 · RC04 真机验证记录（2027-01-01，Lead）

> 设备：小米 24129PN74G（Android 17 / API 37 / HyperOS 4.0.1.0.XOCTWXM），serial `53abbb42`，屏幕 1200×2670 @520dpi。  
> 被测包：`E:\workspace\LiveTTS-Android-V3-RC04\delivery\app-release.apk`（241,531,460 B，SHA-256 `5a7dfe1b6a49782d27b3e05bac33bae7104a269752ca4f1b805abb47258859dc`，正式证书 `93472e06…6635`）。  
> 原则：只做同签名 `install -r` 覆盖安装；不卸载、不清数据、不读取真实 API Key、不删除用户记录、不修改系统安全设置；测后恢复原设置。  

## 1. 安装与启动

| 项目 | 实测结果 | 证据 |
|---|---|---|
| 覆盖安装前设备状态 | 已装同包名 `com.livetts.android`，versionCode 9 / versionName 3.0.0，`firstInstallTime=2026-12-12 05:23:10`，`lastUpdateTime=2027-01-01 09:41:57` | `dumpsys package` 输出；`rc04_dev_00_pre.png` |
| 同签名覆盖安装 | `adb -s 53abbb42 install -r delivery\app-release.apk` → **Success**；`firstInstallTime` 仍为 2026-12-12 05:23:10，`lastUpdateTime` 更新为 2027-01-01 21:25:51 | 命令输出；`dumpsys package` |
| 冷启动 | `am start -W` Status ok，TotalTime **118 ms**；随后 force-stop 重启 139 ms；测后最终重启 130 ms | 命令输出 |
| 启动稳定性 | 冷启/多次强杀重启 logcat 未见 `FATAL EXCEPTION`、`VerifyError`、`UnsatisfiedLinkError`、`ANR in` | logcat 过滤输出 |
| 已有数据保留 | 原有 HK416 内置角色、星野爱（xya）卡、本地 GGUF `qwen3.5-4b-ud-q3kxl.gguf`（2323 MB）与既有设置均在；无需重新下载/导入 | 首页、角色卡页、设置页截图；`rc04_dev_05_settings_top.png`、`rc04_dev_11_cards.png` |

## 2. 首次引导、隐私与模式

- 覆盖安装后因隐私政策升级至 v3，应用显示「首次引导 · 重新查看」第 2 步隐私提示；滚动阅读后点「同意并继续」进入第 3 步，选择本地模式「完成并进入」。
- 页面明确显示「已同意 · v3」、本地模式「完全离线、隐私最好」及云端配置提示；已完成同意流程进入首页，之后重启未重复强迫引导。
- 证据：`rc04_dev_01_first_run.png`、`rc04_dev_02_privacy_scrolled.png`、`rc04_dev_03_mode.png`、`rc04_dev_04_home.png`、`rc04_dev_17_after_restart.png`、`rc04_dev_30_final_restored.png`。

## 3. 首页、Live2D、AI 标识与真实语音链路

| 项目 | 实测结果 | 证据 |
|---|---|---|
| Live2D | 首页 `LivettsLive2D: READY in 396 ms (JS onReady)`；重启后 247 ms；最终恢复 HK416 后冷启 `READY in 454 ms`，无 JS 错误 | logcat；`rc04_dev_04_home.png`、`rc04_dev_30_final_restored.png` |
| AI 标识 | 首页底部常驻「AI 生成 · 内容由人工智能模型生成，仅供参考」；主动关怀问候气泡带「AI 生成」标注 | `rc04_dev_04_home.png`、`rc04_dev_30_final_restored.png` |
| 主动关怀问候 | 首次进入首页出现「主动关怀」问候气泡与「■ 停止朗读」入口；问候由 ProactiveRuntime 投递 | `rc04_dev_04_home.png` |
| 真实 TTS 合成+播放 | logcat：`LivettsWire: speak seg: "おつかれさま。今日も一日、よくがんばったね。" chars=22 synth=1109ms (g2p=0 t2d=22 align=7 m2w=1080) samples=55808 audio=2.530975056689`；`AudioTrack: played 55808 samples (2.531s) in 2557ms` | logcat；`rc04_dev_04_home.png` |

> 局限：本次通过日志确认「文本→真实 TTS 合成→AudioTrack 播放」链路与采样数/时长；**无法凭听觉判断自然度、音量、爆音或语音情感**，不宣称听感通过。

## 4. 设置页与恢复原设置

- 设置页正常渲染：本地 GGUF 已加载（`qwen3.5-4b-ud-q3kxl.gguf 2323 MB · 常驻`）；主动问候、随机小事件、频率、久未互动、安静时段、隐私与协议（v3）、模式设置、首次引导、首次播放 AI 语音提示等面板可见。
- 原有「动画流畅度」为 **无上限**，「语音输入」为 **仅离线**。
- 测试中切到「极致 120fps」再恢复「无上限」，最终 dump 确认 `● 无上限`；识别方式最终确认 `● 仅离线`；应用最终确认「本地对话 / 未启用云端」。截图：`rc04_dev_05_settings_top.png`、`rc04_dev_06_settings_mid.png`、`rc04_dev_07_settings_privacy.png`、`rc04_dev_08_fps120.png`、`rc04_dev_09_fps_restored.png`、`rc04_dev_31_settings_final_state.png`。
- 局限：设置页切到 120fps 时 WebView 不在页面内，未取得真实 GPU 帧率/耗电数据；仅验证选项切换与恢复。

## 5. 3D/PMX 修复真机验证

- 将测试卡 `pmx_clukay_v3.lcard`（3,026,730 B）推入应用导入目录 `/sdcard/Android/data/com.livetts.android/files/lcard-import/`，在角色卡页点「扫描导入」：`LivettsCard: import OK: id=pmx_clukay_v3 name=Clukay Q版 entries=15 bytes=5075969 ms=12`。
- 选中 Clukay Q版后，WebView 加载 `file:///android_asset/character/pmx.html?card=pmx_clukay_v3&fps=0`，`READY in 92 ms (JS onReady)`，`onPageFinished 93 ms`；**返回角色页后 PMX 3D 模型完整可见**，无 JS 错误。这验证了 RC04 对 3D 外观不加载 bug 的修复在真机 WebView 生效。
- 重启后 `active card at boot: pmx_clukay_v3`、`READY in 247 ms`，证明切卡持久化；测后已切回内置 HK416。
- 证据：`rc04_dev_12_cards_import.png`、`rc04_dev_13_cards_list.png`、`rc04_dev_14_pmx.png`。

## 6. 本地 LLM 与对话持久化

- 对话页显示「当前模型 · 本地模型」「本地模型模式 · 已保存的云端配置仍保留」；切换列表显示设备当时无已保存云端配置。
- 输入 `hello` 并发送后，真实本地 GGUF 生成：`LlamaJni: generate: promptTokens=281 maxTokens=30`，`warm: loaded 263 tokens … snapshot reused=263/281`，`first token in 2894 ms`，`generate done: prefill=2822ms decode=124ms/token first=2824ms n=20 prompt=281 reuse=263 total=5212ms rss=2657MB early=1 warm=snapshot`，`mem gen: rss=2658 MB peak=2717 MB`。
- 原始输出出现日中双语标记（`<<<おやすみね、HK416。|||晚安吧，HK416。>>>`）；对话页提示回到角色页听语音，本轮未在对话页直接播放。
- 强杀重启后最近对话持久化：陪伴空间→记忆页显示「本角色保存在本机的最近 1 轮对话 · 最多保留 20 轮」，且有「最近对话」面板及清空入口。证据：`rc04_dev_16_chat_local.png`、`rc04_dev_16a_chat_typed.png`、`rc04_dev_16b_chat_local_reply.png`、`rc04_dev_18_space_plan.png`、`rc04_dev_19_space_memory.png`、`rc04_dev_19b_space_memory_recent.png`。

## 7. 云端配置与 AndroidKeyStore 加密持久化

- 在「设置 → 对话服务 → 新增配置」填写测试配置（假地址/假密钥）：名称 `RealTestA`、地址 `https://api.example.test/v1`、模型 `demo-a`、API Key `sk-test-DUMMY-0001`；保存并启用成功。
- 成功提示：「已保存并启用「RealTestA」· 当前模型 demo-a」「已保存配置（1）」「● RealTestA · 当前使用」。
- `am force-stop` 强杀并重启后：设置页显示「云端 · RealTestA / 当前模型 demo-a · 本机加密保存 · 重启自动启用」，对话页显示「当前模型 · demo-a」「云端配置「RealTestA」 · api.example.test · 已加密保存」。
- 测后通过「切回本地并清除配置」删除该测试配置：最终设置页显示「本地对话 / 未启用云端 · 当前为本地模型模式」「已保存配置（0）」，恢复无保存云端配置的原状态。
- 证据：`rc04_dev_21_cloud_form.png`、`rc04_dev_21d_form_filled.png`、`rc04_dev_22_cloud_saved.png`、`rc04_dev_23_cloud_after_restart.png`、`rc04_dev_24_cloud_after_restart_settings.png`、`rc04_dev_25_chat_cloud_mode.png`。
- **未验**：未点击「测试连接」，未向 `api.example.test` 发真实 HTTPS 请求，未验证真实云端 function calling/外部 API；仅验证假配置的表单、保存启用、强杀重启恢复与清除。

## 8. 测后清理与设备最终状态

| 动作 | 结果 |
|---|---|
| 删除测试卡 | 通过 UI「删除「Clukay Q版」及已绑定的外观？」确认删除；只保留原有 HK416 与星野爱（xya） |
| 清理导入文件 | 删除 `/sdcard/Android/data/com.livetts.android/files/lcard-import/pmx_clukay_v3.lcard` 与 `/sdcard/Download/pmx_clukay_v3.lcard`；导入目录仅剩原有 `xya.lcard`（6,141,039 B） |
| 恢复当前角色 | 切回内置 HK416；最终冷启动 `LivettsShell: active card at boot: builtin`，首页标题 HK416 |
| 恢复输入法 | 测试中为输入 ASCII URL 临时将 Gboard 从「拼音」切到英文 QWERTY；测后切回「拼音」并收起键盘。未改动系统默认输入法 |
| 恢复设置 | 动画流畅度「● 无上限」、语音识别「● 仅离线」、本地模式、无已保存云端配置 |
| 最终冷启 | `am start -W` Status ok / TotalTime 130 ms（另一次 61 ms 为热启动），首页正常，无 FATAL；`rc04_dev_32_final_foreground.png` |

## 9. 本次真机未验/未宣称项

- 听感、音量、爆音、真实耳机/蓝牙弱网/来电音频焦点；真实麦克风输入、连续语音打断续听（VoiceRearm）与回声。
- zh 角色卡真实 `.ms` 中文出声：设备原有 HK416、星野爱卡无 zh 语音资源，本次未导入 zh 真卡；仅确认包内 zh_dict/G2P 单测与打包。
- 真实云端 HTTPS 请求、function calling、6 个联网工具外部 API、真实超时/DNS/TLS 与 Key 存储；仅验证假配置 Keystore 持久化与清除。
- AlarmManager/通知/重复提醒/开机广播/时区广播真实触发；通知权限未开启。
- 120FPS 等六档真实 GPU 帧率、生成期间不降帧/朗读恢复、耗电/温升。
- 折叠屏、系统大字号、横屏、浅色模式、B2 表情视觉、PMX 生命感自然度/长时待机性能、glTF/Spine 真机渲染（真机仅验 PMX 与 Live2D）。
- 其他未逐项点击的功能：人设编辑保存/恢复、清空最近对话/日记点击流、有数据简报、专注跨重启/到点结算、相册增删、记忆编辑/锁定/删除、小组件等。

## 10. 结论

RC04 release APK 在小米 Android 17 真机上完成**同签名覆盖安装保数据**、首启隐私 v3 重新同意、Live2D/PMX 真实渲染、主动关怀问候与真实 TTS 合成播放日志、本地 GGUF 生成、最近对话持久化、假云端配置 AndroidKeyStore 保存/强杀恢复/清除，以及测试后原设置与用户数据恢复。上述项目为真机冒烟通过；**不构成听感、真实云端、真实语音交互、通知/提醒触发或全面对齐的验收通过**。残余见第 9 节；正式发布说明需如实保留这些未验项。


## 11. 追加修复：生成回复期间不限制帧率（2027-01-01 晚）

- 用户反馈：生成回复时仍强制降到 20fps。根因：`ConversationController` 的 `RenderMode.GEN_FPS = 20`；现移除该分支：`renderModeFor` 在生成中默认返回 `IDLE`（跟随「动画流畅度」设置，含无上限），只有用户显式选择「暂停动画」且 `renderPauseEnabled` 时才 `PAUSED`；`speaking` 仍优先返回 `IDLE` 保证口型/动作。
- 设置页文案：`保持动画（跟随设置）`；说明改为「待机、生成与说话时跟随屏幕刷新率（无上限）／$fps fps；生成回复期间不额外限制帧率」。真机截图 `rc04_dev_33_fps_settings_new.png` 确认新文案与 `● 无上限`。
- 单测：`VoiceFlowTest.renderModeNeverCapsFpsDuringGenerationByDefault` 断言生成中/说话中/首句后剩余 decode 均为 `IDLE`，只有显式暂停才 `PAUSED`；重跑 **35 类 527 项 0 失败/0 错误/0 跳过**（`BUILD SUCCESSFUL in 15s`）。
- 新 APK：241,531,460 B，SHA-256 `dc77a52f8fdb126f4579c937713b7517962ba993de1937f639ff061ce32b4d44`（代码提交 `32d2ce8bc3accbe529b2f802be76c436e415c418` / tree `c79c37968e82ad074ab90fff3b44f72cfbee97c8`，BuildConfig 来源一致，正式签名未变）。真机同签名覆盖安装 Success，`firstInstallTime` 仍为 2026-12-12 05:23:10，`lastUpdateTime` 2027-01-01 22:41:20；冷启 TotalTime 116ms，`active card at boot: builtin`（HK416），`READY in 564 ms`，无 FATAL。
- 真机实际生成：首页输入 `hello` 发送后，logcat：`LlamaJni: generate done: prefill=7579ms decode=164ms/token first=7588ms n=11 prompt=303 reuse=263 total=9236ms rss=2833MB`、`LivettsLlm: first token in 7641 ms`、`LivettsWire: speak seg ... samples=26112 audio=1.18421768707483s`；从清空 logcat 到生成结束未出现 `render mode=GEN_FPS` 或 `setTargetFps(20)`（默认 IDLE，不触发降帧）；日志中的 `renderPause=true` 是 LLM system prompt 的标识字段，不是 WebView 渲染暂停。
- 局限与说明：未测真实 GPU 帧率数值（无 `fpsNow`/LIPTRACE 采集）；本轮在 HK416 用户卡新增 1 轮 `hello` 对话（未删除用户数据）；Gboard 已切回「拼音」并收起键盘，active card/无上限/仅离线/本地模式保持原状态。
