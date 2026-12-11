# 鸿蒙端（E:\liveTTS）待修 Bug 清单

> 来源：2026-12-11 Android 移植期间对代码的核实（A3 规格审计 + 逐条 grep/read 复核）。
> **每条都已定位到文件:行号**，未核实的猜测已剔除。
> 修复顺序建议：P0 → P1 → P2 → P3。

---

## P0 · 会导致崩溃或数据损坏

### BUG-01 · 导入人格模型可能触发 SIGBUS（CppCrash）

- **位置**：`entry/src/main/ets/pages/Index.ets:2402`（`importPersonaModel`）、`:2422`（目标路径）、`:2425`（打开方式）
- **现状**：
  ```ts
  const dst: string = dir + '/persona.gguf';
  const f = fileIo.openSync(dst,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);  // 直接截断
  ```
- **问题**：`TRUNC` 会**原地截断**正在被 llama.cpp `mmap` 的同一个文件。旧 context 尚未 `free()`、或后台推理线程仍在读该映射时，写盘 → 映射页失效 → `SIGBUS(BUS_OBJERR)`。
- **证据**：2026-11-29 05:20:38 的 CppCrash 栈顶为 `ggml_vec_dot_iq3_s_q8_K`，提交栈含 `importPersonaModel`，映射文件 `persona/persona.gguf`。
- **修法（任选，推荐第 1 条）**：
  1. **临时文件 + 原子替换**：写到 `persona/persona.gguf.new` → 校验大小 → `fileIo.rename` 覆盖旧名。这样 mmap 的是旧 inode，替换不影响。
  2. 唯一文件名（带时间戳），再更新 `active.txt` 指向新名。
  3. 若坚持原地写：必须**先 `persona.free()` 并等待所有 in-flight 推理结束**，再加互斥锁。
- **验证**：连续导入 3~5 次（每次导入不同大小模型），期间不重启 App；不应出现 CppCrash。`hidumper -e --list com.livetts.app` 无新增 CppCrash。

---

## P1 · 功能实际不工作（界面显示成功但没效果）

### BUG-02 · 口型与表情驱动从未生效 —— ✅ **已修复（2026-12-11 23:56，鸿蒙侧）**

> **修复确认**：`rawfile/web/app.js` 已于 2026-12-11 23:56:24 更新，从 686 行变 744 行，
> 口型/表情改为在 `internalModel.on('beforeModelUpdate')` 里写入（`app.js:294-295`、`:614`），
> 即 `LIVE2D_BRIDGE.md` §6.7 推荐的正确做法。`app.ticker.add` 已不存在。
> Android 侧打包的 `assets/web/app.js` 已是该版本（含 `beforeModelUpdate`=True、含 `app.ticker.add`=False），
> **Android 不需要再打补丁，也不需要自建覆盖机制。**
> 真机实测（A10）：`ParamMouthOpenY` 阶梯 0.0→0.2→0.45→0.7→1.0→0.0 正常，
> `setMood("shy")` 后 `ParamBrowRAngle` 0.85→0.5、`ParamMouthForm` -1→0.3 并能自动回落。
>
> 以下为修复前的原始记录，保留作为背景。

- **位置**：`entry/src/main/resources/rawfile/web/app.js:677-685`
- **现状**：
  ```js
  if (app && app.ticker) {          // ← 此时 app 还没被赋值
    app.ticker.add(function () {
      applyMouth();                  // 口型
      applyMood();                   // 表情
    });
  }

  boot();                            // ← app 在 boot() 内部才创建
  ```
- **问题**：`boot()` 在**注册之后**才执行，此分支永远 `false` → `applyMouth()` / `applyMood()` 从不执行。宿主每 40 ms 调 `setMouth()`（`app.js:654-656`）只改了一个变量（`mouthLevel`），**没有任何消费者**。
- **用户可见现象**：嘴型永远不动（看到的是模型自带的待机动画）；`setMood()` 也不生效。
- **修法**：把注册移到 `boot()` 内部、`app` 创建之后。最小改法：
  ```js
  // 删掉文件末尾那段 if (app && app.ticker) {...}
  // 在 boot() 里 app = new PIXI.Application(...) 之后加：
  app.ticker.add(function () { applyMouth(); applyMood(); });
  ```
