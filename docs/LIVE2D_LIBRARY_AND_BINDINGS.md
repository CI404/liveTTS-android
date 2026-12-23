# 外置 Live2D 模型库 + 卡 ↔ 模型绑定（Android v3）

对齐鸿蒙 2.0.1 的 `Live2DLibrary` / 外观绑定能力（`LCARD_FORMAT.md` §4.5 / §4.6 / §7.5 / §9、
`DESIGN_ONBOARDING_CARD_V3.md` §3 / §5），按 Android 的存储与 UI 现实落地。**本批不修改 Live2D Web 资产、
气泡/TTS、合规、开关批次，也不改版本号。**

## 1. 快速对照

| 能力 | 鸿蒙 2.0.1 | Android（本批） |
|---|---|---|
| 模型库位置 | `Download/com.livetts.app/live2d/` | `getExternalFilesDir(null)/live2d/`（回落 `filesDir/live2d/`） |
| 绑定持久化 | `files/cards/index.json.avatarBinding` + `avatarDismissed` | `filesDir/live2d_bindings.json`（App 私有、唯一可写） |
| 打包器绑定表 | `<资源根>/live2d/bindings.json`（只读） | `<库根>/bindings.json`（只读） |
| 模型清单 | `<资源根>/live2d/models.json` | `<库根>/models.json`（可删、自动重建） |
| 卡内模型加载 | 外观副本 + `rootPrefix` | 既有虚拟域 `https://livetts.card/<cardId>/<entry>` 不变 |
| 外置模型加载 | 外观副本 + `rootPrefix` | 新虚拟域 `https://livetts.live2d/<modelId>/<entry>` |
| 模型导入 | 用户放 Download / 资源目录 | 库页「导入模型文件夹…」走 SAF `OpenDocumentTree` 复制进库根；也可 USB/adb 放入 |
| 切卡未确认弹窗 | 卡片页点卡时弹一次 | **未做**（Android 设置页切卡无弹窗；未确认绑定直接生效，库页可确认/解除） |
| 卡片列表「外观绑定」行 | 有 | **未做**（绑定管理集中在新的「Live2D 模型库」三级页） |

## 2. 真实路径与目录

```
/storage/emulated/0/Android/data/com.livetts.android/files/      ← getExternalFilesDir(null)
  cards/                    角色卡（不变，filesDir/cards 才是安装目录）
  lcard-import/             .lcard 导入源（不变）
  live2d/                   ★ Live2D 模型库根（本批）
    <modelId>/              一个模型一个目录（modelId 见 §3.1）
      xxx.model3.json       入口：目录第一层按名字排序的第一个 *.model3.json
      *.moc3 / 贴图 / 动作 / 物理 / cdi3 …
      forCard.txt           可选：内容 = 角色卡 id（显式绑定线索；也进匹配）
    models.json             App 扫描生成的模型清单（可删；坏/写失败不影响扫描与绑定）
    bindings.json           打包器/用户写的绑定表（App 只读；每次 sync 合并）
    .tmp-import-*           导入暂存目录（隐藏；成功后 rename，失败清理）
```

- **库根**：`AvatarLibrary.root(context)` 走纯 Kotlin 的 `Live2DRoot.choose(...)`：首选
  `getExternalFilesDir(null)/live2d`，只有当该目录**实际可读写**（`mkdirs` 成功 + 写探针读回成功）时才使用；
  若外部存储为 null、mkdir 失败、或目录存在但 App 读写被拒（例如某 AVD 上 `getExternalFilesDir(null)`
  返回路径但 `canRead=false`、`mkdirs`/`models.json` 写入失败），回落到 `/data/user/0/com.livetts.android/files/live2d/`
  （App 私有，用户无法直接放文件，只能走 SAF 导入或 debug 的 `run-as`）。回落首次会记一条
  `LivettsAvatar: external live2d dir unusable: ...; fallback to ...` 警告。
  页面顶部会显示**当前真实绝对路径**，并标明是否回落（「App 专属外部目录」/「App 私有目录回落」）。
- 创建时机：同意隐私政策后的 `MainActivity.startAfterConsent()`、`Live2DView` 创建时、库管理页进入/扫描/导入时（均 `mkdirs`，失败记 `LivettsAvatar` 日志）。
- **绑定文件**：`context.filesDir/live2d_bindings.json`（真机 `/data/user/0/com.livetts.android/files/live2d_bindings.json`）。
  Android 没有鸿蒙的 `files/cards/index.json`，所以**不照抄** `index.avatarBinding` 位置；App 自己读写这个 JSON，其他批次不读写它。
- Android 11+ 的公共 `Download/` 写入/读取受分区存储限制，且部分文件管理器不能进入 `Android/data`；所以：
  库根固定在 App 专属外部目录（与 `lcard-import`、本地模型同根），另提供 SAF 导入作为不依赖文件管理器权限的通道。**不使用** `/sdcard/Download/live2d`。

## 3. 文件格式与扫描

### 3.1 模型目录 / 单模型扫描（`Live2DLibrary.scan(root)`，纯 Kotlin）

- 只遍历库根**第一层**可见子目录（忽略 `.` 开头的隐藏目录 / `.tmp-*`），按目录名排序；库根下的散文件忽略。
- `modelId` 校验：`^[A-Za-z0-9._-]{1,64}$` 且不是 `.` / `..`。不合法的目录跳过并记入 `skipped`（原因给用户看）。
- 目录为空、没有第一层 `*.model3.json`、入口读失败/坏 JSON、缺少 `FileReferences`：跳过并写 `skipped` + 日志，不崩、不静默。
  入口只取第一层排序第一个（不递归找入口）。
