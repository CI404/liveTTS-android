# A1 踩坑记录（工程骨架与构建链）

> 面向 A2/A3/A4 与整合阶段。每条 = 现象 / 原因 / 对策。只写**会再次遇到的**，不写一次性笔误。
> 最后更新：2026-12-11

---

## 1. 工具链

### 1.1 `sdkmanager` 下载 NDK 会**静默挂死**（0 字节，进度条停住）

- 现象：`sdkmanager "ndk;27.0.12077973"` 进度停在 70%，日志反复刷
  `Downloading android-ndk-r27-window`，但
  `Sdk\.temp\PackageOperation02\android-ndk-r27-windows.zip` **一直是 0 字节**，十几分钟不动。
- 原因：未定位到根因（怀疑连接被中间设备掐住后不报错不重连）。`cmake;3.22.1` 和
  `platforms;android-36` 走同一个 sdkmanager 却正常装完，所以不是权限/磁盘/许可证问题。
- 对策：**别等它**。直接下载官方 zip 并解包到 `Sdk\ndk\<version>\`：
  ```powershell
  # dl.google.com 单连接实测 ~280 KB/s，用分段并行可拉到 ~1 MB/s
  & scripts\download-parallel.ps1 `
      -Url https://dl.google.com/android/repository/android-ndk-r27-windows.zip `
      -OutFile E:\liveTTS-Android\tools\android-ndk-r27-windows.zip -Parts 8
  Expand-Archive ...\android-ndk-r27-windows.zip -DestinationPath C:\...\Sdk\ndk\
  Rename-Item C:\...\Sdk\ndk\android-ndk-r27 C:\...\Sdk\ndk\27.0.12077973
  ```
  AGP 的 NDK 自动探测需要 `package.xml`，但**我们自己用 cmake 命令行调 toolchain 文件，只要
  `source.properties` 和 `build\cmake\android.toolchain.cmake` 在位即可**，不依赖 sdkmanager 元数据。

### 1.2 `compileSdk = 36` 在本机原本**必然失败**

- 现象：`platforms\` 里只有 `android-37.0`（`Pkg.Desc=Android SDK Platform 17`、
  `AndroidVersion.ApiLevel=37.0`）。Gradle 找的是目录名 `platforms\android-36`，不会匹配 `android-37.0`。
- 对策：`sdkmanager "platforms;android-36"`。别想着「37.0 比 36 新可以顶替」，目录名是精确匹配。

### 1.3 机器上**没有可用的 JDK 21**，而 JDK 25 编不了 Gradle 8.x

- 实测：Android Studio `jbr` = 25.0.3，DevEco `jbr` = 25.0.2，
  `C:\Program Files\Eclipse Adoptium\jre-17.0.16.8-hotspot` 是 **JRE**（`bin\javac.exe` 不存在），不能当 JDK 用。
- 现象（若用 25）：Gradle 8.x 会直接 `Unsupported class file major version 69`。
- 对策：Temurin 21 解压到 `E:\liveTTS-Android\jdk\`，`gradle.properties` 里
  `org.gradle.java.home=E:/liveTTS-Android/jdk/<jdk-21...>`。**不要改系统 PATH / JAVA_HOME**，
  否则会和 DevEco 的鸿蒙工具链互相打架。

### 1.4 网络：**单连接被限速到 ~280 KB/s，但多连接可叠加到 ~1 MB/s+**

- 实测（同一台机器，`curl -r 0-3000000` 取 3 MB）：
  | 源 | 速度 |
  |---|---|
  | dl.google.com | 279 KB/s |
  | api.adoptium.net（跳 GitHub release assets） | 1135 KB/s |
  | repo.huaweicloud.com | 1032~1161 KB/s |
  | services.gradle.org（跳 GitHub release assets） | 1022 KB/s |
  | mirrors.cloud.tencent.com | 29~266 KB/s |
  | mirrors.tuna.tsinghua.edu.cn/gradle | 404（该路径不存在） |
- 结论：**Gradle 分发包和 JDK 走官方/GitHub 最快，NDK 只能靠 dl.google.com + 分段并行**。
  `scripts\download-parallel.ps1` 就是为此写的（分段、可续跑、按 Content-Length 校验）。

### 1.5 别用嵌套 `pwsh -File` 启后台任务

- 现象：`pwsh -NoProfile -File xxx.ps1` 报 `无法将“pwsh”项识别为 cmdlet`。
- 原因：本会话的工具进程是用绝对路径起的 pwsh，`pwsh` 不在子进程 PATH 上。
- 对策：后台任务里**直接 `& 'E:\...\script.ps1'`** 调用，不要再套一层 `pwsh`。

---

## 2. llama.cpp 编译

### 2.1 源码版本比预期新很多，`src/` 已重构

- `E:\liveTTS\tools\llama.cpp` 是 **2026-11-26** 的提交（`28148b5`），版本号 `1.1.0-dev`。
- `src/` 下已经是「一个大 `llama` 静态库 + `models/*.cpp` 按 glob 编进去」的结构
  （`llama.cpp` / `llama-graph.cpp` / `llama-kv-cache*.cpp` / `llama-vocab.cpp` ...），
  不再有历史上那种按模块拆多个 target 的布局。
- `include/llama.h` 提供 **`llama_version()`**（直接返回版本串），这是 `nativeGetVersion()` 的最省事实现；
  `llama_print_system_info()` 给后端/CPU 特性串。

### 2.2 `BUILD_SHARED_LIBS` 在 Android 上**默认是 ON**

- `CMakeLists.txt` L71-79：非 MINGW/WASM 时 `BUILD_SHARED_LIBS_DEFAULT=ON`。
  不显式关掉的话，llama/ggml 会编成 4 个 `.so`（`libllama.so`、`libggml.so`、`libggml-base.so`、`libggml-cpu.so`），
  APK 里要多打 4 个文件、加载顺序还会互相依赖。
- 对策：`-DBUILD_SHARED_LIBS=OFF` 强制静态，最后只出一个 `libllama_jni.so`。
  注意静态库需要 `-DCMAKE_POSITION_INDEPENDENT_CODE=ON`，否则 x86_64 链接共享库会报
  `relocation R_X86_64_32 ... can not be used when making a shared object`。

### 2.3 必须显式关掉的选项

| 选项 | 为什么 |
|---|---|
| `GGML_OPENMP=OFF` | NDK 没有 OpenMP 运行时，开了必然链接失败 |
| `GGML_NATIVE=OFF` | 默认按**构建机** CPU 做 `-march=native`，产物拿到模拟器/真机上会 SIGILL |
| `LLAMA_BUILD_TESTS/EXAMPLES/SERVER/TOOLS/APP=OFF` | 否则会连带编 server、examples，多花十几分钟 |
| `LLAMA_BUILD_COMMON=OFF` | `common/` 只给工具用，我们的 JNI 不需要 |
| `LLAMA_OPENSSL=OFF` | 交叉编译时 `find_package(OpenSSL)` 可能捡到**宿主机**的库 |
| `LLAMA_SUBPROCESS=OFF` | Android 上默认 OFF，显式写死 |
| `GGML_BUILD_TESTS/EXAMPLES=OFF` | ggml 作为子项目时默认值跟随 `GGML_STANDALONE` |

### 2.4 `vendor/` 子树是无条件加入的（但不联网）

`add_subdirectory(vendor)` 在 L239 无条件执行，会加入 `hash`/`miniaudio`/`nlohmann`/`sheredom`/`stb`
（其中 `cpp-httplib` 只在 `LLAMA_BUILD_COMMON=ON` 时加入）。这些多为 INTERFACE（头文件）库，
不会联网、不会明显拖慢构建，**不用管**。

### 2.5 `ANDROID_STL` 选 `c++_static`

- 选 `c++_shared` 的话要把 NDK 的 `libc++_shared.so` 一起塞进 `jniLibs`；而后续 TTS 层的
  ONNX Runtime AAR 自带一份 `libc++_shared.so`，两份同名 `.so` 会让打包直接失败
  （`2 files found with path lib/arm64-v8a/libc++_shared.so`）。
- `c++_static` 让 `libllama_jni.so` 自包含，JNI 边界是纯 C（`JNIEnv*` + 字符串），
  不跨 STL 边界传对象，静态链接 libc++ 是安全的。
- 代价：`.so` 大约多几百 KB。

---

## 3. 资产挂载

### 3.1 Live2D 必须用 `rawfile\web`，**不是** `E:\liveTTS\web`

- `E:\liveTTS\web\app.js` = **10.5 KB / 316 行**（旧版，缺 `reloadModel`/`modelGen`/`setMouth`/`setMood`/`sayBi`）
- `E:\liveTTS\entry\src\main\resources\rawfile\web\app.js` = **26.5 KB / 611 行**（完整 JS 桥）
- 两个目录下 `model_data.js`、`lib/**`、`live2d/hk416/**`、`index.html` **逐字节相同**，
  **只有 `app.js` 和 `style.css` 不同**。选错的现象是 `evaluateJavascript` 全部静默失败，
  非常像「WebView 集成坏了」，实际是资产选错。
- 已加构建期断言：`stageExternalAssets` 里 `web/app.js` < 20 KB 直接 fail。

### 3.2 为什么用 `Sync` 暂存而不是直接 `assets.srcDirs +=`

- 想让 APK 内路径是 `assets/web/...`，就得把 `web` 的**父目录**加成 assets 源；而 live2d 的父目录是
  `rawfile\`，ONNX 的父目录是 `E:\liveTTS\`（里面有 2.4 GB 模型和 113 MB 卡片）——直接挂会撑爆 APK。
- 用目录联接（`mklink /J`）把 `E:\liveTTS\web` 链进 `app\src\main\assets\web`：Java NIO 遍历时
  junction 被当成符号链接，AGP 合并 assets **不一定会跟随**，跨平台也不可靠。
- 结论：用 Gradle `Sync` 任务把两个目录拷进 `build\stagedAssets\`（web 16.6 MB + ONNX 116 MB），
  再把 `build\stagedAssets` 作为 assets 源，并用
  `tasks.matching { merge*Assets }.configureEach { dependsOn(stageExternalAssets) }` 挂依赖。
  首次构建多花十几秒，之后 Sync 增量跳过。

### 3.2b ONNX 只挂 `vits\onnx\v2` 里的两个文件

- A2 实测：`vits\onnx\v2\` 的 `text2dur + mel2wav` 两段式，与 `vits\onnx\hk416\` 的
  `encp + dp + mel2wav` 三段式**输出逐位相同**（max_abs_err = 0.0），但少两个模型、少 4 类算子。
  所以 A1 只挂 v2。
- `vits\onnx\hk416\hk416.text2dur.onnx` **这个文件根本不存在**（初版 ASSET_MAP 写错，已勘误）。
- `v2\` 里还有 `v2_io.npz` / `*.bin` 测试向量，**不能进 APK** → 用 `include` 白名单只取
  `hk416.text2dur.onnx`（26.9 MB）和 `hk416.mel2wav.onnx`（88.4 MB）。
- APK 内落点：`assets/vits/onnx/hk416.text2dur.onnx`、`assets/vits/onnx/hk416.mel2wav.onnx`。
- **全部是 fp32，没有 fp16**：8 个正式 ONNX 的 initializer 里 float16 个数为 0。
  `M2W_PRECISION='preferred_fp16'` 是 MindSpore Lite 的**运行时**开关，不是文件属性。
  Android 侧按 fp32 准备输入输出；写 `Float16Array` 会在第一次 `run()` 报
  `Unexpected input data type. Actual: (tensor(float16))`。
- 两个**静默错误**（A2 实测，将来 TTS 联调判据）：`x_lengths` 填错**不报错**，只会静默算出错误时长；
  `sid` 不只换音色还换语速（`sid=2` 退化到 100 帧）→ 默认 `sid=0`，不要开放 2。

### 3.3 GGUF 不进 assets（ADR-004）
2.4 GB 的模型若打进去，APK 会大到装不上，且每次构建都要重新压缩。约定：首次启动从
`Download/` 或 SAF 选择后拷进 `filesDir/persona/`。assets 里只放小文件。

### 3.4 `app.js` 的 ticker 注册在 `boot()` 之前（鸿蒙版就有的既有缺陷）

`app.js:677-683` 把 ticker 注册写在 `boot()`（L685）之前，此时 `app` 还未创建，整块被跳过，
导致**口型/表情驱动从未真正执行**（鸿蒙版同样如此）。A1 不修（属 live2d 层）。
**排查顺序**：先确认 JS 桥能通（`evaluateJavascript` 有回调、`window.vits` 存在），再怀疑口型。

---

## 4. 模拟器 / 验证

### 4.1 `system-images\android-33` 是空目录

- 本机真正可用的只有 `system-images\android-37.0\google_apis_playstore\x86_64`。
- `Sdk\.temp\PackageOperation01\x86_64-33_r04.zip`（280 MB，**2026-11-21**）是历史废弃残留，
  既没装完也不是正在下载。
- 所以 AVD 用 `system-images;android-37.0;google_apis_playstore;x86_64`。要 API 33 需再下 ~1.2 GB。

### 4.2 WHPX 可用

`emulator-check accel` → `WHPX(10.0.26300) is installed and usable`。模拟器能硬件加速启动。

---

## 5. 待补 / 后续注意

- （构建完成后补：实际编译耗时、`.so` 体积、APK 体积、模拟器启动耗时）

---

## 6. 接口形状约定（A2/A3/A4 与 P2 各层照这个写，不要另立一套）

### 6.1 Gradle 工程结构

```
E:\liveTTS-Android\
├── settings.gradle.kts        rootProject.name = "liveTTS-Android"；include(":app")
├── build.gradle.kts           AGP 8.9.1 / Kotlin 2.1.10 / compose plugin 2.1.10
├── gradle.properties          org.gradle.java.home -> E:/liveTTS-Android/jdk/<jdk-21...>
├── gradlew / gradlew.bat      Gradle 8.11.1
├── app\                       唯一 Android module（com.android.application）
│   └── src\main\
│       ├── java\com\livetts\android\            MainActivity.kt
│       ├── java\com\livetts\android\nativellama\ LlamaNative.kt
│       ├── jniLibs\<abi>\libllama_jni.so         ← 由 scripts\build-llama.ps1 产出
│       └── res\values\{strings,themes}.xml
├── native\                    CMakeLists.txt + llama_jni.cpp（llama.cpp 不复制进来）
├── scripts\                   build-llama.ps1 / build-apk.ps1 / emulator.ps1 / download-parallel.ps1
└── build\native\<abi>\        CMake 构建树（不入库）
```

- 新增 Kotlin 包：**放在 `app/src/main/java/com/livetts/android/<feature>/`**，包名 `com.livetts.android.<feature>`。
- A4 的提醒代码放 `com.livetts.android.reminder`（PLAN §5 已定）。
- 同名模块不要新建 Gradle module，P1 阶段单 module 更省事；真要拆 module 先改 PLAN。

### 6.2 JNI 契约（LLM 层必须沿用）

| 项 | 值 |
|---|---|
| 共享库名 | `libllama_jni.so`（`System.loadLibrary("llama_jni")`） |
| ABI | `arm64-v8a`、`x86_64` |
| Kotlin 类全限定名 | `com.livetts.android.nativellama.LlamaNative`（`object`） |
| 已实现方法 | `fun version(): String`、`fun systemInfo(): String` |
| 对应 native 符号 | `Java_com_livetts_android_nativellama_LlamaNative_nativeGetVersion`、`..._nativeGetSystemInfo` |
| 签名 | `()Ljava/lang/String;`（C 侧 `extern "C" JNIEXPORT jstring JNICALL (JNIEnv*, jobject)`） |
| 版本来源 | `llama.h` 的 `llama_version()` |
| 后端信息 | `llama_backend_init()`（`std::call_once` 保证一次）后 `llama_print_system_info()` |

- **新增 native 方法时**：C++ 写在 `native/llama_jni.cpp`，Kotlin 声明在 `LlamaNative` 里作为
  `private external fun`，然后重跑 `scripts\build-llama.ps1`。
- **不要**再建第二个 `System.loadLibrary` 的类、也不要再编第二个 `.so`（将来 ONNX Runtime 的 AAR 自带 `.so`，
  两个 STL 混用容易崩）。
- 参数一律走基本类型 / `String` / `ByteArray` / `Long`（不透明 handle），不要跨 JNI 传 STL 对象。
- 本文件用 `ANDROID_STL=c++_static`，`.so` 自包含，**不需要** `libc++_shared.so`。

### 6.3 assets 约定（APK 内路径 = `file:///android_asset/` 后的路径）

| APK 内路径 | 来源 | 用途 |
|---|---|---|
| `assets/web/index.html` | `E:\liveTTS\entry\src\main\resources\rawfile\web\` | **Live2D 唯一入口** |
| `assets/web/app.js` 等 | 同上（26.5 KB / 611 行版） | JS 桥 |
| `assets/vits/onnx/hk416.text2dur.onnx` | `E:\liveTTS\vits\onnx\v2\` | TTS 时长预测 |
| `assets/vits/onnx/hk416.mel2wav.onnx` | 同上 | TTS mel -> wave |

- **不用** `assets/index.html`（曾有跳转 shim，已删）：路径只有 `assets/web/index.html` 一个规范入口，
  避免 404 被兜底掩盖。
- GGUF **不在** assets 里，走 `filesDir/persona/` 首次导入。
- 构建开关：`-PlivettsExternalAssets=false` 可编出不含上述资产的瘦 APK（做 JNI/UI 单点验证时用）。
- 构建期断言：`web/app.js` < 20 KB 直接失败（阈值含义见 `app/build.gradle.kts` 注释：
  旧版 10.5 KB、完整版 26.5 KB）。

### 6.4 常用命令

```powershell
# 编 native（两个 ABI）
& .\scripts\build-llama.ps1
& .\scripts\build-llama.ps1 -Abi x86_64      # 只编模拟器用

# 打包（自动定位 JDK/SDK，不依赖环境变量）
& .\scripts\build-apk.ps1
& .\scripts\build-apk.ps1 -NoExternalAssets  # 瘦 APK

# 模拟器
& .\scripts\emulator.ps1 -Action up
& .\scripts\emulator.ps1 -Action status
& .\scripts\emulator.ps1 -Action down
```
