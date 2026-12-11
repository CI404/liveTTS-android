# PARAMS_INHERIT —— 必须继承的参数与结论

> 用途：Android 侧**不要重新调参**。这张表里的每个值都是鸿蒙版实测出来的，
> 改动前先读「为什么」和「别乱改」两列。
>
> 来源分两类，**列里明确标注**：
> - `代码`：直接可查的常量/赋值，给 `文件:行号`；
> - `实测`：只在 `<assets-dir>\KNOWLEDGE.md` 里有记录，给 `KNOWLEDGE.md:行号`。
>
> 行号口径：2026-12-11 工作副本（`napi_init.cpp` 1148 行、`VitsEngine.ets` 697 行、
> `Index.ets` 2383 行、`PersonaEngine.ets` 651 行、`TtsText.ets` 129 行）。

---

## 1. llama.cpp —— 模型加载参数

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| 默认模型 | `qwen3.5-4b-ud-q3kxl.gguf`（**2,436,420,768 B**） | 用户已验收：prefill 2.87~3.33 s、decode 244~294 ms/tok、总生成 7.1~12.2 s、中文溢出 0 次 | 不要退回 2B（中文溢出 5~6 次/20）、1.7B（格式最差）、Gemma4-e2b（慢）；IQ 量化在 ARM 上比 Q4_K_M **慢 87%**；Q4_0 无收益 | `实测` `KNOWLEDGE.md:40,42`、`KNOWLEDGE.md:16` |
| `n_gpu_layers` | `0`（CPU only） | 端侧无可用 GPU 后端 | — | `代码` `napi_init.cpp:153` |
| `use_extra_bufts`（repack） | **按文件大小自动：`< 1.7 GB` 开、`>= 1.7 GB` 关** | repack 会把 Q4_K/Q6_K 权重重排成一份**额外副本**（≈0.997 × GGUF 字节数，`malloc` 真分配）。**只有 Q4_K/Q6_K 受益**，Q3_K 零收益还白占 ~1.4 GB | 默认模型是 Q3_K → **必须 off**。误开实测：VmRSS 3.10 → 4.57 GB、RssAnon 521 MB → 2.01 GB，prefill/decode 基本不变 | `代码` `napi_init.cpp:180-202`；`实测` `KNOWLEDGE.md:95,384-387` |
| repack 阈值 `kRepackMaxBytes` | `1700L * 1024 * 1024`（1.7 GB） | 4B Q4_K_M 2.38 GB 时开 repack → native heap 2.80 GB / VmHWM 5.56 GB 崩；关 → 0.45 GB / 3.16 GB 稳定 5/5 | 不要为了「加速」调高阈值 | `代码` `napi_init.cpp:180`；`实测` `napi_init.cpp:168-170` |
| 用户覆盖文件 | **`<模型文件路径>.repack.txt`**（内容含 `off` / `on`） | 让用户按内存预算二选一 | **注意**：`napi_init.cpp:184` 的注释写的是 `<filesDir>/repack.txt`，**代码实际用 `w->path + ".repack.txt"`**（`:191`）。以代码为准（`KNOWLEDGE.md:409` 也这么纠正过） | `代码` `napi_init.cpp:183-201` |
| `n_threads` / `n_threads_batch` | **4**（boot 时 seed 到 `filesDir/llm_threads.txt`） | LLM decode 与 VITS predict 抢同一批大核。纯 LLM 时 8 线程最优（9 核取 8），但 `threads=auto` 会把 9 核全拿走 → AppFreeze 诱因之一 | 不要用 auto。文件缺失才回落 auto（C++ 侧 `clamp(hw-1, 2, 8)`） | `代码` `Index.ets:1559-1569`（seed 4）、`PersonaEngine.ets:200-218`（读文件）、`napi_init.cpp:229-236`（auto 逻辑）；`实测` `KNOWLEDGE.md:444-447` |
| `kDefaultThreads` | `4` | 未传参时的兜底 | — | `代码` `napi_init.cpp:94` |
| MTP draft 模型 | **不启用**（路径传空串） | 有 MTP 时**禁用 warm 快照**（恢复行为未验证） | 当前不用；另外 MTP 的 `llama_model_params` 仍用默认 `use_extra_bufts=true`，一旦启用会多复制一份权重 | `代码` `napi_init.cpp:299-329`、`:821-824`、`:513-515`；`实测` `KNOWLEDGE.md:414,437` |