- 模型信息 `Live2DLibrary.Live2DModelInfo`：
  - `name`：已有 `models.json` 的 `name` 优先 > `model3.json` 的 `Name` > `modelId`；
  - `entry`：入口文件名；
  - `motionGroups`：`FileReferences.Motions` 的键，按名排序（本次扫描优先，扫不到回退已有 `models.json`）；
  - `textures`：`FileReferences.Textures` 数组长度（已有清单值优先）；
  - `mocVersion`：`FileReferences.Moc` 指向（或第一层排序第一个 `*.moc3`）文件头：前 4 字节 `MOC3` 时取第 5 字节，否则/读不到 = 0（已有清单 >0 优先）；
  - `params`：`model3.json` 的 `FileReferences.Parameters`（字符串或 `{Id}`）+ 第一层所有 `*.cdi3.json` 的 `Parameters[].Id`，去空去重排序；
    **已有 `models.json` 的 `params` 非空时优先**；
  - `paramSig`：已有 `models.json` 的非空 `paramSig` 优先；否则 `params` 排序去重后以英文逗号拼接、UTF-8 取 SHA-1，写入 `sha1:<hex>`；无参数 = `null`；
  - `forCard`：模型目录 `forCard.txt`（≤1024 字节，去 BOM，取 trim 后第一行，截到换行为止）；空/缺失 = `null`；
  - `source`：保留已有 `models.json` 的 `source`，否则 `"user"`；
  - `dir` = `live2d/<modelId>`；`sizeBytes` = 模型目录总大小（仅展示，安全递归，失败按 0）。
- 符号链接/重解析点：模型目录或文件 canonical 后必须仍在库根/模型目录内，否则跳过（`VirtualLive2D.resolve` 同规则）。

### 3.2 `models.json`（读写合并）

```jsonc
{
  "version": 1,
  "updated": "2026-12-24T00:00:00Z",          // Instant.now()
  "models": [
    { "modelId": "hk416_full", "name": "HK416", "dir": "live2d/hk416_full",
      "entry": "hk416.model3.json", "params": ["ParamAngleX", "…"], "motionGroups": ["Idle", "TapHead"],
      "paramSig": "sha1:…", "textures": 2, "mocVersion": 4, "source": "user" }
  ]
}
```

- 写入：`AtomicText.write`（临时文件 + fsync + 原子移动，失败退回普通替换 + 回读校验）；可删，删除后下次扫描重建。
- **合并且 `updated` 每次刷新**：扫描前读取已有清单（≤512 KB），同 `modelId` 的 `name` / `params` / `paramSig` / `textures` / `mocVersion` / `source`
  沿用已有值；`motionGroups` 以本次扫描为准、扫不到时回退已有值（对齐鸿蒙 `scanModel`）。
  `forCard` 不写进清单；`sizeBytes` 不写进清单（每次从目录统计）。
- 坏/空/缺 `models` 数组/超大：写日志后**按无清单继续扫描**，不抛。
- 写失败（库根不存在、`models.json` 被目录占住、无写权限等）：`writeModelsManifest` 返回 `false` 并记日志，**不影响**扫描、绑定合并与自动匹配；
  库页状态区提示「models.json 写入失败（不影响模型与绑定）」。
- `forCard.txt`、`bindings.json`、模型目录是事实来源；`models.json` 只是可重建的清单/打包器元数据缓存。

### 3.3 `<库根>/bindings.json`（打包器/用户写，App **只读**）

```jsonc
{
  "version": 1,
  "bindings": {
    "hk416": { "modelId": "hk416_full", "confidence": "high", "basis": ["explicit", "paramSig"],
               "boundAt": "2026-12-24T00:00:00Z", "source": "packager" }
  }
}
```

- `modelId` 兼容 `live2d` 字段别名（前者优先）；`modelId` 不合法/缺失 → 跳过该条并写日志。
- 缺省：`confidence="high"`、`basis=["bindings.json"]`（显式空数组保留空）、`boundAt=""`、`source="packager"`、`confirmed=false`。
- `source="user"` 视为已确认（`confirmed=true`）；其它来源（含 `auto`）读出时归一为 `packager`。
- 缺文件 / 空 / 坏 JSON / 缺 `bindings` 对象：按空表，写日志。**App 所有写操作都不会写这个文件**，测试断言读取后内容完全不变。

### 3.4 `filesDir/live2d_bindings.json`（App 自己的绑定状态）

```jsonc
{
  "version": 1,
  "bindings": {
    "hk416": { "modelId": "hk416_full", "live2d": "hk416_full",
               "source": "user",            // user | auto | packager
               "confirmed": true,           // user 恒为 true
               "boundAt": "2026-12-24T00:00:00Z",
               "basis": ["user"], "confidence": "high" }
  },
  "dismissed": ["some_card_id"]
}
```

- `live2d` 是兼容别名（= `modelId`）；读取时 `modelId` 优先、`live2d` 兜底。
- 读取容错：缺失/空/坏 JSON/超大 → 空状态 + 日志；非法 cardId/modelId/非对象条目跳过并记日志；
  `source` 未知 → 按未确认 `packager`；`source=user` 强制 `confirmed=true`；`confidence` 只接受 `high|medium|low`，其它为 `null`。
- 读入时一致性修复：`dismissed` 卡上有受保护绑定（`source=user` 或 `confirmed=true`）→ 保留绑定、移出 `dismissed`；
  `dismissed` 卡上未确认绑定 → 丢弃绑定，`dismissed` 保留。
- 写入：仅当状态有变化时原子写（临时文件 `.live2d_bindings.json.tmp-*` + fsync + 替换 + 回读字节校验）。
  写失败返回 `false`、保留磁盘旧状态、清理临时文件；上层 UI 红字提示且**不**更新为成功、**不**触发外观重载。

## 4. 匹配、自动绑定与合并规则

### 4.1 `live2dHint` 解析（`Live2dHint.kt`）

- `Card.live2dHint`（原始 JSON 字符串，导入时已保存）新增便捷属性 `Card.live2dHintParsed`；**不改** manifest 解析/落盘语义。
- 字段全可选；`names` / `motionGroups` 去空白、过滤空串、去重保序；`paramSig` / `preferredModelId` trim；
  `textureCount` 只接受正数（向下取整），字符串/布尔/null/≤0 按 0；任一字段非空才 `present`。
- 坏 JSON / 非对象 / 字段类型不符：按该字段为空容错（不抛）。与鸿蒙 `hintFromRaw` 语义一致。

### 4.2 匹配评分（`Live2DLibrary.matchModel`，纯函数）

