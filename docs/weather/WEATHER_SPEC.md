# 天气功能规格（WEATHER SPEC）

> 状态：P0 交付物（A5），2026-12-11
> 依据：`docs\PLAN.md` §2.1（用户决定做天气）+ `<assets-dir>\KNOWLEDGE.md` §12（鸿蒙侧为什么放弃）。
> 本文只定义**产品语义与接口形状**，不写 Android 实现代码（`app\` 归 A1/A4）。
> 联网行为的约束见 `docs\network\NETWORK_POLICY.md`（NET-01 / NET-02）。

---

## 0. 为什么鸿蒙侧放弃了，而我们能做

| 项 | 鸿蒙侧（已结案） | Android 侧（本项目） |
|---|---|---|
| 数据来源 | 只能用 `@kit.WeatherServiceKit` 官方接口 | 可用任意开放 HTTP API |
| 卡点 | `1011900001 Capability is not configured`；华为工单明确**未对第三方开放**；Profile 里没有 weather 能力（`app-services-capabilities` 只有 iap） | **不存在这个卡点**。开源分发、不走应用商店、不受"纯单机免备案"约束 |
| 现状 | `weather.txt = off`，App 不请求定位、不调天气；被问天气时角色说"看不见外面" | 用户同意披露后即可查询 |

**必须继承的硬规矩**（鸿蒙侧踩出来的，Android 不要重犯）：

1. **拿不到就返回空，绝不编造**。失败时让角色说"看不见外面"，而不是给一个假温度。
2. **不能回"正在查"却不查**（假承诺会让用户一直等）。
3. **模型不知道真实天气**，所以天气**不能交给 LLM 生成** —— 命中意图就直接用代码生成的台词回（鸿蒙侧的设计原则："能力靠代码，人格靠模板"）。
4. **给 TTS 的日语里不许出现阿拉伯数字**（端侧 G2P 会把数字整个丢掉，实测 `0時11分。` -> `.`）。温度必须写成假名。
5. **天气默认关**时也必须是完整可用的角色伴侣。

> 注：任务书提到的 `<assets-dir>\entry\src\main\ets\services\WeatherService.ets`（含 `jaFromType`）
> **在现有工程里已不存在** —— 天气功能结案时整个服务被删除了，`IntentRouter.route()` 现在只有
> 一个"看不见外面"的固定分支（`IntentRouter.ets` L157-168）。所以本文的映射表**不是照抄**，
> 而是按 Open-Meteo 实际返回的 WMO 现象码重建的（§4），并沿用鸿蒙版的台词风格与硬规矩。

---

## 1. 实测证据（这是唯一能证明"真的能用"的东西）

### 1.1 测试条件

| 项 | 值 |
|---|---|
| 时间 | 2026-12-11 21:55~22:00（Asia/Shanghai） |
| 客户端 | Windows PowerShell 7（`Invoke-RestMethod`） |
| 代理 | **无**。`netsh winhttp show proxy` = `Direct access (no proxy server)`；`HTTP_PROXY`/`HTTPS_PROXY`/`ALL_PROXY` 均为空 |
| UA | `liveTTS-Android/0.1 (weather probe)` |
| API key | **无**（Open-Meteo 免费层不需要 key） |

### 1.2 请求 1：东京实况（首次，含 DNS+TLS 握手）

```
GET https://api.open-meteo.com/v1/forecast
    ?latitude=35.6762&longitude=139.6503
    &current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,
             precipitation,rain,snowfall,weather_code,cloud_cover,wind_speed_10m
    &timezone=auto