---

## 2. llama.cpp —— context 参数

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| `n_ctx` | **2048** | KV 153 MiB（36 层 Q8_0）。降到 512 只省约 115 MiB（相对 2.4 GB 是小头） | 不要靠降它省内存 —— 死因不是 OOM。另外 `GenExecute` 的循环条件是 `n_pos + n_tokens < 2048`（`:660`），改 n_ctx **必须同步改这个魔数** | `代码` `napi_init.cpp:239`、`:660`；`实测` `KNOWLEDGE.md:453` |
| `n_batch` | **128** | 直接决定 compute buffer 大小。512 时 native heap 飙到 2.80 GB | **别指望它省内存**（`KNOWLEDGE.md:454` 明确「与 native heap 大头无关」）；也别调回 512 | `代码` `napi_init.cpp:245`、`:280`、`:312`；warmup 里同一常量 `:847` |
| `n_ubatch` | **256** | 关掉 repack 后 prefill 慢 4 倍，ubatch 是提供 prefill 并行度的唯一手段；内存代价仅 10~15 MB | 实测**没补回** prefill（2674 vs 2600 ms），但也没害处，保留 | `代码` `napi_init.cpp:250`；`实测` `KNOWLEDGE.md:455` |
| `n_outputs_max` | **1** | 只需最后一个位置的 logits；默认按 `n_batch` 分配 logits buffer 74 MiB | 实测**没省到**（470 vs 469 MB），但保留无害 | `代码` `napi_init.cpp:254`；`实测` `KNOWLEDGE.md:456` |
| `flash_attn_type` | `LLAMA_FLASH_ATTN_TYPE_ENABLED` | 省掉 attention 的中间矩阵物化 | 关掉反而更慢更费 | `代码` `napi_init.cpp:265`；`实测` `KNOWLEDGE.md:457` |
| `type_k` / `type_v` | **`GGML_TYPE_Q8_0`**（失败自动退 F16，再退全默认） | KV 读写量减半。三级兜底：Q8_0 → F16 → `llama_context_default_params()` | 别删兜底链：Q8 KV 在某些后端不被支持，删了就启动失败 | `代码` `napi_init.cpp:266-286`；`实测` `KNOWLEDGE.md:458` |

---

## 3. llama.cpp —— 采样参数（**C++ 侧固定，不在 Kotlin 侧**）

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| repeat penalty | `last_n=96`, `repeat=1.3` | 小模型不给惩罚就会自我重复 | 旧文档写 1.1 是错的 | `代码` `napi_init.cpp:337`；`实测` `KNOWLEDGE.md:460` |
| `top_k` | **40** | — | — | `代码` `napi_init.cpp:338` |
| `top_p` | **0.9** | — | — | `代码` `napi_init.cpp:339` |
| `temp` | **0.75** | — | 旧文档写 0.8 是错的；小模型对温度极敏感 | `代码` `napi_init.cpp:340`；`实测` `KNOWLEDGE.md:460` |
| dist / seed | `llama_sampler_init_dist(LLAMA_DEFAULT_SEED)` | 默认随机 | 要复现某句输出需要自己传 seed（当前实现没有暴露） | `代码` `napi_init.cpp:341` |
| 采样器重置 | 每轮 `llama_sampler_reset(c->smpl)` | 从同一快照出发，重复惩罚的 token 历史必须清掉，否则上一轮的话会影响本轮 | 删掉会让「多轮之后语气漂移」 | `代码` `napi_init.cpp:521-523` |

---

## 4. warm 快照（Qwen3.5 是 hybrid，这是**唯一**的复用方式）

