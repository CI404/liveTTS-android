# Android 提醒实现方案（ANDROID_DESIGN）

> 对应 ADR-005。规格（产品语义）见 `SPEC.md`；本文只讲**怎么在 Android 上做到**。
> 骨架代码见 `ReminderScheduler.kt.md`，验收见 `TEST_PLAN.md`。
> 目标工程约定（A1 已定稿，2026-12-11 核对 `app/build.gradle.kts`）：包名 `com.livetts.android`、
> `minSdk 26`、`compileSdk 36`、`targetSdk 36`、Kotlin + Compose、AndroidX 已有、不引提醒相关的第三方 SDK。
>
> **v2 变更（2026-12-11，lead 拍板后）**：
> §2.1 调度改成"问候类不勾闹钟模式、自定义可勾"的分级策略（决策 ②）；
> §3.3 换成 `USE_EXACT_ALARM` 并新增 §3.4 **上架技术债**、§3.6 **能力门**（精确闹钟 + 通知联合校验）；
> §6.4 错过策略定稿（不补发）；§7.2 补新字段映射与 §7.2.1 导入导出；§9.2 给出完整的
> `<application android:name=".LivettsApp">` 片段，并把 `VIBRATE` / `USE_FULL_SCREEN_INTENT`
> 标为【可选、进 Play 需申报】。

---

## 1. 总览

### 1.1 组件清单

| 组件 | 类型 | 职责 | 是否必须 |
|---|---|---|---|
| `ReminderSlot` / `ReminderStore` | 数据层 | `reminders.json` 读写、字段 clamp、迁移判定 | 必须 |
| `ReminderScheduler` | object | `schedule()` / `cancel()` / `rescheduleAll()` / `nextTriggerAt()` | 必须 |
| `ReminderReceiver` | `BroadcastReceiver` | 收到闹钟 → 发通知 → 重排下一次 | 必须 |
| `BootReceiver` | `BroadcastReceiver` | 开机 / 升级 / 改时间 / 改时区 / 权限变更 → `rescheduleAll()` | 必须 |
| `ReminderNotifier` | object | 建渠道、组装通知、发通知 | 必须 |
| `ReminderPermissions` + `ExactAlarmPermission` | object | 能力门（精确闹钟 + 通知联合校验，§3.6）、电池优化 / 自启动跳转 | 必须 |
| `ReminderConfig` | object | 注入 `smallIconRes`、`MainActivity`、台词生成回调（A1 的接缝） | 必须 |
| `LivettsApp` | `Application` | 注入 `ReminderConfig` + `ensureChannel()` + 启动时 `rescheduleAll()` | 必须（lead 已批准新增） |
| 提醒设置页 | Compose 页面 | 三张卡 + 横幅 + 生成内容按钮 | 必须（UI 不在本文范围） |
| 可选：前台服务常驻 | `Service` | 兜底层，仅用户明确选择 | 可选，默认不做 |

### 1.2 数据流

```
用户打开开关
   -> ReminderPermissions 能力门（§3.6）           不过 -> 引导页 + 开关回弹（铁律 1）
   -> ReminderScheduler.schedule(slot)               失败 -> 开关回弹 + 横幅（铁律 1/2）
   -> PendingIntent(requestCode=1000+slotId) + setExactAndAllowWhileIdle(RTC_WAKEUP, next, pi)
      或（自定义且勾了闹钟模式）setAlarmClock(AlarmClockInfo(next, showIntent), pi)
   -> ReminderStore.save(slots)（registered=true, nextTriggerAt=next）
   -> 界面显示：已生效 + 下次触发 明天 07:30

到点
   -> 系统唤醒 CPU 并派发 broadcast
   -> ReminderReceiver.onReceive()
        1) 先重排下一次（幂等覆盖）—— 顺序不能反，见 §2.2
        2) 落盘（lastFireAt / lastFireResult / nextTriggerAt / registered）
        3) 发通知（渠道 HIGH + 锁屏可见 + 点击打开 App）
   -> 用户点通知 -> MainActivity（带 slotKey extra）-> 角色用语音把定稿台词说出来

冷启动（Application.onCreate / 进页面 / 开机 / 换时区）
   -> rescheduleAll()
        0) 先判"有没有错过"（只记账，不补发）—— 顺序不能反，见 §6.4
        1) 逐槽位 schedule()（幂等）
        2) 落盘 + 给界面一行摘要
```

### 1.3 为什么这一节能成立（相对鸿蒙的关键差异）

鸿蒙的"对账"由系统提供（`getAllValidReminders()` 告诉你系统里有哪些）。
Android **没有**这种 API：`AlarmManager` 既不给 id，也不给清单。所以整套设计的前提变成：

> **本地记账（`registered` + `nextTriggerAt`）是主，`PendingIntent` 存在性探测是辅。**

这一句话决定了 §8 的全部内容，也决定了为什么 `reminders.json` 必须比鸿蒙版多存几个字段（SPEC §8.5）。

---

## 2. 调度（AlarmManager）

### 2.1 选型：`setExactAndAllowWhileIdle` + `setAlarmClock`

| 用途 | API | 理由 |
|---|---|---|
| 早安 / 晚间（问候类，恒用这个） | `setExactAndAllowWhileIdle(RTC_WAKEUP, triggerAt, pi)` | 精确；Doze 下仍会触发（受 9 分钟节流，见 §5.1）；不显示状态栏闹钟图标、不打断勿扰 |
| 自定义 + 用户勾了「闹钟模式」 | `setAlarmClock(AlarmClockInfo(triggerAt, showIntent), pi)` | 精确度最高，系统**永不调整**送达时间，会主动退出低电模式；代价是状态栏闹钟图标 + 可打断勿扰 |
| 一次性提醒 | `setExactAndAllowWhileIdle` | 同上；一次性提醒不占用状态栏图标 |

`RTC_WAKEUP` 而不是 `ELAPSED_REALTIME_WAKEUP`：三个槽位的语义是"每天 07:30"这种**墙钟时间**，
不是"距现在 24 小时"。墙钟时间必须用 RTC，且每次重排时按当时的时区重新求值（§6）。

**为什么问候类不给「闹钟模式」（lead 决策 ②，已定）**：

> **问候和闹钟是不同的产品语义，不要用同一种调度策略硬套。**

- 问候晚几分钟无伤（Doze 下最多推迟到一个维护窗口），用户不会因此迟到；
- 而 `setAlarmClock` 的代价是**状态栏常驻闹钟图标 + 可以打断勿扰**，这两件事对
  "早上说一句话的陪伴 App"来说大于收益，对"真的要把你叫起来"来说才是必需的；
- 所以：问候类写死 `setExactAndAllowWhileIdle`（不给开关，减少认知负担），
  自定义槽位给一个「闹钟模式」开关，默认关，用户明确要"叫我"时才占那个图标。

`setAlarmClock` 的三个已知代价（用户勾选前 UI 上要说明）：

1. 状态栏出现闹钟图标，用户可见 —— 但这也正是系统不会推迟它的原因；
2. 多家应用的 alarm clock 会同时存在，`getNextAlarmClock()` 只返回最早的那个；
3. 与 `setExactAndAllowWhileIdle` 用同一个精确闹钟权限（`USE_EXACT_ALARM` / `SCHEDULE_EXACT_ALARM`），
   不额外申请。

字段：`alarmClockMode: Boolean`（落盘，见 SPEC §8.5）。早安/晚间**恒定 false**，
即使有人手改 json 把它改成 true，`schedule()` 也必须忽略 —— 产品语义不允许问候类抢占闹钟图标。

### 2.2 每日重复：用"触发后重排下一次"，不用 `setRepeating`

`setRepeating` / `setInexactRepeating` 对本场景是错的，四条理由：

1. **API 19 起所有 repeating alarm 都是不精确的**（官方原文："on Android 4.4 (API level 19) and
   higher, all repeating alarms are inexact alarms"）。07:30 的早安可能被推到 08:15。
2. **固定 24 小时间隔在夏令时/时区变更下会漂**。"上次 07:30 本地时间 + 24h" 在 DST 切换日
   会变成 06:30 或 08:30 本地时间。重排时用 `LocalDate.atTime(h,m).atZone(zone)` 才永远对。
3. **无法与"开关/改时间/取消"对齐**。repeating 条目改语义要 cancel + 重设，和重排是同一件事，
   不如一开始就用一次性闹钟。
4. **无法在触发时做我们想做的事**（落盘 `lastFireAt` / `lastFireResult`、按当时时区算下次、
   必要时根据 `desired` 决定要不要继续）。

"触发后重排"的代价与补救：