```

**耗时 1688 ms**（冷启动首包）。返回原文（压缩为一行，其余未改动）：

```json
{"latitude":35.7,"longitude":139.625,"generationtime_ms":0.17583370208740234,
 "utc_offset_seconds":32400,"timezone":"Asia/Tokyo","timezone_abbreviation":"GMT+9","elevation":37.0,
 "current_units":{"time":"iso8601","interval":"seconds","temperature_2m":"°C",
   "relative_humidity_2m":"%","apparent_temperature":"°C","is_day":"",
   "precipitation":"mm","rain":"mm","snowfall":"cm","weather_code":"wmo code",
   "cloud_cover":"%","wind_speed_10m":"km/h"},
 "current":{"time":"2026-12-11T22:45","interval":900,
   "temperature_2m":9.0,"relative_humidity_2m":93,"apparent_temperature":8.1,"is_day":0,
   "precipitation":0.00,"rain":0.00,"snowfall":0.00,"weather_code":2,
   "cloud_cover":67,"wind_speed_10m":2.6}}
```

### 1.3 请求 2~6：北京实况（连续 5 次，测稳定性）

```
latitude=39.9042&longitude=116.4074，其余参数同上
```

| 次数 | 耗时 |
|---|---|
| 1（冷） | 1610 ms |
| 2 | 266 ms |
| 3 | 271 ms |
| 4 | 269 ms |
| 5 | 262 ms |

**中位数 269 ms，最快 262 ms，最慢（含握手）1610 ms。** 热连接下延迟远低于我们的 12 s 超时预算。

第 5 次返回（**这一条同时验证了负温度这个边界**）：

```json
{"latitude":39.89455,"longitude":116.35983,"generationtime_ms":0.1550912857055664,
 "utc_offset_seconds":28800,"timezone":"Asia/Shanghai","timezone_abbreviation":"GMT+8","elevation":47.0,
 "current_units":{...,"snowfall":"cm","weather_code":"wmo code",...},
 "current":{"time":"2026-12-11T21:45","interval":900,
   "temperature_2m":-7.7,"relative_humidity_2m":78,"apparent_temperature":-11.3,"is_day":0,
   "precipitation":0.00,"rain":0.00,"snowfall":0.00,"weather_code":0,
   "cloud_cover":2,"wind_speed_10m":2.2}}
```

### 1.4 请求 7：城市名反查（同一主机族，另一个 host）

```
GET https://geocoding-api.open-meteo.com/v1/search?name=Tokyo&count=2&format=json
```

**耗时 1641 ms（冷）/ 312~316 ms（热）**，返回：

```json
{"results":[
  {"id":1850147,"name":"Tokyo","latitude":35.6895,"longitude":139.69171,"timezone":"Asia/Tokyo",
   "country":"Japan","admin1":"Tokyo","population":8336599,...},
  {"id":2093685,"name":"Tokyo","latitude":-8.4,"longitude":147.15,
   "country":"Papua New Guinea","admin1":"Central Province",...}],
 "generationtime_ms":0.13160706}
```

### 1.5 从上面能直接读出的四个结论

1. **可用**：同一个请求连续 5 次全部 200，字段齐全，无 key、无代理、无登录。
2. **服务端会把坐标吸附到模型格点**：请求 `35.6762 / 139.6503`，返回 `35.7 / 139.625`；请求 `39.9042 / 116.4074`，返回 `39.89455 / 116.35983`。
   → **请求坐标的精度高到超过格点分辨率没有意义**，这正好为"出网前四舍五入到 0.1 度"（NETWORK_POLICY §5）提供了技术依据，不是纯粹的隐私妥协。
3. **单位有坑**：`snowfall` 是 **cm**，`precipitation` / `rain` 是 **mm**（见 `current_units`）。混用会把"1 cm 雪"说成"1 mm"。
4. **`interval` = 900 秒**：模型 15 分钟才更新一次，所以缓存 30 分钟完全不影响新鲜度（§6）。

---

## 2. 数据源选型

### 2.1 候选对比

| 数据源 | 免费 | 需 key | 商用 | 许可 / 归属 | 实测结论 |
|---|---|---|---|---|---|
| **Open-Meteo**（首选） | 是 | **否** | **否**（免费层限定非商业；有付费档） | 数据 CC BY 4.0，**必须在展示处放链接** | **采纳**，见 §1 |
| wttr.in（次选） | 是 | 否 | 未明确 | 数据来自第三方，许可页面不清晰 | 可用但**慢**：`https://wttr.in/Tokyo?format=j1` 实测 **6756 ms**、39 KB；无 SLA，不建议做主力 |
| OpenWeatherMap | 是（限额 1000 次/天） | **是** | 付费 | 自有条款 | 需要注册与 key → 违背"clone 下来就能用"的目标，**否决** |
| 和风天气 / 心知 | 部分 | 是 | 付费 | 国内商用条款 | 同 OWM，且引入国内合规问题，**否决** |