| 依据 | 条件 | 基础分 | confidence 贡献 |
|---|---|---|---|
| `explicit` | `forCard == cardId` 或 `modelId == cardId` | 100 | high |
| `preferredModelId` | hint 的 `preferredModelId == modelId` | 96 | high |
| `paramSig` | hint 与模型的 `paramSig` 非空且忽略大小写相等 | 100 | high |
| `name` | 卡侧 `names + cardId + cardName` 与模型侧 `modelId + name + entryBase` 归一化后：相等 90 / 互为前缀 84 | 90 / 84 | high |
| `name` | 仅包含（较短者长度 ≥3；前缀要求较短者长度 ≥2） | 68 | —（medium） |
| `motionGroups` | 卡侧动作组与模型动作组归一化后交集占比 ≥0.6 | `60 + round((ratio-0.6)*50)`（60~80） | — |
| `textures` | `hint.textureCount>0 && model.textures == hint.textureCount` | 单独出现时 30 | —（low） |

- 归一化：NFKC → 小写 → 去掉空白与 `_ - . / \ · ・ : ： ( ) （ ） [ ] 【 】`（与鸿蒙 `normalizeTag` 一致）。
- 多依据叠加：`score = min(100, 最高基础分 + (依据数-1)*5)`（保留鸿蒙算法；例如 preferred 96 + 名字 90 → min(100, 96+5)=100）。
- confidence：有任一 high 依据，或（依据数 ≥2 且 score ≥80）→ `high`；否则 score ≥50 → `medium`；否则 `low`。
- 没有任何依据 → 不产生候选。候选按 `score 降序 → confidence → modelId 升序` 排。
- **简化点**：与鸿蒙一致，没有实现「完整参数集合 Jaccard ≥0.8」——`live2dHint` 不带完整参数表，只有 `paramSig`；
  App 侧用 `*.cdi3.json` / `model3.Parameters` 计算签名来对齐打包器。`forCard.txt` 与目录名/卡 id 的 `explicit` 都实现。
- PMX 排除：鸿蒙自动匹配/外置外观会跳过 `card.isPmx()`；Android 没有 3D 渲染且 `CardStore.Card` 未暴露 `isPmx`，
  本批按任务口径只用「有 hint + 无内嵌 live2d + 无绑定 + 未 dismissed」判断自动匹配资格（Android 上即使卡声明了 3D `anim` 也忽略，属于既有行为）。

### 4.3 自动绑定（`Live2DBindings.autoMatchState`）

只有同时满足：卡有 `live2dHint.present`、无内嵌 `live2dEntry`、未 `dismissed`、当前无任何绑定、且
`bestAutoBind(matches)` 非空，才写入 `source="auto", confirmed=false, basis=命中依据, confidence=评分置信度, boundAt=now`。

`bestAutoBind`：第一名必须 `confidence == "high"` 且 `score >= 80`；若存在第二名，必须 `第二名.score <= 第一名.score - 10`
（**正好领先 10 分允许**；并列 / 领先 <10 分不自动绑定；`medium` / `low` 永不自动绑定）。只写 auto，不覆盖任何已有绑定。

### 4.4 合并只读 `bindings.json`（`Live2DBindings.mergeState`）

每次 `sync`：`读 App 状态 → 读只读 bindings.json → mergeState → autoMatchState → 有变化才原子写 App 文件`。

- **已有 `source=user` 或 `confirmed=true` 的绑定绝不覆盖**（即使外来条目声称 user/confirmed）。
- 被用户 `dismissed` 的卡跳过一切外来绑定（包括外来 `source=user`）；`dismissed` 只能由用户显式绑定清除。
- 外来条目的 `modelId` 必须安全且**存在于本次扫描的模型库**，否则不采用（避免悬空）。
- 外来 `source="user"` → `source=user, confirmed=true`；其余 → `source=packager, confirmed=false`（外来 `confirmed=true` 也归一为未确认）。
  外来 `boundAt` 为空时：若已有同来源、同模型绑定则保留其 `boundAt`（保证重复 sync 幂等、不无谓重写），否则补当前时间
  （这是相对鸿蒙「每次补 now」的一点小改进）。
- App 自己文件里**未确认且模型已不在库里**的 auto/packager 绑定：合并时清理（悬空）；受保护的 user/confirmed 绑定保留
  （`resolveAvatar` 会因模型不在库而不加载，UI 标红提示，模型重新放入后恢复）。
- 已有状态中的不一致（`dismissed` 卡上带受保护绑定 / 带未确认绑定）：受保护绑定优先并清除该卡 `dismissed`；未确认绑定被清掉。
- 合并写失败：不报告 merged/auto 成功，返回原磁盘状态，UI 提示；不会因为 `bindings.json` 是只读/坏文件而崩溃。

### 4.5 用户操作（`AvatarLibrary` 负责落盘）

| 操作 | 语义 |
|---|---|
| `setUserBinding`（库页点「绑定」/推荐项「绑定」） | 模型必须存在于当前扫描库；写 `source=user, confirmed=true, basis=["user"], confidence="high", boundAt=now`；清除该卡 `dismissed`。 |
| `confirmBinding`（待确认绑定点「确认使用」） | 已有 auto/packager 绑定 → 升级为 `source=user, confirmed=true`，保留原 basis 并追加 `user`、`confirmed`，保留原 confidence，`boundAt=now`，清除 `dismissed`；模型已不在库 → 失败（不改绑定）。 |
| `declineBinding`（「解除绑定」/「解除 / 暂不绑定」/「不绑定（无外观）」） | 删除绑定 + 把 cardId 加入 `dismissed`；等价于 `clearBinding`。之后不再 auto/packager，用户手动绑定会清除拒绝标记。 |

写盘失败（`writeApp` 返回 false）时，三个门面均返回 false；UI 红字提示、不更新状态、**不调用**外观重载。
`dismissed` 记录不会因为模型/卡被删除而自动清理（卡 id 集合，很小）。

## 5. 有效外观与加载

### 5.1 优先级（`resolveAvatar(card, binding, models)`，纯函数）