| 代价 | 补救 |
|---|---|
| 设备关机/重启期间链断了 | `BootReceiver` 收 `BOOT_COMPLETED` → `rescheduleAll()` |
| 应用升级会取消闹钟（升级走 force-stop，闹钟被清） | `BOOT_COMPLETED` 不够，必须同时接 `MY_PACKAGE_REPLACED` |
| receiver 里重排失败（权限被撤/异常） | 落盘 `registered=false` + `lastError`，并把 `enabled` 改回 false（铁律 1），下次开 App 横幅提示 |
| 用户改了时区/时间 | `ACTION_TIMEZONE_CHANGED` / `ACTION_TIME_CHANGED` → `rescheduleAll()` |
| 用户在系统设置里收回"闹钟和提醒"权限 | `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` → 重新判定 + 重排 |

**receiver 里的顺序必须是"先重排、后发通知"**。反过来的话，通知组装抛异常（比如小图标资源写错）
会中断链，第二天的闹钟就静默消失 —— 而用户什么都不知道。

### 2.3 为什么不需要鸿蒙那种 `updateReminder` 两段式

官方文档对 `set()` / `setExact()` 的保证："If there is already an alarm scheduled for the same
IntentSender, that previous alarm will first be canceled."

所以"同一个 `PendingIntent` 再设一次"= **原子覆盖**，不会产生重复条目。于是：

- 改时间：直接 `schedule()`，不需要先 cancel；
- 开机恢复：对 `desired==true` 的槽位逐个 `schedule()` 即可，天然幂等；
- 鸿蒙侧"优先 update、失败再 cancel+publish"的分支（及其 `1700003` 回退逻辑）整体删除。

### 2.4 `PendingIntent` 的身份（写错就是静默不出通知）

一个闹钟的身份由 `AlarmManager` 用 `PendingIntent` 的 `filterEquals` 判定，参与比较的是
**action / data / type / class / categories / requestCode**，**不包含 extras**。设计：

| 项 | 取值 | 说明 |
|---|---|---|
| 显式组件 | `Intent(context, ReminderReceiver::class.java)` | 不用隐式 action 广播（Android 8+ 后台隐式广播受限） |
| action | `com.livetts.android.action.REMINDER_FIRE` | 与一次性提醒的 action 区分 |
| requestCode | `1000 + slotId`（槽位）；`2000 + seq`（一次性） | 决定身份，不能重复使用 |
| flags | `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE` | `FLAG_IMMUTABLE` 在 targetSdk 31+ 是**强制**的，漏了直接崩 |
| extras | `slot_key` | 只有键名，内容**不放** extras。原因见 §8.6 |

一次性提醒用独立 action（`...REMINDER_FIRE_ONESHOT`）+ 独立 requestCode 段，
避免覆盖槽位闹钟。通知 id 同理分段（§4.4）。

### 2.5 `cancel()` 必须做两件事

```kotlin
val pi = PendingIntent.getBroadcast(ctx, rc, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
if (pi != null) {
    alarmManager.cancel(pi)   // 取消闹钟条目
    pi.cancel()               // 销毁 PendingIntent 记录
}
```

只做第一步的后果：闹钟不响了（看起来对了），但 `PendingIntent` 记录还在系统里 →
`FLAG_NO_CREATE` 探测永远返回非空 → §8 的"已注册/未注册"判定全部失真，
界面会把用户刚关掉的槽位报成"已生效"。这是 Android 侧最容易漏的一行代码。

另外：`FLAG_ONE_SHOT` 创建的 PendingIntent **不能**取消（官方明确写出）。我们不用 `FLAG_ONE_SHOT`。

### 2.6 重排的所有触发点

| 时机 | 入口 | 备注 |
|---|---|---|
| 用户打开开关 / 改时间 | 页面 → `schedule(slot)` | 走铁律 1/4 |
| 闹钟触发 | `ReminderReceiver` → `schedule(slot)` | 先重排后通知 |
| App 启动 | `Application.onCreate` → `rescheduleAll()` | 等价于鸿蒙 `resyncRemindersOnBoot` |
| 进入提醒页 | `onResume` → `rescheduleAll()` | 鸿蒙也这么做（"进页面才修"） |
| 开机 | `BootReceiver` ← `BOOT_COMPLETED` | 只接这一个，不接 `LOCKED_BOOT_COMPLETED`（filesDir 是 credential-encrypted，锁屏前读不到） |
| 应用升级 | `BootReceiver` ← `MY_PACKAGE_REPLACED` | 升级会清掉闹钟 |
| 改时间 / 改时区 | `BootReceiver` ← `TIME_SET` / `TIMEZONE_CHANGED` | RTC 闹钟的 epoch 值是按旧时区算的 |
| 精确闹钟权限被授予 | `BootReceiver` ← `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` | API 31+；官方要求在此重排 |
| 用户手动"重新同步" | 页面按钮 → `rescheduleAll()` | 鸿蒙也有这个按钮 |

`rescheduleAll()` 的实现就是"对每个 `desired==true` 的槽位调 `schedule()`"，
因为 §2.3 的覆盖保证让它天然幂等，**不需要**像鸿蒙那样先查系统清单。

---

## 3. 权限

### 3.1 权限表

