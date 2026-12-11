# LCARD_SPEC —— 角色卡协议（Android 版规格）

> 权威来源：**代码**（`<assets-dir>\entry\src\main\ets\services\CardManager.ets`，2120 行）
> 与**真实卡包**（`_cards\hk416_full.lcard`、`_cards\xya_v2.lcard` 的 zip 条目实测）。
> `<assets-dir>\docs\LCARD_FORMAT.md`（474 行）只作参考：**凡与代码不一致处，本文以代码为准并在 §10 列出差别**。
>
> 行号口径：`CardManager.ets` 行号按 2026-12-11 工作副本（2120 行，LF 换行）实测。
> 本文只写「照着就能实现」的规格，不含 Android 实现代码（除签名示例）。

---

## 0. 一句话

`.lcard` = **标准 zip + 根目录 `manifest.json`**。解压 → 校验 manifest → 翻译成运行时
`card.json` → 落到 `filesDir/cards/<manifest.id>/` → 由 `active.txt` 决定重启后加载哪张。
卡内语音是 MindSpore `.ms`，Android 必须按 §8 的替换规则改读 `.onnx`。

**参数化声明**：目录名、`live2d` 入口、`voice.dir`、`persona`、`lines` 全部来自 manifest，
代码里**没有写死任何角色名**。将来换角色只需换一张卡包，不用改代码
（IP 合规问题用户已明确「以后再说」，本文不设计换原创角色的迁移路径）。

---

## 1. 客户端能力边界（先看这张表，决定你能不能装一张卡）

| 常量 | 值 | 位置 | 含义 |
|---|---|---|---|
| `SUPPORTED_FORMAT_VERSION` | `2` | `CardManager.ets:1097` | `version > 2` 直接拒绝；`version <= 2` 放行 |
| `KNOWN_AVATAR_TYPES` | `['live2d','vrm','gltf','spine']` | `CardManager.ets:1100` | 认识但可能没实现 |
| `SUPPORTED_AVATAR_TYPES` | `['live2d']` | `CardManager.ets:1102` | **真正实现的只有 live2d** |

- 白名单内但未实现：报「暂不支持该外观类型：vrm（当前只支持 live2d）」（`:1597`）
- 白名单外：报「未知的外观类型：xxx（当前只支持 live2d，预留 …）」（`:1599`）
- 两者**都是明确拒绝**，不尝试硬加载（避免 3D 卡当 2D 卡加载成黑屏）。

---

## 2. 版本矩阵：v1 与 v2 的唯一差别在「内容块的键名」

| 项 | v1 | v2 | 代码归一化位置 |
|---|---|---|---|
| 外观块 | `contents.live2d { entry, viewHint? }` | `contents.avatar { type?, entry, viewHint? }` | `resolveAvatar()` `:1497-1520` |
| 语音块 | `contents.vits { dir, sampleRate? }` | `contents.voice { dir, sampleRate? }` | `resolveVoice()` `:1523-1540` |
| 人格 / 台词库 | `persona` / `lines` | 同 | `:1633-1644` |
| 语音是否必需 | **必需**（归一化后校验同一套） | **必需** | `:1615-1618` |

**关键行为**：`avatar` **优先**；只有 `avatar` 不存在时才回落 `live2d`（`:1501` / `:1510`）。
`present` 语义不同，这是最容易实现错的地方：

- v2 的 `avatar`：**块存在就算 present**（`out.present = true`，`:1503`），
  哪怕 `entry` 为空 —— 因为要在校验里明确报「外观块缺少 entry」（`:1603`）。
- v1 的 `live2d`：**`entry` 非空才算 present**（`:1513`），
  这是刻意保留的老宽松行为，老卡不会因为升级后校验变严而装不上。

`types` 缺省值：`avatar.type` 缺省/空串 → `'live2d'`（`:1505`）；
`viewHint` 只认 `bust` / `full` / `auto`，其它（含拼错、`undefined`）一律 `'auto'`（`:1475-1480`）。

---

## 3. `manifest.json` 逐字段

代码里的类型定义：`LcardManifest`（`:87-97`）、`LcardContents`（`:41-52`）、
`LcardAvatarEntry`（`:60-67`）、`LcardVoiceEntry`（`:70-73`）、
`LcardLive2dEntry`（`:76-79`）、`LcardVitsEntry`（`:82-85`）。

