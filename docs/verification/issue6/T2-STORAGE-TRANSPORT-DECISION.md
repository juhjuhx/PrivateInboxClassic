# 工單 #6 T2：儲存與離線傳輸決策（實作前提案）

狀態：**PROPOSED / NOT IMPLEMENTED**。本文件只盤點目前主線基準 `8e31810` 的程式與儲存面，提出從合併後主線實作時要遵守的決策；沒有改任何產品程式、Manifest、簽章或資料。PR #5 合入後要先重讀差異，行號可能位移。真機上的備份清單、journal 模式、SAF 行為與物理刪除都 **NOT TESTED**。

## 決策摘要

1. **保留 SQLite + Android Keystore 欄位加密，不引入 SQLCipher、Room 或任何新執行期依賴。** 這是延續現況的最小變更；代價是訊息中繼資料仍以明文存於 app-private 資料庫，必須如實揭露，不能宣稱「整個資料庫皆加密」。
2. **交換只走使用者透過系統文件選擇器挑選、且可辨認為離線本機或 USB 儲存的目的地。** 不可辨認、雲端或網路 provider 要拒絕，不改用其他通道。不複製 DB、WAL、`-shm` 或 SharedPreferences，不傳裝置金鑰，不加網路權限、帳號、伺服器、配對或中繼。沒有即時同步或遠端撤銷。
3. **沿用既有 PICBOX01 密碼容器**：PBKDF2-HMAC-SHA256、AES-256-GCM、隨機 salt/nonce。新交換資料格式放在**已驗證的密文內層**，用內層版本欄位分辨；不另創 KDF、密碼協議或簽章。舊 V1 包仍可辨識並走 legacy 匯入路徑。
4. **明文只留在程序記憶體。** 匯入先完整驗證再以單一 SQLite 交易提交；不把解密後 JSON、圖片或預覽內容寫入暫存檔、快取、日誌或 SharedPreferences。
5. **內容以外的中繼資料是明示的隱私邊界。** 新表若為查詢而存來源套件、帳號、thread id、時間、墓碑識別，它們是明文；不把它們放進日誌，也不把它們當成正式簽章或跨裝置祕密。

## 目前資料盤點（基準 `8e31810`）