| 权限 | 声明位置 | 是否运行时申请 | 作用 | 缺失后果 |
|---|---|---|---|---|
| `SCHEDULE_EXACT_ALARM` | Manifest | 不是运行时权限，是"特殊应用访问"，需跳设置页由用户开启 | 精确闹钟（Android 12+） | `setExact*` 抛 `SecurityException`；`canScheduleExactAlarms()==false` |
| `USE_EXACT_ALARM` | Manifest | 无需申请（安装即授予，用户不可撤销） | 同上，但受 Google Play 政策限制 | 不适用（有它就没有缺口） |
| `POST_NOTIFICATIONS` | Manifest | **是**（Android 13+，`requestPermissions`） | 发通知 | 闹钟照跑，通知被静默丢弃 |
| `RECEIVE_BOOT_COMPLETED` | Manifest | 否 | 收开机广播 | 关机一次后提醒永久消失 |
| `USE_FULL_SCREEN_INTENT` | Manifest | 否（14+ 可能需用户授权） | 锁屏全屏弹出 | 退化为横幅，不算失败 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Manifest | 否（跳系统确认框） | 直接申请忽略电池优化 | 只能用间接路径（§5.2） |
| `VIBRATE` | Manifest | 否 | 渠道震动 | 只响不震 |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE` | Manifest | 否 | 仅兜底层用 | 不做兜底就不需要声明 |

### 3.2 版本矩阵

> A1 已定 `compileSdk = 36`、`targetSdk = 36`、`minSdk = 26`（2026-12-11 观测 `app/build.gradle.kts`）。
> targetSdk 36 落在下表"14（34）"那一行的行为集合里 —— 三条限制（精确闹钟默认拒绝、
> 通知必须运行时申请、FSI 默认受限）**全部生效**，没有一条可以靠"应该没问题"绕过。

| Android 版本 | 精确闹钟 | 通知 | 全屏通知 | 备注 |
|---|---|---|---|---|
| 8.0 ~ 11（API 26~30） | 无权限概念，直接可用 | 无需权限 | 可用 | `NotificationChannel` 强制（API 26 起）；本应用 `minSdk 26`，不做兼容分支 |
| 12（31）/ 12L（32） | 需 `SCHEDULE_EXACT_ALARM`；**新装默认授予** | 无需权限 | 可用 | `ACTION_REQUEST_SCHEDULE_EXACT_ALARM` 跳设置 |
| 13（33） | 同上；可用 `USE_EXACT_ALARM` 代替 | **运行时申请** | 可用 | 通知被拒时闹钟照跑但静默 |
| 14（34） | **targetSdk >= 33 的新装应用默认拒绝**；升级安装的老应用保持已授予 | 同上 | targetSdk >= 34 时**默认只授予通话/闹钟类应用**；Play 会对非该类应用撤销 | 数据备份恢复后仍是拒绝 |
| 15（35）/ 16（36） | 同 14 | 同 14 | 同 14 | 截至本文件撰写时（2026-12）这两个版本没有新增精确闹钟限制；A1 若把 targetSdk 再往上抬，先回来重读本表 |

> 依据：Android 14 变更文档「Schedule exact alarms are denied by default」
> （<https://developer.android.com/about/versions/14/changes/schedule-exact-alarms>）与
> AOSP「Full-screen intent limits」（<https://source.android.com/docs/core/permissions/fsi-limits>）。
> 全屏那条原文的坑：*"For all apps being installed on Android 14, the permission is enabled by
> default. Upon installation, the Google Play Store revokes the FSI permission for apps that don't
> have calling or alarm functionalities."* —— 即"预装状态是开的，Play 侧会撤"，
> 所以**侧载与 Play 安装的行为不同**，测 FSI 必须在真机 + 两种安装方式各测一次。

### 3.3 `SCHEDULE_EXACT_ALARM` 还是 `USE_EXACT_ALARM`（lead 拍板：当前用 `USE_EXACT_ALARM`）

| 选项 | 授予方式 | 适用 | 我们的取舍 |
|---|---|---|---|
| `SCHEDULE_EXACT_ALARM` | 用户手动授予（Android 14+ 新装默认**拒绝**） | 通用 App | **兼容路径**：检测未授予 → 横幅引导 → `ACTION_REQUEST_SCHEDULE_EXACT_ALARM`。代码保留、测试保留，但当前构建不声明 |
| `USE_EXACT_ALARM` | 安装即授予（`normal` 级，用户不可撤销） | **核心功能就是闹钟 / 日历**的 App | **当前采用**（侧载开发，不受 Play 政策约束） |
| 两者都声明 | 重叠声明 | — | **不允许**。Android 文档的表述是"declare either A or B"（二选一），本项目按**互斥**实现：Manifest 里只留一个生效，另一个以注释形式保留切换说明，避免行为与政策上的歧义 |

实现要点：

- 我们的代码**只调 `AlarmManager.canScheduleExactAlarms()`**，不自己去读权限声明。
  在 `USE_EXACT_ALARM` 构建里它恒为 `true`；在 `SCHEDULE_EXACT_ALARM` 构建里它反映用户设置。
  这样一个判断函数覆盖两条路径，不需要 `if (用哪个权限)` 分叉（DESIGN §3.6 / 骨架 `ExactAlarmPermission`）。
- **不要**因为"`USE_EXACT_ALARM` 安装即授予"就删掉检测逻辑：一旦切回兼容路径，
  缺的检测就是"永远亮着但不响"的另一半。
- `USE_EXACT_ALARM` **不等于**能显示东西：它只解决"能不能排准点闹钟"。
  通知权限是另一条独立的门（§3.6）。

### 3.4 已知技术债：`USE_EXACT_ALARM` 只能用到上架之前

**这条必须让下一个人看到，别以为可以永远这么写。**

- `USE_EXACT_ALARM` 是 `normal` 权限、安装即授予、用户无法撤销 —— 这是它好用的原因，
  也是它被 Google Play 盯上的原因：**政策要求声明它的应用核心功能是闹钟或日历**
  （官方原文："Request the auto granted version of the permission, `USE_EXACT_ALARM`,
  only if your app's core functionality is of alarm or calendar."）。
  本应用的核心功能是**端侧角色伴侣**，闹钟只是其中一个小功能。
- 结论：**内部/侧载/自测构建用 `USE_EXACT_ALARM`；一旦要上 Google Play，必须切回
  `SCHEDULE_EXACT_ALARM` + 引导流程**，否则有被拒/下架风险。

切换时**必须一起改的四处**（漏一处就会"看起来改了但没生效"）：

| # | 位置 | 改动 |
|---|---|---|
| 1 | `AndroidManifest.xml` | 去掉 `USE_EXACT_ALARM`，换成 `SCHEDULE_EXACT_ALARM`（两者不同时声明） |
| 2 | 骨架里的 `ExactAlarmPermission.MODE` 常量 | 从 `USE_EXACT_ALARM` 改成 `SCHEDULE_EXACT_ALARM`（决定是否需要跳设置页引导） |
| 3 | 提醒页 UI | 打开"精确闹钟未授予 → 横幅 + 去开启"这条分支（代码在，开关由 `MODE` 控制） |
| 4 | 测试 | 跑 TEST_PLAN 的 P1（新装默认拒绝 → 开关回弹）与 P1b（安装即授予）两套 |

**回退风险**：切换后 Android 14+ 新装用户首次进入会拿到"拒绝"，必须走完引导才能开提醒。
这是**必然的体验降级**，不是 bug；产品上要靠清晰的横幅文案承担这个成本。

### 3.5 引导流程（不要一进门就弹）

```
打开开关
  └─ 能力门（§3.6）：精确闹钟 ok？且 通知 ok？
       ├─ 精确闹钟不 ok（仅 SCHEDULE_EXACT_ALARM 路径）-> 不打开开关；横幅：
       │    「系统还没允许本应用设置精确闹钟」
       │    按钮：「去开启」（ACTION_REQUEST_SCHEDULE_EXACT_ALARM + package: uri）
       │    返回 App 后：onResume -> rescheduleAll() -> 成功才把开关打开
       ├─ 通知不 ok（API 33+ 未授予 / 渠道被关）-> 不打开开关；横幅：
       │    「通知没开，到点不会有任何提示」+ 「去开启通知」
       │    POST_NOTIFICATIONS 只能在 Activity 上下文里 requestPermissions
       └─ 两条都 ok -> schedule()
```

三条硬规则：

1. **权限缺失 ≠ 打开成功**。开关必须保持关（铁律 1），即使"技术上闹钟能设上"。
   理由：Android 13+ 上闹钟能设但通知被丢，用户看到的现象就是"到点没反应"，
   和假成功在体验上完全一样。
2. 跳设置页用 `Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$pkg"))`，
   必须 `try/catch(ActivityNotFoundException)` 回退到 `ACTION_APPLICATION_DETAILS_SETTINGS`
   （部分 ROM 没有这个页面）。
3. 从设置页回来后**必须重新探测**，不能假设用户已经开好 —— 用户的常见路径是"看了一眼没动"。

### 3.6 能力门：两条权限必须联合校验

"能排准点闹钟"和"能显示通知"是**两条独立的门**，任何一条不过，用户体验都是"到点没反应"。
所以实现上收敛成一个布尔门，**开关只有在门全开时才能打开**：

```kotlin
data class ReminderCapability(
    val exactAlarmOk: Boolean,   // AlarmManager.canScheduleExactAlarms()（两个权限模式共用这一个判断）
    val notifyOk: Boolean,       // POST_NOTIFICATIONS 已授予 && 渠道 importance != IMPORTANCE_NONE
) {
    val allOk: Boolean get() = exactAlarmOk && notifyOk
}
```

为什么必须一起校验（这是 lead 明确要求补的一条）：

| 只检查精确闹钟的后果 | 只检查通知的后果 |
|---|---|
| `USE_EXACT_ALARM` 构建下永远为 true，于是"全绿"，但通知被拒 → 闹钟设上了、到点安静无声。用户以为没响，我们以为成功 —— **这就是换了个平台的假成功** | 通知正常，但精确闹钟不可用 → 只能退化成不精确闹钟（Android 12+ 上 repeating 一律不精确），问候会漂到不可接受的位置 |

实现约束：

- `notifyOk` 必须包含**渠道**检查，不只是 `areNotificationsEnabled()`：
  用户可以在"应用通知"开着的情况下单独关掉"角色提醒"这个渠道；
- 这个门是**每次打开开关时实时求值**，不缓存（用户随时能在设置里改）；
- UI 上两条横幅可以合并成一条，但**原因必须分开写**（"精确闹钟没开" vs "通知没开"），
  因为用户要去的系统设置页完全不同；
- 失败时按铁律 1 回滚 `enabled`，但保留 `desired`（用户意图），并提供「重试」入口。

---

## 4. 通知

### 4.1 通知渠道（不可逆，一次要选对）

```kotlin
val ch = NotificationChannel(
    "reminder_alarm_v1",            // 渠道 id：升级重要性时换新 id（见下）
    "角色提醒",                      // 用户可见名称
    NotificationManager.IMPORTANCE_HIGH
)
ch.description = "早安、晚间关怀与自定义提醒"
ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
ch.setSound(alarmSoundUri, audioAttrs)   // 见 §4.7
ch.enableVibration(true)
ch.vibrationPattern = longArrayOf(0, 400, 200, 400)
```

要点与坑：

- **`IMPORTANCE_HIGH` 是唯一能"横幅弹出"的等级**。鸿蒙侧的教训在这里同样成立：

  > 用 LEVEL_MIN 的渠道会把提醒压成静默，表现为「到点了但什么都不响」。

  Android 上 `IMPORTANCE_LOW` / `MIN` = 无声音、无横幅、折进通知栏底部，
  即使闹钟精准触发，用户也以为没响。
- **渠道重要性一经创建不可修改**（官方："Once you submit the channel to the
  NotificationManager, you can't change the importance level."）。如果第一版误建了 LOW，
  修代码没有用 —— 必须换渠道 id（`reminder_alarm_v2`）并删旧渠道，或者引导用户去设置里改。
  这就是 id 里带 `_v1` 的原因。
- 渠道**不能**在 `Application.onCreate` 里每次删了重建（会清掉用户的手动设置）。
  正确做法：只"若不存在则创建"，永不 `deleteNotificationChannel`（除非版本升级时故意换 id）。