| 字段 | 类型 | 必填 | 代码行为 | 行号 |
|---|---|---|---|---|
| `format` | string | **是** | 必须严格等于 `"lcard"`，否则「不是角色卡（format=…，应为 lcard）」 | `:1563-1565` |
| `version` | number | **是** | `undefined` 或 `< 1` → 报错；`> 2` → 报「这张卡需要更新的 App」 | `:1566-1572` |
| `id` | string | **是** | 空 → 报错；不匹配 `^[a-z0-9_-]{1,32}$` → 报错 | `:1573-1578` |
| `name` | string | **是** | 空 → 报错；同时作为 `card.json.name` 与 UI 标题 | `:1579-1581` |
| `subtitle` | string | 否 | 原样落 `card.json.subtitle`，缺省 `''` | `:1674` |
| `author` | string | 否 | 原样落 `card.json.author`，缺省 `''` | `:1675` |
| `createdAt` | string | 否 | **代码完全不读**（只有打包脚本会写） | — |
| `minAppVersion` | number | 否 | **代码完全不读**（声明了但未实现） | — |
| `contents` | object | **是** | 缺 → 「manifest 缺少 contents」 | `:1582-1584` |
| `contents.avatar` | object | v2 用 | 见 §3.1 | `:1497-1520` |
| `contents.voice` | object | **必需** | 缺 `dir` → 「这张卡没有自带语音模型（v2 起语音是必需项）」 | `:1614-1618` |
| `contents.live2d` | object | v1 用 | `entry` 空 = 当这块不存在 | `:1510-1518` |
| `contents.vits` | object | v1 用 | 结构同 `voice` | `:1532-1538` |
| `contents.persona` | string | 否 | 非空时校验文件存在 | `:1633-1638` |
| `contents.lines` | string | 否 | 非空时校验文件存在 | `:1639-1644` |
| `checks` | object | **不存在于代码** | 文档里有、代码里没有；size/sha256 校验**未实现** | 见 §10-#3 |

### 3.1 `contents.avatar`

| 字段 | 必填 | 说明 |
|---|---|---|
| `type` | 否 | 缺省 `live2d`；必须落在 `SUPPORTED_AVATAR_TYPES` 内 |
| `entry` | **是**（`avatar` 存在时） | 相对卡根目录；必须是**文件真实存在**的路径，否则「缺少外观入口文件：…」 |
| `viewHint` | 否 | `bust` / `full` / `auto`（缺省 `auto`） |

### 3.2 `contents.voice`

`dir` 必须指向同时含 **`text2dur.ms` + `mel2wav.ms` + `meta.json`** 的目录（`:1621-1630`）。
这是**硬校验**，Android 侧若改用 `.onnx`，必须保留这三个文件名的存在性检查（或改成本节 §8 的检查），
否则现有两张真卡都会装不上（它们都带这三个文件）。

`sampleRate` 可缺省；**真实采样率以 `<voice.dir>/meta.json` 的 `sample_rate` 为准**（`VitsEngine` 读 meta，不读 manifest）。

---

## 4. 真实卡包实测（这是「协议是否成立」的唯一证据）

### 4.1 `_cards\hk416_full.lcard`（118,028,125 B，zip 条目 27 个，**v1 格式**）

```
manifest.json      671    ← version: 1
persona.txt        235
lines.json        8776
vits/lines.json   8776    ← 与根 lines.json 重复（历史遗留，代码只按 manifest 读根那份）
vits/meta.json     960
vits/mel2wav.ms  92,784,488
vits/text2dur.ms 28,114,480
vits/tts/accent_dict.json   13,713
vits/tts/kana_phoneme.json   9,371
live2d/hk416.model3.json     1,196
live2d/hk416.moc3          410,048
live2d/hk416.physics3.json  48,074
live2d/hk416.xklive.json     6,895
live2d/cc_hk416.cfg            243
live2d/cc_names_hk416.cfg      181
live2d/hk416.4096/texture_00.png  5,384,363
live2d/motions/hk416.json           10,577   （Idle 组）
live2d/motions/hk416_m01..m06.motion3.json   （TapHead m01-m03 / TapBody m04-m06）
live2d/motions/hk416_m07..m09 + hk416_talking.motion3.json  ← 在包里但 model3.json 未引用
```

实际 `manifest.json`（**原文**）：

```json
{
    "format": "lcard",
    "version": 1,
    "id": "hk416",
    "name": "HK416",
    "contents": {
        "live2d": { "entry": "live2d/hk416.model3.json" },
        "vits":   { "dir": "vits", "sampleRate": 22050 },
        "persona": "persona.txt",
        "lines": "lines.json"
    },
    "subtitle": "少女前线 · ツンデレ",
    "author": "内置迁移",
    "createdAt": "2026-11-27T14:10:52Z"
}
```

### 4.2 `_cards\xya_v2.lcard`（118,702,626 B，zip 条目 23 个，**v2 格式**）