```
卡内嵌 live2d（card.live2dEntry 非空）  →  AvatarTarget.Embedded(cardId, entry)      // 最高；绑定即使存在也不生效
否则 有绑定且绑定的 modelId 在扫描结果  →  AvatarTarget.External(modelId, entry, binding, pendingConfirmation = !confirmed)
否则                                    →  AvatarTarget.None
```

- **未确认的 auto/packager 绑定也直接加载**（产品取舍）：库页把未确认绑定标「待确认」，提供「确认使用 / 解除 / 暂不绑定」；
  `pendingConfirmation` 只用于 UI/日志标记，不阻断加载。
- 卡内嵌卡片：库页明确写「此卡自带 Live2D 外观，外部绑定不会覆盖」，外部选择按钮不显示（禁用）；若磁盘上已有该卡片的外部绑定记录，只注明「不生效，仅保留记录」。
- 无 active 卡：库页显示「未选择角色卡：外部绑定只对角色卡生效」，不显示绑定操作，但仍可导入/扫描/看模型列表。
- 绑定指向的模型不在库 / 没有绑定：`None` → 回退默认（内置/空白）；如果之前加载过卡内/外置模型，会 `reloadBuiltinModel` 清空。

### 5.2 取景 hint（`full` / `bust`，不是模型名）

`Live2DController.reloadModel(url, hint)` 最终调用 JS `window.vits.reloadModel(url, hint)` → `setViewHint`（只认 `full` / `bust`，其它按 `bust`）。
- Embedded：沿用既有 `card.viewHint`（`full` / `bust` / `auto`，`auto` 经 JS 归一成 `bust`，与之前行为一致）。
- External：外置库没有 per-model 取景元数据，**固定传 `full`**（`reloadModelFromExternal` 默认 `full`，非 `bust` 一律归一 `full`）。
- 外置加载 URL：`https://livetts.live2d/<modelId>/<entry>`。入口的 moc3/贴图/动作按入口 URL 相对解析，自动落到同一虚拟域。

### 5.3 统一加载入口（`AvatarLoader.applyForActive(context, controller, reason, onApplied?)`）

内部单线程执行器（`livetts-avatar`）串行执行，避免快速切卡时旧解析结果后到；流程：

1. `AvatarLibrary.sync`：扫描 + 写清单（失败忽略）+ 合并只读绑定 + 自动匹配 + 原子写 App 绑定；
2. `CardStore.active` + 绑定状态 + 扫描模型 → `resolveAvatar`；
3. `Embedded → controller.reloadModelFromCard(...)`；`External → controller.reloadModelFromExternal(...)`；`None →` 仅当上次加载的不是内置状态时才 `reloadBuiltinModel`（页面初始就是内置空形象，启动时对 None 不重载整页，避免 boot→reload→boot 循环）；
4. 日志 `resolve:` / `load ...` / 结果；`onApplied` 切回主线程回调。

**所有加载点都改为调用它（MainActivity 里已无直接 `reloadModelFrom*` / `reloadBuiltinModel` 调用）：**

| 加载点 | reason 示例 | 说明 |
|---|---|---|
| 启动常驻 WebView 的 `onController` | `boot` | 首次/重建后的 WebView；控制器内部「就绪前排队」保留 |
| 设置页卡片列表点击切卡 `switchCard` | `switch card=<id|builtin>` | 仍先 `CardStore.switchTo/switchToBuiltin`（人格/台词/记忆逻辑不变），状态文案由回调更新 |
| `livetts.debug.card`（含 `builtin`） | `debug.card=<id|builtin>` | 仍先 `CardStore.switchTo*` |
| 库页绑定/确认/解除并落盘成功后 | `binding changed` | 通过 `Live2DModelsScreen(onAvatarChanged=…)` 调 helper |
| 库页扫描/导入完成后 | `binding changed` | 新模型、删除模型、合并/自动绑定都可能改变当前卡有效外观 |
| 控制器未就绪时 | — | 记 `load skipped` 日志，不崩；下次 boot/切卡会重新解析 |

`lastLoadedKey` 初始 `"builtin"`：Embedded/External 每次都下发 reload（幂等，页面重建后也能恢复模型）；None 仅当上一次不是 builtin 时才 `window.location.reload()` 清空。

### 5.4 虚拟域与安全（`VirtualLive2D.kt` + `Live2DView.kt`）