- `lockscreenVisibility = VISIBILITY_PUBLIC` + 通知自身的 `setVisibility(VISIBILITY_PUBLIC)`
  都要给：前者是渠道级默认，后者是单条覆盖。只给一个的时候，某些 ROM 仍会显示"内容已隐藏"。
- 渠道创建必须在**发通知之前**完成（首次安装后应用被闹钟拉起时，`Application.onCreate` 可能
  还没跑过 `ensureChannel()`），所以 `ReminderNotifier.notify()` 自己也要调一次 `ensureChannel()`（幂等）。

### 4.2 通知内容

| 项 | 取值 | 原因 |
|---|---|---|
| 标题 | `LiveTTS · 早安问候` 这类 | 鸿蒙原样：`'LiveTTS · ' + s.label`；一眼看出是谁在叫 |
| 正文 | `content` 里 `|||` 换成 `｜` | 与鸿蒙一致；三个竖线在通知里是噪音 |
| 正文为空 | 回落到该槽位默认台词 | 否则通知正文空白 |
| category | `Notification.CATEGORY_ALARM`（早安）/ `CATEGORY_REMINDER`（其余） | 影响系统排序与勿扰呈现 |
| visibility | `VISIBILITY_PUBLIC` | 锁屏显示完整内容（角色台词就是要给人看的） |
| priority | `PRIORITY_HIGH` | API 26+ 由渠道决定，但保留以兼容个别 ROM |
| when | `System.currentTimeMillis()` | 通知时间戳 |
| autoCancel | `true` | 点一下就消失 |
| onlyAlertOnce | `false` | 每天都是新的一条，必须重新响 |
| 通知 id | 槽位 1001/1002/1003；一次性 2000+ 自增 | 见 §4.4 |

### 4.3 `setSmallIcon` 用哪个资源

**不能用 `mipmap/ic_launcher`**。Android 会把小图标当作 alpha 蒙版渲染成纯白剪影，
彩色启动图标会变成一个白色方块或空白（不同 ROM 表现不同），这是最常见的"通知看起来坏了"。

要求：

- `app/src/main/res/drawable/ic_stat_reminder.xml`，**24dp 单色矢量**（白色填充、透明背景；
  系统自己会染色）。
- 尺寸约定：`android:width="24dp" android:height="24dp" android:viewportWidth="24"`。
- 内容用 Material "notifications" 的官方路径（Apache-2.0），保证形状语义正确：

```xml
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp" android:height="24dp"
    android:viewportWidth="24" android:viewportHeight="24">
    <path android:fillColor="#FFFFFF"
        android:pathData="M12,22c1.1,0 2,-0.9 2,-2h-4c0,1.1 0.9,2 2,2zM18,16v-5c0,-3.07 -1.63,-5.64 -4.5,-6.32V4c0,-0.83 -0.67,-1.5 -1.5,-1.5s-1.5,0.67 -1.5,1.5v0.68C7.64,5.36 6,7.92 6,11v5l-2,2v1h16v-1l-2,-2z" />
</vector>
```

- 代码里通过 `ReminderConfig.smallIconRes` 注入（A1 决定资源 id 落在哪个 module 的 `R` 上）。
  `ReminderNotifier` 里对 `0`（没注入）要做兜底：退回 `android.R.drawable.ic_lock_idle_alarm`
  并打一条警告日志，**不要**让 `setSmallIcon(0)` 直接崩在 receiver 里（崩了就等于提醒丢了）。

### 4.4 通知 id 的分配（修掉鸿蒙的一个缺陷）

| 区间 | 用途 |
|---|---|
| `1001` / `1002` / `1003` | `morning` / `evening` / `custom` 三个槽位（固定） |
| `2000` 起自增 | 一次性提醒（"10 分钟后提醒我喝水"） |

固定 id 的原因（鸿蒙原注释）：

> 同一个 notificationId 的提醒会让系统「覆盖」而不是「新增」通知卡片，
> 避免重启补注册后通知栏堆出一串重复卡片。

鸿蒙侧 `buildAgentRequest` 用 `1001/1002/1003` 表示 timer/calendar/兜底，
与槽位页撞号 —— 一次日历提醒会覆盖掉槽位通知。Android 侧用区间分段修掉。

### 4.5 点击通知打开 App

```kotlin
val open = Intent(context, ReminderConfig.mainActivityClass!!).apply {
    action = Intent.ACTION_MAIN
    addCategory(Intent.CATEGORY_LAUNCHER)
    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    putExtra("livetts.slot_key", slot.key)      // 让页面定位到对应槽位
    putExtra("livetts.from_reminder", true)     // 触发"用语音念这句"的逻辑
}
val contentPi = PendingIntent.getActivity(
    context, 3000 + slot.id, open,
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
)
builder.setContentIntent(contentPi)
```

- `FLAG_ACTIVITY_CLEAR_TOP` + `SINGLE_TOP`：App 已在后台时复用同一个实例，
  避免 `MainActivity` 叠三份（三个槽位各点过一次就会出现）。
- `MainActivity` 需要 `launchMode` 与服务端一致地处理 `onNewIntent()`（A1 的工程决定）。
- `PendingIntent.getActivity` 在 API 31+ 同样必须给 `FLAG_IMMUTABLE`。
- 如果 `mainActivityClass` 没注入（`null`），**不设** contentIntent，而不是崩溃。

### 4.6 全屏 / 横幅

| 场景 | 做法 |
|---|---|
| 锁屏时全屏弹出（闹钟式） | `builder.setFullScreenIntent(fullScreenPi, true)` + `USE_FULL_SCREEN_INTENT` |
| 亮屏时横幅 | 渠道 `IMPORTANCE_HIGH` 自动横幅，不需要额外代码 |
| 只有锁屏可见、不打扰 | 渠道降到 `IMPORTANCE_DEFAULT`（**不要**，会失去横幅） |

坑与对策：

1. **`USE_FULL_SCREEN_INTENT` 在 Android 14+ targetSdk 34 上默认不授予**（§3.2），
   而且 Play 会对非通话/闹钟类应用撤销。所以：
   - 发通知前判断 `NotificationManager.canUseFullScreenIntent()`（API 34+ 才有）；
   - 不可用时**只降级为横幅**，并把这件事写进 UI 说明（"锁屏不会全屏弹出，只显示横幅"），
     不要当成失败去回滚开关。
2. 全屏意图只会在**屏幕熄灭或锁屏**时真正"全屏"；亮屏时它表现为横幅。
3. `fullScreenPi` 建议与 `contentPi` 同一个 PendingIntent，别再造第三个。

### 4.7 "响 6 秒"怎么办（鸿蒙 `ringDuration: 6` 在 Android 无对应物）

鸿蒙侧不设这两项时是"系统提示音响 1 秒，听感像一条普通通知，不像闹钟"。Android 上：

| 方案 | 效果 | 成本 | 建议 |
|---|---|---|---|
| A. 只用渠道音（默认） | 响一次（约 1~3 秒，取决于系统提示音长度） | 0 | **MVP 采用** |
| B. 渠道音用"闹钟铃声"而不是通知音（`RingtoneManager.TYPE_ALARM` + `USAGE_ALARM`） | 声音更响、走闹钟音量通道，听感接近闹钟 | 3 行 | **推荐一并采用** |
| C. 自己在 receiver 里用 `MediaPlayer` 循环播 6 秒 | 完全可控 | 需要一个前台服务或 wakelock 保证 receiver 结束后还能播；Doze/后台限制下容易被打断 | V1.1 再做，且只在"早安"槽位开 |

方案 B 的代码要点（渠道创建时一次性给，之后不可改）：

```kotlin
val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
val attrs = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_ALARM)
    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
    .build()
ch.setSound(uri, attrs)
```

注意：用户把媒体/闹钟音量调到 0 或开了勿扰时，什么都听不见。这不是 bug，
但 UI 上要有一句提示（鸿蒙侧的等价物是"通知被关掉了"文案）。

---

## 5. Doze / 国产 ROM：分层对策

### 5.1 标准层（不依赖任何用户操作）

| 机制 | 保证 | 已知限制 |
|---|---|---|
| `setExactAndAllowWhileIdle(RTC_WAKEUP)` | Doze 下仍会触发，会唤醒 CPU | **同一个 app 每 9 分钟最多触发一次**（官方："Neither `setAndAllowWhileIdle()` nor `setExactAndAllowWhileIdle()` can fire alarms more than once per nine minutes, per app."）。每天一次的槽位完全不受影响；但"2 分钟后又 2 分钟"的连发测试会被节流 |
| `setAlarmClock()` | Doze 下**照常触发**，系统视为最高优先级，会主动退出低电模式 | 显示状态栏闹钟图标；多应用共存时只显示最早的 |
| `ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` | 权限被授予时立刻重排 | API 31+ |
| 电池优化白名单（`isIgnoringBatteryOptimizations`） | 免于 Doze 的**网络/任务**限制 | 不解锁精确闹钟权限；也不保证国产 ROM 不杀 |

