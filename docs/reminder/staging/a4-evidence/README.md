# A4 集成与 T0 冒烟证据

> 采集时间：2026-12-11 22:5x（Asia/Shanghai）／设备时钟 GMT 14:4x-14:5x
> 环境：<emulator>，Android 13（API 33），x86_64
> 构建：`powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1`
> APK：`app\build\outputs\apk\debug\app-debug.apk`，150,230,736 B（143.27 MB）

## 三轮 T0 的关系

| 轮次 | 构建 | 结果 | 用途 |
|---|---|---|---|
| run1 | 集成后首次构建（含 UI，未含 Store 写锁） | 通过 | 证明整条链路通；同时暴露两个 bug |
| run2 | 最终构建（UI 副本修复 + `Store.save` 加锁） | 通过 | **交付证据以这一轮为准** |

`bug-01-stale-card-before-fix.png` / `bug-02-reopen-shows-true-state.png` 是 run1 期间发现的
Compose 重组 bug 现场：系统里闹钟已按 15:48 排上、消息行已显示"已注册 今天 15:48"，
但卡片仍停在 12:00 / 已关闭（就地改 `var` 字段导致 Compose 认为参数没变而跳过重组）。
重开页面（bug-02）显示的是真实状态。

## 交付要回答的三个判据（run2，最终构建）

1. **`dumpsys alarm` 里有条目**：见 原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文）。
   到点前（14:53:42）三条 `RTC_WAKEUP`，其中自定义槽位：

   ```
   tag=*walarm*:com.livetts.android.action.REMINDER_FIRE
   type=RTC_WAKEUP origWhen=2026-12-11 14:55:00.000 window=0 exactAllowReason=policy_permission ...
   ```

   同文件里另两条：`2026-12-11 22:30:00.000`（晚间）与 `2026-12-12 07:30:00.000`（早安）。
   到点后（原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文））自定义槽位已滚到
   `2026-12-12 14:55:00.000`，并在 `Alarm manager stats` 里留下
   `+631ms running, 2 wakeups, 2 alarms: u0a126:com.livetts.android`。

2. **渠道 importance = 4（HIGH）**：见 原始 dump（原始 dump 含其它应用与设备信息，未随仓库发布；关键行摘录见正文）。

   ```
   NotificationRecord(... pkg=com.livetts.android ... id=1003 ... importance=4 ...
     Notification(channel=reminder_alarm_v1 ... category=reminder vis=PUBLIC))
   effectiveNotificationChannel=NotificationChannel{mId='reminder_alarm_v1', mName=角色提醒, ...
     mImportance=4, ... mSound=content://settings/system/alarm_alert, mVibrationEnabled=true ...}
   ```

3. **到点后通知真的出现**：`t0-run2-notification-shade.png`（通知栏里的完整卡片）
   与 `t0-run2-fsi-opened-app.png`（全屏意图把 App 拉到提醒页）。
   时序证据（logcat）：

   ```
   14:53:42  am kill 后 pid 为空，屏幕 Dozing
   14:55:00.290 I Reminder: 重排 custom 成功，下次 1797087300000     ← receiver 在**新起的进程**里跑
   14:55:00.299 I Reminder: 启动重排：alive=3 repaired=0 failed=0 missed=0 err=null
   14:55:00.678 I LivettsReminder: open from reminder: slot=custom fromReminder=true  ← 点/全屏意图进来
   ```

   即：进程已被 `am kill` 杀掉（不是 force-stop），闹钟仍把进程拉起来并发出通知。

## run2 操作序列（可复现）

1. `adb install -r app-debug.apk`（覆盖安装，`MY_PACKAGE_REPLACED` 触发重排，0 次写失败）
2. 启动 App → 首页「提醒设置」按钮 → 提醒页
3. 自定义槽位：关闭开关 → 用 `-1时/+1时/-1分/+1分` 把时间从 14:51 调到 **14:55**
   （`ui-run2-time-1455.xml`）→ 打开开关（`ui-run2-slot-on.xml`）