```
manifest.json      437    ← version: 2
persona.txt        336
lines.json        8789
vits/meta.json     968
vits/mel2wav.ms  92,784,488      ← 与 hk416 卡大小完全相同
vits/text2dur.ms 28,114,480      ← 与 hk416 卡大小完全相同
vits/tts/accent_dict.json / kana_phoneme.json   ← 与 hk416 卡大小相同
live2d/xya.model3.json       598
live2d/xya.moc3        2,104,064
live2d/xya.physics3.json    40,649
live2d/textures/texture_00.png  4,232,402
live2d/textures/texture_01.png    774,145
live2d/motions/m01..m10.motion3.json
```

实际 `manifest.json`（**原文**，只截关键块）：

```json
{
  "format": "lcard",
  "version": 2,
  "id": "xya",
  "name": "星野爱",
  "subtitle": "偶像 · 元气",
  "author": "ChatWaifuL2D",
  "createdAt": "2026-11-28T15:35:20Z",
  "contents": {
    "avatar": { "type": "live2d", "entry": "live2d/xya.model3.json", "viewHint": "full" },
    "voice":  { "dir": "vits", "sampleRate": 22050 },
    "persona": "persona.txt",
    "lines": "lines.json"
  }
}
```

### 4.3 从实测得出的三条硬事实

1. **v1 卡仍是主流**：`hk416_full.lcard`（本次选定的移植资产）是 **v1**。
   任何「只实现 v2」的解析器会直接装不上它。
2. **`viewHint` 只在 v2 卡里有**：HK416 卡没有 → `auto` → 走「按 canvas 高宽比猜」的旧路径。
   Android 侧不要假设 `viewHint` 一定存在。
3. **两张卡的语音文件大小完全一致**（92,784,488 / 28,114,480），`meta.json` 的
   `symbols` / `n_speakers: 3` / `sample_rate: 22050` 也一致，只有 `name` 与
   `speakers[0].name` 不同 —— 即 **同一个三说话人模型**，靠 `speakerId=0` 区分角色。
   语义上「声音是共享模型」，所以 §8 的 ONNX 替换规则天然成立。
   （压缩后字节数略有差异 → 未逐字节比对内容；若将来要按 sha256 去重，得先实测。）

---

## 5. 校验顺序与**逐字错误文案**

顺序**按「用户最容易犯的错」排**：格式标识 → 版本 → 必填字段 → 内容块 → 文件存在性（`validateManifest`，`:1556-1649`）。

按代码执行顺序抄下来（Kotlin 侧建议用同一顺序与同一文案，便于和旧日志对账）：

| # | 条件 | 输出（原文） | 行号 |
|---|---|---|---|
| 1 | `manifest.json` 解析失败 | `manifest.json 不是合法 JSON` | `:1561` |
| 2 | `format !== 'lcard'` | `不是角色卡（format=${m.format}，应为 lcard）` | `:1564` |
| 3 | `version` 未定义或 `< 1` | `manifest 缺少合法的 version` | `:1567` |
| 4 | `version > 2` | `这张卡需要更新的 App（格式 v${m.version}，本机支持到 v2）` | `:1571` |
| 5 | `id` 缺失/空 | `manifest 缺少 id` | `:1574` |
| 6 | `id` 不匹配 `^[a-z0-9_-]{1,32}$` | `id「${m.id}」不合法（只允许小写字母、数字、下划线、短横线，≤32 字符）` | `:1577` |
| 7 | `name` 缺失/空 | `manifest 缺少 name` | `:1580` |
| 8 | `contents` 缺失 | `manifest 缺少 contents` | `:1583` |
| 9 | 有 `avatar`/`live2d` 且 type 不支持 | `暂不支持该外观类型：${type}（当前只支持 live2d）` 或 `未知的外观类型：…` | `:1597` / `:1599` |
| 10 | `avatar` 存在但 `entry` 为空 | `外观块缺少 entry（应指向 .model3.json 这类入口文件）` | `:1603` |
| 11 | `entry` 文件不存在 | `缺少外观入口文件：${avatar.entry}` | `:1606` |
| 12 | 无 `voice` 块或 `dir` 为空 | `这张卡没有自带语音模型（v2 起语音是必需项）。manifest.contents.voice.dir 必须指向含 text2dur.ms / mel2wav.ms / meta.json 的目录。` | `:1616-1617` |
| 13 | 缺 `text2dur.ms` | `缺少语音模型：${voice.dir}/text2dur.ms` | `:1623` |
| 14 | 缺 `mel2wav.ms` | `缺少语音模型：${voice.dir}/mel2wav.ms` | `:1626` |
| 15 | 缺 `meta.json` | `缺少语音模型元信息：${voice.dir}/meta.json` | `:1629` |
| 16 | `persona` 声明了但文件不在 | `缺少人格文件：${c.persona}` | `:1636` |
| 17 | `lines` 声明了但文件不在 | `缺少台词库：${c.lines}` | `:1642` |
| 18 | 四个块一个都没声明 | `这张卡是空的（外观 / 语音 / 人格 / 台词库都没有）` | `:1646` |