关键定量结论（写进 TEST_PLAN 的判据）：

- **不在 Doze** 时 `setExactAndAllowWhileIdle` 基本准时（误差 < 1 秒）；
- **在 Doze** 时：`setAlarmClock` 准点；`setExactAndAllowWhileIdle` 可能延后到 9 分钟窗口内。
  这条差异不是 bug，测试时必须分开断言（TEST_PLAN §5）。

### 5.2 引导层（用户操作，明确告知）

目标：让用户做三件事，UI 用"一次性引导卡"列出，每项显示当前状态。

| 项 | 检查方式 | 跳转 |
|---|---|---|
| 允许精确闹钟 | `canScheduleExactAlarms()` | `ACTION_REQUEST_SCHEDULE_EXACT_ALARM` |
| 忽略电池优化 | `PowerManager.isIgnoringBatteryOptimizations(pkg)` | 首选 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`（打开列表让用户自己选）；直接申请用 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` + `package:` uri（需在 manifest 声明权限） |
| 允许自启动 / 允许后台活动 | **无公开 API**，只能跳厂商页面 | 见下表 |
| 锁屏通知 / 通知渠道未被关 | `areNotificationsEnabled()` + `getNotificationChannel().importance != IMPORTANCE_NONE` | `ACTION_APP_NOTIFICATION_SETTINGS` |
| 全屏通知（14+） | `canUseFullScreenIntent()` | `Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` |

厂商"自启动管理"常见做法（**全部可能因 ROM 版本/机型失效，必须 `try/catch` + 回退到
`ACTION_APPLICATION_DETAILS_SETTINGS`**）：

| 厂商 | 常见 Component | 回退 |
|---|---|---|
| 小米 / Redmi（MIUI / HyperOS） | `com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity` | 应用详情页；另需引导"省电策略 -> 无限制" |
| 华为 / 荣耀（EMUI / HarmonyOS） | `com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity`；部分版本为 `...optimize.process.ProtectActivity` | 应用启动管理页 |
| OPPO / 一加 / realme（ColorOS） | `com.coloros.safecenter/com.coloros.safecenter.permission.startup.StartupAppListActivity`；耗电管理在 `com.coloros.oppoguardelf/...powerusage` 系 | 应用详情 -> 耗电管理 |
| vivo / iQOO（OriginOS / Funtouch） | `com.vivo.permissionmanager/com.vivo.permissionmanager.activity.BgStartUpManagerActivity` | i 管家 -> 自启动 |
| 三星 | 无独立入口 | 电池 -> 后台使用限制 -> 永不休眠的应用 |
| 通用兜底 | — | `ACTION_APPLICATION_DETAILS_SETTINGS` + `package:` uri |

实现要点：

- 用 `PackageManager.resolveActivity()` 或直接 `try { startActivity } catch (ActivityNotFoundException)`，
  失败就静默回退（不要弹"本机型不支持"的技术错误）。
- 用一个 `List<OemGuideTarget>` 数据驱动，新增厂商只加一行。
- **Play 合规**：直接申请 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 在 Google Play 上
  属于受限行为（政策要求白名单用途）。侧载版本可以用；上架版本改走"打开设置页让用户自己选"。

### 5.3 兜底层（前台服务常驻，默认不做）

只在用户**明确选择**"加强提醒可靠性"时启动，且必须：

- 通知常驻（`IMPORTANCE_LOW`、不可清除、文案"提醒守护运行中"），否则用户不知道为什么耗电；
- Android 14+ 声明 `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`
  说明用途，并申请 `FOREGROUND_SERVICE_SPECIAL_USE`；
- 提供关闭入口，且在电池设置里能一眼看到"正在运行"。

它**不能**替代 `AlarmManager`：前台服务防的是"进程被杀"，不解决"Doze 里没人唤醒你"。
所以它是"闹钟已经设上、但设备把进程杀干净后仍想在触发时做更多事（比如直接播语音）"的补强，
不是主方案。ADR-005 已经把它列为否决项（耗电 + 用户反感），这里保留为可选项而非默认。

### 5.4 "到底是谁把提醒吃掉了" —— 三段定位法

出问题先分清三类，判据完全不同：

| 现象 | 判据 | 结论 |
|---|---|---|
| 系统里有条目、到点没响 | `dumpsys alarm` 能看到我们的闹钟 + 无 `logcat` 的 receiver 记录 | ROM 冻结/推迟（走 §5.2 引导）；或设备在深度休眠且被厂商策略压制 |
| 系统里没有条目 | `dumpsys alarm` 查不到 | 我们自己取消了（`cancel` / 开关被关）、或应用被 force-stop、或从未成功注册 |
| 条目有、receiver 有、通知没有 | `dumpsys notification` 无记录；`areNotificationsEnabled()` 为 false / 渠道 `IMPORTANCE_NONE` | 通知权限或渠道问题 |
| 通知有但锁屏看不到 | 渠道 `lockscreenVisibility` / 系统"锁屏通知"设置 | 显示设置问题，不是调度问题 |

补充：**force-stop 之后闹钟必然不响**，这是平台设计（应用进入 stopped 状态，闹钟被清）。
所以测试"杀进程后是否还响"必须用 `am kill` 或从最近任务划掉，**不能**用 `am force-stop`
（TEST_PLAN §2 有具体命令）。

---

## 6. 时间计算：时区 / 夏令时 / 跨天

### 6.1 算法

`minSdk 26` 的额外好处：`java.time` 原生可用，**不需要 core library desugaring**。

```kotlin
fun nextTriggerAt(hour: Int, minute: Int, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMillis)
    val today = now.atZone(zone).toLocalDate()
    var candidate = today.atTime(hour, minute).atZone(zone)
    if (!candidate.toInstant().isAfter(now)) {          // 今天这个点已经过了（或正好等于 now）
        candidate = today.plusDays(1).atTime(hour, minute).atZone(zone)
    }
    return candidate.toInstant().toEpochMilli()
}
```

三个设计决定及其理由：

1. **用 `LocalDate.atTime().atZone()` 而不是 `Calendar.set(HOUR_OF_DAY, ...)`**：
   `atZone` 会按**目标日期当天**的时区规则解析（含 DST），而 `Calendar` 的 `set` 在夏令时切换日
   会误导（`Calendar` 的 `HOUR_OF_DAY` 设置后 `getTimeInMillis` 对不存在的时间处理不直观）。
2. **只做一次 `plusDays(1)`，不用 while 循环**：今天的候选不在将来 ⇒ 明天的同一本地时间必然在将来
   （最多 ±1 小时 DST 偏差，不会回到过去）。
3. **纯函数 + 显式 `now`/`zone` 参数**：可以直接单测，不依赖系统时钟和系统时区。

### 6.2 边界用例（这些是验收的一部分）

| # | 场景 | 期望 | 说明 |
|---|---|---|---|
| 1 | 现在是 07:29:59，槽位 07:30 | 今天 07:30:00 | 正常 |
| 2 | 现在是 07:30:00.000，槽位 07:30 | **明天** 07:30 | `isAfter` 判定为"不大于 now"，顺延一天。避免"设完立刻响" |
| 3 | 现在是 07:31，槽位 07:30 | 明天 07:30 | 同上 |
| 4 | 夏令时"春季前跳"：02:00 直接跳到 03:00，槽位 02:30 | 当天 **03:30** | `atZone` 对 gap 的处理是"按跳变前的偏移平移到之后"，即本地时间 +1 小时。**这是可接受的**：宁可晚一小时，也不能不响。文档必须写明，否则会被当成 bug |
| 5 | 同上，且现在已是 03:10 | 当天 03:30（不是等到明天） | 因为解析后是 03:30，仍在将来 |
| 6 | 夏令时"秋季回拨"：02:00 掉回 01:00，槽位 01:30 | 第一次 01:30（较早的那个偏移） | `atZone` 对重叠默认取较早偏移；触发后重排到次日，**不会**响两次 |
| 7 | 槽位 23:59，现在 00:00:30 | 当天 23:59 | 跨天边界；同一天内 |
| 8 | 槽位 00:00，现在 23:59:30 | 次日 00:00 | 30 秒后触发；`plusDays(1)` 路径 |
| 9 | 用户从 UTC+8 飞到 UTC-5，落地后打开 App | 按新时区重算，07:30 = 当地 07:30 | 靠 `TIMEZONE_CHANGED` 广播 + 启动时 `rescheduleAll()` |
| 10 | 用户手动把系统时间从 10:00 调回 08:00，槽位 07:30 | 次日 07:30（不是今天） | 已过。注意：调时间会让已设闹钟的 epoch 指向"旧时刻"，所以 `TIME_SET` 必须重排 |
| 11 | 设备关机 3 天 | 开机后：今天或明天的下一次，**不补发**过去 3 天 | 补发策略见 §6.4 |
| 12 | 槽位 02:30，夏令时 gap 那天且用户在 02:10 设的 | 当天 03:30 | 与 #5 一致 |

