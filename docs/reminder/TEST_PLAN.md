# 提醒功能测试计划（TEST_PLAN）

> 目标：证明**提醒真的响了**，而不是"代码没报错"。
> 依据：`SPEC.md`（产品语义与铁律）、`ANDROID_DESIGN.md`（实现方案）。
> 门禁（PLAN.md P4）：本文件 §11.1 的 8 条判据全部通过，才算提醒功能完成。
>
> **v2 变更（2026-12-11，lead 拍板后）**：前置认知从 3 条变 4 条（增加"两条权限门"）；
> §6 换成"错过只说不做"的 S1~S6 + 7 天上限 S7~S9；§7 增加 P0（当前构建）与 P7（能力门联合校验）；
> 矩阵增加 T17~T20；判据从 6 条变 8 条；记录模板增加"构建变体"列。

---

## 0. 四条前置认知（不先接受这几条，会把正常行为当 bug）

1. **`am force-stop` 之后闹钟一定不响**。这是平台设计：应用进入 stopped 状态，
   `AlarmManager` 里的条目被清空，所有广播都不再投递，直到用户下次手动启动该应用。
   所以"杀进程后还响不响"必须用 `am kill` 或从最近任务划掉来测（§3.4）。
2. **Doze 里 `setExactAndAllowWhileIdle` 每 9 分钟最多触发一次**（同 app）。
   "2 分钟后再响"在强制 Doze 下会被延到 9 分钟窗口内 —— 这是平台行为，不是 bug。
   要做到 Doze 下准点，唯一形态是 `setAlarmClock`（§5）——而它只给**用户勾了闹钟模式的自定义槽位**
   用（lead 决策 ②：问候类不用，代价大于收益）。
3. **当前构建用 `USE_EXACT_ALARM`（安装即授予）**，所以"新装默认拒绝"这条**不会**出现在
   日常自测里（lead 决策）。但 `SCHEDULE_EXACT_ALARM` 是保留的上架兼容路径（DESIGN §3.3/§3.4），
   切过去之后 §7 的 P1 立刻生效 —— 两条路径都要有测试记录，不能只测舒服的那条。
4. **通知权限和精确闹钟是两条独立的门**。当前路径下精确闹钟几乎永远 ok，
   于是"通知被拒"成了唯一会导致"到点没反应"的原因 —— 它必须被单独测（§7 的 P4/P5），
   而且**只测精确闹钟是不够的**（DESIGN §3.6）。

---

## 1. 环境

| 项 | 要求 | 说明 |
|---|---|---|
| 模拟器 | Pixel，API 34 或 35，`userdebug` | 只有模拟器能方便地 `force-idle`、改时区 |
| 真机 | 至少一台国产 ROM（小米/华为/OPPO/vivo 任选） | 只用来验 §8 的 ROM 存活，其余用模拟器 |
| 安装方式 | **两种都要试**：`adb install`（侧载）与 Play/内测分发 | FSI 权限在 Play 安装时会被撤销，行为不同（DESIGN §3.2） |
| 构建变体 | **两种都要留记录**：当前 `USE_EXACT_ALARM` 的构建 + 兼容路径 `SCHEDULE_EXACT_ALARM` 的构建 | 后者是上架形态，只在必要时切，但 §7 的 P1/P6 必须在它上面跑（DESIGN §3.4） |
| 日志 | `adb logcat -s Reminder:*` | 骨架里 `ReminderConfig.log` 的默认 tag 是 `Reminder` |
| App id | 下文命令统一用 `com.livetts.android`（A1 定稿后替换） | 用变量：`$pkg = "com.livetts.android"` |

开机口令（PowerShell）：

```powershell
$adb = "adb"
$pkg = "com.livetts.android"
```

---

## 2. 黄金路径 T0（最快的一条：5 分钟内出结论）

这是"提醒到底通没通"的最短验证。**先做这个，再做其它**。

### 2.1 步骤

