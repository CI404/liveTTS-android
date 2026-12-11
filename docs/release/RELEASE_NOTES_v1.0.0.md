# liveTTS Android v1.0.0

一个完全跑在手机上的角色伴侣：Live2D 立绘、本地语音合成、端侧语言模型。
对话、语音、立绘都在本机处理，默认不联网、不需要账号。

---

## 下载哪个

| 文件 | 大小 | 适合谁 |
|---|---|---|
| `liveTTS-android-1.0.0-full.apk` | 220 MB | **想装上就能用**。已内置角色形象与语音模型，装完打开就有立绘、会说话 |
| `liveTTS-android-1.0.0-slim.apk` | 100 MB | 想自己准备角色素材的人，或者只想看界面 |

两个包**签名相同**，可以互相覆盖安装（同版本号时需先卸载）。

---

## 安装

```bash
adb install -r liveTTS-android-1.0.0-full.apk
```

或在手机上直接点开 APK（需要允许"安装未知来源应用"）。

**要求**：Android 8.0（API 26）以上，arm64 设备（x86_64 模拟器也能跑）。

---

## 装完第一次打开

1. **立绘与语音**：完整版装好即可用 —— 角色会动、点她会说话
2. **让她能对话**：需要一个本地语言模型（`.gguf`），推到这里：
   ```bash
   adb push qwen3.5-2b-q4km.gguf /sdcard/Android/data/com.livetts.android/files/models/
   ```
   然后打开「设置 → 本地模型 → 重新扫描」。没放模型时，角色页会显示提示条，长按她也会告诉你还差什么，不会静默失败。
3. **想要别的角色**：把 `.lcard` 放进 `files/lcard-import/`，或「设置 → 角色卡 → 导入 .lcard」

推荐模型（越小的越快）：
- `qwen3.5-2b-q4km.gguf` — 1.2 GB，加载 1.4 s，prefill 约 1.3 s，PSS 约 1.4 GB ← **默认推荐**
- `qwen3.5-4b-ud-q3kxl.gguf` — 2.4 GB，质量更好，代价是慢一倍、内存约 2.9 GB

---

## ⚠️ 从旧版本升级

这个版本用的是**新的发布签名**（`CN=liveTTS`）。如果你装过之前调试版或用其它 key 签的包：

```bash
adb uninstall com.livetts.android    # 会清掉模型与卡片
adb install -r liveTTS-android-1.0.0-full.apk
```

卸载会删除 `Android/data/com.livetts.android/` 下的**模型文件与已导入的角色卡**，升级前先备份。

---

## 这个版本能做什么

- Live2D 角色常驻底层，不随页面切换销毁
- **轻点角色** → 台词库随机一句（即时）
- **长按角色** → 先应一声「ん？」，再现场生成回应（每次不同）
- 端侧 LLM 流式对话，双语字幕（中文主行 + 日语副行）
- 本地 VITS 语音合成 + 口型同步
- 意图路由：问时间、设闹钟不进大模型
- **系统闹钟**：三个每日槽位，进程被杀也会响
- 角色卡 `.lcard` 导入 / 切换（形象 + 台词 + 人格一起换）
- 动画流畅度 60 / 45 / 30 fps；生成回复期间自动降到 20 fps（人物继续动）
- 调试通道（仅 debuggable 构建）便于自测

真机实测（小米 15 / Snapdragon 8 Elite / Android 16）：

```
2B 模型：加载 1.4 s · prefill 1.3 s · decode 47~51 ms/token · PSS 1.4 GB
4B 模型：加载 2.6 s · prefill 2.6 s · decode 111~170 ms/token · RSS 2.8~3.0 GB
TTS：1.17 s 音频播 1.19 s（≈实时）
冷启动首轮：首次 34 s（建快照），之后约 2 s（复用磁盘快照）
Live2D 加载：277~571 ms
```

---

## 已知限制

| 限制 | 说明 |
|---|---|
| **App 内麦克风按钮置灰** | 部分机型（实测小米 HyperOS）的系统语音识别服务对第三方 App 不可用。可以用**键盘自带的语音键**输入 |
| 卡内语音（`.ms`） | 角色卡里若有 MindSpore 语音模型，本版不会使用，仍走内置 ONNX 语音 |
| 卡内动作组缺失 | 卡里没有 `TapHead`/`TapBody` 时按能力降级，只出气泡 |
| 电话/打开应用类指令 | 只识别不执行，日志里会明确写 `skill not implemented yet` |

---

## 网络行为

默认不发起任何网络请求。唯一会出网的是**可选的在线语音识别**，且必须你明确同意后才启用（设置里可锁「仅离线」）。对话内容、语音输出、立绘、卡片内容一律不出本机。

---

## 校验

```
# SHA256SUMS.txt
c24ff00684efbbd9…  liveTTS-android-1.0.0-full.apk
390971a7121fe2f8…  liveTTS-android-1.0.0-slim.apk
```

签名证书 SHA-256：`93472e06a46509b6762ff995ecdd008d3a81585859e26f54b1ee9b39fe436635`

---

## 许可与素材说明

App 代码以 **Apache-2.0** 授权，源码见 [liveTTS-android](https://github.com/CI404/liveTTS-android)。

**完整版 APK 内含的角色素材（Live2D 模型、立绘贴图、角色语音）版权归原作者所有**，
本包仅为方便体验而打包分发，不适用 Apache-2.0。如需在自己项目中使用，请自行获得授权。