### 6.3 时钟与时区变更

`RTC_WAKEUP` 存的是 **epoch 毫秒**。用户改时区/改时间后，这个 epoch 仍指向"同一个绝对时刻"，
但它已经**不是**用户想要的"当地 07:30"了。所以：

- `ACTION_TIMEZONE_CHANGED` / `ACTION_TIME_CHANGED` → `rescheduleAll()`
- 启动与进页面也各做一次（兜住广播丢失、应用被冻结期间变更的情况）

### 6.4 错过的提醒怎么处理（已定：不补发，只如实说一次）

lead 决策 ③：**不补发**。补发会在错误的时间打扰（半夜补一句「早上好」比不补更糟）。

| 策略 | 行为 | 结论 |
|---|---|---|
| A. 不补发 + 如实告知 | 开机/启动时算下一次；状态行写一句"上次 07:30 的问候已错过" | **采用** |
| B. 单条补发一条通知 | 发一条"错过了一次"的系统通知 | **禁止**：通知本身就是打扰，而且用户可能正在开会 |
| C. 逐条补发 | 把错过的 N 条全发 | **禁止**：开机瞬间弹一串通知，会被系统限流 |

实现落点（详见 SPEC 铁律 7、SPEC §8.6）：

1. `rescheduleAll()` **先判错过、后覆盖 `nextTriggerAt`**（顺序反了就永远检测不到，SPEC §7.1）；
2. 判定用 `nextTriggerAt` + `lastFireAt` 两个时间戳，容忍窗口 `GRACE = 90 秒`
   （吸收 Doze 晚到与系统时钟微调；正常晚到会被 receiver 记账，不会误判）；
3. 判定结果写 `lastFireResult = "missed"`、`lastFireAt = 原 nextTriggerAt`（以"计划时刻"记账，
   这样界面能说"上次 07:30"）；
4. 界面只在状态行显示一次，用户看过即清空；**不弹窗、不响铃、不发通知、不进对话上下文**。

**这一段鸿蒙侧完全没有对应逻辑**（鸿蒙根本不知道有没有响过，因为永远响不了），
属于 Android 侧第一次拿到"真实触发"后才可能出现的问题。

---

## 7. 数据迁移：鸿蒙版 `reminders.json`

### 7.1 能不能自动迁移：不能

- 两个应用的包名不同（`com.livetts.app` vs `com.livetts.android`），沙箱目录互不可见；
- 没有共享的外部目录约定；
- HarmonyOS 侧的 `reminders.json` 位于 `filesDir`（应用沙箱），除了 hdc + root 之外拿不到。

所以现实路径只有两条：

1. **手动导入**（推荐先用这个）：`adb push` 到设备，App 内提供一个"从文件导入"入口（SAF）；
2. **不管它**：Android 是第一次真正能响的版本，让用户重新设一遍成本很低。

**关键**：即使导入，`reminderId` 也必须丢弃（§7.2）。

### 7.2 字段映射表

| 鸿蒙字段 | Android 字段 | 处理 | 原因 |
|---|---|---|---|
| `morning/evening/custom` | 同名 | **原样保留** | 键名相同，两端都可读 |
| `enabled` | `enabled` | **不直接采用**：初始写入 `desired`，`enabled` 由实际注册结果决定 | 鸿蒙的 `enabled=true` 表示"鸿蒙系统里有"，Android 里此时什么都没有 |
| `hour` / `minute` | 同名 | 原样保留 + clamp(0..23 / 0..59) | 手改的坏值不能崩 |
| `content` | 同名 | **原样保留**（含 `|||`） | 台词是用户资产，跨平台无损 |
| `reminderId` | `reminderId` | **丢弃**，写 `-1` | Android 没有系统注册 id（§8.1） |
| （无） | `registered` | 读不到该键 ⇒ 视为迁移而来 ⇒ `false` | 迁移判定规则 |
| （无） | `nextTriggerAt` | `0` | 由 `rescheduleAll()` 填 |
| （无） | `alarmClockMode` | `false`（自定义槽位由用户勾，问候类恒 false） | lead 决策 ②；鸿蒙没有"闹钟形态"概念 |
| （无） | `lastFireAt` | `0` | 不知道鸿蒙侧有没有响过（它也从来没响过） |
| （无） | `lastFireResult` | `""`（从没触发） | 取值见 SPEC §8.5 |
| （无） | `lastError` | 空 | — |
| `notificationId` / `label` / `hint` | 不落盘 | 常量 | 鸿蒙侧也不落盘 |

### 7.2.1 导入入口（lead 决策 ④：做，但排 P2）

- 走 SAF `ActivityResultContracts.OpenDocument`，选 `application/json`；
- 校验与导出规格见 **SPEC §11.1**（字段 clamp、`|||` 最多一个、大小上限 1 MB、
  `enabled` 一律置 false 后重排）；
- **导出一起做**：`MediaStore.Downloads` 下 `liveTTS/reminders-日期.json`，不需要存储权限；
- 导入后必须 `rescheduleAll()`，失败按铁律 1 回弹。
- 本轮骨架**不实现**，但接口位置预留：`ReminderStore.loadFrom(InputStream)` 与
  `ReminderStore.exportTo(context, uri)`。

### 7.3 迁移判定与自愈流程

```
读到 reminders.json
  └─ 是否缺 "registered" 键？
       ├─ 是（来自鸿蒙版，或从没被本版写过）
       │    -> desired = enabled；enabled = false；registered = false；nextTriggerAt = 0
       │    -> save()（立刻把新版结构落盘，避免每次启动重复判定）
       │    -> rescheduleAll()
       │         ├─ 成功 -> enabled = true（界面"已生效"）
       │         └─ 失败（精确闹钟权限没给）-> enabled 保持 false + lastError 横幅（铁律 1）
       └─ 否 -> 正常加载
```

一条必须写进实现注释的话：**迁移不能把"鸿蒙的 on"当成"Android 的 on"**。
这正是铁律 1 在数据层面的体现 —— 否则用户会看到一个亮着的开关和一条永远不响的提醒，
和在鸿蒙上遇到的情况一模一样。

### 7.4 双向可读性（回归测试项）

- Android 写入的文件**必须**仍然能被鸿蒙版的 `RawCfg` 解析（它只取已知键，未知键忽略）；
- 手段：共用键不改名、不改语义、新增键只用新名字。
- 验证：把 Android 写出的 json 手工喂给一个按鸿蒙 `mergeSlot` 逻辑写的单测
  （只需断言它能解析并拿到 `hour/minute/content/enabled`）。

---

## 8. 错误处理：如何区分"已注册 / 未注册"

这是 Android 侧**最重要**的一节。`AlarmManager` 没有 `reminderId`，也没有
`getAllValidReminders()` —— 系统不会告诉你"你有没有设过闹钟"。而铁律 1 要求开关必须等于
系统真实状态。所以必须自己造一个"真值"。

### 8.1 三个可用的信息来源及其盲区

| 来源 | 能回答 | 盲区 |
|---|---|---|
| 本地 flag `registered` | 我们"上一次以为"注册成功了 | 重装/清数据/被系统清掉后仍是 true → 假阳性 |
| `PendingIntent` 存在性探测（`FLAG_NO_CREATE`） | 系统里是否还有这个 PendingIntent 记录 | ① 闹钟被 `cancel()` 但 PI 没 `cancel()` 时会残留（假阳性，见 §2.5）；② 重启后 PI 记录清空，但我们的 flag 可能还是 true（假阳性） |
| `dumpsys alarm`（仅调试） | 系统的真实清单 | 只能人眼看，不能作为运行时判据 |

结论：**没有任何单一来源可信**，必须组合，并以"宁可真阴性"为原则
（宁可多注册一次，也不要显示一个不响的开关）。

### 8.2 状态真值表（实现必须照这个走）