注意 #12 与 #18 的关系：`voice` 已经是**强制必需**，所以实际上 `blocks === 0` 这条
几乎不可达（除非未来放宽 voice）。保留它不碍事，但别据此认为「可以没有语音」。

---

## 6. 运行时 `card.json`（**不是**分发格式）

`materializeCardJson()`（`:1664-1695`）把 manifest **翻译**成运行时格式，
目的是「manifest 描述包里有什么 / card.json 描述装在哪、怎么加载」。
**v1 与 v2 装完后产出的 `card.json` 结构完全一致**，差异全部在这一层吃掉（`:1658-1662`）。

字段映射（原文实现）：

| card.json | 来源 | 行号 |
|---|---|---|
| `id` | `m.id` | `:1672` |
| `name` | `m.name` | `:1673` |
| `subtitle` | `m.subtitle ?? ''` | `:1674` |
| `author` | `m.author ?? ''` | `:1675` |
| `version` | `m.version > 1 ? "2.0" : "1.0"`（**仅展示用**） | `:1677` |
| `builtin` | 恒 `false` | `:1678` |
| `voice` | 有语音 = `m.id`，否则 `"builtin"` | `:1679` |
| `vitsDir` | `voice.dir`（**相对卡根目录**，不是绝对路径） | `:1680` |
| `live2d` | `avatar.entry`（相对路径）；无外观 = `"builtin"` | `:1681` |
| `viewHint` | `avatar.viewHint`；无外观 = `"auto"` | `:1683` |
| `linesFile` | `contents.lines ?? ''` | `:1684` |
| `personaFile` | `contents.persona ?? ''` | `:1685` |

**读侧**（`readUser()`，`:1429-1470`）与写侧不完全对称，这是实现时第二个易错点：

- `card.json.vitsDir` 相对路径会被拼成绝对：`card.vitsDir = root + '/' + raw.vitsDir`（`:1451`）。
- 若 `card.json` 没写 `vitsDir`，但磁盘上存在 `root/vits/meta.json`，**兜底认它**（`:1452-1454`）。
- `card.vitsDir` 的默认值是**空串**，绝不能默认成 `root/vits`（`:1436-1439` 的注释就是踩过这个坑）。
- `personaText` 不是从 `personaFile` 读的，而是**写死读 `root + '/persona.txt'`**（`:1460-1461`）。
  即：`card.json.personaFile` 只作记录，实际读取忽略它。Android 侧要么同样写死（与真卡一致，
  两张真卡的 persona 都叫 `persona.txt`），要么按 `personaFile` 读（更正确）——
  **建议按 `personaFile` 读，但把 `persona.txt` 作为缺省值**，并在文档里标注这是「比原实现更正确」的一处偏离。

---

## 7. 沙箱布局与三个状态文件

### 7.1 目录布局（`filesDir` 下的相对路径）

```
filesDir/
├── cards/                       ← CardManager.cardsDir（`:1128` = ctx.filesDir + '/cards'）
│   ├── active.txt               ← 当前激活卡 id（纯文本，无换行也可以）
│   ├── .from_root.json          ← 「哪些 .lcard 从公共目录导入过」的 stamp 账本
│   ├── _import/                 ← 导入临时目录（在 -> 装完即删）
│   │   ├── in.zip
│   │   └── out/                 ← zlib.decompressFile 的落点
│   └── <manifest.id>/           ← 一张卡一个目录，目录名 = manifest.id（重名加 _1/_2）
│       ├── card.json            ← 安装时生成（§6）
│       ├── manifest.json        ← 原样保留（不删）
│       ├── persona.txt
│       ├── lines.json
│       ├── live2d/…
│       └── vits/…（Audio 在 Android 上改成 onnx 时见 §8。meta.json / tts/ 必须保留）
├── persona/                     ← 人格 GGUF 与 active.txt（与角色卡无关的另一个命名空间）
└── …                            ← root_dir.txt / llm_threads.txt / diag.log 等
```

### 7.2 `cards/active.txt`