### 2.2 Open-Meteo 的条款要点（原文摘要）

- 免费层限额：**< 10,000 次/天、5,000 次/小时、600 次/分钟**，按 IP + 应用限制。
- 免费层**仅限非商业用途**。定义（官方举例）：无订阅、无广告的私人/非营利应用算非商业；
  有订阅或有广告算商业。
  → **本项目符合**（开源、无广告、无订阅、无内购），但**不能**拿去上架卖钱或加广告，否则需要买订阅。
- 数据许可 **CC BY 4.0**，且官方明确要求：
  > "You must include a link next to any location Open-Meteo data are displayed"
  > 示例：`<a href="https://open-meteo.com/">Weather data by Open-Meteo.com</a>`
- 城市反查的数据来自 **GeoNames**（也是 CC BY 4.0），同样要署名。

**落地要求（必须做，不是建议）**：

1. 天气卡片底部一行小字 + 可点链接：`データ提供: Open-Meteo.com`（或 `Weather data by Open-Meteo.com`）。
2. `docs\release\THIRD_PARTY_NOTICES.md` 里登记 Open-Meteo（CC BY 4.0）与 GeoNames（CC BY 4.0）。
3. 如果将来加广告/内购，**必须**先改成付费订阅 API 或换数据源（这会同时触发 PLAN §2.1 的联网政策变更流程）。

### 2.3 城市反查的实测限制（会直接决定 UI 怎么写）

对同一个接口，用不同语言的城市名实测：

| 输入 | 结果数 | 说明 |
|---|---|---|
| `Tokyo` | 2 | 正常 |
| `Osaka` | 2 | 正常 |
| `%E6%9D%B1%E4%BA%AC`（東京，正确 UTF-8 百分号编码） | **0** | **查不到** |
| `%E5%A4%A7%E9%98%AA`（大阪） | **0** | 查不到 |
| `%E5%8C%97%E4%BA%AC`（北京） | **0** | 查不到 |
| `%E4%B8%8A%E6%B5%B7`（上海） | **0** | 查不到 |

**结论**：该接口的 name 索引**不覆盖中日汉字**，只认拉丁转写。
所以"用户手填城市"不能只做一个输入框了事，必须二选一（推荐两个都做）：

- **A（推荐）内置城市表**：随应用带一份 `cities.tsv`（`汉字名 / 假名 / 罗马字 / lat / lon`），
  本地模糊匹配，**零网络、零权限、零延迟**，覆盖日本主要城市 + 中国省会 + 常见海外城市（500~2000 条足够）。
- **B 在线查找**：输入框旁写明"请用英文/罗马字，例如 Tokyo、Osaka"，只有点到"查找"才发请求。

---

## 3. 需要哪些字段

### 3.1 必须（缺一个功能就不成立）

| 字段 | 用途 | 单位/类型 | 来源字段 |
|---|---|---|---|
| 当前气温 | 说"现在几度" | °C，**先四舍五入到整数** | `current.temperature_2m` |
| 天气现象码 | 决定说什么（晴/雨/雪/雷） | WMO 码，整数 | `current.weather_code` |
| 是否有降水 | "记得带伞" | mm > 0 | `current.precipitation` |
| 是否下雨 | 带伞提示 | mm | `current.rain` |
| 是否下雪 | 防寒/带伞提示 | **cm**（注意！） | `current.snowfall` |

### 3.2 可选（有就用，没有不许编）