| 資料 | 位置／形式 | 保護與暴露 | 新功能含意 |
|------|------------|------------|------------|
| 訊息內容 | `inbox.db` 的 `messages.sealed_content`，JSON `title/sender/body/sourceTs` 以 Keystore AES-256-GCM 密封（`InboxDatabase.kt:793-795,880`；`CryptoStore.kt` seal/open） | 內容密文；AAD 目前是套件名，金鑰不可匯出。明文只在讀取或匯出的程序記憶體 | 新匯入不可直接寫 sealed blob；需用正式解析後的本機密封路徑。既有 blob 不改格式 |
| 圖片 | `messages.sealed_image`，Keystore AES-GCM，AAD 為 `套件名:image`（`InboxDatabase.kt:872`） | 加密 blob；解碼在記憶體。現有 V1 匯出只有 `hasAttachment` 的中繼資料，沒有圖片位元組（`DhcExporter.kt`） | 本切片不攜帶附件位元組；只有中繼資料不算內容已驗證。預覽／結果要分列已攜帶且實際解碼比對成功、未攜帶、不可讀數量；合成 fixture 24 筆皆無附件，已驗證攜帶數為 0，Android 尚無執行期計數。不可因同步而外洩原圖 |
| 訊息索引與指紋 | `messages` 的 `id/package_name/received_at/source_ts/conversation_key/message_kind/fingerprint`（`InboxDatabase.kt:31-40`） | **明文**套件、時間、舊 conversation key、類型；fingerprint 是裝置本機 Keystore HMAC（`CryptoStore.kt`），只供本機去重，不能跨裝置比對 | 新邏輯訊息與來源觀測不可用 fingerprint 當 ID；新表要另建，不能把舊 fingerprint 欄位當跨端鍵 |
| 舊 conversation key | `conversation_key` 為 `package\0(shortcutId or title)\0title`（`ConversationIdentity.kt`；`InboxDatabase.kt:1205-1214`） | 可能含**明文標題**。它也是舊 V1 message id 的輸入，因此不可原地改寫 | 新房間身分另用帳號＋原始 thread id；保留舊 key 作 legacy alias，避免破壞既有資料 |
| 正規化聊天室層 | `conversations(conversation_id,package_name,is_group,display_title,created_at,merged_into)`；`conversation_aliases` 存原始 alias、強度、provenance；`message_conversation` 與 undo/merge log（`ConversationStore.kt:78-125` 起） | conversation id 是配置識別；**display_title 與 raw alias 明文**，另有訊息關聯與合併紀錄 | 帳號／來源 thread 欄位如放新表同屬明文；既有合併／撤回是同一裝置的整理，不自動等於跨端手動配對 |
| WAL／journal／`-shm` | `onConfigure` 設 `secure_delete=ON`、`busy_timeout=5000`（`InboxDatabase.kt:163-177`）；`setJournalMode/journalMode` 只被 androidTest 呼叫，主程式未強制指定（`rg` 結果）；清除、刪除、保留期限 prune 後 `wal_checkpoint(TRUNCATE)`（`InboxDatabase.kt:1178-1180,1328,1357,1371`） | 側檔仍可能含密文列與明文索引；WAL 未 checkpoint 前可保留已刪除的舊頁。`secure_delete`／truncate 是 SQLite 層緩解，不保證 NAND 物理抹除 | 新交易沿用 checkpoint 習慣；不能把 WAL 當傳輸或備份。匯入交易回滾後不得留下半套列；真正 WAL 復原需裝置測試 |
| App 私有檔案與快取 | `LocalSettings.storageBytes` 計入 DB、`-wal`、`-shm`、`filesDir`、`cacheDir`（`LocalSettings.kt:98-107`） | 目前主程式原始碼搜尋未見把訊息明文寫入一般檔案；影像解碼與匯出 JSON 在記憶體。框架或 OS 快取不在此保證 | 新程式不得新增明文 temp/cache。容量 preflight 可用此 footprint 再加安全餘量；只讀使用者選的 URI |
| 系統備份／裝置轉移 | Manifest `allowBackup=false`、`fullBackupContent=false`、`dataExtractionRules`；`res/xml/data_extraction_rules.xml` 對 cloud-backup 與 device-transfer 的所有 domain 排除 `.` | 設計上不讓 DB/prefs 進平台備份；Keystore 金鑰本就不隨備份走。註解提到曾以 `dumpsys backup` 驗證，但本次未重跑真機 | 不改這些旗標。還原只承諾 App 內加密邏輯匯出／匯入，不承諾 Android 備份還原 |
| 設定 SharedPreferences | `local_config`：來源套件集合、錄音、影像、保留天數；`thread_last_seen`：thread key → 時間（`LocalSettings.kt:5-13,38-121`） | 無訊息內文，但有套件、偏好、thread key（可能含舊標題）與時間中繼資料 | 新 sync 設定另用專屬 prefs 或 DB，不存通關語、匯出明碼或內容；只存如上次匯入／匯出時間、結果碼、計數 |
| 匯出裝置 ID | `dhc_export` SharedPreferences 的 `device_id`，`dev_` 加隨機 16 bytes（`DhcExporter.kt:271` 起） | 非祕密、可匯出為來源裝置標示；只做 provenance，不做去重、排序或授權 | 新 bundle 可續用同一裝置 ID；它不是帳號或簽章，不能拿來當「這包一定來自某台手機」的證明 |
| 擷取診斷 | `capture_diag` SharedPreferences：有界事件（`ts,id,traceId,pkg,stage,code,err`）、計數、最後時間；最多 100 筆、保留 7 天（`CaptureDiagnostics.kt:109-128,375-405,563-576`） | 無標題／內文／通關語；有套件、階段、錯誤型別、時間。id 是事件序號、trace id 是短隨機值 | 同步日誌遵守同一原則，只記代碼、階段、時間、例外型別、計數；不記訊息／來源／房間識別或 bundle 完整 ID。不可把明文預覽寫進診斷 |
| 匯出密碼與明文 | `MainActivity.askExportPassphrase` 用 CharArray、完成後清零；`DhcExporter`/`DhcExportService` 在記憶體組 JSON、加密後寫使用者選的 SAF URI | 密碼不儲存、不記錄；JVM String/ByteArray 與 UI EditText 可能有不可清零副本，不能保證實體記憶體抹除 | 匯入密碼也只在 CharArray/必要 KDF 介面短暫存在，finally 清零；不存「記住密碼」。UI 說明忘記密碼不能復原、密碼應與檔案分開傳遞 |
| 現有匯出檔 | SAF 目的地為 PICBOX01 密文；`DhcExportService.export` 直接開 output stream 寫入 | 檔名由使用者位置決定；沒有網路。寫入中失敗可能留下部分目的檔（不影響來源），沒有加密包之外的簽章 | 匯入要限大小、完整 AEAD 驗證，截斷／改位元／錯密碼一律拒絕。新匯出失敗要清楚提示改用新檔重試；不得覆蓋來源資料 |