| 项 | 值 / 行为 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| 快照 API | `llama_state_get_data` / `llama_state_set_data`（整块 state） | Qwen3.5 = 18 层 DeltaNet + 6 层 full attention；`seq_rm` 删递归状态必然失败 → attention KV 也没删 → 位置校验报错 | **不要**改用 `llama_memory_seq_rm` 做前缀复用（M-RoPE 模型每轮只能清空） | `代码` `napi_init.cpp:504-525`、`:590-624`；`实测` `KNOWLEDGE.md:416-432` |
| 快照前缀 | `system + fewshot_user + fewshot_assistant + '<|im_start|>user\n'` | 每轮完全相同的部分才能进快照；停在「下一个 user 开头」以便每轮只算增量 | 前缀必须与 `buildPrompt` **逐字节一致**，否则 `warm-mismatch` 全量 prefill | `代码` `PersonaEngine.ets:51-58`、`napi_init.cpp:574-589` |
| 快照恢复失败时 | `llama_memory_clear(mem, true)` + `forkInfo=" warm-mismatch"` | 半写入的 state 不可信，必须清干净走全量 | 不要「失败就继续用旧 KV」 | `代码` `napi_init.cpp:584-589` |
| 换 persona | `clearWarmState(ctxId)` + 标 `warmDirty` → 下一轮重建 | 只改文本不清 KV 会命中旧人格的缓存（实测仍叫「指挥官」） | 这是 2026-11-28 五个 bug 之一，别省 | `代码` `PersonaEngine.ets:170-184`、`:357-364`；`napi_init.cpp:962-986` |
| 快照大小（参考） | Qwen3.5-2B 19.73 MB / **Qwen3.5-4B 54,417,538 B ≈ 54.4 MB** / Qwen3-4B 9.3 MB | 按「层数 × delta 状态」估，不能按 KV 大小估 | 内存预算按 54 MB 算 | `实测` `KNOWLEDGE.md:438` |
| warmup 前缀分块 | `kBatch = 128`（与 `cp.n_batch` 一致） | 默认 512 会让 compute buffer 大 4 倍 | 改 n_batch 必须同步改它 | `代码` `napi_init.cpp:847` |
| warmup 统计串 | `tokens=<n> stateBytes=<m> prefillMs=<t> rss=<x>MB preRss=<y>MB` | 排查用 | 格式被 `PersonaEngine.load()` 用 `indexOf('tokens=') >= 0` 判断成败（`PersonaEngine.ets:240`），**别改前缀** | `代码` `napi_init.cpp:885-889` |

---

## 5. 生成长度、流式与早停

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| `MAX_TOKENS`（ArkTS 传入） | **30** | decode 是主耗时：4B 关 repack 下 30 token 要 5.4~7.8 s（180~257 ms/tok）。30 是「够一句半」的下限 | **不要用降 MAX_TOKENS 掩盖卡顿**（卡顿是别的原因） | `代码` `PersonaEngine.ets:151`；`实测` `KNOWLEDGE.md:745-748` |
| `kDefaultMaxTokens` | 128 | 未传参时 | — | `代码` `napi_init.cpp:93` |
| 长度钳制 | 入参 `<=0` 或 `>128` → **回落 64** | 防 JS 侧漏传导致失控（实测曾冲到 168 token，多出来的全是废话） | 保留这道闸 | `代码` `napi_init.cpp:775-779` |
| 译文调用长度 | **40** | 独立一次简单调用 | — | `代码` `PersonaEngine.ets:497` |
| 流式轮询间隔 | 首句敏感期（`emittedJa==0 && elapsed<1500ms`）**25 ms**，之后 **60 ms** | 真机 decode 一个 token 要 91~159 ms；60 ms 粒度等于首字白等 0~60 ms | 不要简化成固定 60 ms（首字延迟会变差），也不要用固定 25 ms（白烧 CPU） | `代码` `PersonaEngine.ets:410-422`；`实测` `KNOWLEDGE.md:465` |
| `getPartial` 编码 | `"1|" + text`（还在生成）/ `"0|" + text`（已结束） | 反直觉（0=done）但下游全依赖 | 移植时不要"修正"成 1=done | `代码` `napi_init.cpp:1082-1096`、`PersonaEngine.ets:383` |
| 早停 `ShouldStopBilingual` | `|||` 出现在**非 0 位置** 且其后已出现句末标点（`。！？!?`） | 判据刻意与 `parseReply` 对齐，丢掉的字节正好是解析器不要的 → **输出零变化** | 别改成「只看长度」或「看 think 块」 | `代码` `napi_init.cpp:459-478`、`:496-502`、`:704-709` |
| 单句切句上限 | **30 字**（正则 `^[^。！？!?]{1,30}[。！？!?]?`） | 单句越长声码器 predict 越久，被判定假死风险越高；30 字能把单次 predict 最坏耗时砍一半以上（m2w 与音节数近似正比） | 从 60 降到 30 是**修过崩溃的参数**，别改回去 | `代码` `PersonaEngine.ets:624-630`；`实测` `KNOWLEDGE.md:717`、`:88` |