- 写：`setActiveId(id)`（`:1751-1761`）—— `CREATE|READ_WRITE|TRUNC`，写入 id 原文，**失败返回 false**。
- 读：`getActiveId()`（`:1736-1748`）—— 读不到或为空时**回落到第一张内置卡**（`:1746-1747`）。
- 为什么必须第一个写：它是「下次开机加载哪张卡」的唯一依据。
  `CardSession.activate` 的第 1/5 步就是它（`CardSession.ets:297-313`）；
  写失败**不中断**切卡，但必须留痕（`CardSession.ets:311-313`）。
  Android 侧建议同样「失败不中断 + 落日志 + UI 提示重启会回退」。

### 7.3 `cards/.from_root.json`（stamp 账本）

常量名 `CARD_STAMP_NAME = '.from_root.json'`（`ResourceDir`，`CardManager.ets:278`）。
结构 = `RootCardStamp[]`（`:186-198`）：

```jsonc
[
  {
    "name": "hk416_full.lcard",   // 公共目录里的 zip 文件名（唯一键）
    "size": 118028125,            // 导入时的 zip 字节数；-1 = 当时也没拿到
    "id": "hk416",                // install() 最终落盘的目录名（可能是 hk416_1）
    "removed": false              // 墓碑
  }
]
```

读写实现：`readStamps()` `:1177-1185`（JSON 坏了就当空数组）、`writeStamps()` `:1187-1197`、
`stampOf(name)` `:1199-1206`、`upsertStamp()` `:1208-1221`（重置 `removed=false`）。

**为什么需要它**：`syncPublicCards()`（`:1259-1328`）靠 `(name, size)` 判「已导入没变」，
靠 `stamp.id` 判「要重装就删哪个目录」。没有这个账本，每次启动都会把所有 zip 重装一遍 →
`<id>_1`、`<id>_2` 无限增殖（doc §9.1 记的就是这个坑）。

**目录锚点**：stamp 只记文件名 `it.name`，且 join 出来的 ref 是
`<rootUri>/cards/<name>`（`:1281-1282`）—— 所以 `name` 必须**不含路径分隔符**。

### 7.4 tombstone（墓碑）

`removed: true` 的含义与规则（`:1291-1295`、`remove()` `:1764-1792`）：

1. 用户在 App 里删了从公共目录导入的卡 → 沙箱副本删掉，**源 `.lcard` 留在 Download**，
   同时把对应 stamp 标 `removed = true`（`:1778-1784`）。
2. 下次同步：`size` 没变 + `removed === true` → **跳过，不复活**（`:1291-1294`）。
3. 想让它回来：**换一个 zip**（size 变了，`:1289` 的 `sizeSame` 为 false → 走重装）
   或用「＋添加」手选一次。
4. 重装/upsert 成功后 `removed` 被清回 `false`（`:1213`）。

**为什么需要墓碑**：没有它，「App 内删除」会被下一次自动同步无条件撤销 —— 用户会觉得删不掉。
反过来若永久不复活，换新版 zip 就永远装不上，所以判据必须是 **name + size** 二元组。

### 7.5 导入流程（`installOne`，`:1964-2119`）与 Android 对应动作

| 步 | 代码动作 | 行号 | Android 对应 |
|---|---|---|---|
| 0 | 进程级导入锁 `CardManager.importBusy` | `:1950-1955` | `Mutex` / 单线程 dispatcher，理由同「`_import` 是共享临时目录」 |
| 1 | 清 `_import`、建目录 | `:1966-1973` | `File(cacheDir,"import").deleteRecursively()` |
| 2 | 拆 zip 路径：复制 URI → `_import/in.zip` | `:1975-1992` | SAF `ContentResolver.openInputStream` → `copyTo` |
| 3 | 若清单给了 sha256 才校验 | `:1995-2007` | 同 |
| 4 | 解压到 `_import/out` | `:2015-2022` | `ZipInputStream` 或 `ZipFile`（**必须防 Zip Slip**，见下） |
| 5 | 兼容「多套一层文件夹」 | `:2024-2041` | `out` 下只有一个可见目录且含 manifest/card.json 就下沉 |
| 6 | 认 `manifest.json` 或 `card.json`，都没有 → 报错 | `:2044-2050` | 同 |
| 7 | 有 manifest：`validateManifest` + `materializeCardJson` | `:2055-2073` | §5 / §6 |
| 8 | 决定 id：manifest.id > card.json.id > `"card" + Date.now()` | `:2076-2091` | 同 |
| 9 | 移到 `cards/<id>`，重名加 `_1` `_2` 后缀 | `:2093-2099` | 同（`while (exists) finalDir = cards/<id>_<n>`） |
| 10 | 删 `_import`，`readUser(finalDir, finalId)` | `:2109-2118` | 同 |
| 11 | 写 `cards/active.txt` | **不在 install 里** | 由调用方（切卡）写；doc §9 ⑧ 把它写进 install，代码没这么做 |