4. `input keyevent 3`（回桌面）→ `am kill com.livetts.android` → `pidof` 为空
5. `input keyevent 26`（锁屏，`mWakefulness=Dozing`）
6. 14:55:00 触发 → 通知 + 全屏意图
7. `input keyevent 224` 唤醒后抓图（唤醒前截屏是黑的：屏幕本来就是灭的，不是失败）

## 本轮发现并已修的两处真实缺陷

| 缺陷 | 现象 | 修法 |
|---|---|---|
| 并发写 `reminders.json` | 装包后 Application 的 `rescheduleAll` 与 `BootReceiver` 同时起线程，共用同一个 `reminders.json.tmp`；实测 `写 reminders.json 失败：无法替换旧文件` | `ReminderStore.save` 加 `@Synchronized`；复测同一场景 0 次失败 |
| Compose 重组被跳过 | 连点 `+1分` 时卡片不变（系统里其实已经改了），只有重开页面才显示真值 | 页面所有修改改成 `slot.copy()` 后再替换列表项，不再就地改已渲染实例 |

## 与 `INTEGRATION.md` 不符的地方（集成时踩到的）

| # | 文档写的 | 实际 |
|---|---|---|
| 1 | §1 P3「`gradlew.bat` 未满足」 | 已存在且可用，整列表格是过期状态 |
| 2 | S8 `pwsh -File scripts\build-apk.ps1` | 本机没装 PowerShell 7（`pwsh` 不在 PATH）；脚本 `#Requires -Version 5.1`，用 `powershell.exe -File` 跑，构建正常 |
| 3 | §4「`Ui.kt` 是可选的界面适配层」+ S7「一个按钮打开你 `Ui.kt` 里的页面」 | `Ui.kt` 里**没有页面**，只有 `viewOf/humanTime/consumeMissedNotice` 等纯函数。T0 要能从界面设时间，必须另写一个 Compose 页面（本轮新增 `ReminderScreen.kt`，第十个文件） |
| 4 | S9 通过标准只提渠道与 alarm | Android 13 上 `POST_NOTIFICATIONS` 是运行时权限，按 S9 脚本直接跑会"alarm 有条目、通知不出现"。必须补运行时授权（本轮用 `pm grant` 自动化，页面里也有真实请求） |
| 5 | S6 片段里的 `SCHEDULE_EXACT_ALARM` 注释行 | 行首仍是 `<uses-permission`，正则计数会变 7 条；已按任务要求改成单行 `<!-- ... -->`，`^\s*<uses-permission` 计到 6 条 |
| 6 | §4「除这三处外没有别的占位」 | 另有 S7 `MainActivity` 与 `LivettsApp` 的 `TODO(a1)` 注释（不是 `TODO()` 调用）；清单漏列 |
| 7 | 未提醒并发风险 | Application 启动重排与 `BootReceiver` 会并发写同一个 `reminders.json.tmp`，实测一次 `renameTo` 失败（已加锁修掉） |
| 8 | §3.3 只提 `USE_EXACT_ALARM` 安装即授予 | 该权限 **API 33 才有**。API 31/32 设备上系统不认识它，`canScheduleExactAlarms()` 为 false，能力门会拦住所有开关（本轮只在 API 33 验证） |

## 没验证到的（需要在真机/更高 API 上补）

- **声音与振动**：模拟器以 `-no-audio` 启动，听不到闹钟音、摸不到振动。
  渠道本身 `mSound=alarm_alert` + `mVibrationEnabled=true` 已确认。
- **API 31/32 设备**：`USE_EXACT_ALARM` 是 API 33 才有的权限，31/32 上系统不认识它，
  `canScheduleExactAlarms()` 会返回 false → 能力门会拦住所有开关。本轮只在 API 33 上验证。
- **Android 14/15 的全屏意图**：`Notifier.canUseFullScreen()` 在 SDK≥34 走
  `canUseFullScreenIntent()`，拿不到就退化成横幅（降级，不是失败）。本轮是 API 33。
- **真实锁屏（有密码）**：模拟器 `isKeyguardShowing=false`，全屏意图直接盖过锁屏，
  所以"锁屏上长什么样"这部分无法在本环境复现。