---

## 6. TTS（VITS）

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| 模型输出采样率 | **22050 Hz** | `meta.json.sample_rate` 恒定 22050（两张真卡实测）；`VitsEngine` 缺省也是 22050 | 「21880」是笔误，别再引用 | `代码` `VitsEngine.ets:38`、`:422`、`:569`；`实测` `KNOWLEDGE.md:497` |
| 播放采样率 | **48000 Hz（重采样）** | 避免设备不支持 22050 时变速变调。实现是线性插值 | **注意：`ARCH.md` ADR-006 写「PCM 22050 Hz 单声道 AudioTrack」，与代码不符**（代码在播放前重采样到 48 k，见 §10-#2）。Android 上两种都行，但**必须只选一种**并写清 | `代码` `VitsEngine.ets:626-629` |
| 声道 / 位深 | 单声道 / S16LE | — | — | `代码` `VitsEngine.ets:641-647` |
| t2d 精度 | **fp32**（`'preferred_fp32'`） | 只占合成耗时 2~5%（47~67 ms），不值得为它冒「时长预测抖动→语调变味」的风险 | — | `代码` `VitsEngine.ets:103`；`实测` `KNOWLEDGE.md:503` |
| m2w 精度 | **fp16**（`'preferred_fp16'`） | m2w 占合成耗时 95%+，是**算力瓶颈**且近线性扩展；fp16 拿到 armv8.2+ 的 2× 峰值，权重读取减半（92.7 MB 模型）。实测 m2w 1186~2978 ms → **341~449 ms** | 官方 ArkTS API 里**只有 `'preferred_fp16'` 真的开半精度**，其余字符串等价 `enforce_fp32` | `代码` `VitsEngine.ets:104`；`实测` `KNOWLEDGE.md:502-505`、`:88` |
| TTS 线程数 | **4**（t2d 与 m2w 各自一个 context） | 与 LLM 的 4 线程共存不抢死核 | 真机 2/4/6/8 的 A/B **还没做**（`KNOWLEDGE.md:512`）；`M2W_THREAD_OVERRIDE=0` 是留给这项测试的口子 | `代码` `VitsEngine.ets:118`、`:321-324`；`实测` `KNOWLEDGE.md:510-512` |
| 合成串行化 | **Promise 链排队（排队不丢弃）** | MindSpore context 非线程安全；流式一次触发 3~4 个 `onSentence`，并发合成**直接崩 App** | Android 上 ONNX Runtime 的 `OrtSession.Run` 是线程安全的，但 **AudioTrack 仍是单 sink**，仍要串行播放 | `代码` `Index.ets:530-546`；`实测` `KNOWLEDGE.md:514-529` |
| 单句合成超时 | **8000 ms**（`Promise.race`） | 异常音素序列（中文泄漏进 G2P）会让推理卡死；主动放弃，别堵死整条链 | 这是「中文/怪句子」的唯一防线（`isJaSafe` 已下架） | `代码` `Index.ets:569-580`；`实测` `KNOWLEDGE.md:704` |
| 分段上限 | `MAX_CHARS = 40`，硬切 `80` | ≤40 整段合成让模型自己处理停顿最自然；只有明显超长才切 | 与「切句 30」不是同一件事（`PARAMS` §5） | `代码` `TtsText.ets:17,59` |
| 段间静音 | `GAP_MS = 450` | 接近模型自己在句号处的停顿（约 0.5 s） | 小了听起来「赶」 | `代码` `TtsText.ets:19` |
| 峰值归一化 | `target = 0.95` | 避免削波爆音 | 不要按段归一，要**整段拼完再归一**（`Index.ets:594` 在 concat 之后） | `代码` `TtsText.ets:111-128`、`Index.ets:591-594` |
| 首尾静音 | **不裁剪** | 裁了会把模型自然的停顿一起去掉 | — | `代码` `TtsText.ets:13` |
| 时长兜底 | `yLen < 16` → 启发式时长 | 模型给出的时长明显异常时兜底，杜绝 `yLen=0` | 每个 token 至少 1 帧（`Math.max(1, …)`）也不能去 | `代码` `VitsEngine.ets:483-506`、`:381-401` |
| 噪声 / 时长缩放 | `noiseScale = 0.667`、`lengthScale = 1.0` | 与训练/上游默认一致 | 别拿它调「语速」——会变音色 | `代码` `VitsEngine.ets:407-409`、`Index.ets:574` |
| 播放结束等待 | `播放时长 + 250 ms` | `write()` 只把数据塞进缓冲，不代表播完；提前返回 → busy 提前释放 → 两段音频在同一 renderer 排队，听感「上一句没说完被打断」 | Android `AudioTrack` 用 `setNotificationMarkerPosition` 或 `estimate` 时长同理，**不要只等 write 返回** | `代码` `VitsEngine.ets:674-679`；`实测` `VitsEngine.ets:76`（renderer 复用） |