| `desired` | `registered`（本地） | `PendingIntent` 探测 | 判定 | 动作 |
|---|---|---|---|---|
| false | false | null | 已关闭 | 无 |
| false | true / 非 null | 任意 | 已关闭但有残留 | `cancel()`（连带 `pi.cancel()`），清零字段 |
| true | false | null | 未注册 | `schedule()`；成功 → `registered=true` |
| true | false | 非 null | 残留 PI（上次没销毁干净） | `cancel()` 后 `schedule()` |
| true | true | null | **假成功**（重启/清数据/被 ROM 清） | `schedule()`（覆盖），成功后 `registered=true` |
| true | true | 非 null | 已注册（唯一可信的正向组合） | 再 `schedule()` 一次以对齐 `nextTriggerAt`（幂等，§2.3） |

第 6 行的"再设一次"看起来多余，其实必要：本地 `nextTriggerAt` 可能已经过期
（比如上次触发后重排失败、或用户改过时间），重设一次让本地值与系统值必然一致，
也顺便验证了权限仍然有效。

### 8.3 探测的实现细节

```kotlin
fun probe(context: Context, slot: ReminderSlot): PendingIntent? =
    PendingIntent.getBroadcast(
        context,
        1000 + slot.id,
        fireIntent(context, slot),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )
```

- `FLAG_NO_CREATE`：不存在返回 `null`，**不会**创建 —— 这是 probe 而不是 create。
- 必须同时带 `FLAG_IMMUTABLE`（API 31+ 的强制要求，即使是 `FLAG_NO_CREATE` 组合）。
- `Intent` 必须与创建时**filterEquals**：同样的显式组件、action、requestCode（§2.4）。
  用 `setPackage()` 或隐式 action 会导致探测永远返回 null。
- 探测本身很便宜（一次 binder 调用），可以在 UI 每次刷新时做，但**不要在每帧做**。

### 8.4 为什么"本地 flag 是主、探测是辅"

- 探测只能说明"PI 记录在"，不能说明"闹钟条目在"。真正的"条目在不在"没有 API。
- 因此正向判断永远要两个条件同时成立（`registered == true` **且** 探测非 null）——
  这正是真值表最后一行。
- 反向判断（"一定没注册"）只需要一个条件成立：探测为 null，或 `canScheduleExactAlarms()==false`。
- 重装/清数据的场景靠 `registered` 与 `nextTriggerAt` 一起兜：`nextTriggerAt <= now`
  且 `desired == true` ⇒ 一定需要重排。

### 8.5 与 UI 的映射

| 内部状态 | 开关 | 角标 | 时间行副标 | 横幅 / 状态行 |
|---|---|---|---|---|
| `desired && registered && probe` | 开 | 已生效 | `下次触发 明天 07:30` | 无 |
| `desired && !registered` | **关** | 未注册 | `尚未注册到系统` | 红：原因 + 处置按钮 |
| `!desired` | 关 | 无（或"已关闭"） | `每天 07:30（未开启）` | 无 |
| 能力门不过（§3.6） | 全部关 | 未注册 | — | 红：分两条写清"精确闹钟没开"或"通知没开"+「去开启」 |
| 渠道 `IMPORTANCE_NONE` / 通知被关 | 保持 | 已生效 | `通知已关闭，不会响` | 黄："通知被关掉了" |
| `lastFireResult == "missed"` | 不变 | 不变 | 不变 | **状态行**一次性写："上次 07:30 的问候已错过（设备当时不在线）"，用户看过即清 |
| `lastFireResult == "notify_failed"` | 不变 | 已生效 | `上次通知没发出去` | 黄："上次提醒响了但通知被拦下了" |
| `alarmClockMode == true`（仅自定义） | 不变 | 已生效 + 「闹钟」小标 | `下次触发 明天 07:30` | 无（勾选时用一句说明代价） |

注意第 2 行：界面必须显示出"用户意图还在"（否则他不知道自己设过），
但开关必须显示系统真实状态。这就是 `desired` 字段存在的全部理由。

最后两行是 Android 侧新增的：`missed` **只在状态行说一次**（绝不弹窗/响铃，铁律 7），
`notify_failed` 是"响了但用户没看见"的痕迹，必须能和"没响"区分开。

### 8.6 为什么 extras 里不放台词

`ReminderReceiver` 拿到 `slot_key` 后**重新读 `reminders.json`** 取最新台词，而不是靠 extras 传。
理由：

1. extras 参与不了 `filterEquals`，改了 extras 探测照样命中，容易让人误以为"内容会自动更新"；
2. 用户可能在两次触发之间改了台词，extras 里的是旧值（`FLAG_UPDATE_CURRENT` 只在重新创建
   PendingIntent 时才更新）；
3. 每天重排本来就会读到最新配置，行为一致。

**兜底**：如果读文件失败（极端情况），receiver 用一条内置通用文案发通知而不是什么都不做
（"时间到啦"），并在 `lastError` 记下读失败原因。宁可文案难看，也不要静默。

### 8.7 Android 失败面 → 用户话术

| 触发条件 | code（我们自定义） | 文案 | 处置建议 |
|---|---|---|---|
| `canScheduleExactAlarms()==false`（仅兼容路径） | `E_NO_EXACT_PERM` | "系统还没允许本应用设置精确闹钟，提醒暂时无法生效。" | 「去开启」+ 说明 Android 14 起新装应用默认关闭 |
| `SecurityException` | `E_SECURITY` | "注册精确闹钟被系统拒绝（SecurityException）：{msg}" | 同上（多半就是权限） |
| 通知权限缺失 / 渠道被关（能力门 §3.6） | `E_NO_NOTIFY` | "通知被关掉了，到点不会有任何提示。" | 「去开启通知」 |
| 渠道被关 | `E_CHANNEL_OFF` | "「角色提醒」通知渠道被关闭。" | 「去通知设置」 |
| 一次性提醒超过 7 天 | `E_TOO_FAR` | "最远只能设到 {日期}，再远我记不住。" | 让用户改时间（**不静默截断**，铁律见 SPEC §9.2） |
| 一次性提醒时间已过 | `E_TOO_SOON` | "这个时间已经过去了。" | 让用户改时间 |
| 读配置失败 | `E_LOAD` | "读 reminders.json 失败：{msg}（已改用默认值）" | 无（自愈） |
| 写配置失败 | `E_SAVE` | "写 reminders.json 失败：{msg}（重启后会丢掉这次的设置）" | 无 |
| 未知异常 | `E_UNKNOWN` | "注册提醒失败：{class}: {msg}" | 附原始信息 |

规则继承自铁律 2：**原始 message 一定要露出**（横幅小字，不翻译、不丢）。
Android 侧多一层：把 `Throwable.stackTraceToString()` 的前 5 行写进应用内日志，
方便用户截图反馈（鸿蒙侧等价物是 `AssistantExt.trace()` 写文件的 `ext.log`）。

**注册失败 ≠ 只回滚开关**：还要把"用户意图"留下（`desired` 仍为 true），
并给「重试」入口 —— 否则用户改好权限回来，还得自己记得去把三个开关重新打开一遍。

---

## 9. 接进 A1 工程需要改的地方（集成清单）

> 骨架代码在 `ReminderScheduler.kt.md`，这里只列"接线点"。

### 9.0 A1 现状对照（2026-12-11 核对 `app/`）

已存在：`app/build.gradle.kts`（`namespace/applicationId = com.livetts.android`、`minSdk 26`、
`compileSdk 36`、`targetSdk 36`、Compose + AndroidX）、`app/src/main/AndroidManifest.xml`、
`MainActivity.kt`（`ComponentActivity` + Compose，`exported="true"`，无 `launchMode`）、
`res/values/strings.xml`、`res/values/themes.xml`。

接入时要补的（按重要性排序）：

| # | 缺口 | 现状 | 要做什么 |
|---|---|---|---|
| 1 | **Manifest 里一条 `uses-permission` 都没有** | 22 行的最简 manifest | 按 §9.2 加 6 条权限 + 2 个 receiver |
| 2 | **没有 Application 类** | `<application>` 上没有 `android:name` | 加 `LivettsApp : Application`，`onCreate` 里注入 `ReminderConfig` + `ReminderNotifier.ensureChannel()` + 后台线程跑一次 `rescheduleAll()`。**注意**：即使不加 Application 也不会丢提醒（`notifySlot()` 内部会自己 `ensureChannel()`），只是少了"启动即修" |
| 3 | 没有 `res/drawable/` 目录 | 只有 `values/` | 新建 `res/drawable/ic_stat_reminder.xml`（§4.3 的 vector），注入 `R.drawable.ic_stat_reminder` |
| 4 | `MainActivity` 不读 intent extra | 只跑 `probeBackend()` | `onCreate` 与 `onNewIntent` 都要读 `livetts.slot_key`；`launchMode` 可保持默认（我们用的是 intent flags 的 `SINGLE_TOP`），但显式写 `android:launchMode="singleTop"` 更稳 |
| 5 | 没有提醒设置页 | Compose 只有一个 shell 页 | 按 `ReminderUi.viewOf()` 画三张卡（SPEC §2.2 的展示规则） |
| 6 | `strings.xml` 只有 `app_name` | — | 加渠道名、权限引导文案（避免硬编码进 Kotlin） |

