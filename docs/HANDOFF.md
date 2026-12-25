# 交接说明（给下一个人）

> **2026-12-26：v2.1.0 已发布**（并入 GPT 2026-12-26 分支：卡内 MindSpore `.ms` 语音、PMX/glTF/GLB/Spine 多引擎渲染、图标与小项修复；
> 详见 [docs/release/RELEASE_NOTES_v2.1.0.md](release/RELEASE_NOTES_v2.1.0.md) 与 [docs/GPT_2026_12_26_INTEGRATION.md](GPT_2026_12_26_INTEGRATION.md)）。
> **2026-12-24：v2.0.0 已发布（对齐鸿蒙 2.0.1）**。本文件里的「286 用例」「1.0.x」「62 个提交」等
> 是第一版交接时的快照；当前状态请以 [README](../README.md)、
> [docs/release/RELEASE_NOTES_v2.0.0.md](release/RELEASE_NOTES_v2.0.0.md) 为准。
> 当前单元测试 **1098 项（549×2）/ 0 失败 / 2 跳过**（v2.1.0）。2.0.0 各批次实现说明：
> [合规与引导](COMPLIANCE_AND_ONBOARDING.md) · [人格与能力开关](CAPABILITIES_AND_PERSONA.md) ·
> [气泡同步](BUBBLE_TTS_ANDROID.md) · [外置 Live2D 库](LIVE2D_LIBRARY_AND_BINDINGS.md) ·
> 云端/记忆/主动关怀见 release notes。

> 最后更新：2026-12-12 04:30
> 仓库：`<repo>`　分支 `master`　62 个提交　工作区干净

---

## 1. 三十秒上手

```powershell
cd <repo>

# 构建（JAVA_HOME 必须指向工程内的 JDK 21，机器上其它 JDK 都是 25，Gradle 8.x 不认）
$env:JAVA_HOME = '<repo>\jdk\jdk-21'
cmd /c "gradlew.bat assembleDebug"

# 产物
app\build\outputs\apk\debug\app-debug.apk     # 约 231 MB

# 装到真机（小米 15，adb serial <device>）
adb -s <device> install -r app\build\outputs\apk\debug\app-debug.apk

# 单元测试（286 用例，必须全绿）
cmd /c "gradlew.bat test"
```

> ⚠️ 本机没有 PowerShell 7，`pwsh` 不在 PATH；**不要**用 `powershell -File gradlew.bat`（这是 .bat 不是 .ps1）。

---

## 2. 真机现状（用户的小米 15）

```
型号   Xiaomi <device-model> / HyperOS V816 / Android 16 (SDK 36) / arm64-v8a / 11.4 GB RAM
模型   qwen3.5-2b-q4km.gguf       1,280,835,840 B   ← 默认（最快）
       qwen3.5-4b-ud-q3kxl.gguf 2,436,420,768 B   ← 设置里可一键切
缓存   qwen3.5-2b-q4km.gguf.warm.bin  21.9 MB      ← 冷启动免建快照
卡片   /sdcard/Android/data/com.livetts.android/files/lcard-import/xya.lcard （可「扫描并导入」）
```

**默认模型策略**：有持久化偏好用它；否则从"头 4 字节是 GGUF 且 >1MB"的文件里取**最小**的。
真机实测：2B 时 `PSS 1390 MB`，4B 时 `PSS 2862 MB`。

**取景**：`full`（整幅立绘居中留白）。`bust` 在矮容器下会裁掉头顶，别改回去。

---

## 3. 真机操作纪律（踩过坑，务必遵守）

| 禁止 | 原因 |
|---|---|
| `adb uninstall` / `pm clear` / 删 `Android/data/com.livetts.android/` | **会连模型和卡片一起删掉**（发生过一次，丢了 2.4GB 4B 模型）|
| 跑连续实验时不打招呼就装包 | 会把别人的实验打断、把进程换掉（`LLM refused: state=LOADING`）|
| 在共用设备上 `adb logcat -c` | 清掉别人正在取证的缓冲 |
| 用 `Start-Job` 跑长任务 | pwsh 单次调用结束会带走子进程 |
| 用 PowerShell 的 `>` 抓二进制 | 会写成 UTF-16，WAV/PNG 直接坏 |
| 用 `adb shell input text` 而不先禁输入法 | 拼音/英文输入法会吞掉注入的按键，输入框始终为空 |

需要测"首次安装 / 没有模型"这类破坏性场景 → **用模拟器 `<emulator>`**。

---

### 3.1 小米 / HyperOS 会拦 `adb install`

`adb install` 会直接报 `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`
（即使开发者选项已开、`install_non_market_apps=1` 也照样拦）。这是 MIUI 的"USB 安装"保护，
不弹框、命令直接失败。**已验证的绕法：会话式安装**

```bash
adb push app-release.apk /data/local/tmp/app.apk
SIZE=$(stat -c %s /data/local/tmp/app.apk)
SID=$(adb shell pm install-create -r -S $SIZE | grep -o '\[[0-9]*\]' | tr -d '[]')
adb shell pm install-write -S $SIZE $SID base /data/local/tmp/app.apk
adb shell pm install-commit $SID
adb shell rm -f /data/local/tmp/app.apk
```

### 3.2 换签名版本必须卸载，卸载会清掉模型