---

## 7. 交互参数

| 参数 | 值 | 为什么 | 别乱改 | 来源 |
|---|---|---|---|---|
| 长按进 LLM / 轻点念台词 | `LONG_PRESS_MS = 450` | 轻点是最容易误触的手势，而 LLM 一条要 3~5 s —— 误触的代价应该只是一句台词 | 改小会误触进 LLM，改大会像「点了没反应」 | `代码` `rawfile/web/app.js:362`；`实测` `Index.ets:496-500` |
| 拖动判定阈值 | **10 px** | 从 6 px 提上来的，注释：「手指微抖不该被当成『点了』」 | — | `代码` `rawfile/web/app.js:421` |
| 捏合缩放范围 | `0.4 ~ 4.0` | — | — | `代码` `rawfile/web/app.js:27-28` |
| 头/身分区阈值 | `localY < ch * 0.40` | 决定走 `TapHead` 还是 `TapBody`，以及台词库的 key 组 | 改了台词库 pick 会不匹配观感 | `代码` `rawfile/web/app.js:205` |
| 气泡停留 | `4200 ms` | — | — | `代码` `rawfile/web/app.js:105` |
| 表情衰减 | `180 帧`（≈3 s） | 避免一直僵着 | — | `代码` `rawfile/web/app.js:662` |
| 重复输入抑制 | 同一句 **3000 ms** 内忽略 | 防误点 / 语音识别重复 | — | `代码` `Index.ets:256-262` |
| 长按生成超时 | **18000 ms**（`Promise.race` + `requestStop`） | 实测降频时单次生成能拖到 35 s，与其干等不如降级到台词库 | 超时后必须 `requestStop()`，否则下一轮 `busy` 卡死 | `代码` `Index.ets:438-446` |
| 口型推送间隔 | **40 ms**，幅度 `env[i] * 0.85` | — | 无背压是已知隐患（`KNOWLEDGE.md:654`）；Android 建议改 Web 侧自驱 | `代码` `Index.ets:629-638` |
| 口型包络 | 每 **20 ms** 一帧 RMS，再按峰值归一 | 与 40 ms 推送配成 2:1 采样 | 包络 hop 与推送间隔都别单改一个 | `代码` `Index.ets:656-678` |
| 布局兜底轮询 | `setInterval(layout, 1500)` | ArkWeb 里 resize 偶发不触发 | Android WebView 同样建议保留 | `代码` `rawfile/web/app.js:579` |

---

## 8. 内存基线（用于判定「有没有退化」）

| 指标 | 值 | 条件 | 来源 |
|---|---|---|---|
| **VmRSS 稳态** | **3.10 ~ 3.25 GB** | Qwen3.5-4B UD-Q3_K_XL + **repack off** | `实测` `KNOWLEDGE.md:16`、`KNOWLEDGE.md:385` |
| VmRSS（repack on，仅作对照） | 4.58 ~ 4.68 GB | 同样模型误开 repack | `实测` `KNOWLEDGE.md:384` |
| native heap | 0.59 GB（off）/ 1.96 GB（on） | 同上 | `实测` `KNOWLEDGE.md:384` |
| VmHWM | ~3.16 GB（Q4_K_M 关 repack） | 4B Q4_K_M | `实测` `napi_init.cpp:169` |
| 模型文件本身 | 2,436,420,768 B（2.32 GiB） | 默认模型 | `实测` `KNOWLEDGE.md:40` |
| KV cache | 153 MiB（36 层 × 2048，Q8_0） | 默认模型 | `实测` `KNOWLEDGE.md:453` |
| warm 快照 | 54.4 MB（4B）/ 19.7 MB（2B） | hybrid 递归状态占绝大部分 | `实测` `KNOWLEDGE.md:438` |
| VITS | ~114.4 MB | t2d 26 MB + m2w 88 MB + 运行时 | `实测` `KNOWLEDGE.md:394` |
| Live2D（GL） | ~0.28 GB | pixi + 4096 贴图 | `实测` `KNOWLEDGE.md:159` |
| 崩溃判据 | **`ThreadBlock6S` = 主线程阻塞 6 s，不是 OOM** | 崩溃瞬间 RSS 3.89 GB、MemAvailable 约 3.1 GB | `实测` `KNOWLEDGE.md:85,566` |

