# LiveTTS Android 開發交接 · 2026-12-26

## 使用這個版本

- 開發副本 E:\workspace\LiveTTS-Android，分支 android/harmony-ui。接續 5369ff5，原 E:\liveTTS-Android 的 master e32ce48 未動。沒有推送或正式發布。
- E:\workspace\LiveTTS-Android-20261226-debug.apk，包名 com.livetts.android，維持 1.0.1 (3)，281416210 bytes。SHA-256 為 639B6478939F7C490ADD1C35C35C9A791B5037C21E199926637A5990F8841368。
- 交付 APK 已以原本機 Android debug 憑證重簽，apksigner 驗證成功，憑證 SHA-256 為 17a803fda7147437e0b245eca6b4fd62fe23a69271d85e8108fc79dd92c4fd0e。Gradle 隔離環境自行產出的 app-debug.apk 簽名不同。若手機簽名不符請停止安裝，保留資料。
- E:\workspace\LiveTTS-Android-20261226.patch 涵蓋從 e32ce48 起兩輪程式與圖標改動，含 Android AAR 與渲染器。沿用上一份交接說明的 assets-link/web、assets-link/vits 快照，這兩個目錄沒有放進補丁。原倉庫若需合併，先把該倉庫的 app/build/stagedAssets/web 與 vits 複製到 assets-link 下再建置，以免 clean 清掉舊資源。

## 已接入的路徑

1. 角色卡會優先使用使用者綁定的 Live2D，再依卡片載入。MainActivity 按角色重建渲染頁，其他頁切換保持同一 WebView。assets/character 使用同一份鴻蒙引擎，pmx.html 承接 PMX 和烘焙資料，scene.js 提供本地資源讀取、glTF/GLB、Spine JSON、口型與點按。Spine 不處理二進位 skel。新後端尚未驗收 Android 畫面。
2. CardVoice 使用 MindSpore Lite 2.6.0 Android CPU，支援 arm64、日語字典、兩階段 22050 Hz、hop 256、192 通道、sid 0。載入或推理出錯會嘗試內建 ONNX。x86_64 沒有卡內 Lite 原生庫。中文專用音素、三段式模型和不同採樣率尚未移植。匯入僅應使用可信任的卡片。
3. HK416 的特定 text2dur.ms 在 Windows Lite 2.3、2.5、2.6 的 Where 運算失敗，2.12 測試程序退出。CardVoice 只對大小、符號數與 SHA-256 相符的該份檔案使用配套 ONNX 編碼器，仍用卡內 mel2wav.ms。其他圖不套用此替換。
4. 設定 → 陪伴。每個角色有自己的本地長期記憶。輸入「記住：內容」或「记住：内容」可寫入，最多 40 條各 60 字，最近 150 字帶入本地提示。編輯清空後須按保存。主動問候需手動啟用，只在角色頁前台早午晚各一次，22:00 至 07:00 靜音。未移植天氣、事件推送與背景主動生成。
5. 設定 → 對話服務。雲端預設關閉，使用者輸入 HTTPS 位址（含 /v1）、模型和可選金鑰並同意後，使用 OpenAI 相容 chat/completions，支援 SSE 和 JSON。只發送本輪輸入和角色人格，不主動附加本地記憶或歷史。金鑰只在程序記憶體中。可按關閉清除。原有線上辨識同意獨立。計算、查時間和電量在本機處理。尚未移植完整網路搜尋與雲端工具集。
6. 第三方依賴來源 https://www.mindspore.cn/lite/docs/en/r2.6.0/use/downloads.html 。Android aarch64 原始包已核對 SHA-256 b6157014e0c74b49754f88f2574f9956ff3e3eb33f2cc18af58fbd3b4f2b81fc。app/libs/mindspore-lite-2.6.0.aar 的 SHA-256 為 466B66DD54D36C4CA025C695D69263AE6AF0191654CFE95C668CEEF7CD6CC21F。發布前需覆核第三方授權和角色素材分發權。

## 重建與驗證

依 ANDROID_HANDOFF_2026-12-25.md 設定本機 JDK 21、SDK、Gradle 8.11.1 與工作區快取。執行 assembleDebug testDebugUnitTest lintDebug。此次 166 項通過、0 跳過。Lint 0 錯誤，67 警告。測試含分段 SSE、多位元文字、非串流回覆、錯誤回覆、網址驗證、靜音時段、記憶長度、計算及外觀欄位。未連接真實雲端服務，取消與超時仍需連線回歸。

- node scripts/check-avatars.cjs ../pmxtest/sample.pmx 以實卡 PMX、合成 glTF 和 Spine 樣本執行解析、改尺寸、更新和釋放，無畫面渲染。引擎檔與鴻蒙原檔 SHA-256 相同。三個 APK 圖標也與鴻蒙相同。
- PC 以 67 個測試 token 產生 212 幀，ONNX Runtime 1.32 編碼，MindSpore Lite 2.6 卡內解碼 benchmark 成功。未做 Android 音質或延遲驗收。
- ADB 無裝置，未安裝。優先驗收實機 WebView 畫面及貼圖、跨引擎切換、錄音和聲音回退、雲端停止及斷線、重啟後的記憶與問候。尚無 Android 幀率及耗電數據。
- 若要回退，先選內建角色、關閉雲端，使用上一輪相同憑證的 LiveTTS-Android-Harmony-debug.apk 保留資料覆蓋。原始碼可從 5369ff5 另開分支。不要同時套用兩輪補丁。