- 新 host 常量 `VirtualLive2D.HOST = "livetts.live2d"`，与既有 `livetts.card` **分开**；`livetts.card` 的代码路径/行为未改。
- `shouldInterceptRequest`：`https` 且 host 为 `livetts.live2d` → `VirtualLive2D.resolve(root, url.pathSegments)`：
  - 至少两段 `modelId` + 相对路径；
  - `modelId` 必须匹配 `^[A-Za-z0-9._-]{1,64}$` 且非 `.` / `..`；
  - 相对路径每段非空、非 `.` / `..`、不含 `/` `\` 或控制字符（URL 解码后检查）；
  - 库根/模型目录/目标文件 canonical 化后必须仍在模型目录内，模型目录 canonical 必须在库根 canonical 内（挡符号链接/跨根）；
  - 拒绝 → 404 + `LivettsAvatar` 日志（`external 404 <url> (<reason>)`，traversal/escapes 按 error 级）；文件不存在 → 404 日志；读取异常 → error 日志 + 404；
  - 成功：MIME 沿用 `mimeFor`（`.moc3`=application/octet-stream、`.json`=application/json、`.png`、`.webp` 等）、
    `Access-Control-Allow-Origin: *`、`Cache-Control: no-cache`、200 OK、`FileInputStream`。
- 纯函数 `VirtualLive2D.buildUrl(modelId, entry)` 与 `resolve` 用同一套 id/段校验；对 entry 做 `URI.toASCIIString()` 百分号编码（空格/中文文件名安全）；
  拒绝空 entry、前导 `/` 或 `\`、`..`/`.`/空段/反斜杠。`Live2DController.reloadModelFromExternal` 入口 URL 不合法时记日志并回调 `false`，不调用 JS。
- 虚拟域请求全部由 WebView 拦截器读盘，**不发网络请求**。

## 6. SAF 导入（「导入模型文件夹…」）

UI：`rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree())`（不申请持久化 URI 权限，导入即复制）。
SAF 读取用 Android 框架 `DocumentsContract` + `ContentResolver`（`SafImportReader`），**没有新增依赖**（不直接依赖 `documentfile`）。
导入核心 `Live2DImporter` 是纯 Kotlin：`ImportTreeReader` 由 `SafImportReader` 与单测 fake 实现。

### 6.1 选择规则

- 用户选一个文件夹（`treeName` = 所选文件夹显示名）：
  1. 所选文件夹**第一层直接**有 `*.model3.json` → 把整个文件夹当作一个模型导入（`sourceDir=""`，包含其所有子目录文件）；
  2. 否则看第一层的**直接子目录**：某个子目录第一层直接有 `*.model3.json` → 每个这样的子目录各作为一个模型导入；
  3. 都没有 → 明确报错「这个文件夹里没有 .model3.json 模型」，不复制任何文件。
- 根有 model3 时**不会**再逐个导子目录（整棵树算一个模型）。

### 6.2 modelId、重名与原子性

- `sanitizeModelId(raw, salt=raw)`：只保留 `[A-Za-z0-9._-]`，去掉开头 `.`，截到 64 字符；清洗后为空 / `.` / `..` / 不合法 → `model_<sha1(raw + "|" + salt) 前 8 位 hex>`
  （同一次导入 salt = 所选文件夹名；稳定可复现）。例：`"My Model!" → "MyModel"`，`"中文模型" → "model_xxxxxxxx"`，`"A B"` 与 `"AB"` 都 → `"AB"`（同批重名时后一个报错）。
- **目标 `<库根>/<modelId>/` 已存在 → 不覆盖**：该模型失败，提示「模型目录 <id> 已存在，未覆盖（请先删除或重命名后重试）」；其他模型继续。
  同一次选择里清洗后 modelId 重复 → 后一个失败（「模型目录名重复」）。UI 不提供覆盖/删除按钮；删除请用文件管理/adb。
- 每个模型：先完整计划（读目录树、统计文件数/大小），再复制到库根下隐藏暂存目录 `.tmp-import-<modelId>-<nowMs>-<index>/`；
  所有文件成功、校验第一层存在 `*.model3.json`、目标仍不存在后 `renameTo(<modelId>)`；任何失败删除暂存目录，**不留半个模型**。
  多模型选择时逐个原子：已成功的保留，失败的列原因。
- 限制（`ImportLimits` 默认值）：单模型文件数 4096；单模型总大小 1 GiB；目录深度 12（根下文件深度 1）；单次最多 16 个模型；
  **复制时按实际读取字节再次计数**（不信任 provider 报的大小，超限立即中止并清理）。
- 防路径穿越：每个显示名必须是安全单段（非空、非 `.`/`..`、不含 `/` `\` 控制字符），否则该模型整体失败；每个目标 canonical 必须在暂存目录内；读取端逐段按名字查子项，不拼系统路径。
- 读取失败 / `openInputStream` 返回 null / 复制中断：该模型失败并清理，不抛出到 UI 线程。
- 后台线程：`Thread("livetts-live2d-import")`；进度 `正在导入 done/total：<标签>…` 经主线程 Handler 更新；成功后在同一后台线程 `AvatarLibrary.sync` 并刷新 UI，再触发 `onAvatarChanged`。
- 结果文案：成功列表（modelId、文件数、字节数）；失败列表（逐个原因）；全局错误（如没有 model3）——失败/错误红字显示；`LivettsAvatar` 日志 `ui import: imported=… failed=… errors=…`（失败再加一条 `ui import failed` 警告）。

## 7. UI（设置 → 角色形象 → Live2D 模型库）

- 入口：设置页「角色形象」卡片内新增 **「Live2D 模型库」**（`BasicComponent`，副标题「外置 Live2D 模型：导入模型文件夹、重新扫描、为当前角色卡绑定或解除外观」），位于动画流畅度控件上方。
- 另在「能力总览」→「语音与互动」顶部新增同名链接行（`LinkRow`，只作能力/位置说明与跳转，不是开关；状态不显示）。两处入口都进入同一个 `Screen.Live2DModels`。
- 新三级页 `Screen.Live2DModels`（`parent=Settings`，返回键回设置；`RestorePolicy.RESTORABLE_SCREENS` 已同步加入，启动恢复开关可恢复它）。
  文件 `ui/Live2DModelsScreen.kt`（Miuix Scaffold/SmallTopAppBar/Card/SmallTitle/Button/TextButton，风格同 PersonaEdit / CapabilityOverview）。
- 页面内容（自上而下，可滚动）：
  1. 状态/结果条（蓝/红；扫描、导入、绑定成功或失败）；
  2. 模型库位置卡：真实绝对路径（等宽字体）、外部/私有回落标记、放置说明 + Android/data 访问提示 +「卡内嵌 > 绑定模型 > 无」优先级与「卡内模型优先」说明；
  3. 按钮行：「导入模型文件夹…」（SAF）与「重新扫描」（均主线程外执行，处理中显示「处理中…」）；
  4. 「当前角色卡绑定」：
     - 无 active 卡 → 未选择角色卡说明，不提供绑定操作；
     - 有内嵌 live2d → 明示卡内模型优先、外部绑定不覆盖/不生效；不渲染外部选按钮（禁用选择）；有已保存外部绑定时注明「不生效，仅保留记录」；
     - 无内嵌：显示卡内 `live2dHint` 摘要（别名/动作组/参数指纹前 18 字符/贴图数/推荐模型），无 hint 时说明可手动选；
       当前绑定行（模型名、modelId、来源 `用户选择 / 自动匹配 / bindings.json`、已确认/待确认、依据/置信度；绑定模型不在库时红字提示）；
       「确认使用」（仅待确认且模型在库时）与「解除绑定 / 解除 / 暂不绑定」/「不绑定（无外观）」；
       「推荐（来自卡内 Live2D 线索）」：按评分列出前 5 个候选（模型名/id、分数、置信度、依据），每项可「绑定」/「确认」/「已绑定」；
       说明自动匹配只在 high 且唯一领先 ≥10 分（或唯一候选）时写待确认绑定；
  5. 「模型库（N）」：每模型一行卡片（`●/○` + 名称/id + 「绑定」/「已绑定」按钮（仅当有 active 且无内嵌卡时可选）；
     入口文件名、贴图数、动作组、moc 版本、大小、参数签名、forCard.txt 显式线索、被哪些角色卡绑定（含 user/auto/packager））；
     空库 → 明确空态与导入指引（支持单模型目录或上一级多模型目录）；
  6. 「已跳过的目录（M）」：每个坏目录的名称与原因（红字）；
  7. 底部说明：绑定保存在 App 私有 `live2d_bindings.json`，库根 `bindings.json` 只作只读输入；不联网。
- 操作后：绑定写盘成功 → 更新状态、调用 `onAvatarChanged()`（MainActivity 里 `AvatarLoader.applyForActive(..., "binding changed")` 即时重载当前外观）→ 日志；失败 → 红字，不重载。
- 调试：`livetts.debug.screen` 新增别名 `live2dmodels` / `live2d` / `avatar` / `library` → `Screen.Live2DModels`（仅 debuggable 生效）。
- 「能力总览」页仅新增上述模型库链接行；既有开关（语音朗读/首次提示/触摸互动/恢复上次页面）的读写逻辑未改动。

## 8. 日志（tag = `LivettsAvatar`）

`adb logcat -s LivettsAvatar`（可再加 `LivettsLive2D` 看 WebView/JS 的 reload 细节）。主要日志行：

| 阶段 | 示例 |
|---|---|
| 库根 | `library root ready: /storage/emulated/0/Android/data/com.livetts.android/files/live2d`（启动） |
| 扫描汇总 | `scan: root=… models=2 skipped=1 ids=[hk416_full, sample]` |
| 扫描跳过/坏清单 | `scan: 跳过目录 broken：model3.json 解析失败：…`；`scan: models.json 解析失败（按无清单继续）：…` |
| 清单写失败 | `models: models.json 写入失败（不影响扫描/绑定）` |
| 同步汇总 | `sync: modelsWritten=true merged=1 auto=1 saved=true error=none` |
| 合并只读表 | `binding merge: merged=1 from bindings.json (read-only)` |
| 自动匹配 | `binding auto: <cardId>→<modelId> source=auto confirmed=false` |
| 用户绑定 | `binding card=<cardId> model=<modelId> source=user confirmed=true basis=user persisted=true` |
| 确认待确认绑定 | `binding card=<cardId> model=<modelId> source=user confirmed=true (confirmed pending binding) persisted=true` |
| 解除/不绑定 | `binding card=<cardId> removed=true dismissed=true source=declined persisted=true` |
| 解析结果 | `resolve: reason=boot card=<id|none> target=Embedded|External|None detail=…`（None 会说明 no active card / no binding / bound model not in library） |
| 外置加载 | `load external: reason=… card=… model=… url=https://livetts.live2d/<modelId>/<entry> hint=full pendingConfirmation=true` |
| 控制器 | `reloadModelFromExternal: url=https://livetts.live2d/<modelId>/<entry> hint=full` |
| 加载回调 | `load external result: model=<modelId> ok=true`（`ok` 是 JS `reloadModel` 的同步返回值，表示已接受重载；实际加载成功还要看 `LivettsLive2D` 的 JS 日志 `reload-ok`） |
| 清除回内置 | `load none: reason=… reload page -> builtin (clears previous card/external model)`；`load none result: builtin restored ok=true` |
| 外置请求失败 | `external 404 https://livetts.live2d/<...> (<reason>)`（路径穿越为 error 级）；`external read failed: …` |
| 绑定文件坏/写失败 | `bindings: 绑定文件解析失败（按空绑定继续）：…`；`bindings: 绑定文件写入失败：…` |
| 导入结果 | `ui import: imported=[sample(12f,345B)] failed=[] errors=[]`；失败另有 `ui import failed: […]` |
| 绑定失败（未落盘） | `binding: reject card=… model=… (model not in library)`；`persisted=false` |