**Android 侧怎么用这张表**：新平台的绝对数值会不同（RAM 更大、LLM 后端相同但分配器不同），
但**三个相对关系必须成立**：
1. `VmRSS - 模型文件大小` 应在 0.7~0.9 GB 量级（KV + compute + VITS + GL + 快照）；
2. 开 repack 会让 RSS 多出 ≈1.0 × 模型大小 → 看到这个增量就说明 repack 被打开了；
3. 内存吃紧时**先怀疑 repack / 双 context**，不要先去调 `n_ctx`/`n_batch`
   （`KNOWLEDGE.md:118` 把这条列为「下一个人最可能重复做的事」第 3 名）。

---

## 9. 「必须原样照抄」vs「可以按 Android 惯用法重写」

### 9.1 必须原样照抄（改了就退化或崩）

1. `n_threads = 4`（并保留 `llm_threads.txt` 覆盖机制）。
2. `use_extra_bufts = false`（Q3_K 模型；阈值 1.7 GB 逻辑可保留）。
3. `n_ctx = 2048` / `n_batch = 128` / `n_ubatch = 256` / `n_outputs_max = 1`；
   **且 `n_ctx` 与 decode 循环里的 `< 2048` 魔数必须同步**。
4. `flash_attn = ENABLED` + `type_k/type_v = Q8_0` **以及三级兜底链**。
5. 采样链：`penalties(last_n=96, 1.3) → top_k 40 → top_p 0.9 → temp 0.75`；
   每轮 `sampler_reset`。
6. warm 快照：`state_get_data/set_data` 整块存取 + 前缀 token 逐一比对 + mismatch 时
   `memory_clear` 兜底；换 persona 必须 `clearWarmState` + `warmDirty`。
7. `MAX_TOKENS = 30`、切句 30、`GAP_MS = 450`、`MAX_CHARS = 40`、`normalizePeak 0.95`。
8. 22050 Hz 输出；m2w 走 fp16、t2d 走 fp32（Android 对应 ONNX Runtime 的
   `provider`/精度选择，语义等价即可）。
9. 全部 prompt 文本、正则、意图模板（见 `PERSONA_PORT.md` §12.1）。
10. 语音渲染器**单实例 + 串行播放 + 等播完再释放 busy**；播放前重采样到设备支持的采样率。
11. 三个超时：单句 synth **8 s**、长按生成 **18 s**、重复输入抑制 **3 s**。
12. 台词/情绪驱动参数名：`ParamMouthOpenY` + `MOODS` 里的 8 个参数 ID。

### 9.2 可以按 Android 惯用法重写

| 项 | 建议 |
|---|---|
| 线程覆盖的载体 | `llm_threads.txt` 文件 → `SharedPreferences`（但**值仍是 4**） |
| Promise 链 | 协程 `Mutex` / `Channel` + 单消费者 |
| `Promise.race([task, sleep])` | `withTimeoutOrNull` / `select` |
| 轮询 `getPartial` | 可改 `Flow` 的 `polling`，但保留 25/60 ms 自适应粒度 |
| AudioTrack 等待 | `setNotificationMarkerPosition` + `AudioTrack.OnPlaybackPositionUpdateListener`（比 sleep 精确），但**语义必须是「等真的播完」** |
| WebView 口型推送 | 一次性推包络数组 + Web 侧 `requestAnimationFrame` 自驱（去掉 25 Hz 桥调用） |
| 日志/diag | 格式可换，但 `promptTokens / reused / genTokens / prefill / decode / forkInfo / early` 这几个字段**必须保留**，否则无法与基线对账 |
| 内存探针 | `/proc/self/status` 的 `VmRSS` 解析可直接照搬；`Debug.MemoryInfo` 口径不同，别拿来比数值 |

