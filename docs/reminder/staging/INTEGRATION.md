# 提醒模块集成清单（INTEGRATION）

> 本目录 `docs/reminder/staging/` 是**待落盘的源码**，不是工程的一部分（放在 `docs/` 下不会被 Gradle 编译）。
> 目的：把"抄代码块"这个易错动作提前做掉，让集成退化成 **复制 + 改 Manifest + 跑验证**。
>
> 上游文档：`../SPEC.md`（产品语义）、`../ANDROID_DESIGN.md`（实现方案）、`../ReminderScheduler.kt.md`
> （与本目录内容同源的设计说明）、`../TEST_PLAN.md`（验收）。
> 三个 `.md` 与 staging 的对应关系：`ReminderScheduler.kt.md` 里的代码块 === staging 里的 `.kt` 文件。

---

## 0. 这个目录是什么 / 不是什么

| 是 | 不是 |
|---|---|
| 可直接复制的 9 个 `.kt` + 1 个 `LivettsApp.kt` | 一个能独立编译的 module（没有 build.gradle.kts，也不打算有） |
| 一份含有 6 条权限和完整 `<application>` 的 Manifest 片段 | 已经合并进 `app/` 的成品 |
| 一份含 20 多个 string 资源的补充文件 | 多语言方案（只做中文，占位为了以后不返工） |

**不会自动生效**：把文件放进 `app/` 之前，提醒功能对 App 完全透明（没有改动任何现有行为）。

---

## 1. 前置条件（**必须等 A1**）

| # | 条件 | 检查命令 | 当前状态（2026-12-11） |
|---|---|---|---|
| P1 | `com.livetts.android` 命名空间与 `applicationId` | `Select-String -Path app\build.gradle.kts -Pattern 'namespace\|applicationId'` | 已满足 |
| P2 | `minSdk 26` / `compileSdk >= 34` | 同上 | 已满足（26 / 36 / 36） |
| P3 | `gradlew.bat` 存在（否则无法编译验证） | `Test-Path gradlew.bat` | **未满足**（A1 尚未生成 wrapper；`scripts\build-apk.ps1` 已就绪，它只差 wrapper） |
| P4 | `MainActivity.kt` 存在且包名 `com.livetts.android` | `Test-Path app\src\main\java\com\livetts\android\MainActivity.kt` | 已满足 |

**P3 是唯一硬门禁**：没有 wrapper 时就只能做 S1~S7（复制类工作），S8/S9 的验证必须等 A1。
S1~S6 本身不会破坏构建（新文件不与任何现有代码冲突），但**S6 改 Manifest 之后如果 Application 类没同步复制，App 会启动即崩**（找不到 `.LivettsApp`）—— 所以 S2 必须在 S6 之前完成。

---

## 2. 集成步骤（按顺序执行）

> 所有命令都以仓库根 `E:\liveTTS-Android` 为工作目录。
> 建议先 `git -C . status` 确认干净，出问题好回滚。

### S1 · 复制提醒包（9 个文件）

```powershell
$stage = 'E:\liveTTS-Android\docs\reminder\staging'
$app   = 'E:\liveTTS-Android\app\src\main'

New-Item -ItemType Directory -Force "$app\java\com\livetts\android\reminder" | Out-Null
Copy-Item "$stage\com\livetts\android\reminder\*.kt" "$app\java\com\livetts\android\reminder\" -Force
Get-ChildItem "$app\java\com\livetts\android\reminder" | Select-Object Name, Length
```

期望：9 个文件，包名全部是 `com.livetts.android.reminder`。

文件与类名对照（Kotlin 不要求文件名等于类名，所以原样复制即可：

| 文件 | 内含声明 |
|---|---|
| `Config.kt` | `ReminderConfig` |
| `Slot.kt` | `ReminderSlot` + `clampInt` / `defaultContentFor` / `mainLineOf` / `subLineOf` / `notificationTextOf` |
| `Store.kt` | `ReminderStore` + `LoadResult` |
| `Scheduler.kt` | `ReminderScheduler` + `ScheduleResult` + `ReconcileResult` |
| `Notifier.kt` | `ReminderNotifier` |
| `Permissions.kt` | `ExactAlarmPermission` + `ReminderCapability` + `ReminderPermissions` |
| `Receiver.kt` | `ReminderReceiver` |
| `BootReceiver.kt` | `BootReceiver` |
| `Ui.kt` | `ReminderUi` + `SlotView` + `SlotBadge` |

### S2 · 复制 Application 类（**必须在 S6 之前**）

```powershell
Copy-Item "$stage\LivettsApp.kt" "$app\java\com\livetts\android\LivettsApp.kt" -Force
```

