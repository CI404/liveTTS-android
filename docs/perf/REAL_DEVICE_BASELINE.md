# 真机基线（2026-12-12 首次真机实测）

> 设备：**小米 15（24129PN74G）** / HyperOS V816 / Android 16 (SDK 36) / arm64-v8a
> CPU：Snapdragon 8 Elite（2 大核 + 6 性能核）/ RAM：11.4 GB
> 模型：`qwen3.5-4b-ud-q3kxl.gguf`（2,436,420,768 B / 2324 MB / Q3_K_XL）
> 参数：`n_ctx=2048 n_batch=128 n_ubatch=256 n_outputs_max=1 kv=Q8_0 repack=off`

## 1. LLM（4B）与鸿蒙版对照

| 指标 | **Android 真机 4 线程** | Android 8 线程 | **鸿蒙（Kirin 9030 Pro）** | 结论 |
|---|---|---|---|---|
| 模型加载 | **1.6 s** | — | — | 冷加载很快 |
| prefill | **7358 / 8576 / 9395 ms** | **17607 ms** | 2870 ~ 3330 ms | Android **慢 2.5 倍** |
| decode | **111 ~ 130 ms/token** | 158 ms/token | 244 ~ 294 ms/token | Android **快 2.2 倍** |
| 首字延迟 | 7359 ~ 9398 ms | 17610 ms | 同 prefill | 待优化 |
| RSS（生成后）| **2545 ~ 2589 MB** | 2589 MB | 3100 ~ 3250 MB | Android 更低 |

### 1.1 prefill 慢的原因（已定位，不是移植缺陷）

把数字换算成**单 token** 就清楚了：

```
Android : 7454 ms / 93 token  ≈ 80 ms/token   （每轮全量 prefill）
鸿蒙    : 3000 ms / 30 token  ≈ 100 ms/token  （有 warm 快照，只 prefill 新增）
```

**鸿蒙版的 prefill 其实更慢**（100 vs 80 ms/token）。鸿蒙看起来快，是因为它有
**warm KV 快照**（`llama_state_get_data/set_data`）：系统提示部分的 prefill 结果被缓存，
每轮只 prefill 用户新增的那几十个 token。

Android 版 A8 明确没有移植这一层（它的注释写着：Qwen3.5 是混合 M-RoPE，
recurrent state 不能截断，所以先做「每轮全量 prefill」的保守版本）。

**所以下一步最大的性能收益 = 补上 warm 快照**，预期 prefill 从 7.4 s 降到 1.5~2 s。

### 1.2 8 线程为什么更差（负结果，别再试）

```
4 线程: prefill 7454 ms  decode 111 ms/tok
8 线程: prefill 17607 ms decode 158 ms/tok    ← 慢 2.4 倍
```

原因是 ggml 的线程池是**忙等自旋**，8 个自旋线程在「2 大核 + 6 性能核」上互相抢核，
加上海思/HyperOS 的调度与 `HyperSentinel` 内存监控介入，整体劣化。
**鸿蒙版定 4 线程是对的，不要调高。**

### 1.3 一个要留意的系统行为

```
HyperSentinel: ->pid:18433, processName:"com.livetts.android",
               Rss Memory Size Change 1974168kb -> 1769908kb
```

小米的系统服务在运行中回收了约 200 MB 页（mmap 的模型权重被回收）。
后续如果观察到「越跑越慢」，优先怀疑缺页重读而不是 CPU 降频。

## 2. TTS（ONNX VITS，两段式）

| 指标 | **Android 真机 arm64** | 模拟器 x86_64 | 说明 |
|---|---|---|---|
| session 创建 | 238 ms + 110 ms | 595 ms 合计 | 真机更快 |
| mel2wav | **986 ms**（2.46 s 音频）| 410 ms | 真机慢 2.4 倍（模拟器吃宿主 CPU）|
| **RTF** | **0.40** | 0.17 | 真机 RTF 0.40，**优于 A2 预测的 0.7~0.9** |
| 输出 | 22050 Hz / 1ch / 16bit | 同 | — |
| 音频数值 | peak 0.863251 / RMS 0.182818 | 同 | **逐位相同**，跨架构数值稳定 |

## 3. 数据来源与复现

- 拉取方式：`adb -s <device-serial> exec-out run-as com.livetts.android cat files/tts-say.wav > x.wav`
  （PowerShell 的 `>` 会写成 UTF-16 破坏 WAV，必须用 `cmd /c` 做二进制重定向）
- 数值校验：`docs/tts/evidence/verify_wav.py`
- 输入文字要在 App 里注入时，**必须先禁用输入法**（`ime disable <id>`），
  否则 `adb shell input text` 会被输入法吞掉，输入框始终为空
- 截图：`docs/ui/shots/x15-real-home.png`、`x15-real-4b-chat.png`

## 4. 待办（按收益排序）

1. **warm KV 快照** → prefill 7.4 s → 目标 1.5~2 s（最大收益）
2. 系统提示词瘦身（93 token 里有 fewshot，可评估压缩）
3. Live2D WebView + 口型（含 `app.js` ticker bug 修复）
4. 端到端串联：出词 → 首句 → TTS → 口型