发布版与调试版签名不同，覆盖安装会失败；而卸载会删掉 `Android/data/<pkg>/` 下的模型与卡片。
正确的顺序：

```bash
adb shell cp -r /sdcard/Android/data/com.livetts.android/files/models /sdcard/Download/backup/
adb uninstall com.livetts.android
# ... 装新版 ...
adb shell cp -r /sdcard/Download/backup/models /sdcard/Android/data/com.livetts.android/files/
# 关键：cp 出来的目录是 770、文件 660，新装的 App uid 变了 → 读不到，必须放开权限
adb shell chmod 777 /sdcard/Android/data/com.livetts.android/files/models
adb shell chmod 666 /sdcard/Android/data/com.livetts.android/files/models/*
```

不放开权限的现象：日志 `scan ...: canRead=false gguf=0`，界面显示"本地模型未就绪"。

## 4. 已知限制（诚实记录）

| 限制 | 说明 |
|---|---|
| **系统语音识别不可用** | 这台机器唯一的识别服务是 Google 端侧 `com.google.android.as`，对第三方 App 拒绝：中文 `cmn-Hans-CN`→`code=13`→`zh-CN`→`code=11`，日语同理，云端 `code=12`。用户已装离线语言包也无效。<br>**当前方案**：App 内麦克风按钮置灰；用**键盘自带的语音键**（Gboard 麦克风）输入，已实测可用。<br>`core/SpeechInput.kt` 引擎、同意框、设置里的语言/方式选项**都保留**，换一台有可用识别服务的设备即可用。 |
| 卡内 TTS（`.ms`） | 卡里是 MindSpore 模型，Android 侧走 ONNX，暂不支持；两张现有卡用全局 ONNX 就够 |
| 卡内动作/表情映射 | `xya` 卡没有 `TapHead/TapBody` 动作组、两张卡都没 `Expressions` → 动作按卡能力降级（点身体时只有气泡） |
| `probe.js` 热换模型后 LIPTRACE 归零 | 诊断盲区，不影响用户（口型本身正常，`attach()` 不可重入） |
| `BATTERY` / `OPEN_APP` 意图 | 只有占位台词，日志明确打 `skill not implemented yet`，**不假装执行** |
| `Live2DTestActivity` | `exported=true`，只适合 debug；发布前应挪进 `src/debug/` |
| 长按延迟 | 先播预合成语气词（`react=1ms`），LLM 回复约 1.3~2s 后到达 —— 这是刻意的取舍 |

---

## 5. 怎么验证它没坏（冒烟清单）

```bash
# 1) 冷启动应走磁盘快照（2B 约 1.8s 加载，首轮 prefill ~1.3s）
adb -s <device> logcat -c
adb -s <device> shell 'am start -n com.livetts.android/.MainActivity --es livetts.debug.chat "你好"'
sleep 12 && adb -s <device> logcat -d -s LlamaJni:* -s LivettsWire:*
# 期望：warm=snapshot reuse=263 / prefill≈1300ms / decode≈50ms/token / 有 raw output

# 2) 长按应「先ん？再现场生成」（两次长按要拿到不同回复）
adb -s <device> shell 'input swipe 600 1150 600 1150 800'

# 3) 提醒应真的注册到系统
adb -s <device> shell 'am start -n com.livetts.android/.MainActivity --es livetts.debug.chat "明天早上八点叫我"'
adb -s <device> shell 'dumpsys alarm | grep REMINDER_FIRE_ONESHOT'
```

调试通道只在 debuggable 构建生效：
```
--es livetts.debug.chat "一句话"      --es livetts.debug.screen settings|chat|reminder|character
--es livetts.debug.context full|time|none     --es livetts.debug.asrlang zh|ja|auto
--es livetts.debug.model <名字片段>   --es livetts.debug.nopause true
```

---

## 6. 下一步优先级（我建议）

1. **真的端侧语音输入**：上 `sherpa-onnx`（自带特征提取，中文准确率优于 Whisper tiny）+ 60~100MB 模型；系统 ASR 这条路在本机封死
2. **首次引导 Onboarding**：现在首启靠一条提示条告诉用户放模型，完整引导（模型/卡片/权限）还没做
3. **人格编辑**：卡内 `persona.txt` 已生效，但没有编辑 UI
4. **卡内动作/表情映射**：按卡能力降级 + 设置里显示
5. **发布前清理**：`Live2DTestActivity` 挪 debug source set；`README/LICENSE/THIRD_PARTY_NOTICES` 落地（见 `docs/release/`）

---

## 7. 别踩的思维坑（本项目真实教训）

1. **静默 fallback 最危险**：`seq_pos_min()==0` 一个断言写错，每轮白丢 6 秒，日志里只有一个 `warm=fallback` 词
2. **规则必须可判定**：system 里写 `右は漢字` 不等于"左边必须是日语"，模型左槽写中文 → 她张嘴没声音
3. **界面文案要与实现一致**：出现过两次"功能做了但界面说没做"（卡片的 Phase 1 说明、流畅度的"生成期间暂停"）
4. **叙述项目约束要回到文档原文**：我一度把"无 INTERNET 权限"讲成项目原则，实际那是鸿蒙端免备案的手段，Android 从不需要
5. **给子智能体的边界要说"不许做什么"**：只讲要做什么，会有人去 `git add -A`、去 `pm clear` 真机