- **验证**：`hdc shell` 抓页面截图，在说话中截 2~3 帧，`ParamMouthOpenY` 应随音量变化；或直接在 `applyMouth()` 里临时打一条日志确认被调用频率 ≈ 60/s。

### BUG-03 · 「更换目录」按钮在手机上不可用

- **位置**：`entry/src/main/ets/pages/Cards.ets:463`（`chooseRoot`）、`:477`（调 `pickFolder`）；`entry/src/main/ets/services/CardManager.ets:790-793`
- **现状**：
  ```ts
  opt.selectMode = picker.DocumentSelectMode.FOLDER;   // 让用户选任意目录
  ...
  await fileShare.persistPermission(...)               // 手机上 13900001
  ```
- **问题**：手机形态下 `persistPermission` 报 `13900001 Operation not permitted`，`mkdir(uri)` 报 `13900002`。**这条路径已被证实走不通**（真正可行的是 `picker.save({pickerMode: DOWNLOAD})`，见 `KNOWLEDGE.md` §11）。
- **修法（二选一）**：
  1. 把 `chooseRoot` 改成调用 `picker.save({ pickerMode: picker.DocumentPickerMode.DOWNLOAD })`（与 `Index.probeDownloadModeDir` 同一套逻辑，可复用）。
  2. 直接**移除**「更换目录」按钮 —— 目录已由 App 首次启动自动获取，用户不需要手动选。
- **验证**：点该按钮，应得到 `Download/com.livetts.app` 或直接隐藏；不应出现 `13900001`。

### BUG-04 · 开机重注册提醒不校验通知开关

- **位置**：`entry/src/main/ets/pages/ReminderEdit.ets:576`（`resyncRemindersOnBoot`）
- **现状**：开机路径直接 `reconcileSlots()` → `publishReminder()`；而 `ensureNotifications()`（`:736`）只在 **UI 开关路径**（`:793`）被调用。
- **问题**：后台无法弹通知授权窗，因此开机重注册在通知未开启时必然失败，只能拿到 `1700002`/`1700001`；`reminders.json` 里又保留 `enabled: true`，用户以为已开启。
- **修法**：`resyncRemindersOnBoot` 开头加
  ```ts
  if (!notificationManager.isNotificationEnabledSync()) {
    return '通知未开启，跳过重注册';   // 或把对应槽位置 enabled=false 并在 UI 横幅提示
  }
  ```
- **验证**：关闭系统通知 → 重启 App → 日志应显示「跳过重注册」而不是 `17xxxxx` 错误；打开通知后重启，应正常重注册。

---

## P2 · 文案与注释错误（会误导排障，不影响运行）

### BUG-05 · fewshot 里有错字，喂给模型的示例是错的

- **位置**：`entry/src/main/ets/services/PersonaEngine.ets:132`
- **现状**：`'ふん、遄いわ。|||哼，慢死了。'` —— **「遄」是 U+9044，应为「遅」U+9045**
- **影响**：fewshot 是教模型输出格式的**范例**，错字会让模型模仿到错字。
- **修法**：`遄いわ` → `遅いわ`

### BUG-06 · 注释与代码不符：切句上限

- **位置**：`entry/src/main/cpp/napi_init.cpp:484`（注释）vs `entry/src/main/ets/services/PersonaEngine.ets:630`（代码 `{1,30}`）
- **现状**：注释写「最多 60 字」，实际代码切 30 字。
- **修法**：改注释为 30，并补一句**为什么是 30**（60 字会触发主线程长阻塞，见 `KNOWLEDGE.md` §6.5）。