包名是 `com.livetts.android`（与 `MainActivity`、`R` 同包）。它依赖 S3 的 drawable 资源 id
`R.drawable.ic_stat_reminder`，所以 **S3 要在 S8 编译之前**完成。

### S3 · 复制通知小图标

```powershell
New-Item -ItemType Directory -Force "$app\res\drawable" | Out-Null
Copy-Item "$stage\res\drawable\ic_stat_reminder.xml" "$app\res\drawable\" -Force
```

### S4 · 复制文案资源

```powershell
Copy-Item "$stage\res\values\strings.additions.xml" "$app\res\values\strings_reminder.xml" -Force
```

注意**目标文件名必须是 `strings_reminder.xml`**（不能带点）：staging 里叫
`strings.additions.xml` 只是为了避免被误当成真资源文件，aapt2 对 `res/values` 下的文件名有要求。
资源名统一 `livetts_reminder_` 前缀，与现有 `strings.xml` 不撞名，所以整文件合并即可。

### S5 · Manifest 块 A：加 6 条权限

打开 `app\src\main\AndroidManifest.xml`，把 `staging\Manifest.fragment.xml` 的
**块 A**（6 个 `<uses-permission>`，含注释）粘贴到 `<manifest ...>` 之后、`<application>` 之前。

要点：

- `USE_EXACT_ALARM` **生效**；`SCHEDULE_EXACT_ALARM` 保持注释（二选一，不同时声明）；
- `USE_FULL_SCREEN_INTENT` / `VIBRATE` / `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 标了【可选】，
  可以先全加（不影响行为），上架 Play 前再按注释裁剪与申报。

### S6 · Manifest 块 B：替换整个 `<application>`

用片段里的**块 B** 整体替换现有 `<application ...> ... </application>`。与 A1 当前版本的差异只有三处：

| 差异 | 为什么 |
|---|---|
| `android:name=".LivettsApp"` | 新增 Application 类（`ensureChannel` + 启动重排） |
| `android:launchMode="singleTop"` | 点通知复用同一实例，否则三个槽位点三次叠三个页面 |
| 两个 `<receiver>` | `ReminderReceiver`（无 intent-filter，`exported="false"`）+ `BootReceiver`（5 个 action，`exported="false"`） |

**不要**给 `ReminderReceiver` 加 `<intent-filter>`：它只接受显式 Intent；加了 filter 就强制
`exported="true"`，等于让第三方 App 能伪造"角色提醒"广播。

**不要**加 `LOCKED_BOOT_COMPLETED`：那时 `filesDir` 还是 credential-encrypted，读不到 `reminders.json`。

### S7 · MainActivity 读 intent extra（改 A1 已有文件）

这一步改的是 A1 的 `MainActivity.kt`。最小改动（两处）：

```kotlin
// 1) onCreate 里、setContent 之前加一行：
handleReminderIntent(intent)

// 2) 新增两个方法：
override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleReminderIntent(intent)
}

/**
 * 点通知进来时读槽位 key。
 * key 的取值是 "morning"/"evening"/"custom"；from_reminder=true 表示
 * "用户是点了提醒通知进来的"，页面可以顺势用语音把定稿台词念出来。
 * TODO(a1): 把这两个值接到页面状态里（提醒页定位到对应槽位 / 首页播报）。
 */
private fun handleReminderIntent(intent: Intent?) {
    val key = intent?.getStringExtra("livetts.slot_key") ?: return
    val fromReminder = intent.getBooleanExtra("livetts.from_reminder", false)
    Log.i("LivettsReminder", "open from reminder: slot=$key fromReminder=$fromReminder")
}
```

不改也能跑通"提醒响"这条主链路 —— 只是点通知进来后 App 不知道是哪个槽位。

### S8 · 编译（**需 A1 提供 gradlew.bat**）

```powershell
cd E:\liveTTS-Android
pwsh -File scripts\build-apk.ps1              # 默认 assembleDebug
# 或直接装到模拟器：
pwsh -File scripts\build-apk.ps1 -Task installDebug
```

期望：`BUILD SUCCESSFUL`。若报 `Unresolved reference: LivettsApp` / `ic_stat_reminder`，
说明 S2 / S3 没做；若报 Manifest merger 冲突，检查是否漏了 S5 的某个权限。

### S9 · 冒烟验证（模拟器）

```powershell
$pkg = 'com.livetts.android'
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n "$pkg/.MainActivity"
Start-Sleep -Seconds 3

# 1) 渠道建出来了，且 importance=4（HIGH）
adb shell dumpsys notification --noredact | Select-String "reminder_alarm_v1" -Context 0,8