| # | 操作 | 预期 |
|---|---|---|
| 1 | 装 APK，启动，进入提醒页 | 三张卡（早安 07:30 / 晚间 22:30 / 自定义 12:00） |
| 2 | 若弹"允许发送通知" → 允许；若横幅提示精确闹钟 → 点「去开启」并打开 | 横幅消失，开关能保持"开" |
| 3 | 展开「自定义提醒」，把时间设成**当前时间 + 2 分钟**（例如现在 14:03，就设 `14:05`） | 保存后卡片显示"已生效 / 下次触发 今天 14:05" |
| 4 | 按电源键锁屏（或等屏幕自动熄灭），把手机放下，**不要碰** | — |
| 5 | 等到 14:05 | 锁屏弹出全屏/横幅通知 + 响铃 + 振动；内容为角色台词（日文｜中文） |
| 6 | 点通知 | 打开 App，落在提醒页或首页，且 `logcat` 里有 `slot_key=custom` |

### 2.2 一条命令的替代路径（不想等，或想省掉改时间的操作）

如果 App 提供了调试入口（MainActivity 读一个 extra 就排一条 60 秒后的一次性提醒）：

```powershell
& $adb shell am start -n "$pkg/.MainActivity" --ez livetts.test_reminder true
```

这条路径**不需要** receiver 是 exported（`am broadcast` 打非导出组件会被拦，见 §3.5），
是自动化回归的首选。

### 2.3 三个最容易踩的计时坑

| 坑 | 现象 | 原因 |
|---|---|---|
| 把时间设成"当前这一分钟" | 不响，卡片显示"明天 14:03" | `nextTriggerAt` 用 `isAfter` 判定，等于 now 一律顺延一天（DESIGN §6.2 用例 2）。**这是有意为之**：否则设完立刻响一声 |
| 设成 1 分钟后，到点却没响 | 以为失败 | 可能正好跨了分钟边界：`14:03:59` 设 `14:04` 实际只剩 1 秒。设 "+2 分钟"并确认秒数 |
| 改完时间没点「确定」关掉了面板 | 卡片时间没变 | UI 层问题（`commitEdit` 才写回），不是调度问题 |

---

## 3. adb 工具箱

### 3.1 看系统里到底有没有我们的闹钟

```powershell
& $adb shell dumpsys alarm | Select-String -Pattern $pkg -Context 2,6
```

要看到类似（不同版本字段名有差异）：

```
RTC_WAKEUP #0: Alarm{... type=0 when=1765431900000 origWhen=... package=com.livetts.android}
    operation = PendingIntent{... act=com.livetts.android.action.REMINDER_FIRE ...}
```

判读：

| 看到 | 结论 |
|---|---|
| 有 `RTC_WAKEUP`，`when` = 我们算的 `nextTriggerAt` | 注册成功 |
| 一个条目都没有 | 未注册 / 被取消 / 应用被 force-stop 过 |
| 条目数 > 3 | 有残留（旧 requestCode 改过？），见 §3.6 |

`AlarmManager` 没有"列出我的闹钟"的 API，`dumpsys` 是唯一能直接看到系统真实清单的手段
（所以它只用于测试，不能当运行时判据 —— DESIGN §8.1）。

### 3.2 看通知有没有真的发出来

```powershell
# 正在显示的通知
& $adb shell dumpsys notification --noredact | Select-String -Pattern $pkg -Context 0,12

# 渠道配置（重要性、声音、锁屏可见性）
& $adb shell dumpsys notification --noredact | Select-String -Pattern "reminder_alarm_v1" -Context 0,10
```

渠道段要看到 `importance=4`（`IMPORTANCE_HIGH`）。若是 `importance=2`（LOW）就是错的，
且**改代码没用** —— 渠道重要性一经创建不可修改，必须换渠道 id（DESIGN §4.1）。

### 3.3 看通知权限 / 精确闹钟权限的真实状态

```powershell
# 只在兼容路径构建（SCHEDULE_EXACT_ALARM）下有意义：
& $adb shell cmd appops get $pkg SCHEDULE_EXACT_ALARM
& $adb shell dumpsys package $pkg | Select-String -Pattern "POST_NOTIFICATIONS" -Context 0,3
& $adb shell cmd appops get $pkg USE_FULL_SCREEN_INTENT
# 确认当前构建到底声明了哪个精确闹钟权限（USE_EXACT_ALARM 构建下上面第一条会是空/unknown）
& $adb shell dumpsys package $pkg | Select-String -Pattern "EXACT_ALARM" -Context 0,1
```

- `SCHEDULE_EXACT_ALARM` 的输出是 `allow` / `ignore` / `deny`（`ignore` 等于默认拒绝）。
  **`USE_EXACT_ALARM` 构建下拿到 `deny` 或空都不代表有问题** —— 那个 appop 本来就没人问。
