# A6 Miuix 迁移 · 合并说明

- 实验副本：`E:\liveTTS-Android-miuix`（git 自建，基线 commit `f50378c`）
- 成果提交：`eebd184`（feat(ui): 换用 Miuix 0.8.8 重写首页与提醒页）
- 完整补丁：`E:\liveTTS-Android-miuix\probe\patches\0001-feat-ui-Miuix-0.8.8-MIUI-HyperOS.patch`
  （`git apply -R --check` 已通过，说明与 `eebd184` 完全一致）
- APK：`E:\liveTTS-Android-miuix\app\build\outputs\apk\debug\app-debug.apk`
  （153,806,966 B / 146.68 MB，md5 D869B3F2A85508312B0992177A6073FD）

## 1. 为什么是 0.8.8，不是 0.9.x

Maven Central 上 `top.yukonga.miuix.kmp:*` 的**已发布最新版是 0.8.8**（2026-03-22），
不存在 0.9.0/0.9.5-rc06（那是 main 分支未发布版本 / GitHub 上的版本号）。
`maven-metadata.xml` 的 `latest`/`release` 都是 `0.8.8`，目录列表里 0.8.8 之后没有新版本。

0.8.8 的 POM / Gradle module 依赖正好是：`kotlin-stdlib 2.3.20`、
`org.jetbrains.compose.foundation:foundation 1.10.3`、
`org.jetbrains.compose.material3:material3-window-size-class 1.9.0`、
`org.jetbrains.androidx.navigationevent:navigationevent-compose 1.0.1`、
`io.github.kyant0:shapes 1.2.0`、`com.materialkolor:material-color-utilities 4.1.1`。
也就是说 Kotlin 必须 >= 2.3.20（Kotlin 元数据只能被同版本或更新的编译器读取）。

## 2. 版本 / 依赖 diff（主工程 -> 副本）

```
Kotlin   (org.jetbrains.kotlin.android)         2.1.10        -> 2.3.20
Kotlin   (org.jetbrains.kotlin.plugin.compose) 2.1.10        -> 2.3.20
AGP      com.android.application               8.9.1         -> 8.9.1   （未动）
Gradle   gradle-wrapper                        8.11.1        -> 8.11.1  （未动）
JDK      org.gradle.java.home / JAVA_HOME      21            -> 21      （未动）
Compose  androidx.compose:compose-bom          2024.12.01    -> 2026.03.00
         即 ui/foundation/runtime              1.7.6         -> 1.10.5
            material3                           1.3.1         -> 1.4.0
Miuix    top.yukonga.miuix.kmp:miuix           (无)          -> 0.8.8
         解析到 miuix-android AAR               （1.62 MB，517 个 class，源码 Apache-2.0）
```

为什么 BOM 选 2026.03.00：Miuix 背后的 Compose Multiplatform 1.10.3 的 Android
变体只是 androidx 的门面，`foundation` POM 直接依赖 `androidx.compose.foundation:foundation:1.10.5`。
BOM 2026.03.00 恰好把 ui/foundation/runtime 定为 1.10.5、material3 定为 1.4.0，
是唯一能让全栈版本对齐的 BOM（2026.02.01 是 1.10.4，2026.03.01 是 1.10.6）。

**没有**引入 `org.jetbrains.compose` Gradle 插件，**没有**用 dependencySubstitution，
**没有**用 `-Xskip-metadata-version-check`。Miuix 的 android 变体本来就走 androidx 坐标，
直接用 androidx BOM + 新 Kotlin 即可，构建链改动最小。

## 3. 改动文件（6 个）

| 文件 | 性质 |
|---|---|
| `build.gradle.kts` | Kotlin 2.1.10 -> 2.3.20（两处 plugin 版本 + 注释） |
| `app/build.gradle.kts` | BOM 2024.12.01 -> 2026.03.00；新增 `implementation("top.yukonga.miuix.kmp:miuix:0.8.8")` |
| `app/src/main/java/com/livetts/android/ui/LivettsTheme.kt` | **新增**：Miuix `darkColorScheme` 定制（背景 `#0E1016`、卡片 `#161A22`、主色 `#5FD3A0`），`LivettsTheme {}` |
| `app/src/main/java/com/livetts/android/MainActivity.kt` | ShellScreen 用 Miuix `Scaffold`/`SmallTopAppBar`/`Card`/`BasicComponent`/`Button` 重写；Activity 逻辑只把 `MaterialTheme{}` 换成 `LivettsTheme{}` |
| `app/src/main/java/com/livetts/android/reminder/ReminderScreen.kt` | 只换视图层：`Card`/`BasicComponent`/`Switch`/`TextButton`/`SmallTopAppBar`/`IconButton`；`commit()`/`setEnabled()`/`shiftTime()`/`readScreenState()`/调度器调用**一字未改** |
| `app/src/main/res/values/themes.xml` | 平台主题 Light -> dark，`windowBackground`/`statusBarColor`/`navigationBarColor` = `#0E1016` |