| 字段 | 用途 | 单位 | 来源字段 |
|---|---|---|---|
| 体感温度 | "体感零下十一度"（比气温更有体感） | °C | `current.apparent_temperature` |
| 湿度 | 中暑/干燥提示 | % | `current.relative_humidity_2m` |
| 昼夜 | 选"早上好"/"晚上"语气 | 0/1 | `current.is_day` |
| 云量 | 可选描述"云挺多" | % | `current.cloud_cover` |
| 风速 | 可选描述"风大" | km/h | `current.wind_speed_10m` |
| 观测时刻 | 卡片上显示"21:45 观测" | ISO 本地时间 | `current.time` |
| 时区 | 把 `current.time` 解释成本地时间 | 秒 | `utc_offset_seconds` |

**明确不要的字段**（少发一点就少一点问题，也少一点流量）：
逐小时、多日预报、分钟级降水、预警、空气质量、花粉/紫外线指数。
理由：鸿蒙侧实测"不设 `limitedDatasets` 会返回全量、慢且更容易整体失败"——同一条经验适用于任何 API：
**只请求你真正会用的字段**。

---

## 4. 现象码 → 日语台词映射

### 4.1 数字处理铁律（先看这条，否则表里全是错的）

端侧 G2P **会丢掉阿拉伯数字**（实测 `0時11分。` 只剩 `.`），所以：

- 给 TTS 的日语里**一个阿拉伯数字都不许有**，温度必须写成**假名**。
- 摄氏度符号 `°C` / `℃` 一样不许出现。

假名数字（沿用 `IntentRouter.ets` L51-63 的 `jaNum`，0~99）：

| 数 | 假名 | 数 | 假名 |
|---|---|---|---|
| 0 | ゼロ | 10 | じゅう |
| 1 | いち | 11 | じゅういち |
| 2 | に | 15 | じゅうご |
| 3 | さん | 20 | にじゅう |
| 4 | よん | 25 | にじゅうご |
| 5 | ご | 30 | さんじゅう |
| 6 | ろく | 40 | よんじゅう |
| 7 | なな | 41 | よんじゅういち |
| 8 | はち | 99 | きゅうじゅうきゅう |
| 9 | きゅう | 负数 | `マイナス` + 绝对值 |

- 温度取整规则：**四舍五入到整数**（-7.7 -> -8，9.0 -> 9，-0.4 -> 0）。避免"负零"：取整后为 0 时不加 `マイナス`。
- 实测样例：北京 `-7.7` -> `マイナスはち`，东京 `9.0` -> `きゅう`。

### 4.2 映射表（12 组，覆盖 WMO 表中 Open-Meteo 会返回的全部码）

`{t}` = 按 §4.1 规则生成的假名温度，**不带单位**（表里已写好「度」）。