## 9. 与鸿蒙 2.0.1 的差异 / 已知限制

1. **路径与存储**：不使用 `Download/com.livetts.app/live2d/`（Android 分区存储）；库根为 App 专属外部目录 `getExternalFilesDir(null)/live2d`，不可用时回落私有 `filesDir/live2d`。
   Android 11+ 部分文件管理器无法访问 `Android/data` → 用库页 SAF 导入，或 adb / 桌面工具放入。
2. **绑定文件位置**：`filesDir/live2d_bindings.json`，不是鸿蒙的 `files/cards/index.json`；Android 不维护 `avatarBinding` 于 index（无 index.json）。
   应用绑定文件额外带 `live2d` 别名字段、`version:1`；读取容错更宽松（逐条跳过坏条目）。
   不读取鸿蒙资源根目录的旧兜底文件 `<资源根>/live2d_bindings.json`（Android 的只读输入只有 `<live2d>/bindings.json`）。
   若外部存储 `getExternalFilesDir(null)` 在运行中从不可用恢复为可用，库根会从 `filesDir/live2d` 切到外部目录，两者不合并（极少数设备场景；库页顶部显示当前实际路径）。
3. **未做卡片页外观行与切卡未确认弹窗**：模型库页集中展示/操作；未确认 auto/packager 绑定**直接生效**（按「可用绑定」处理），不会在切卡时弹窗询问；
   未确认卡片在使用外观时没有任何阻断提示（仅库页标「待确认」）。「暂不绑定」只通过库页「解除 / 暂不绑定」或「不绑定（无外观）」完成。