# 2) 早安/晚间默认 desired=true，启动重排后系统里应有 2 条条目
adb shell dumpsys alarm | Select-String $pkg -Context 2,4
```

通过标准：**渠道 `importance=4`** + **`dumpsys alarm` 里有 2 条 `RTC_WAKEUP`**。
之后按 `../TEST_PLAN.md` §2 做 T0（把自定义槽位设成 +2 分钟 → 锁屏 → 看是否弹）。

---

## 3. 验证清单（复制粘贴用）

| # | 检查 | 命令 | 期望 |
|---|---|---|---|
| V1 | 文件齐全 | `Get-ChildItem app\src\main\java\com\livetts\android\reminder` | 9 个 `.kt` |
| V2 | Application 已注册 | `Select-String -Path app\src\main\AndroidManifest.xml -Pattern 'LivettsApp'` | 命中 1 行 |
| V3 | 权限条数 | `Select-String -Path app\src\main\AndroidManifest.xml -Pattern 'uses-permission'` | >= 6 行（含注释内的不算） |
| V4 | 接收器已注册 | `Select-String -Path app\src\main\AndroidManifest.xml -Pattern 'reminder\.(Reminder\|Boot)Receiver'` | 命中 2 行 |
| V5 | 渠道重要性 | `adb shell dumpsys notification --noredact \| Select-String "importance=4"` | 命中 |
| V6 | 闹钟已排 | `adb shell dumpsys alarm \| Select-String $pkg` | 2~3 条 |
| V7 | 端到端 | TEST_PLAN §2 的 T0 | 锁屏能弹出 + 声音 + 点开 App |

---

## 4. 故意留下的 `TODO()`（及其卡点）

| 位置 | 内容 | 卡在什么信息上 |
|---|---|---|
| `Store.kt` `importFrom()` | SAF 导入（SPEC §11.1：大小上限、字段 clamp、`enabled` 一律置 false） | lead 决策 ④ 定为 **P2**，本轮不实现。留 `TODO()` 是为了让调用方一编译就知道"还没好"，而不是拿到一个静默返回默认值的假实现 |
| `Store.kt` `exportTo()` | 导出到 `MediaStore.Downloads` | 同上（P2） |
| `LivettsApp.kt` `sayProvider` | 接入人格层，让"生成内容"真正能跑 LLM | **等人格层（A1 的 LlmBridge / 后续 PersonaEngine）出现**。当前显式给 `{ _ -> null }`：这是契约内的"不可用"，界面会如实显示"人格引擎未加载"，不会骗用户 |

除这三处外没有别的占位。`Ui.kt` 是可选的界面适配层，若 A1 想自己画 Compose 页面，
可以只保留 `viewOf()` / `humanTime()` 两个函数，其余删掉不影响编译。

---

## 5. 两条**容易踩反**的实现约定（写页面前务必看）

### 5.1 能力门只拦"从关变开"，不自动注销已注册的槽位

这是 `ANDROID_DESIGN.md` §8.5 与 `TEST_PLAN.md` P7 之间需要说清的一个细节：

| 场景 | 正确行为 | 为什么 |
|---|---|---|
| 用户点开关（关 → 开），但能力门不过 | **拦住**，开关不许变开，横幅写清是"精确闹钟"还是"通知"没过 | P7：否则就是"闹钟设上了但到点静默"的假成功 |
| 槽位已经注册着，用户后来在系统里关了通知 | **开关保持开** + 黄色横幅 + `lastError` 记 `E_NO_NOTIFY` | 若这时自动注销，用户只是临时静音一次通知，设置就被清空了 —— 比假成功更糟 |

判断"能不能把开关打开"用 `ReminderCapability.read(context).allOk`；
判断"开关现在该显示什么"用 `ReminderUi.viewOf(...)`（它只看 `desired && registered && probe`）。
**这两个判断不能混用。**

### 5.2 `missed` 提示只出现一次

`ReminderUi.consumeMissedNotice(slots)` 会**就地清空** `lastFireResult`，所以调用方拿到
非 null 之后**必须** `ReminderStore.save()`，否则下次进页面又会出现一次。
（自测点见 `ReminderScheduler.kt.md` §11 的第 7/8 条。）

---

## 6. 回滚

```powershell
cd E:\liveTTS-Android
git checkout -- app/src/main/AndroidManifest.xml   # 还原 Manifest
Remove-Item -Recurse -Force app\src\main\java\com\livetts\android\reminder
Remove-Item -Force app\src\main\java\com\livetts\android\LivettsApp.kt
Remove-Item -Force app\src\main\res\drawable\ic_stat_reminder.xml
Remove-Item -Force app\src\main\res\values\strings_reminder.xml
```

回滚后 App 行为与集成前完全一致（提醒模块整体消失，没有任何残留的权限或组件声明）。
若 `MainActivity.kt` 已按 S7 改过，也要一并还原（它只多了两处，不影响其它功能）。