| WMO 码 | 官方描述（WMO WW） | ja 台词（送 TTS） | zh 台词（气泡） | 提示 |
|---|---|---|---|---|
| 0 | Clear sky | よく晴れてるわ。{t}度よ。 | 外面很晴。{t}度哦。 | — |
| 1 | Mainly clear | だいたい晴れね。{t}度。 | 基本是晴的。{t}度。 | — |
| 2 | Partly cloudy | 晴れ時々曇り。{t}度よ。 | 晴转多云。{t}度。 | — |
| 3 | Overcast | 曇ってるわ。{t}度。 | 阴天。{t}度。 | — |
| 45, 48 | Fog / depositing rime fog | 霧が出てる。{t}度よ。足元見なさい。 | 起雾了。{t}度。看着脚下。 | 能见度 |
| 51, 53, 55 | Drizzle: light / moderate / dense | 霧雨よ。{t}度。傘、あったほうがいいわ。 | 毛毛雨。{t}度。带把伞比较好。 | **伞** |
| 56, 57 | Freezing drizzle: light / dense | 着氷性の霧雨。{t}度。転ばないでよ。 | 冻雨。{t}度。别摔着。 | **伞 + 防滑** |
| 61, 63, 65 | Rain: slight / moderate / heavy | 雨よ。{t}度。傘、忘れたら知らないから。 | 下雨。{t}度。忘带伞我可不管。 | **伞** |
| 66, 67 | Freezing rain: light / heavy | 着氷の雨。{t}度。…気をつけて。 | 冻雨。{t}度。…小心点。 | **伞 + 防滑** |
| 71, 73, 75 | Snow fall: slight / moderate / heavy | 雪よ。{t}度。…あったかくして。 | 下雪。{t}度。…穿暖和点。 | 防寒 |
| 77 | Snow grains | 細かい雪。{t}度。 | 小雪粒。{t}度。 | 防寒 |
| 80, 81, 82 | Rain showers: slight / moderate / violent | にわか雨よ。{t}度。傘、持ちなさい。 | 阵雨。{t}度。带上伞。 | **伞** |
| 85, 86 | Snow showers: slight / heavy | にわか雪。{t}度。 | 阵雪。{t}度。 | 防寒 |
| 95 | Thunderstorm: slight or moderate | 雷よ。{t}度。…外、出ないほうがいいわ。 | 打雷。{t}度。…别出门比较好。 | 不外出 |
| 96, 99 | Thunderstorm with slight / heavy hail | 雷に雹。{t}度。…本当に出ないで。 | 雷加冰雹。{t}度。…真的别出门。 | 不外出 |
| **其它（未知码）** | —— | 外の様子は分かんない。{t}度だけ。 | 外面什么情况我不清楚。只知道{t}度。 | 兜底 |

**未知码的处理原则**：只说温度，**不猜现象**。不要"默认当晴天"——猜错比不说更糟。

### 4.3 判定规则（代码要按这个算，不要凭感觉）

| 标志 | 判定条件 | 用途 |
|---|---|---|
| `needsUmbrella` | `rain > 0` 或 `precipitation > 0` 或 `snowfall > 0` 或 `code ∈ {51,53,55,56,57,61,63,65,66,67,80,81,82,95,96,99}` | 追加"带伞"那一句 |
| `isSnowing` | `snowfall > 0` 或 `code ∈ {71,73,75,77,85,86}` | 追加防寒提示 |
| `isSevere` | `code ∈ {95,96,99}` 或 `wind_speed_10m ≥ 50` | 追加"别出门" |
| `isCold` | `apparent_temperature ≤ 5` 或 `snowfall > 0` | 追加"多穿点" |
| `isHot` | `apparent_temperature ≥ 30` | 追加"小心中暑" |
| `isFreezing` | `apparent_temperature ≤ 0` | 冰点以下，提防结冰 |

### 4.4 组合方式（长度必须守 30 字）

PLAN §1 的硬约束：**切句长度 30 字**（60 字会触发主线程长阻塞）。台词拼装顺序：

```
第 1 句：现象 + 温度        （映射表里那一句，长度已控制在 30 字内）
第 2 句：可选提示            （只挑最重要的一个，不叠加）
```

- 第 2 句候选：`傘、忘れずにね。` / `路面、凍ってるからね。` / `あったかくしてよ。` / `外、出ないほうがいいわ。`
- **最多加一句**。三个提示全满足时只保留 `isSevere` > `needsUmbrella` > `isCold` 的优先级。
- 中文气泡可以把两句合起来显示（气泡不送 TTS，长度不受 30 字限制）。

---

## 5. 定位策略

### 5.1 推荐顺序（与直觉相反，但理由成立）

| 顺序 | 方案 | 需要权限 | 需要网络 | 精度 | 采用 |
|---|---|---|---|---|---|
| **①** | **内置城市表 + 用户手选** | 无 | 无 | 城市级（正好够） | **默认** |
| ② | GPS（用户主动开启） | `ACCESS_COARSE_LOCATION` | 无（GPS 本身不联网） | 米级（远超需求） | 可选增强 |
| ③ | IP 粗定位 | 无 | **是**（要连第三方） | 城市级，且经常错（VPN / 运营商出口 / 双出口） | **不做默认，只作兜底且默认关** |

### 5.2 为什么手填城市排第一

