# Issue #6 r2 — Android offline exchange: implementation and verification receipt

日期：2026-12-23（Asia/Taipei）。狀態：**Android 實作已落地；API 36 模擬器與 JVM 實跑通過；兩部指定真機 NOT TESTED；未發布。**

## 1. 基準與分支

- PR #5 以正常 merge 合入 `integration/dsh-v040`，回讀的真實合併 SHA：`768769c8492a70307042f61a7b95c875fb02fc73`（parents `8e31810`、`903ae046`）。
- 唯一產品分支：`feat/issue6-offline-exchange`，由此合併 SHA 建立；工作樹 `F:\PrivateInboxClassic-worktrees\issue6-product`。
- 準備提交 `ee73dadf958bbd79c40e6371aebcc709c9ec86e0` 留在 `prep/issue6-synthetic-ab`。它的 16 情境／19 測試是可執行參考模型，不是 Android 驗收；本回報不把它算進 Android 通過數。
- 未改正式版資料、正式簽章、版本號或發布設定；未 push 主線、未建 tag／release、未覆蓋任何手機。

## 2. 實作範圍

- `OfflineSyncModels.kt`／`OfflineSyncData.kt`：房間鍵由來源 App＋帳號＋thread 計算；只有可靠平台訊息 ID 才合併成共同邏輯訊息，否則每筆來源觀測各自保留，供本機、可撤回的人工關聯。顯示名稱不是身分。
- `OfflineExchangeCodec.kt`：沿用既有 PICBOX01（PBKDF2-HMAC-SHA256、AES-256-GCM），密文內才是版本化的 `PRIVATE_INBOX_EXCHANGE_V1`。嚴格驗版本、欄位、重算鍵、附件長度／SHA-256；錯密碼、截斷、篡改、未知版本有明確錯誤碼。
- `OfflineSyncStore.kt`：同一 SQLite 加建 `sync_*` 表，不改舊資料庫版本、不搬 DB/WAL/Keystore。房間標題與訊息內容仍由 Android Keystore 加密；來源帳號／thread／平台訊息 ID 等查詢中繼資料在 App 私有資料庫，不能宣稱整庫密文。匯出只含邏輯快照、內容已驗證的合成附件及 BOTH 墓碑；本機刪除只留 LOCAL 墓碑，不匯出。匯入先完整預覽，再以單一交易提交；失敗回滾。
- `InboxDatabase.kt`：`clear()` 同時清除 `sync_*` 衍生狀態，避免「全部清除」留下離線訊息。舊封存列不因加表被刪；v6 列由 `OfflineSyncStore` 冪等回填為 `LEGACY_V6` 未歸屬來源，讀不出的列保留並技術計數，不臆測帳號。
- `DhcExporter.kt`：改用 Java 標準 Base64，移除 JVM 測試中的 Android stub 依賴；PICBOX01 格式及密碼協定不變。
- `OfflineExchangeActivity.kt`／`MainActivity.kt`／Manifest：原生 Views；首頁可見「⇄ 離線交換」，預覽／提交／時間線／來源標籤／附件實際解碼／改名／手動關聯與撤回／本機刪除／最近一次本機匯出匯入時間及實際計數。新 Activity `exported=false`，全程 `FLAG_SECURE`。匯入匯出只接受可辨認的本機／USB SAF provider（ExternalStorage、Downloads）；其他 provider 在寫入前拒絕。通關語欄位為 password 遮罩，停用建議、儲存狀態、自動填入；字元陣列在用畢清除，不記錄內容。
- `app/build.gradle.kts`：只加 JVM 測試用 `org.json:json:20240303`，不進 APK；執行期仍只有 `androidx.activity`。

## 3. 實際執行的測試與輸出

最終原始碼的 Gradle 指令（`ANDROID_HOME=ANDROID_SDK_ROOT=F:\Android\Sdk`、JDK 17）：

```powershell
.\gradlew.bat --no-daemon :app:testDevtestDebugUnitTest :app:testProdDebugUnitTest `
  :app:lintDevtestDebug :app:lintProdDebug :app:assembleDevtestDebug :app:assembleProdDebug `
  :app:assembleDevtestDebugAndroidTest :app:connectedDevtestDebugAndroidTest `
  '-Pandroid.testInstrumentationRunnerArguments.class=tw.personal.privateinbox.OfflineExchangeInstrumentedTest'