### BUG-07 · 注释与代码不符：repack 标记文件路径

- **位置**：`entry/src/main/cpp/napi_init.cpp:184`（注释）vs `:191`（代码）
- **现状**：注释写 `<filesDir>/repack.txt`，实际是 `w->path + ".repack.txt"`（即 `<模型文件全路径>.repack.txt`）。
- **影响**：按注释去写标记文件会**静默失效**（不报错，但配置不生效）。
- **修法**：改注释为真实路径，并注明「文件不存在 = 按模型大小自动判断」。

### BUG-08 · 死代码：`BILINGUAL_RULE` 是空串

- **位置**：`entry/src/main/ets/services/PersonaEngine.ets:65`
- **现状**：`BILINGUAL_RULE: string = '';`
- **问题**：空常量拼接无效果，读代码的人会以为双语规则由此控制。
- **修法**：删除，或补全为真正规则文本（双语格式现已硬编码在 prompt 里）。

### BUG-09 · 注释描述了一个不存在的回调

- **位置**：`entry/src/main/resources/rawfile/web/app.js:5`
- **现状**：注释提到 `vitsHost.onModelEvent`，实际注入的是 4 个方法（见 `Index.ets:2038` 附近）。
- **修法**：改成实际方法名。

### BUG-10 · 注释声称一个「bug」其实不存在

- **位置**：`entry/src/main/ets/services/AssistantExt.ets:95-97`
- **现状**：注释说 `jaMinute` 在 11~19 分会拼错；实际代码有 `if (t === 1) return 'じゅう' + jaMinute(o)`，**输出正确**。
- **修法**：删除这段误导性注释（否则有人会去"修"一个没坏的东西）。

---

## P3 · 工程隐患与文档债

### BUG-11 · 两份 `app.js` 分叉，改错一份静默无效

- **位置**：
  - `E:\liveTTS\web\app.js` —— **324 行（旧版）**
  - `E:\liveTTS\entry\src\main\resources\rawfile\web\app.js` —— **686 行（真在用的）**
- **问题**：两个目录其余文件（`index.html`/`lib/**`/`live2d/**`/`model_data.js`）逐字节相同，**只有 `app.js`（和 `style.css`）不同**。任何人改在 `web\` 那份都不会生效，且现象是「改了半天没反应」。
- **修法**：删除根目录 `web\`（或改成只读镜像 + `README` 大字标注），只保留 `rawfile\web\` 一份作为唯一真源。**这项建议优先做**，成本极低、收益很高。

### BUG-12 · `docs/LCARD_FORMAT.md` 与实现不一致

| 文档说 | 实现 |
|---|---|
| `:58` 「`vits/` 强烈建议」 / `:118` 「强制必需」| 代码是**强制**（`CardManager.ets:1614-1618`）|
| §9 解码流程第⑧步「写 active.txt」| `installOne` **不碰** active.txt，写操作在 `CardSession.ets:307` |
| `checks`（size/sha256）、`minAppVersion` 字段 | **代码完全不读**，类型里也没有 |
| `:364` 「ArkTS 侧还没传 `viewHint`」| 已传（`Index.ets:1876-1882`）|

- **修法**：按实现更新文档；`checks`/`minAppVersion` 要么实现，要么从协议里删掉（**留着但不实现是最坏的选择**：第三方做卡的人会以为会被校验）。

---

## 附：核对与未修说明

- 上述 12 条**全部经 grep/read 复核**，位置准确。
- 其中 BUG-02 / BUG-11 由 Android 移植侧（A3）首先发现。
- BUG-01 / BUG-03 / BUG-04 是此前已知但**未修**的问题，本次重新定位到精确行号。
- **未列入**（已由 Android 移植侧顺手修掉、无需再处理）：`CardManager` 里「index.json 是手机唯一枚举方式」的错误注释、`probePersistThenMkdir` 死代码、`Index` 里未被使用的 `Environment`/`fileShare` 导入、`1700002` 错误码文案。