1. **零权限**：不弹定位框、不需要在设置里解释"为什么要定位"。角色伴侣是长期使用的应用，用户常住地基本固定，选一次就够了。
2. **零额外网络**：不增加域名、不增加披露条目。IP 定位要多一条联网行为 + 一家第三方公司（还要在披露页加一行），成本比收益高。
3. **精度正好**：天气数据本身是网格化的（§1.5 第 2 条：服务端会把坐标吸附到格点），米级精度毫无意义。
4. **可预测**：用户选了"東京"，就永远是"東京"，不会因为出差/开 VPN 突然变成别的城市还说出奇怪的台词。

### 5.3 为什么 GPS 排第二而不是第一

- GPS 精度**远超需求**（天气要 10 公里，GPS 给 5 米），收益为零。
- 需要权限弹窗 + Android 12+ 的"仅本次/仅大致位置"分支，UI 复杂度上升。
- 鸿蒙侧的实测教训（`KNOWLEDGE.md` §12.7）就是定位这块：字段名写错会**静默不生效**，且"拿不到坐标就退回不做天气，而不是瞎猜城市"。同样的纪律：
  **用户不给权限也必须有天气可用** —— 这就是手选城市必须先存在的原因。

用法约定：GPS 只在"用户显式打开『使用当前位置』"后读取一次，取到坐标后**只存在内存里**并立即四舍五入到 0.1 度；
**原始坐标不落盘**，也不进入任何日志。

### 5.4 IP 粗定位（兜底才用）

如果将来一定要做：**必须**是用户显式打开、默认关、并在披露页新增一条域名。不接第三方 IP 库（例如 `ip-api.com`）
就不要做"自动识别城市"，让用户选。

---

## 6. 缓存与失败策略

### 6.1 缓存

| 项 | 值 | 理由 |
|---|---|---|
| TTL | **30 分钟** | 模型 `interval` = 900 s（§1.2），30 分钟内数据本来就不会变 |
| 强制刷新 | 允许，但**最少间隔 60 秒** | 防用户狂点刷新 |
| 缓存位置 | 内存 + `SharedPreferences`（只存 JSON 与时间戳，**不含原始坐标**） | 重启后不必立刻请求 |
| 旧数据可用窗口 | **6 小时** | 断网时还能说"大概是这个"，但**必须标注是旧数据** |
| 超过 6 小时 | 视为无数据 | 宁可说看不见，也不拿昨天的温度当今天 |
| 关闭天气时 | 缓存也清掉 | 关掉就是关掉，不留痕迹 |

### 6.2 超时与重试（与 NETWORK_POLICY §3.3 一致）

| 项 | 值 |
|---|---|
| connect | 5 s |
| read | 8 s |
| 总上限 | 12 s |
| 重试 | 1 次（间隔 800 ms），只对超时/DNS/IO |
| 4xx | 不重试，直接降级 |
| 响应体上限 | 64 KB |

### 6.3 失败时的行为（**绝不编造**）

| 情况 | 角色说什么 | 卡片显示 |
|---|---|---|
| 天气功能关闭 | `外の様子は見えないのよ。窓の外、自分で見てきなさい。` | "未开启" + 去设置 |
| 没有城市 | 同上（不许猜城市） | "还没选城市" + 去选 |
| 网络失败且有 ≤6 h 缓存 | 正常台词 + `…ちょっと古いけどね。` | "旧数据 · N 分钟前" |
| 网络失败且无缓存 | 同上"看不见"台词 | "连不上，稍后再试" |
| HTTP 4xx（参数错/被封） | 同上 | "查询失败（HTTP xxx）"，同时写一条本地日志 |
| 未知现象码 | 只说温度那一句 | 显示"现象未知" |
| 超时 | 同上 | "超时" + 重试按钮 |

**三条不可协商的**：

1. **不许出现"正在查"但实际没查**（假承诺）。
2. **不许把温度/天气交给 LLM 生成**（模型只会编）。
3. **不许在失败时返回一个"默认晴天 25 度"** 之类的兜底值。