`settings.gradle.kts` **不需要改**（Miuix 在 Maven Central，现有 `mavenCentral()` 已覆盖；
Kotlin/Compose 插件也在现有仓库里）。

## 4. 合并时唯一的冲突点

主工程 `MainActivity.kt` 现在被 A7 改过（`TtsDeviceSelfTest` / `runTtsSelfTest()` /
`selfTestLines` / `selfTestRunning` / ShellScreen 多了 3 个参数和一个"跑 TTS 设备自检"按钮 + 自检输出区）。
合并时不要整文件覆盖，而是：

1. Activity 里保留 A7 的 `selfTestLines` / `selfTestRunning` / `runTtsSelfTest()`，只把
   `setContent { MaterialTheme { ... } }` 换成 `setContent { LivettsTheme { ... } }`。
2. 把 A7 的 3 个新参数搬进 Miuix 版 `ShellScreen(report, onOpenReminder, selfTestLines, selfTestRunning, onRunSelfTest)`。
3. 自检按钮用 Miuix `Button(onClick = onRunSelfTest, enabled = !selfTestRunning, colors = ButtonDefaults.buttonColorsPrimary())`，
   自检输出区用 `SmallTitle("TTS 自检")` + `Card { lines.forEach { BasicComponent(title = it) } }`（或直接 `Text` + Monospace）。
4. 其余 5 个文件与 A7 的改动无重叠（`app/build.gradle.kts` 只需合并 `dependencies {}` 里那 2 行，
   A7 的 asset staging 在文件上半部分，互不影响）。

## 5. 验证记录（副本 APK，模拟器 emulator-5554 / Android 13）

- `assembleDebug`：BUILD SUCCESSFUL（首轮冷构建 68.9s，增量 2-4s），APK 153,806,966 B。
- 首页/提醒页截图：`probe/shots/a6-home.png`、`probe/shots/a6-reminder.png`（均非白屏，Miuix 暗色生效）。
- 提醒 T0 复测（最终提交的 APK）：
  - 15:13:12 把"自定义提醒"改到 15:16（UI 点 +1分 5 次：15:11 -> 15:16，验证连点不丢、不误触）
  - 15:13:12 `adb shell am kill com.livetts.android`，`pidof` 为空
  - 15:16:00.009 logcat：`ActivityManager: Start proc ... for broadcast {com.livetts.android/...ReminderReceiver}`
  - `dumpsys notification`：`pkg=com.livetts.android id=1003 importance=4 channel=reminder_alarm_v1 category=reminder vis=PUBLIC`
  - 通知栏截图：`probe/shots/a6-notification.png`
- 未改动 `com/livetts/android/reminder/` 下除 `ReminderScreen.kt` 以外的任何文件（`git show --stat` 可查）。
- 未改动 `native/`、`app/src/main/cpp`、JNI、`scripts/NOTES-A1.md`。

## 6. 遗留 / 风险

- Miuix 0.8.8 的 README 自述 experimental；API 会变，所以版本号写死 `0.8.8`（未用 `+`/`latest.release`）。
- 升级收益之外的成本：Kotlin 2.3.20 + Compose 1.10.5 一并升级，属于一次性大跳；
  未来回到更低 Kotlin 不可能（Miuix 元数据锁 2.3.20+）。
- 未使用 `miuix-preference` / `miuix-icons-symbol` / `miuix-squircle` / `miuix-blur`
  （现有两个页面用不到；图标在核心 `miuix` 里已有 `MiuixIcons.Basic.*`）。
- 库里没有"返回箭头"图标，用 `MiuixIcons.Basic.ArrowRight` + `Modifier.rotate(180f)` 代替，
  这是唯一一处"拼"出来的视觉，不是临时 hack。
- Agent 模拟器上的包已装回主工程 APK；要看 Miuix 版请 `adb install -r` 上面的副本 APK。