第 5 步的判据细节（`:2032-2041`）：过滤掉以 `.` 开头与 `__MACOSX` 的条目，
`visible.length === 1` 且该条目是目录且含 `manifest.json` 或 `card.json` 时才下沉。

---

## 8. 语音资产替换规则：`.ms` → `.onnx`（**本文最需要拍板的一节**）

### 8.1 事实基础

- 卡内 `vits/meta.json` 是 **vits-mobile/v1 两段式**（实测 hk416 / xya 两张卡都一样）：
  ```json
  { "engine": "vits-mobile/v1", "sample_rate": 22050, "hop_length": 256, "add_blank": true,
    "n_speakers": 3, "symbols": [52 个], "g2p_type": "ja-kana-dict",
    "accent_dict": "tts/accent_dict.json", "kana_table": "tts/kana_phoneme.json",
    "model_text2dur": "text2dur.ms", "model_mel2wav": "mel2wav.ms", "duration_mode": "builtin" }
  ```
- 全局 ONNX 有三套，**架构不同**（实测目录）：

  | 目录 | 文件 | 架构 |
  |---|---|---|
  | `vits\onnx\hk416\` | `hk416.encp.onnx`(25.7MB) + `hk416.dp.onnx`(2.7MB) + `hk416.mel2wav.onnx`(92.7MB) | **三段**：encp → dp → mel2wav |
  | `vits\onnx\v2\` | `hk416.text2dur.onnx`(28.2MB) + `hk416.mel2wav.onnx`(92.7MB) | **两段**：text2dur → mel2wav |
  | `vits\onnx\hk416_mobile\` | `encp` + `dp` + `mel2wav` + `accent_dict.json` + `kana_phoneme.json` + `durations.json` | 三段（mobile 变体） |

- **卡里的 `.ms` 是两段式**（`text2dur.ms` + `mel2wav.ms`），
  所以**唯一在架构上对得上的 ONNX 是 `vits\onnx\v2\`**。
  `onnx\hk416\` 与 `hk416_mobile\` 缺 `text2dur`、多出 `encp`+`dp`，换过去等于换了一套管线
  （G2P 输出要先过 encp 再做时长预测，`meta.json` 也得改）。

### 8.2 方案 A（推荐）：卡内 `vits/` 目录优先，缺什么再按**文件名映射**到全局 ONNX

优先级链（对每个模型文件独立解析，不要整目录二选一）：

```
1) <卡>/<voice.dir>/<meta.model_text2dur>        → 卡内 .ms（若卡已升级成 .onnx 则直接可用）
2) <卡>/<voice.dir>/<basename>.onnx              → 卡内自带的 ONNX（同名替换）
3) <globals>/vits/onnx/<卡id>/<basename>.onnx    → 按卡 id 找全局目录
4) <globals>/vits/onnx/v2/<basename>.onnx        → 按文件名映射（当前的兜底）
```

`basename` 取值（**由 `meta.json` 决定，不靠猜**）：

| meta 字段 | 卡内文件名 | 全局 ONNX 目标 |
|---|---|---|
| `model_text2dur` | `text2dur.ms` | `vits\onnx\v2\hk416.text2dur.onnx` |
| `model_mel2wav` | `mel2wav.ms` | `vits\onnx\v2\hk416.mel2wav.onnx` |

映射表可以硬编码一行（`text2dur`→`hk416.text2dur.onnx`、`mel2wav`→`hk416.mel2wav.onnx`，
前缀取 `manifest.id`），因为现在只有一套 ONNX；但**查找路径必须是参数**，不能把
`hk416` 写进代码（用户已确认将来可能换卡包）。

保留卡内的：`meta.json`（symbols / add_blank / hop_length / sample_rate / speakerId 来源）、
`vits/tts/accent_dict.json`、`vits/tts/kana_phoneme.json` —— **这三类不替换**，
它们与推理引擎无关，且 `g2p_type` 决定前端实现。

**取舍**：

- 优点：卡保持自描述（`meta.json` 说的是真话）；换 ONNX 版本只改一个映射表；
  不会出现「用 A 卡的元信息跑 B 卡的模型」；卡将来若直接打包 `.onnx`，方案 A 无需改动。
- 缺点：需要在「卡目录」和「全局目录」两个根之间拼接，路径逻辑多一层；
  必须显式处理「同一个卡 id 在全局目录里不存在」的降级（回落方案 B 的兜底）。

### 8.3 方案 B：给 manifest 加 `vitsOnnx` 字段（卡显式声明 ONNX 路径）

```jsonc
"contents": { "voice": { "dir": "vits", "onnxDir": "vits/onnx" } }
```

**取舍**：

- 优点：意图最清晰，卡自包含，不依赖全局目录的命名约定；将来一张卡想用不同音色只需改卡。
- 缺点：**现有两张真卡都没有这个字段**，必须同时实现方案 A 的兜底，否则它们装不上；
  等于多写一条路径却没有消灭旧路径。而且 `onnxDir` 若指向卡外（`../..`）就引入路径穿越风险。
- 结论：**B 作为 A 的扩展（可选字段），不单独使用**。
  即：`voice.onnxDir` 存在且合法就用它，否则走 §8.2 的优先级链。

### 8.4 校验（Android 必须放宽，但不能放宽到「什么都不查」）

原 `validateManifest` 硬要求 `text2dur.ms` / `mel2wav.ms` / `meta.json` 三个文件
（`CardManager.ets:1621-1630`），Android 上这样会绑死 `.ms`。建议改成等价判据：

- `meta.json` **必须存在**（G2P / 采样率 / speaker 都靠它）；
- 推理模型按 §8.2 逐文件解析，**两个都必须解析成功**（可以一个来自卡内、一个来自全局）；
- 失败文案沿用原文案形状：`缺少语音模型：<卡内路径>（也未找到全局 ONNX <目标路径>）`。

---

## 9. Android 侧实现建议（只给签名与关键决策）

```kotlin
// 目录锚点：一个卡 = filesDir/cards/<manifest.id>/
class CardRepository(private val filesDir: File) {
    val cardsDir = File(filesDir, "cards")          // 类比 CardManager.cardsDir (:1128)
    fun activeId(): String                          // 读 cards/active.txt，空则回落第一张内置卡
    fun setActiveId(id: String): Boolean            // 失败返回 false，不抛
    fun listAll(): List<CardInfo>                   // 内置在前，用户卡在后（listAll :1336-1346）
    fun find(id: String): CardInfo?
    fun install(uri: Uri): InstallResult            // §7.5 十一 步
    fun remove(id: String): RemoveResult            // 打墓碑，跳过正在用的那张
    fun syncFromRoot(rootUri: Uri, progress: (String)->Unit, cancelled: ()->Boolean): String
}