---

## 7. Kotlin 接口形状（不含实现）

放在 `app/src/main/java/com/livetts/android/weather/`。命名与 `NETWORK_POLICY.md` §3.1 对齐。

```kotlin
// ---------- 领域模型 ----------

/** 用户选定的地点。坐标在出网前会被 NetPolicy 再四舍五入到 0.1 度。 */
data class Place(
    val label: String,          // 给用户看的名字，如 "東京"、"東京都 千代田区"
    val lat: Double,
    val lon: Double,
    val source: PlaceSource,    // BUILTIN_CITY / MANUAL_SEARCH / GPS
)

enum class PlaceSource { BUILTIN_CITY, MANUAL_SEARCH, GPS }

/** 一次实况。所有字段来自 API 原文，不做"合理推测"。 */
data class Weather(
    val tempC: Int,                 // 已四舍五入到整数
    val apparentC: Int?,            // current.apparent_temperature
    val humidityPct: Int?,          // current.relative_humidity_2m
    val wmoCode: Int,               // current.weather_code（未知码原样保留）
    val precipitationMm: Double,    // current.precipitation
    val rainMm: Double,             // current.rain
    val snowfallCm: Double,         // current.snowfall（注意是 cm）
    val isDay: Boolean,             // current.is_day == 1
    val cloudCoverPct: Int?,
    val windKmh: Double?,
    val observedAt: String,         // current.time（本地时间字符串，原样）
    val utcOffsetSeconds: Int,      // utc_offset_seconds
    val fetchedAtEpochMs: Long,     // 本地取到的时间，用于判 TTL
    val placeLabel: String,
    val fromCache: Boolean,
    val staleMinutes: Long,         // 0 表示新鲜；>0 表示旧数据
) {
    val needsUmbrella: Boolean      // §4.3
    val isSnowing: Boolean
    val isSevere: Boolean
    val isCold: Boolean
    val isHot: Boolean
}

// ---------- 客户端 ----------

/**
 * 唯一的天气入口。
 * 实现约定：
 *  1. 只通过 NetPolicy.execute() 出网，自己不 new HTTP 客户端；
 *  2. 内部处理 TTL / 旧数据窗口 / 重试；
 *  3. 失败返回 null（**不抛异常给 UI**，也不返回假数据）；
 *  4. 出网坐标先四舍五入到 0.1 度；原始坐标不落盘、不写日志。
 */
interface WeatherClient {
    /** 拉取实况。返回 null 表示"这次拿不到"，调用方必须走降级台词。 */
    suspend fun fetch(place: Place, forceRefresh: Boolean = false): Weather?

    /** 读缓存（同步、不发网络）；无缓存返回 null。 */
    fun cached(place: Place): Weather?

    /** 清缓存（用户在设置里关掉天气时必须调用）。 */
    fun invalidate()
}

// ---------- 台词生成 ----------

/**
 * 现象码 -> 台词。纯函数、无 IO、可单测。
 * 输出必须满足：日语里没有阿拉伯数字、没有 ℃、单句 <= 30 字。
 */
interface WeatherLineMapper {
    fun ja(w: Weather): String
    fun zh(w: Weather): String
    /** 日语温度假名，单独暴露便于单测：-8 -> "マイナスはち"，9 -> "きゅう"。 */
    fun tempKana(tempC: Int): String
}

// ---------- 城市表 ----------

/** 内置城市表（离线）。数据文件随 assets 走，格式见 §8。 */
interface CityIndex {
    /** 按汉字/假名/罗马字/英文模糊查询，返回最多 10 条，本地匹配、不发网络。 */
    fun search(query: String, limit: Int = 10): List<Place>
    fun byId(id: String): Place?
}
```

### 7.1 与 `PersonaEngine` / `IntentRouter` 的接缝