## 威脅模型與如實限制

| 情境 | 現況與新設計的界線 |
|------|----------------------|
| 手機遺失、螢幕鎖定、只取得離線 app 私有檔案 | DB 內容欄位仍是密文，Keystore 金鑰不可匯出；平台備份已關。**但**內容解密金鑰沒有要求使用者認證就能在背景擷取，且中繼資料明文；不能宣稱「鎖屏即完全不可讀」。同步不新增裝置金鑰外流路徑 |
| 已解鎖手機被他人操作、或 App 程序被控制 | App 可以解密顯示內容，也可啟動匯出；這不是同步可解的威脅。FLAG_SECURE 只防截圖／最近使用清單預覽，不防實體觀看或 root |
| Root、除錯備份、取證工具、作業系統／硬體被攻破 | 可讀明文索引與程序記憶體，甚至代替 App 呼叫解密；不在保證範圍。不加入 root 檢測或繞過機制 |
| 通知在鎖屏時根本沒送達或被系統抑制 | 同步只能交換「已成功擷取」的副本，不能補回未擷取的通知，也不能取代原平台。屬既有擷取限制，UI 不可暗示完整歷史 |
| 檔案存到錯誤位置、交給錯誤的人、通關語一起外洩 | 傳輸層只保證密文與通關語正確時可解密；無法替使用者驗證收件者。UI 預覽要顯示來源裝置、筆數、是否含未歸屬／墓碑與目的地提醒；密碼與檔案最好分開傳 |
| 弱通關語被離線猜測 | PBKDF2 210,000 次只是成本，不是防猜保證；沿用既有容器與 UI 提醒。正式資料不可用 fixture 的合成通關語 |
| 通關語正確但檔案被改／截斷，或格式版本不支援 | AEAD 驗證失敗或版本拒絕；在任何 DB 交易前回錯，不寫半套。錯密碼與密文損毀對外可同一錯誤碼，避免預言機式細節 |
| 匯入時空間不足、程序死亡、SQLite full | 容量先檢查、交易內失敗回滾；已提交交易由 SQLite 保證原子性。實體斷電／WAL 回收仍需真機或模擬器故障測試，不從程式閱讀推論 PASS |
| 使用者清除 App 資料或移除 App | 所有本機墓碑、手動關聯、同步狀態消失；舊包可再匯入，不能承諾「刪除後永久無法還原」。兩端刪除只對仍保有墓碑的裝置與舊包重播有效，不是遠端銷毀 |

## 建議的交換外殼與新資料邊界