// 解析三件套，建议独立成纯函数（便于单测，不依赖文件系统）
object LcardManifestParser {
    fun parse(json: String): LcardManifest                  // 只做 JSON 形状
    fun validate(m: LcardManifest, cardRoot: File): String  // 空串 = 通过，否则是用户可见文案（§5 表）
    fun materialize(m: LcardManifest): CardJson             // §6 映射
    fun resolveAvatar(c: Contents): ResolvedAvatar          // v2 优先、v1 回落
    fun resolveVoice(c: Contents): ResolvedVoice
}

// 语音模型定位（§8）
object VoiceAssetResolver {
    fun resolve(card: CardInfo, meta: VitsMeta, globalOnnxRoot: File): VoiceAssets  // 返回两个 File
}
```

关键决策（每条都有代码依据）：

1. **解压必须防 Zip Slip**：`zlib.decompressFile` 本身不管路径穿越（doc §12 也承认要自己查）。
   Kotlin 用 `ZipEntry.name` 规范化后必须仍在目标目录下；拒绝含 `..` 的条目。
2. **不要用 `ZipFile` 直接把 `cards/<id>/` 当解压根**：先解到 `cacheDir/import/out`，
   校验通过再 `renameTo`（原实现 `:2093-2101` 也是先解到 `_import/out` 再 rename）。
3. **`manifest.id` 用作目录名，但要先校验**（`^[a-z0-9_-]{1,32}$`，`:1576`）——
   否则 `id = "../../x"` 会写到 `filesDir` 外面。校验不过直接拒绝导入，不要「清洗后使用」。
4. **重名不覆盖**：`<id>` 已存在 → `<id>_1`、`<id>_2`（`:2096-2099`）。
   覆盖会毁掉正在使用的那张卡。
5. **stamp 是唯一账本**：`install()` 与 `syncFromRoot()` 必须走同一条打 stamp 的路径，
   否则重复导入（doc §9.1 与 `:1308-1321` 是同一件事）。
6. **`lines.json` 格式**（实测）：`{ "model": "HK416", "sample_rate": 22050, "lines": [ {key, text, zh, ids[], w_ceil[]} ] }`。
   `ids` / `w_ceil` 是预合成的音素 id 与帧长，**只对卡内那套 `.ms` 有效**；
   Android 换 ONNX 后如果模型一致，可继续复用（省一次 G2P+时长预测），
   但**必须校验 `symbols` 一致**，否则 id 全错（表现：乱音）。
   保守做法：忽略 `ids`/`w_ceil`，每次重新 G2P（轻点台词延迟从 0 变成一次 synth，约 0.5~1 s）。
7. **轻点台词的 key 契约**（`Index.ets:27-28`）：
   head 用 `['tap_head','hello','wait','good']`、body 用 `['tap_body','ready','thanks','bye']`，
   逐个 key 找第一个命中，全不命中退 `lines[0]`（`pickLine()` `:765-783`）。

---

## 10. 文档与代码不一致（**照文档做会错的地方**）

| # | 文档说 | 代码是 | 影响 |
|---|---|---|---|
| 1 | `LCARD_FORMAT.md:58` 目录结构写「`vits/` … **强烈建议**；缺省则沿用宿主声音」 | `voice` 自 2026-11-28 起**强制必需**，缺失直接拒绝导入（`CardManager.ets:1614-1618`；doc 自己在 §4.2 也这么写） | 同文档 §2 与 §4.2 自相矛盾。按 §2 实现会放过无语音卡 → 走到「加载不存在的 meta.json」的坑 |
| 2 | doc §9 步骤 ⑧「写入 `active.txt`（如果是用户指定立即切换）」写在**解码流程**里 | `install()` / `installOne()` **完全不碰 active.txt**（`:1964-2119`），写 active.txt 在 `CardSession.activate` 第 1/5 步（`CardSession.ets:307`） | 若在 install 里写 active.txt，会出现「装完就成激活卡」的副作用，与切卡流程打架 |
| 3 | doc §3 有 `checks`（size/sha256）、`minAppVersion` 字段 | 代码**完全不读**这两个字段（`LcardManifest` `:87-97` 里根本没有 `checks`；`minAppVersion` 声明了但无人读） | 依赖它们做完整性校验会得到一个「永远不生效」的假防线。doc §9 里「待实现」的标注是对的 |
| 4 | doc §13 表格：取景提示「⚠️ ArkTS 侧字段已有，`Index.ets` 尚未传参」 | **已经传了**：`window.vits.reloadModel("${esc}", "${hint}")`（`Index.ets:1881-1882`），`hint` 来自 `card.viewHint`（`:1878`） | 以为没传的人会重复实现一遍 |
| 5 | doc §4.1 说 `avatar.type` 缺省 `"live2d"`；`LCARD_FORMAT.md:137` 也这么说 | 一致（`:1505`）。**但 v1 的 `live2d.entry` 为空时整块当不存在**（`:1513`），doc §7.2 末尾也承认了 | 若把 v1 也按「块存在就算 present」处理，历史遗留 v1 卡会被新校验拒掉 |
| 6 | doc §6 注：`auto` 等价 `bust`，「按比例猜只发生在 bust 分支内部」 | 正确。`normalizeHint()` 只认 `full`（`app.js:50`），`auto`→`bust`；`bust` 内部再按 `ch/cw >= 1.65` 判全身（`app.js:143`） | 无 |
| 7 | doc §9 步骤 ⑤「校验 contents 里声明的每个文件都存在（外观 entry / 语音三件套 / persona / lines）」 | 一致（§5 表 #11/#13-17） | 无 |
| 8 | doc §5 卡片 field 说明里 `voice` 缺省 `"builtin"` | `materializeCardJson` 恒写 `builtin:false`，`voice` = 有语音时 `m.id`（`:1679`）；`"builtin"` 那条分支实际不可达（因为 voice 强制必需） | 无实际影响，但别在 Android 侧实现「`voice == "builtin"` 就沿用宿主声音」这条不存在的降级 |

---

## 11. 给实现者的一句话清单

1. 先按 **v1 卡**（`hk416_full.lcard`）把流程跑通，再补 v2 —— 选定的移植资产是 v1。
2. 三份**必须原样保留**的东西：`id` 校验正则 `^[a-z0-9_-]{1,32}$`、
   §5 的 18 条错误文案、`active.txt` / `.from_root.json` 的文件名与字段名。
3. 两处**可以按 Android 惯用法重写**：解压（`ZipInputStream` + Zip Slip 防护）、
   路径拼接（`File`/`Path` 取代字符串 `root + '/' + rel`）。
4. 一处**必须改**：语音资产从 `.ms` 改成「卡内优先 + 全局 ONNX 兜底」（§8）。
5. 一处**建议改得更正确**：`personaText` 按 `card.json.personaFile` 读，
   缺省回落 `persona.txt`（原实现写死 `persona.txt`，`:1460-1461`）。