| 位置 | 接法 | 与鸿蒙版的差异 |
|---|---|---|
| `IntentRouter` | 命中天气意图时**不直接返回固定台词**，而是返回 `Intent.WEATHER` 让上层去取 `WeatherClient.cached()`；有数据用 `WeatherLineMapper` 生成，没数据用"看不见"台词 | 鸿蒙侧当前是写死"看不见"（因为能力永远不通），Android 要改成两分支 |
| `PersonaEngine` 上下文注入 | 注入一行**短假名日语句**（如 `外は雨、気温はきゅう度。`）供闲聊引用；天气关闭时注入 `外の天気は見えない。` | 与鸿蒙侧一致 |
| 卡片 | 天气是独立卡片（可关），不塞进对话流 | 新增 |
| 提醒 | 早安提醒可以附带天气（可选，P4） | 新增 |

**重要**：`IntentRouter` 是同步的，`WeatherClient.fetch()` 是挂起的。所以路由只做分类，
取数据由调用方 `await` —— 这与 A4 在 `AssistantExt` 里的既有做法一致（"判断"和"干活"分开）。

---

## 8. 内置城市表格式

文件：`app/src/main/assets/weather/cities.tsv`，UTF-8 无 BOM，Tab 分隔，首行注释。

```
# id	name_zh	name_ja	name_kana	name_romaji	lat	lon	tz
jp-tokyo	东京	東京	とうきょう	Tokyo	35.6895	139.6917	Asia/Tokyo
jp-osaka	大阪	大阪	おおさか	Osaka	34.6937	135.5023	Asia/Tokyo
cn-beijing	北京	北京	ペキン	Beijing	39.9042	116.4074	Asia/Shanghai
```

- 覆盖目标：日本 47 都道府县厅所在地 + 主要市（约 200 条）、中国省会与直辖市（约 40 条）、
  用户可能提到的常见海外城市（约 50 条）。**首版 300 条就够**，宁可少而准。
- 只用公开的 GeoNames / 维基坐标，注意 GeoNames 是 CC BY 4.0（已登记在 NOTICES）。
- 搜索规则：罗马字前缀匹配优先，其次假名，最后汉字包含匹配（不区分大小写）。

---

## 9. 验收清单

任何一项没过就不能宣布"天气功能完成"：

| # | 验收项 | 怎么验 |
|---|---|---|
| 1 | 真机 + 真网络能拿到实况 | 问"今天天气怎么样"，角色说出真实温度且与手机自带天气接近 |
| 2 | 飞行模式下不崩、台词正确 | 开飞行模式问天气 -> 说"看不见外面"，无 ANR、无空白气泡 |
| 3 | 关闭开关后零请求 | 关天气 -> 设置页网络日志为空；抓包无 `open-meteo` 域名 |
| 4 | 30 分钟内不重复请求 | 连问 3 次，抓包只看到 1 次请求 |
| 5 | 日语台词可被 TTS 念完整 | 听一遍 12 组分句，**没有"说到一半只剩句号"**（数字泄漏会出现这个症状） |
| 6 | 负温度正确 | 用北京 -7.7 那条缓存，应当说 `マイナスはち度`，不能说"负七点七"或"七点七" |
| 7 | 带伞提示会出现 | 用一个 `rain > 0` 的响应（可用假响应单测），第 2 句应含 `傘` |
| 8 | 未知码不瞎猜 | 假响应 `weather_code = 42`，只说温度，不出现"晴/雨/雪" |
| 9 | 署名可见 | 天气卡片上有 Open-Meteo 链接且可点 |
| 10 | 坐标未被高精度外传 | 抓包看请求 URL 里的 `latitude`/`longitude`，小数位 ≤ 1 位 |

---

## 10. 未决事项

| 事项 | 需要谁定 |
|---|---|
| 是否内置城市表（§2.3 的结论让它几乎成为必需） | 用户 / A3（资产） |
| 天气卡片的具体 UI 位置（独立卡片 or 设置项） | 用户 |
| 早安提醒是否附带天气（P4） | 用户 |
| Open-Meteo 免费层够不够（单机每天最多 ~48 次请求，远低于 10,000） | 已确认够，除非将来做后台定时刷新 |