- **外層**：保留 PICBOX01 v1 容器與既有加密參數（預設 210,000、最低 50,000）。未知外層版本由容器拒絕為 `UNSUPPORTED_VERSION`。既有 V1 JSON 解出後沒有新格式標記，走 legacy 匯入並標示未歸屬；新格式在密文內層帶自己的格式名稱／版本，舊版 App 不應誤讀，新版遇到已認證但未知的內層版本也在交易前拒絕。
- **內層內容**：只放交換所需的來源觀測、可靠邏輯訊息識別、房間歸屬（來源套件、帳號、原始 thread id、顯示標題）、來源裝置、來源時間／收到時間、刪除墓碑與匯出 manifest。不要放本機 DB row id、Keystore fingerprint、密碼、Keystore blob、WAL 頁、手動配對或本機限定墓碑。圖片不在本切片承諾範圍；如日後加入，需另行定義格式與大小上限。
- **新本機表**：以加法遷移建立；內容仍以既有 Keystore 密封後才存。新識別欄位如帳號、thread、原平台訊息 ID、墓碑為查詢所需而明文，範圍只到 app-private DB 與其 journal，不進日誌或一般檔案。新表不依賴 mutable display title 當唯一鍵。
- **匯入**：唯讀使用者選的 URI；先限長度並讀完密文，解密／解析／欄位與版本檢查／跨欄一致性全部完成，建立只含代碼與計數的預覽；使用者確認後才在單一交易內解析既有房間、寫入新列／墓碑、更新 manifest 核對，任何錯誤整體回滾。不要先匯入到暫存表再逐段提交，也不要一邊解密一邊寫正式表。
- **匯出**：從已提交的本機狀態建立邏輯快照，只輸出可攜狀態；密文直接寫使用者選的新 SAF 文件。目的地限可辨認的離線本機或 USB provider；不可辨認、雲端或網路 provider 要拒絕。若目的地寫入失敗，來源資料不變，該目的檔不視為有效備份。
- **狀態與日誌**：最近一次匯出／匯入只顯示本地事實（時間、結果、計數、來源裝置標籤），不等於對方已收到或已刪除。日誌用穩定代碼，例如 `EXCHANGE_PREVIEW_READY`、`EXCHANGE_COMMIT_OK`、`EXCHANGE_WRONG_PASSPHRASE`、`EXCHANGE_UNSUPPORTED_VERSION`、`EXCHANGE_INSUFFICIENT_CAPACITY`、`EXCHANGE_INTERRUPTED`；只加階段、耗時、計數、例外型別，不加內容或識別碼。

## 為什麼不選其他方案

| 方案 | 不採用的原因 |
|------|----------------|
| 直接複製 `inbox.db` 或 WAL 到另一台 | 綁裝置 Keystore 無法解密；含明文索引；會帶入本機 row id、本機刪除與設定；沒有跨帳號／來源身分層，無法安全合併。WAL 可能含未提交或已刪頁，不是一致備份 |
| 加密的 append-only 檔取代 SQLite | 只換內容存放，不會讓明文查詢索引、WAL、交易、刪除、復原自動變安全；還要重做一致快照、查詢與升級。除非需求要求連索引也機密，否則不是最小變更 |
| SQLCipher／Room | 可加密整個 DB 頁與索引，但引入新的執行期依賴與遷移／金鑰復原風險；與目前只允許 `androidx.activity` 的規則衝突，且不消除解鎖後與匯出明文的暴露。沒有正式範圍變更就不做 |
| 自訂新加密／簽章／裝置配對 | 超出票面且容易自創密碼協議。沿用使用者通關語的既有 AEAD 容器；來源裝置 ID 只做標示，不宣稱收件者身分驗證或前向保密 |
| 網路中繼、雲端同步、即時送達 | 直接違反離線隱私前提與無 INTERNET 規則，不在範圍 |

## 實作後必須補的實證

- 真機／模擬器：平台備份清單不含本套件、journal 實際模式、交易中斷後 WAL 復原、SAF 匯入取消／唯讀／低容量、背景切換與程序死亡後沒有半套列。
- 程式層：既有 V1 匯出／匯入仍可用；新內層格式經完整驗證才進交易；日誌與 SharedPreferences 掃描不含合成內文、通關語或完整識別；升級後舊列與舊 blob 全在。
- 以上目前皆未執行；本文件是決策提案，不是 T2 驗收 PASS。