### 9.3 明确不要做的

1. 不要「顺手」把 `temp` 调到 0.8 或 `repeat` 调到 1.1（旧文档的错值）。
2. 不要为省内存调 `n_ctx`/`n_batch`（基线里的问题是主线程阻塞，不是内存）。
3. 不要给 Q3_K 模型开 repack「试试会不会变快」。
4. 不要因为「声音有点慢」就降 MAX_TOKENS。
5. 不要把「切句 30」和「TTS 分段 40」混成一个参数。

---

## 10. 文档与代码不一致（参数相关，全部以代码为准）

| # | 文档说 | 代码是 | 影响 |
|---|---|---|---|
| 1 | `napi_init.cpp:184` 注释：用户覆盖文件是 `<filesDir>/repack.txt` | **`<模型文件路径>.repack.txt`**（`:191`，即 `xxx.gguf.repack.txt`） | 按注释去写 `filesDir/repack.txt` 会「开关不生效」，而代码不报错 |
| 2 | `ARCH.md` ADR-006：「PCM **22050 Hz** 单声道，`AudioTrack` 流式写入」 | 合成是 22050，但**播放前重采样到 48000**（`VitsEngine.ets:626-629`） | 按 22050 直接写 AudioTrack 也能出声，但会与「避免设备不支持 22050 时变速变调」这个已修过的问题重新撞上 |
| 3 | `napi_init.cpp:484-485` 注释：`firstSentence`「最多 **60** 字」 | **30** 字（`PersonaEngine.ets:630`） | 按注释实现会翻倍单句合成耗时 |
| 4 | `PLAN.md` §1 表格：「切句长度 30 字（60 字会触发主线程长阻塞）」—— 正确；但同表未提 `TtsText.MAX_CHARS=40` | 两个不同常量并存（LLM 切句 30 / TTS 分段 40） | 只看 Plan 会以为「整条链路只有一个 30」 |
| 5 | `PLAN.md` §1：「内存 VmRSS 3.10~3.25 GB（repack 关）」 | 一致 | 无 |
| 6 | `ASSET_MAP.md` §2.1 把 `hk416.encp.onnx` / `hk416.dp.onnx` 标成「可选：缺省则走另一路径 / 缺省用启发式」 | 代码里**不存在「缺省走另一路径」**：`VitsEngine` 的两段式只认 `text2dur` + `mel2wav`（`meta.json` 的 `model_text2dur/model_mel2wav`）；`encp`/`dp` 属于**另一套三段管线**（`vits/ms/`、`vits/onnx/hk416/`），不是「可选件」 | 把 `encp/dp` 当可选件会导致 TTS 管线接错（详见 `LCARD_SPEC.md` §8） |
| 7 | `KNOWLEDGE.md:497`：「任务书里写的 21880 是笔误」 | 一致（22050） | 无 |

---

## 11. 一页速查（打印版）

```
LLM  模型 qwen3.5-4b-ud-q3kxl.gguf 2,436,420,768 B
     n_threads=4   use_extra_bufts=false   n_ctx=2048
     n_batch=128   n_ubatch=256   n_outputs_max=1
     flash_attn=ON  type_k/type_v=Q8_0 (→F16→默认)
     temp=0.75  top_k=40  top_p=0.9  repeat=1.3(last_n=96)
     warm 快照 54.4 MB；换 persona 必须 clearWarmState
     MAX_TOKENS=30   切句≤30 字   早停=|||后见句末标点
TTS  22050 Hz 输出 → 播放前重采样 48 kHz   单声道 S16LE
     m2w=fp16  t2d=fp32   线程 4   串行播放，等播完再释放
     分段 ≤40 字，硬切 80，段间静音 450 ms，整段峰值归一 0.95
     单句 synth 超时 8 s
交互 轻点=台词库  长按 450 ms=LLM（18 s 超时）  拖动阈值 10 px
     口型 ParamMouthOpenY，包络 20 ms RMS ×0.85，每 40 ms 推
内存 稳态 VmRSS 3.10~3.25 GB（repack off，4B Q3_K）
     开 repack 会 +≈1.0×模型大小；崩溃判据是主线程阻塞 6 s，不是 OOM
```
