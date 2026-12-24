# LiveTTS Android 介面重構交接 · 2026-12-25

## 範圍和交付

- 基線為 E:\liveTTS-Android 的 master e32ce48。原倉庫在寫入範圍之外，未改動。可寫工作副本在 E:\workspace\LiveTTS-Android，分支 android/harmony-ui。未推送。
- 安裝檔 E:\workspace\LiveTTS-Android-Harmony-debug.apk，com.livetts.android 1.0.1 (3)，arm64-v8a 和 x86_64。保留版本號，僅供測試。SHA-256 為 07F0F65F30398B849E5BE8D7A59E3A4BC0B5DAEBE7E86688E9F1B26211719074。
- 上述交付 APK 已使用本機原有 Android debug 簽名，與原倉庫 app/build/outputs/apk/debug/app-debug.apk 的憑證相同。隔離 Gradle 環境直接產出的 app-debug.apk 使用另一張調試憑證，不要混用。若手機已裝正式版或其他憑證的版本，請勿卸載清資料。
- E:\workspace\LiveTTS-Android-Harmony.patch 是相對基線的 Git 二進位補丁，包含圖標和測試，未包含本機資產、簽名或 SDK。合併前先在目標倉庫建立分支。原倉庫的 app/build/stagedAssets 必須先另外保存在 assets-link 下，避免 clean 刪除唯一的資源副本。

## 操作與結構

- MainActivity 保留常駐 Live2D 和頁面返回邏輯。CharacterOverlay 負責頂部角色選單、模型、對話、設定和底部輸入。點角色名稱進角色庫，輕觸、長按角色互動維持原行為。主題沿用深色和薄荷綠。App、模型和對話圖標取自鴻蒙，三份 APK 內 PNG 與來源逐一核對 SHA-256 一致。
- SettingsScreen 按頁載入清單，診斷預設收起。LibraryPanels 提供角色庫與模型匯入，寬度達 680 dp 時角色庫雙列。匯入角色後需點「切换」。使用中的卡先切回內建角色才可更新、解除外觀或刪除。刪除需確認。
- LocalImports 以 1 MiB 緩衝複製 GGUF 到私有 models 目錄，檢查檔頭和最低大小後重新命名，同名加序號。真正的相容性由 native 載入判斷，載入失敗的檔案仍保留。LlmSession 切換失敗後若原模型恢復成功，將錯誤訊息放在 hint，避免 READY 仍不能生成。
- v1/v2 支援舊 Live2D 卡。v3 可讀人格和台詞，禁止卡內 Live2D。外觀另選 ZIP，須含一個 .model3.json、Moc 及貼圖，最多 4096 項、解壓 512 MiB。每張卡的綁定存在 .bound。失敗保留舊卡，若發生非正常斷電應先檢查 .previous-* 備份。卡內 MindSpore 語音、PMX/glTF/Spine、雲端模型與工具、長期記憶和主動對話尚未移植。純 3D 或純語音卡可能只顯示內建形象、使用內建語音。
- Dialogue 以角色 ID 隔離最近 50 輪，只在程序內保留，最近兩輪作為提示上下文。首頁語音和文字頁共用記錄，文字頁保持靜音。生成忙碌時保留輸入。SpeechInput 對遲到回調檢查識別器身分，完成和失敗均釋放，手動停止後 8 秒超時。保留線上語音辨識同意流程。

## 重建與驗證

工作副本 assets-link/web 和 assets-link/vits 已從原 Android 建置快照複製，為 Git 忽略項。新版鴻蒙樹不再提供完整舊版 WebView 與 HK416 模型，Gradle 會選用這份快照。無資產環境可能產生空殼包，請檢查 APK 中的 web/model_data.js、兩個 ONNX 和詞典。勿公開傳送未確認分發權的角色素材。

```powershell
Set-Location E:\workspace\LiveTTS-Android
$env:JAVA_HOME = 'E:\liveTTS-Android\jdk\jdk-21'
$env:GRADLE_USER_HOME = 'E:\workspace\gradle-home'
$env:ANDROID_USER_HOME = 'E:\workspace\android-home'
$gradle = (Get-ChildItem C:\Users\CI404\.gradle\wrapper\dists\gradle-8.11.1-bin -Recurse -Filter gradle.bat)[0].FullName
& $gradle --offline assembleDebug testDebugUnitTest lintDebug
```

- Debug 建置成功，單元測試 158 通過、0 跳過，包含 9 項新增測試。Lint 0 錯誤、67 警告，見 app/build/reports/lint-results-debug.html。警告涉及提醒權限、常駐引擎引用、未使用資源等，仍需後續確認。
- 另對 E:\liveTTS\_cards 中 12 份實卡使用編譯後的 CardStore 解析清單並檢查引用的台詞、人格和 Live2D 入口。這不涵蓋解壓、渲染或發聲。apksigner 驗證通過。
- ADB 無 Android 真機。虛擬機硬體加速不可用，軟體模擬器在 Android 啟動前以 0xC0000005 退出。未安裝、未做畫面驗收。優先驗證窄屏與橫屏鍵盤、切卡與返回、錄音拒權和超時、模型載入失敗恢復、語音口型、提醒和連續對話。
- 回退可切回基線 e32ce48。若已有真機安裝此調試包，保留資料覆蓋回原同簽名調試包，先切回內建角色，以免舊版不能識別 v3。