4. **未做外部绑定在卡片列表上的摘要**：设置页卡片列表只显示已有卡片/切卡，不显示「外观：…」行；是否绑定需进「Live2D 模型库」。
5. **未做模型删除/重命名/覆盖导入**：同名目标明确失败，不覆盖；删除/改名请用系统文件管理或 adb。重命名/删除后需点「重新扫描」。
6. **无持久化 SAF 权限/不直接以 SAF 目录为库根**：导入即复制；取消/失败不留半个目录。
7. **外置取景 hint 固定 `full`**：库没有 per-model `viewHint` 元数据；卡内模型仍用 `card.viewHint`。若需要 bust，后续可扩展 models.json 字段。
8. **不校验 v3 卡内嵌 Live2D**：Android `CardStore` 仍按既有规则接受 v1–v3 内嵌 live2d 的卡；有效外观解析始终让内嵌优先（本批未改卡校验，避免破坏既有卡兼容）。
9. **PMX 排除未实现**：Android 不渲染 PMX/3D；自动匹配资格按任务四条判断（见 §4.2），没有鸿蒙的 `isPmx()` 门。
10. **不扫描第二层模型**：只识别库根第一层子目录，入口只取模型目录第一层第一个 `*.model3.json`；不会递归把 `live2d/a/b/` 当模型。
11. **不监控文件变化**：库页进入时自动同步一次；外部放入/删除文件后需点「重新扫描」（或重新进页/重启 App 触发 sync）。
12. **自动匹配/合并仅在高置信且领先 ≥10 分**；并列/低置信只在卡片绑定区的「推荐」列表出现（最多前 5 个），全部模型仍在下方列表可手动选。
13. **`models.json` 是缓存清单**：可删；打包器预写的 `models.json` 中 `name/params/paramSig/textures/mocVersion/source` 会保留，`motionGroups` 以实际扫描优先（扫不到时回退清单值）。`forCard.txt` 仍来自模型目录。
14. **绑定文件写失败不重试队列**：返回 false/红字，用户重试；不会在后台悄悄覆盖或回滚成成功。`models.json` 写失败只提示不影响绑定。
15. **测试边界**：JVM 单测覆盖纯数据层（扫描/匹配/绑定合并/自动匹配/解析/虚拟域路径校验/导入复制与清理）与 RestorePolicy 白名单；
    **未**在真机/模拟器执行（按任务约束）；SAF 系统选择器、真实 WebView 加载、权限/路径 UI、中文文件名编码后的实际读取需 lead 在真机/模拟器验收。
16. **Android 测试/构建**：仅现有依赖；未新增第三方依赖；未改 `assets/live2d/lib/*`、`compat.js`、verName（仍 1.0.1）。

## 10. 构建与单测

```powershell
$env:JAVA_HOME='<jdk-21 路径>'
gradlew.bat assembleDebug -PlivettsSourceRoot=<鸿蒙只读资源目录> --console=plain
gradlew.bat test --console=plain
```

- 基线：assembleDebug 通过（约 224.45 MB）；`test` = 896 项 / 0 失败 / 2 跳过（448×2）。
- 本批：新增 7 个单测类、82 个测试方法（`Live2dHintTest` 7、`Live2DLibraryScanTest` 13、`Live2DMatchTest` 16、`Live2DBindingsTest` 20、`Live2DAvatarTest` 4、`VirtualLive2DTest` 7、`Live2DImporterTest` 15；debug/release 各跑一遍）。
- 本批实测：`test` = **1060 项 / 0 失败 / 2 跳过**（debug 530 + release 530，各 1 跳过为既有用例）；`assembleDebug` 通过，APK **224.45 MB**（与基线一致）。

## 11. lead 验收步骤（真机/模拟器 + logcat）

> 以下命令里的 `com.livetts.android` 是 applicationId；debug 包可用 `run-as`。验收前请先确认按任务约束由 lead 自行操作设备（本批开发未使用 adb/模拟器）。

### 11.1 准备测试模型

- 必须使用**真实可用的 Cubism 3/4 模型目录**（含第一层 `xxx.model3.json`，以及它引用的 `.moc3`、贴图、物理/动作，以及可选 `*.cdi3.json`）才能验收 WebView 真正渲染；仅造一个空 JSON 只能验收扫描/UI/绑定/日志，不能渲染。
  可从合法的公开 Cubism 示例模型或测试资产生成/复制一个目录，例如重命名/整理为：
  ```
  sample_model/
    sample.model3.json     ← FileReferences.Moc / Textures / Motions / 可选 Parameters
    sample.moc3
    textures/…
    sample.cdi3.json       ← 可选（用于 paramSig 匹配）
    forCard.txt            ← 可选，内容例如 hk416（某张卡 id，用于 explicit 线索）
  ```
- 没有真实模型时，可先用一个含 `{"FileReferences":{"Moc":"m.moc3","Textures":[],"Motions":{}}}` 的 `m.model3.json` 验收库页扫描/绑定/日志（加载会在 JS 报模型错误，`LivettsLive2D` 日志可见；此时不要把它当成渲染验收）。
- 角色卡：用一张已导入的、**无内嵌 live2d** 的 v3 卡（带 `live2dHint` 更好），或切回 builtin / 仅有台词库的卡。内嵌卡用于验证「卡内优先、外部不生效」。

### 11.2 放置/导入模型

方法 A（推荐，SAF，无文件管理器权限问题）：
```powershell
adb push sample_model /sdcard/Download/sample_model
# 打开 App → 设置 → 角色形象 → Live2D 模型库 → 导入模型文件夹… → 选择 Download/sample_model
# 或选择包含多个模型子目录的上一级文件夹（只导入第一层子目录里直接含 *.model3.json 的目录）
```
方法 B（adb 直接放入 App 专属外部库根）：
```powershell
adb shell mkdir -p /sdcard/Android/data/com.livetts.android/files/live2d
adb push sample_model /sdcard/Android/data/com.livetts.android/files/live2d/sample_model
# 若 adb push 被设备策略拒绝，改用方法 A；debug 包也可先 push 到 /data/local/tmp 再由 run-as（app uid）
# 复制到 App 专属外部库根；若设备仍拒绝，用方法 A（SAF 导入）最稳：
adb push sample_model /data/local/tmp/sample_model
adb shell run-as com.livetts.android sh -c 'mkdir -p /sdcard/Android/data/com.livetts.android/files/live2d && cp -r /data/local/tmp/sample_model /sdcard/Android/data/com.livetts.android/files/live2d/sample_model'
```
方法 C：`adb shell run-as com.livetts.android ls files/live2d` 可核对（外部库根也可用 `adb shell ls /sdcard/Android/data/com.livetts.android/files/live2d` 核对）。随后在库页点「重新扫描」。