```

實際結果：`BUILD SUCCESSFUL in 1m 39s`。兩個 AVD 各 `Starting 8 tests`、`Finished 8 tests`，0 failed／0 skipped。Gradle 測試 XML 加總：

| 層級 | 裝置／變體 | 結果 |
|---|---|---|
| JVM | devtestDebug | 16 suites、170 tests、0 failures／0 errors／0 skipped |
| JVM | prodDebug | 16 suites、170 tests、0 failures／0 errors／0 skipped |
| Android instrumentation（真 SQLite＋Android Keystore） | `pic06_test` API 36 x86_64 emulator | 8／8 通過 |
| Android instrumentation | `pic06_test_b` API 36 x86_64 emulator | 8／8 通過 |
| Android Lint | devtestDebug、prodDebug | 均 BUILD SUCCESSFUL；既有 deprecation 警告仍在 |
| `python scripts\audit-test-isolation.py` | 原始碼閘門 | `RESULT: PASS — 53 instrumentation test file(s) scanned` |

第一次 instrumentation 跑出 3 個失敗：一個是真產品 bug（首次匯入的既有邏輯訊息數在交易後才計算，狀態顯示 0 而非 1），已改為交易前快照；另兩個是測試把本機刪除後剩餘的獨有訊息數／時間線次序寫錯，已按來源時間與實際保留資料更正。修正後重跑全綠。稽核另發現新測試直接 `deleteDatabase`，已改走受保護的 `TestDataIsolation.clearDatabase`，並補上 `InboxDatabase.clear()` 清除 sync 衍生資料。

### Instrumentation 實際覆蓋（每部 AVD 各跑一次，共 16 次）

1. A／B 起始各一則獨有＋各一筆同平台 ID 共同；匯入後兩端皆同一房間、3 則邏輯訊息、4 筆來源觀測；重播與反向交換後零新增；共同訊息保留 A、B 兩個來源。附件 68 bytes 經 Keystore 解密、SHA-256 比對與 PNG 位元組解碼，確實屬於該訊息。
2. 同 App、同 thread、同顯示名稱但不同帳號 → 兩個房間；手動關聯拒絕 `CROSS_ACCOUNT_LINK_REFUSED`；只改 A 房間顯示名稱，不動 B，也不減資料。
3. 同文、同秒、無可靠 ID 的兩筆來源 → 預設兩則；人工關聯變一則但保留 2 筆觀測；匯出不含手動連結，另一端重新匯入仍是兩則；撤回後恢復兩則。
4. 錯通關語、翻轉密文位元、截斷、空通關語 → 拒絕且快照不變、沒有成功匯入時間。
5. 交易中途 SQLite trigger 對第二筆來源插入 `RAISE(ABORT)` → `INTERRUPTED_ROLLBACK`，整批回滾；移除 trigger 後重試成功 3 則／4 筆。
6. SQLite 回報 `database or disk is full` → `INSUFFICIENT_CAPACITY`，整批回滾；重試成功。這是引擎錯誤訊號注入，不是實際耗盡手機儲存空間。
7. B 本機刪除共同訊息 → 留 LOCAL 墓碑、不匯出；重播舊 A／B 包不復活也不增加；匯入 BOTH 墓碑後共同訊息在接收端移除，再重播舊包仍被阻擋。未刪另一端獨有訊息。
8. 真的以 `InboxDatabase.save` 寫入舊 v6 列 → 新 Store 回填 `LEGACY_V6`、未歸屬、房間數 0、內容完整；匯出到乾淨 Store 保留；本機刪除後不被 recapture 復活，封存列在呼叫刪除前仍可讀。

### 額外人工 UI 走查（API 36 兩部模擬器）

在較早的除錯建置 `AD70CA5F…E4C8` 上，以真實系統文件選擇器、通關語對話框及 UI 點擊走完：A 種合成 A（2 則／2 筆，附件顯示「已攜帶且解碼驗證成功 · 68 bytes」）；點開附件對話框顯示 1×1、68 bytes、SHA-256 `431ced6916a2a21a…`、實際位元組解碼成功且屬於此訊息。A 匯出 2028 bytes；B 種合成 B 匯出 1774 bytes；經主機作離線媒介把兩個密文檔分別交給另一端。A 匯入 B 前預覽新 1 則／2 筆、既有共同 1 則；提交後兩端皆 **1 間聊天室、3 則邏輯訊息、4 筆來源觀測、0 未歸屬**。B 匯入 A 的預覽明列新增且已驗證附件 1 件；兩端最後本機成功時間／計數皆更新。B 再匯入同一包：預覽新增 0／0／0、既有邏輯 2／觀測 2，提交實際新增 0 則／0 筆，時間線仍 3／4。該次匯出、預覽、提交與重播結果的 UIAutomator XML 只留在本機忽略目錄 `out/issue6-evidence/`，不提交、不貼上密文包。

人工走查也抓到通關語欄位在無障礙階層顯示原輸入文字；已把 password `inputType`、`PasswordTransformationMethod`、私有 IME／停用儲存與 autofill 的套用次序修正。**最終 APK 重新安裝後實際輸入合成測試字串，uiautomator 回讀為 `••••••••••••••••••`、`password=true`**；未把修正前的缺陷藏起來。

## 4. 最終交付物（僅本機，devtest，不是正式版）

- 路徑：`F:\PrivateInboxClassic-worktrees\issue6-product\out\issue6\PrivateInboxClassic-0.4.7-devtest-issue6.apk`（與 `app/build/outputs/apk/devtest/debug/app-devtest-debug.apk` 同一最終建置）。
- 大小：**6,668,445 bytes**。
- SHA-256：**76E8885F5CB2721FF45C0846C4F1A3A120882EBF2C09343C16335AF07989945F**。
- 套件：`tw.personal.privateinbox.devtest`，versionCode 12，versionName `0.4.7-devtest`，minSdk 28、target/compile 36。
- 簽章：本機 debug 憑證（apksigner v2 `Verifies`；cert SHA-256 `b0fc37e1bfe43681a64dde1969dba02da1123522cd4e89892afa24a715e3c496`）。**不是正式版簽章，不發布、不可拿來覆蓋正式手機。**
- `aapt dump permissions`：僅 `POST_NOTIFICATIONS` 與 App 自己的 debug／動態接收權限；**無 INTERNET、READ_SMS、READ_CONTACTS、QUERY_ALL_PACKAGES、READ_EXTERNAL_STORAGE、ACCESS_NETWORK_STATE**。正式版與 release 簽章設定未動；Gradle 仍提示 release 無正式 keystore、維持 unsigned。
- 最終 APK 已實跑：JVM 雙變體、Lint 雙變體、兩個 API 36 AVD 的 8 項 instrumentation、實際安裝啟動／解鎖／首頁入口／離線頁空狀態／通關語遮罩回讀。兩部模擬器的人工往返截圖前證據是較早除錯建置；最終建置的程式差異是通關語遮罩次序與清除衍生表，交易邏輯另由最終建置在兩部 AVD 的 instrumentation 全數重跑通過。

## 5. 分層限制與未驗項

- **準備工具（PASS，另一分支）**：16 情境、19 測試；純記憶體，不是 Android，不列入上表 Android 測試數。
- **Android 實作（已落地）**：版本化離線交換、預覽、交易提交、聊天時間線、人工關聯撤回、改名、本機刪除墓碑、附件驗證、Keystore 加密及舊 v6 保留；只在本產品分支，未發布。
- **Android JVM／Lint（PASS）**：上表實際數字。Windows 上 repo 的 CRLF bash 稽核腳本未當作通過；實際跑了 Gradle、aapt/apksigner 與 Python test-isolation 稽核。
- **Android 模擬器（PASS，僅 API 36）**：兩部 AVD 各自獨立 UID／Keystore，主機複製密文檔模擬 USB 離線媒介；不是兩部實體手機，也不是實體 USB OTG。API 28–35 未跑。
- **兩部指定真機（NOT TESTED）**：vivo X200 Pro、MIAD01 未授權且此環境 adb 無實體裝置，各記 NOT_TESTED，不阻擋本地試用 APK。未安裝、解鎖、清除或覆蓋任何正式手機資料。
- **其他 NOT TESTED**：真實 LINE／IG 等通知到 sync 的端到端捕獲（本次核心旅程用 devtest 合成按鈕；v6 舊列以真 SQLite/Keystore instrumentation 驗證）；真正程序被殺／斷電／手機重開的 WAL 恢復（僅交易內 ABORT 與 SQLite full 回滾注入）；實際磁碟耗盡；雲端／網路 provider 的拒絕實機案例（程式白名單僅放行兩個本機 provider，人工成功案例是系統 Downloads／ExternalStorage）；UI 上的 BOTH 全域刪除建立入口（BOTH 墓碑傳播由 instrumentation 驗證，UI 僅提供本機刪除）；真實照片傳輸（只驗一件已知內容的 68-byte 合成 PNG；未攜帶與不可讀計數有顯示，錯誤位元組的不可讀案例在 codec 測試）。
- 這是離線檔案交換與本機續接，不提供即時同步、遠端撤回、雲端備份，也不宣稱補回兩部手機都沒收到的通知。