**不需要改**的：ABI/NDK、assets 挂载、Compose BOM —— 提醒模块与它们零耦合。

### 9.1 目录与包

| 项 | 值 | 谁决定 |
|---|---|---|
| Kotlin 包 | `com.livetts.android.reminder` | 本文档（跟随 A1 的 `com.livetts.android`） |
| 源码目录 | `app/src/main/java/com/livetts/android/reminder/` | A1 |
| `minSdk` | **26**（`NotificationChannel` 与 `java.time` 免 desugar 的下限）—— A1 已定 | A1 |
| `compileSdk` / `targetSdk` | **36 / 36**（A1 已定）。行为落在 §3.2 的"14+"行；引导流程（§3.5）是**必须**的，不是可选优化 | A1 |
| 依赖 | 只用 `org.json`（Android 内置）+ 内置 `Notification.Builder`。A1 已引入 `androidx.core:core-ktx`，若偏好 `NotificationCompat` 也可换，但骨架刻意不依赖它，好让本模块能独立编译 | A1 |

### 9.2 Manifest（完整片段，可直接粘）

当前构建用 `USE_EXACT_ALARM`（lead 拍板，见 §3.3）。`SCHEDULE_EXACT_ALARM` 以注释形式留在旁边，
**两者绝不同时生效**；上架 Play 时按 §3.4 的清单互换。

```xml
<!-- ===== 精确闹钟：二选一，绝不同时声明（§3.3） ===== -->
<!-- 当前（侧载/内测）：安装即授予，用户不可撤销，受 Play 政策限制（§3.4 技术债） -->
<uses-permission android:name="android.permission.USE_EXACT_ALARM" />
<!-- 上架 Play 时换成下面这条，并把 ExactAlarmPermission.MODE 一起改（§3.4）
<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" />
-->

<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<!-- 【可选】锁屏全屏弹出。没有它只是退化成横幅，不影响提醒是否响。
     注意：Android 14+ targetSdk>=34 默认只授予通话/闹钟类应用，
     且 Google Play 会撤销非该类应用的 FSI 权限 —— 进 Play 必须申报用途，否则会被撤。 -->
<uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />
<!-- 【可选】渠道震动。不声明只是不震，不影响响铃。进 Play 无特殊申报要求，
     但用户可见"震动"授权项，属正常通知权限组。 -->
<uses-permission android:name="android.permission.VIBRATE" />
<!-- 只有真的做"直接申请忽略电池优化"时才需要；上架版本改走设置列表页，可不声明（§5.2 合规说明） -->
<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />

<application
    android:name=".LivettsApp"
    android:allowBackup="false"
    android:label="@string/app_name"
    android:supportsRtl="true"
    android:theme="@style/Theme.Livetts">

    <activity
        android:name=".MainActivity"
        android:configChanges="orientation|screenSize|screenLayout|keyboardHidden|uiMode"
        android:exported="true"
        android:label="@string/app_name"
        android:launchMode="singleTop">
        <intent-filter>
            <action android:name="android.intent.action.MAIN" />
            <category android:name="android.intent.category.LAUNCHER" />
        </intent-filter>
    </activity>

    <!-- 闹钟触发：只接受显式 Intent，只由系统投递，必须不导出 -->
    <receiver
        android:name=".reminder.ReminderReceiver"
        android:exported="false" />

    <!-- 开机/升级/改时间/改时区/权限变更。这些都是 protected broadcast，由系统发送，
         exported="false" 不影响系统投递 -->
    <receiver
        android:name=".reminder.BootReceiver"
        android:exported="false">
        <intent-filter>
            <action android:name="android.intent.action.BOOT_COMPLETED" />
            <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
            <action android:name="android.intent.action.TIME_SET" />
            <action android:name="android.intent.action.TIMEZONE_CHANGED" />
            <action android:name="android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" />
        </intent-filter>
    </receiver>
</application>
```

注意：

- **`android:name=".LivettsApp"`**：lead 已批准新增 Application 类。它做三件事：
  注入 `ReminderConfig`（图标 / Activity / 台词回调）、`ensureChannel()`、后台线程 `rescheduleAll()`。
  **即使这段没跑，`notifySlot()` 内部也会自建渠道**（双保险，进程被重建时 Application 会走，
  但保险不嫌多）。
- **不要**加 `LOCKED_BOOT_COMPLETED`：那时 `filesDir`（credential-encrypted）还读不到
  `reminders.json`，加了只会收到一个什么都干不了的广播。
- 不要给 `ReminderReceiver` 加 `<intent-filter>`：它只接受显式 Intent（§2.4），
  加了 intent-filter 反而要求 `exported="true"`（targetSdk 31+ 强制声明），
  等于让第三方 App 能伪造我们的提醒广播。
- `android:launchMode="singleTop"`：配合 intent flags 让"点通知"复用同一个 Activity，
  三个槽位各点一次不会叠出三个页面。
- 权限清单里标注【可选】的两条（`USE_FULL_SCREEN_INTENT` / `VIBRATE`）**删掉也不会让提醒失效**，
  只是少了全屏与震动；进 Play 时这两项容易被审核关注，需要如实申报用途。

### 9.3 资源

| 资源 | 路径 | 内容 |
|---|---|---|
| 小图标 | `app/src/main/res/drawable/ic_stat_reminder.xml` | §4.3 的 vector |
| 文案 | `res/values/strings.xml` | 渠道名、权限引导文案（先写死中文亦可，但别硬编码进 Kotlin） |
| 可选 | `res/raw/reminder_alarm.ogg` | 若要自定义铃声（先不做，用系统闹钟音） |

### 9.4 需要 A1 注入的四个值（`ReminderConfig`）

| 注入项 | 从哪来 | 不注入的后果 |
|---|---|---|
| `smallIconRes` | `R.drawable.ic_stat_reminder` | 退化为系统图标 + 警告日志（不崩） |
| `mainActivityClass` | `MainActivity::class.java` | 通知点不开 App（不崩） |
| `sayCallback` | `PersonaEngine` 的台词生成（可选） | "生成内容"按钮只填内置默认台词 |
| `applicationContext` | `Application.onCreate` | — |

---

## 10. 风险与待确认

| # | 风险 | 影响 | 最小验证 |
|---|---|---|---|
| 1 | 国产 ROM 冻结后台 / 拦截 alarm | 到点不响 | TEST_PLAN §8（真机 + 划掉进程 + 锁屏 30 分钟） |
| 2 | 通知权限缺失而精确闹钟正常 → 无声的假成功 | 开关亮、到点静默 | 能力门联合校验（§3.6）+ TEST_PLAN P4/P5 |
| 3 | 渠道重要性创建错（LOW） | 到点静默，且改代码无效 | TEST_PLAN §3.2（`dumpsys notification` 查 importance=4） |
| 4 | Android 14+ FSI 被撤 → 锁屏不弹全屏 | 体验降级（横幅仍在） | TEST_PLAN §7（真机 + Play 安装方式） |
| 5 | 三星/OPPO 等对 `setExactAndAllowWhileIdle` 的额外限制 | 延迟数分钟 | 真机 + `dumpsys deviceidle` 组合 |
| 6 | `PendingIntent` 身份写错（requestCode 重复） | 三个槽位互相覆盖 | 单测：三个槽位 PI 两两不等 |
| 7 | 用户手动改系统时间后闹钟错位 | 早/晚 1 小时 | TEST_PLAN §9（改时区后看 `nextTriggerAt`） |
| 8 | **`USE_EXACT_ALARM` 被带上 Play** | 应用被拒/下架 | 上架前按 §3.4 清单切回 `SCHEDULE_EXACT_ALARM`；ASSET/DESIGN 里有逐条改动表 |
| 9 | `setAlarmClock` 的状态栏图标打扰用户 | 体验争议（已用默认关规避） | lead 决策 ②：只有自定义槽位由用户勾选，问候类恒不勾 |

## 11. 明确不做

- 不用 `WorkManager` 做准点提醒（最小周期 15 分钟，ADR-005 已否决）；
- 不用 `JobScheduler` 替代闹钟；
- 不申请 `SYSTEM_ALERT_WINDOW`（悬浮窗）做"全屏弹出"，那是通知的职责；
- 不试图监听/覆盖系统闹钟应用；
- 不做"错过补发"（lead 决策 ③）；不做"问候类闹钟模式"（lead 决策 ②）；
- 不做任意条数的提醒列表（lead 决策 ⑤：三个固定槽位）。