清空旧状态（debug 包）：
```powershell
adb shell run-as com.livetts.android sh -c 'rm -f files/live2d_bindings.json'
adb shell am force-stop com.livetts.android
adb logcat -c
```

### 11.3 启动与日志断言

```powershell
adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.screen live2d
# 若隐私闸门/首次引导拦着，先按既有流程完成同意；debug.screen 只在 MAIN 阶段处理
adb logcat -s LivettsAvatar LivettsLive2D
```
期望至少看到：
- `library root ready: /storage/emulated/0/Android/data/com.livetts.android/files/live2d`（若外部存储不可用则是 files/live2d 并 UI 标「App 私有目录回落」）；
- `scan: root=… models=<N> skipped=<M> ids=[…]`；
- `sync: modelsWritten=true merged=… auto=… saved=true error=none`；
- `resolve: reason=boot card=<activeId> target=Embedded|External|None detail=…`；
- 绑定 auto/packager 时：`binding auto: <cardId>→<modelId> source=auto confirmed=false` 或 `binding merge: merged=… from bindings.json (read-only)`；
- 加载外部模型时：`load external: … url=https://livetts.live2d/<modelId>/<entry> hint=full pendingConfirmation=…`、`reloadModelFromExternal: url=… hint=full`、`load external result: model=… ok=true`；
  真正加载成功看 `LivettsLive2D` 的 `JS D: [vits] reload-ok`；失败看 `JS E: … 换模型失败` / `external 404 …`；
- 如果 active 卡自带 live2d：`target=Embedded`，`load embedded: … url=https://livetts.card/<cardId>/<entry> hint=<viewHint>`，外部绑定不生效。

### 11.4 绑定/确认/解除验收

1. 库页顶部应显示真实绝对路径、模型库列表（name/modelId/entry/贴图数/动作组/moc 版本/大小/参数签名/forCard/被绑定卡）。
2. 选择无内嵌卡：点某模型「绑定」→ 页面该模型变 `●` 并显示「当前绑定：…（… · 用户选择 · 已确认 · …）」；日志 `binding card=… model=… source=user confirmed=true … persisted=true` + `resolve: reason=binding changed … target=External …` + `load external: …`。
   检查 `adb exec-out run-as com.livetts.android cat files/live2d_bindings.json`：`version:1`、`bindings.<cardId>.source="user"`、`confirmed=true`、`dismissed` 不含该卡。
3. 把 `bindings.json` 写入 `live2d/`（只读测试）：例如 `{"version":1,"bindings":{"<另一张无内嵌且无既有绑定的卡id>":{"modelId":"sample_model","source":"packager","confidence":"high","basis":["bindings.json"]}}}`；
   重新扫描/重启：日志 `binding merge: merged=1 from bindings.json (read-only)`；库页该卡绑定标「bindings.json · 待确认」；若为当前卡，日志 `pendingConfirmation=true` 且**直接加载**（预期行为）。确认该只读文件内容未被 App 改写。
4. 切到该卡（已合并 packager 待确认）：库页点「确认使用」→ 变「用户选择 · 已确认」；日志含 `(confirmed pending binding)`，绑定文件 source=user/confirmed=true。
5. 点「解除绑定」/「不绑定（无外观）」→ 绑定从文件删除，`dismissed` 含该卡；日志 `removed=true dismissed=true source=declined persisted=true`；当前外观回退（若之前是外置/卡内模型，`load none: … reload page -> builtin …`；如果本就在内置状态则 `keep builtin`）。
   再点「重新扫描」/重启：该卡不会被自动绑定回来（仍可用下方模型列表手动重选，重选后 `dismissed` 清除）。
6. 内嵌 live2d 的卡：库页应显示「此卡自带 Live2D 外观…外部绑定不会覆盖」且模型行没有「绑定」按钮；日志 `target=Embedded`。
7. 无 active 卡：显示「未选择角色卡：外部绑定只对角色卡生效…」，没有绑定按钮，不写绑定。
8. 切卡（设置页卡片列表 / `--es livetts.debug.card <id|builtin>`）：观察 `resolve: reason=switch card=…` / `resolve: reason=debug.card=…` 及相应 load；台词/人格/记忆仍按既有逻辑切换（本批未改 `switchTo` 相关）。

### 11.5 导入验收

- `导入模型文件夹…` 选单模型目录（第一层有 `*.model3.json`）：成功提示 `导入成功：<modelId>（N 个文件，X MB）`，库根出现 `<modelId>/`，无 `.tmp-import-*` 残留；列表/`scan:` 日志出现该模型。
- 选上一级目录（含多个模型子目录）：逐个导入；其中一个重名（已存在同名 `<modelId>/`）时，该模型红字失败且原有目录内容不变，其余成功；无 model3 的文件夹 → 红字「这个文件夹里没有 .model3.json 模型」。
- 选非模型目录/权限失效/取消：无残留目录，提示取消或失败原因；坏 `models.json` 在库根时扫描仍成功并提示警告日志。
- 扫描坏目录：放一个坏 JSON 的模型目录（有 `.model3.json` 但内容坏）→ 库页「已跳过的目录」列出原因，日志 `scan: 跳过目录 …：model3.json 解析失败…`。

### 11.6 虚拟域安全与回归

- `VirtualLive2DTest` 覆盖：非法 modelId/`.`/`..`/空段/反斜杠/绝对路径段/编码穿越/符号链接逃逸均拒绝，`buildUrl` 编码空格/中文。运行时若模型3 引用了不存在的资源，logcat 应出现 `external 404 https://livetts.live2d/...`，不会崩。
- 回归：既有内嵌 live2d 卡通过 `https://livetts.card/...` 加载（`LivettsLive2D` 日志不变）；气泡/TTS/合规/开关/人格 override 未被本批修改；版本号仍 1.0.1。