- 老一些的 ROM 上 appop 名可能写作 `android:schedule_exact_alarm`；两条都试，
  或者直接在「设置 > 应用 > 特殊应用权限 > 闹钟和提醒」里手动关。
- 判断"能不能排闹钟"的**唯一权威**是 App 里的 `ReminderCapability.read()`，
  不是 appops 的文本（DESIGN §3.6）。

### 3.4 杀进程（正确姿势）

```powershell
# 正确：只杀进程，应用仍在 "started" 状态，闹钟保留
& $adb shell am kill $pkg

# 验证进程确实没了
& $adb shell pidof $pkg          # 应输出空

# 错误示范（会清掉闹钟，必然不响，别拿它判失败）
# & $adb shell am force-stop $pkg
```

### 3.5 直接打 receiver（多数情况下会被拦，知道原因即可）

```powershell
& $adb shell am broadcast -a com.livetts.android.action.REMINDER_FIRE `
    -n "$pkg/.reminder.ReminderReceiver" --es livetts.slot_key morning
```

如果返回 `Permission Denial: not exported`，**这是预期的**（我们就是要 `exported="false"`，
否则任何第三方 App 都能伪造"角色提醒"）。不要为了测试把它改成 `true` ——
改用 §2.2 的调试入口，或者临时在 debug 变体里改。

### 3.6 清理残留（换过 requestCode / 反复测试后）

```powershell
& $adb shell am force-stop $pkg        # 这里是故意的：用来把该应用的所有闹钟清空
& $adb shell am start -n "$pkg/.MainActivity"   # 再启动，让 rescheduleAll 重新排
& $adb shell dumpsys alarm | Select-String -Pattern $pkg -Context 2,4   # 应只剩 3 条以内
```

### 3.7 Doze 控制

```powershell
& $adb shell dumpsys deviceidle get deep            # 当前档位：ACTIVE/INACTIVE/IDLE
& $adb shell dumpsys deviceidle force-idle          # 强制进入 Doze
& $adb shell dumpsys deviceidle unforce             # 退出
& $adb shell dumpsys deviceidle whitelist +$pkg     # 加入电池优化白名单
& $adb shell dumpsys deviceidle whitelist -$pkg     # 移出
& $adb shell dumpsys deviceidle step                # 逐档推进（比 force-idle 更真实）
```

---

## 4. 测试矩阵

> 每条都写"判据"，避免用"感觉响了"当结论。

| ID | 场景 | 步骤要点 | 判据 |
|---|---|---|---|
| **T1** | 基础注册 | 打开自定义槽位，设 +2 分钟 | `dumpsys alarm` 有 1 条 `RTC_WAKEUP`，通知 id 1003，正文 = 台词（`\|` 已换 `｜`） |
| **T2** | 到点触发 | T1 之后锁屏等待 | 通知出现 + 有声音 + 锁屏可见（§11 判据 1~3） |
| **T3** | 点通知 | 点通知 | App 打开，`logcat` 有 `slot_key=custom`，且只叠一个 MainActivity |
| **T4** | 触发后重排 | T2 之后立刻 `dumpsys alarm` | 该槽位**恰好 1 条**，`when` = 明天同一时刻（误差 < 60 秒） |
| **T5** | 关闭 | 关掉开关 | `dumpsys alarm` 里该条目消失；开关是关的；角标不显示"已生效" |
| **T6** | 关闭后不复活 | T5 之后再次 `am kill` + 启动 | 仍然关着（`desired=false` 不参与重排） |
| **T7** | 改时间 | 已开启状态下改时间到 +3 分钟 | 只有 1 条闹钟（不是 2 条），`when` 是新时间 |
| **T8** | 进程被杀后仍响 | `am kill` + 锁屏等到点 | 通知照常出现（§3.4 的姿势，**不用** force-stop） |
| **T9** | 开机恢复 | 设 10 分钟后 → `adb reboot` → 解锁 → 等 | 重启后 `dumpsys alarm` 里条目回来，且到点会响 |
| **T10** | 升级恢复 | 覆盖安装（`adb install -r`）后打开 App | 条目重新出现（`MY_PACKAGE_REPLACED` 生效） |
| **T11** | 换时区 | 改成 `Asia/Tokyo` 后打开 App | `nextTriggerAt` 仍是"当地 07:30"，不是 ±1 小时偏移 |
| **T12** | 精确闹钟权限被撤 | 关掉"闹钟和提醒"权限 → 重启 App | 开关**全部**回弹为关 + 红色横幅 + 原始信息可见（§7） |
| **T13** | 通知权限被拒 | 撤销 `POST_NOTIFICATIONS` 后触发 | 不崩溃；`lastError` 记录 `E_NO_NOTIFY`；下次打开 App 有提示 |
| **T14** | 坏配置自愈 | `adb push` 一个 `reminders.json` 内容为 `{` 的半截文件 | App 不崩；横幅提示"不是合法 JSON"；三张卡用默认值 |
| **T15** | 鸿蒙 json 迁移 | 推入 SPEC §8.1 的鸿蒙格式文件（含 `reminderId`） | 开关按注册结果为准（不是直接亮）；台词原样保留；`reminderId` 被忽略 |
| **T16** | 三槽位不冲突 | 三个都开 | `dumpsys alarm` 三条，`requestCode`/`when`/通知 id 三三不同 |
| **T17** | 闹钟模式（决策 ②） | 自定义槽位勾上「闹钟模式」后保存 | `dumpsys alarm` 里出现 `*walarm*`（alarm clock）条目；状态栏出现闹钟图标；`cmd dumpsys alarm` 里该条不受 9 分钟节流 |
| **T18** | 问候类不许闹钟模式 | 手改 `reminders.json` 把 `morning.alarmClockMode` 写成 `true`，重启 App | 条目仍是普通 `RTC_WAKEUP`（不是 alarm clock），状态栏**不出现**闹钟图标；界面上的开关也不出现 |
| **T19** | 错过记账（铁律 7） | 见 §6 的 S1/S5/S6 | 状态行说一次就清；正常触发不误报 |
| **T20** | 一次性提醒 7 天上限 | 见 §6.1 的 S7 | 明确拒绝，且 `dumpsys alarm` 无新条目、json 里时间未被截断 |

---

## 5. Doze 专项（模拟器）

### 5.1 强制 Doze 下的两种形态

| 闹钟形态 | 预期 | 说明 |
|---|---|---|
| `setExactAndAllowWhileIdle`（**问候类固定用这个**，自定义未勾闹钟模式时也用它） | 可能延后，最多落在 9 分钟窗口内 | 平台节流，**不算失败**。若延后 20 分钟以上，才是 ROM/系统异常 |
| `setAlarmClock`（**只有自定义且用户勾了闹钟模式**） | **准点**触发 | 系统视为最高优先级，会主动退出低电模式 |

> lead 决策 ②：问候类**不给**闹钟模式。所以"早安能不能在 Doze 里准点"这个问题，
> 答案是"不需要准点"——问它是否准点已经是问错了问题。要验准点能力请用 T17 的自定义槽位。

### 5.2 步骤

```powershell
# 1) 设一个 5 分钟后的自定义提醒（避开 9 分钟窗口的干扰：设 12 分钟更稳）
# 2) 锁屏，然后强制 Doze
& $adb shell dumpsys deviceidle force-idle
& $adb shell dumpsys deviceidle get deep          # 应为 IDLE

# 3) 等到点，观察是否触发；统计实际触发时刻 - 计划时刻
# 4) 退出
& $adb shell dumpsys deviceidle unforce
```

### 5.3 两个常见的假失败

| 现象 | 不是 bug |
|---|---|
| 连续设两个 2 分钟的提醒，第二个晚了约 9 分钟 | 就是 9 分钟节流 |
| 强制 Doze 后通知**内容**正常但声音没响 | 可能是勿扰/静音/媒体音量为 0；先 `adb shell settings get global zen_mode` 确认不是 DND |

---

## 6. 错过与补发（lead 决策 ③：不补发，只如实说一次）

| # | 场景 | 预期 |
|---|---|---|
| S1 | 设一个 10 分钟后的**槽位**提醒 → 关机 60 分钟 → 开机 → 打**开 App** | 不补发（不响、不弹通知）；状态行出现一次「上次 HH:MM 的提醒已错过」；`lastFireResult="missed"`；`nextTriggerAt` 已是下一次 |
| S2 | S1 之后**再进一次**提醒页 | **不再**出现错过提示（只唠叨一次）；`lastFireResult` 已被清空 |
| S3 | 设提醒后把系统时间往回调 1 小时 | 重新排到"当地 07:30"；不会因为 epoch 偏移而在奇怪的时间响 |
| S4 | 闹钟到点时用户在通话中 | 通知照发；不崩溃；不自动朗读（避免抢音频设备） |
| S5 | 正常触发一次（不关机）→ 立刻打开 App | **不得**出现"错过"提示（`lastFireAt >= nextTriggerAt` 的判定生效） |
| S6 | 强制 Doze，让 `setExactAndAllowWhileIdle` 晚到 9 分钟 → 打开 App | **不得**出现"错过"提示（晚到仍由 receiver 正确记账） |

> S5/S6 是这条功能最容易误报的地方：判"错过"用的是 `lastFireAt` vs `nextTriggerAt`，
> 顺序写反（先重排后判定）就会**永远检测不到**，阈值写小就会把正常晚到报成错过。

### 6.1 一次性提醒的 7 天上限（lead 决策 ①）

| # | 场景 | 预期 |
|---|---|---|
| S7 | 说"下个月 1 号提醒我开会" | 明确拒绝："超过一周的提醒我记不住，说个近一点的时间吧。"；`dumpsys alarm` 里**没有**新条目 |
| S8 | 检查 `reminders.json` | `nextTriggerAt` **没有被改成第 7 天**（禁止静默截断） |
| S9 | 说"3 秒后提醒我" | 拒绝或接受但不得立刻连响两次（`ONESHOT_MIN_AHEAD_MS` 生效） |

---

## 7. 权限专项（这一组是"诚实性"的验收）

> 当前构建走 `USE_EXACT_ALARM`（安装即授予），所以 P1 只在**兼容路径构建**
> （Manifest 换成 `SCHEDULE_EXACT_ALARM` + `ExactAlarmPermission.MODE` 同步改）上测。
> 但这一组**必须两条路径各留一份记录**（DESIGN §3.4 技术债的验收），否则切到 Play 那天等于没测过。

| # | 操作 | 必须看到 | 绝对不允许 |
|---|---|---|---|
| P0 | 当前构建（`USE_EXACT_ALARM`）全新安装后打开开关 | 不出现"精确闹钟未授权"横幅；`cmd appops get $pkg SCHEDULE_EXACT_ALARM` 为 allow/不一致也不影响（该权限根本没声明） | 拿 `SCHEDULE_EXACT_ALARM` 的状态误导自己 |
| P1 | **兼容路径构建**、Android 14+、全新安装，直接打开开关 | 横幅："系统还没允许本应用设置精确闹钟"；开关**保持关**；有「去开启」 | 开关亮着、没有任何提示 |
| P2 | 从设置页返回但不授权 | 重新探测后仍显示横幅 + 关 | 假设用户已授权 |
| P3 | 授权后返回 | 自动重排，开关变开，横幅消失 | 需要用户再点一次才生效（可接受，但要说明） |
| P4 | 撤销通知权限后触发 | App 不崩；通知不发；`lastFireResult="notify_failed"`、`lastError` 有 `E_NO_NOTIFY` | 静默无痕 |
| P5 | 在系统里关掉"角色提醒"通知渠道 | 横幅提示"通知渠道被关闭" | 仍显示"已生效"却不响 |
| P6 | 撤销精确闹钟权限（兼容路径）→ 触发一次 → 打开 App | 开关回弹 + 横幅 + 原始异常信息小字可见 | 只显示"失败"没有人话 |
| P7 | **能力门联合校验**：精确闹钟全绿、只关通知，然后打开开关 | 开关**不许**变开（`allOk == false`） | 因为"闹钟能设上"就显示已生效 |

> P1 与 P7 是**最重要的一条**：它们直接对应鸿蒙侧"开关亮着、永远不响"的教训（SPEC 铁律 1）。
> P7 是 lead 特别要求补的：`USE_EXACT_ALARM` 让精确闹钟这条门看起来永远开着，
> 于是**通知**成了唯一真正的风险点，只测闹钟等于没测。

---

## 8. 国产 ROM 存活（真机，只测一台也要测）

### 8.1 步骤

| # | 操作 | 预期 |
|---|---|---|
| R1 | 装上，设 +3 分钟提醒，划掉最近任务，锁屏 | 到点响 |
| R2 | 同上，但把系统"省电模式"打开 | 到点响（或被延后，记录实际延迟） |
| R3 | 按厂商引导关掉"自启动"限制后重复 R1 | 从"不响"变成"响"（这是引导的必要性证据） |
| R4 | 静置 2 小时后再设一条 +3 分钟 | 仍能响（验证不是"刚装完才有效"） |

### 8.2 判据与归因（用 DESIGN §5.4 的三段法）

```powershell
# 到点没响时，先看条目还在不在
& $adb shell dumpsys alarm | Select-String -Pattern $pkg -Context 2,6
```

| 结果 | 归因 | 处理 |
|---|---|---|
| 条目在、`logcat` 无 `ReminderReceiver` 日志 | ROM 冻结/推迟 | 走引导层（DESIGN §5.2），并把机型记进文档 |
| 条目不在 | 我们自己取消 / 应用被 force-stop | 检查是否测试方式的问题（§3.4） |
| 条目在、receiver 有日志、无通知 | 通知权限/渠道 | 走 §7 的 P4/P5 |

**必须记录**：机型、ROM 版本、Android 版本、是否加白名单、实际延迟秒数。
国产 ROM 的行为差异是本文档唯一无法靠读文档确定的变量。

---

## 9. 时区 / 夏令时

夏令时不要靠真机改时钟去测（改系统时间会污染其它测试，且很多机型不给改）。正确做法：

- **JVM 单测**覆盖 DESIGN §6.2 的 12 条用例（显式传 `now` 与 `ZoneId`，完全确定性）；
- 真机只测"换时区后重排"（T11）：

```powershell
& $adb shell "setprop persist.sys.timezone Asia/Tokyo"   # 模拟器 userdebug 可以；真机需 root
& $adb shell getprop persist.sys.timezone
# 然后重新打开 App，看卡片上的"下次触发"是否仍是当地 07:30
```

真机上改不了时区的，用"设置 > 日期和时间 > 手动选择时区"操作，效果等价。

---

## 10. 迁移专项

```powershell
# 1) 造一个鸿蒙格式的 reminders.json（内容见 SPEC §8.1，含 reminderId 字段）
# 2) 推到应用私有目录（需要 root 或 debug 版本可 run-as）
& $adb push .\reminders.json /data/local/tmp/reminders.json
& $adb shell run-as $pkg cp /data/local/tmp/reminders.json files/reminders.json

# 3) 启动 App，然后读回来确认字段被改写
& $adb shell run-as $pkg cat files/reminders.json
```

判据：

- 三个槽位的 `content` 一字不差（含 `|||`）；
- `enabled` 由**实际注册结果**决定，不是原样继承 `true`；
- 出现 `registered` / `desired` / `nextTriggerAt` / `alarmClockMode` / `lastFireAt` / `lastFireResult`
  几个新键；
- `reminderId` 变成 `-1`。

---

## 11. 判据：什么算"通"，什么不算

### 11.1 算通（八条全过）

| # | 判据 | 怎么确认（不看感觉） |
|---|---|---|
| 1 | 通知真的出现 | `dumpsys notification` 里有该 id 的记录 |
| 2 | 锁屏可见且内容完整 | 锁屏上能读到日文｜中文两段，不是"内容已隐藏" |
| 3 | 有声音/振动 | 渠道 `importance=4` 且有 sound/vibration（§3.2） |
| 4 | 点击能打开 App 并带上槽位 | `logcat` 里 `slot_key` 正确；不叠多个 Activity |
| 5 | 触发后次日已重排 | `dumpsys alarm` 里仍是**恰好 1 条**，`when` ≈ 明天同一时刻 |
| 6 | 权限缺失时**开关回弹 + 横幅** | 兼容路径下拒一次精确闹钟（P1/P6），或关掉通知（P7），看到开关是关的 |
| 7 | **错过只说不做** | 关掉设备跨过触发点后：无补发通知，状态行说一次，再进页面不再提（S1/S2） |
| 8 | **闹钟模式只给自定义** | 勾选后出现 alarm clock 条目；手改问候类为 true 也不生效（T17/T18） |

### 11.2 不算通（常见自欺）

| 现象 | 为什么不算 |
|---|---|
| App 在前台/刚退到后台立刻响 | App 活着时任何定时器都能"响"，证明不了系统级调度 |
| 只看到通知、锁屏上没有 | 可能是渠道 LOW 或锁屏可见性没设 |
| `dumpsys alarm` 有条目但没等到响 | 条目在 ≠ 能响（ROM 冻结、时间算错、通知权限没给） |
| 日志里打印了"注册成功" | 我们自己的日志不是系统状态；必须看 `dumpsys` |
| 用 `am broadcast` 手动打 receiver 响了 | 那只验证了通知组装，没验证 `AlarmManager` |
| 精确闹钟权限全绿就以为万事大吉 | `USE_EXACT_ALARM` 下它恒为真；通知没开照样"到点没反应"（P7） |
| 开机后弹出的"补发的错过的提醒" | 违反铁律 7；这是 bug，不是贴心 |
| 用 `am force-stop` 之后不响 | 平台设计，不是失败（§0.1） |

---

## 12. 症状 → 定位表

| 症状 | 最可能的原因 | 第一步查什么 |
|---|---|---|
| 到点完全没反应，`dumpsys alarm` 没条目 | 从未注册成功（未授权 / 能力门不过）或已被 cancel | App 内横幅；`ReminderCapability.read()` 的两个布尔；兼容路径下再看 `cmd appops get $pkg SCHEDULE_EXACT_ALARM` |
| 条目在，到点没反应 | ROM 冻结 / 被推迟 | `logcat -s Reminder:*` 有没有进入 `onReceive` |
| 进入 `onReceive`，但没有通知 | 通知权限 / 渠道被关 / 小图标非法 | `dumpsys notification`、`areNotificationsEnabled()` |
| 通知有、锁屏看不到 | `lockscreenVisibility` / 系统锁屏通知开关 | 渠道信息 + 系统设置 |
| 通知静音 | 渠道重要性是 LOW/MIN | `importance=` 值必须为 4；改代码无效，要换渠道 id |
| 每天只响一次，第二天没有 | 重排失败（receiver 里报错）或应用升级后没重排 | `logcat` 的重排日志；`MY_PACKAGE_REPLACED` 是否在 Manifest |
| 时间总是差 1 小时 | 时区变更后没重排 | `TIMEZONE_CHANGED` 是否在 Manifest；`nextTriggerAt` 值 |
| 设完立刻响 | `nextTriggerAt` 把"等于 now"判成了未过 | DESIGN §6.2 用例 2 的实现是否被改坏 |
| 三个槽位互相覆盖 | requestCode 重复 | 单测断言三个 PI 两两不 `filterEquals` |
| 关掉后又自己开起来 | `cancel()` 没销毁 PendingIntent，或重排没看 `desired` | DESIGN §2.5 / §8.2 真值表 |
| 早安槽位也出现了状态栏闹钟图标 | 手改 json 绕过了 `effectiveAlarmClockMode`，或读取时没把问候类压回 false | 看 `merge()` 里 `&& dst.key == KEY_CUSTOM` 那一行 |
| 每次打开 App 都提示"错过了" | `lastFireResult` 没被清空（`consumeMissedNotice` 没被调用） | 检查页面读完提示后有没有 `save()` |
| 明明错过了却不提示 | 重排顺序反了（先覆盖 `nextTriggerAt` 再判） | DESIGN §6.4 / SPEC §7.1：判定必须在覆盖之前 |
| 关机后开机收到一堆补发通知 | 有人"好心"加了补发逻辑 | 违反铁律 7，删掉 |

---

## 13. 结果记录模板

| ID | 机型/API | 构建变体 | 安装方式 | 结果 | 延迟(s) | 证据（命令输出片段） | 备注 |
|---|---|---|---|---|---|---|---|
| T0 | Pixel 8 / 34 | USE_EXACT_ALARM | adb | 通过 | 0 | `dumpsys alarm` 有 1 条 | — |
| T8 |  |  |  |  |  |  |  |
| R1 |  |  |  |  |  |  |  |
| P1 |  | SCHEDULE_EXACT_ALARM | adb |  |  |  | 兼容路径专项 |

> 提交门禁时，本表 + §11.1 的八条判据各附一条证据（命令 + 输出片段）即可，不需要截图堆砌。
> **构建变体一列必须填**：`USE_EXACT_ALARM` 与 `SCHEDULE_EXACT_ALARM` 的行为差异是本次决策的核心，
> 不写变体的测试记录等于没有记录。
