# 工單 #6：合成 A/B 驗收矩陣

本表是 `dataset.json` 的可讀摘要；機器可讀的起始清單與預期在 JSON。此矩陣目前描述**待實作的產品行為**，不是已通過的 App 測試。準備工具本身的測試結果見 `README.md`。

計數簡寫：`房間/訊息/觀測/未歸屬`；另有註明者才列墓碑、來源或時間軸。

## 逐項證據標記

三層證據不能互相代替：**舊 V1 上的實際行為**只列本次真正執行過的既有 Python `protocol`／`crypto` 容器測試，或明寫「讀碼」；讀碼不等於跑過舊 Android App。**參考模型預期**是純記憶體 oracle 對跑 fixture 的結果，沒有 SQLite、Keystore、SAF、UI 或真實交易。**Android 尚未實作**表示產品分支還沒開始，全部 `NOT IMPLEMENTED / NOT TESTED`。

| 情境 | 舊 V1 上的實際行為 | 參考模型預期 | Android |
|------|--------------------|--------------|---------|
| `core_first_delivery` | —（未執行；舊 V1 無邏輯訊息合併或重播計數） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `same_name_accounts` | 讀碼：V1 `conversation_id` 是套件／thread／標題，不含帳號；未跑舊 App 合併 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `relogin_same_account` | —（未執行；V1 無工作階段或重登合併測試） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `same_text_multiples` | 讀碼：V1 `message_id` 由 conversation、套件、來源時間、內文雜湊，無可靠平台 ID 欄位；未執行合併測試 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `unknown_account_attribution` | 讀碼：V1 無帳號欄位，未歸屬只會落在依套件／thread／標題推得的舊 conversation key；未執行 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `out_of_order_clocks` | —（未執行；V1 僅匯出，無時間軸或匯入排序測試） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `wrong_password_atomic` | PASS（僅容器）：既有 `decrypt_bundle` 對合成舊包用錯通關語拋 `DecryptionError`；未測舊 importer 交易 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `tampered_or_truncated_atomic` | PASS（僅容器）：截斷、改位元合成舊包皆拋 `DecryptionError`；未測舊 importer 交易 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `unsupported_version_atomic` | PASS（僅外層 header）：`future-header-v2` 拋 `UnsupportedVersionError`；未驗內層 payload 版本 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `mid_transaction_interruption_atomic` | —（未執行；未測舊 importer 的故障注入或交易回滾） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `insufficient_capacity_atomic` | —（未執行；V1 無容量預檢或 SQLite full 測試） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `local_delete_old_bundle_replay` | —（未執行；V1 無墓碑；Android `deleteById` 直接刪列僅讀碼） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `both_end_delete_old_bundle_replay` | —（未執行；V1 無兩端刪除或墓碑） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `legacy_v1_import_replay_and_delete` | PASS（僅容器／格式）：合成舊包以既有 protocol 解密、parse 等於 oracle；錯通關語／截斷／改位元／future header 皆拒絕。未跑舊 importer；重播、歸屬、刪除仍是模型預期 | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `upgrade_restore_no_silent_loss` | —（未執行；V1 無 v6→同步 schema 加法遷移） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |
| `restore_new_format_attributed_no_silent_loss` | —（新格式不存在；V1 無帳號、thread、來源觀測 ID） | PASS（模型對跑） | NOT IMPLEMENTED / NOT TESTED |

**附件界線**：這 24 筆合成觀測都沒有附件，可驗證內容的已攜帶附件數為 **0**。本切片不攜帶圖片位元組；只有 `attachment_metadata` 或 `hasAttachment` 不能算內容已驗證。日後預覽／結果要分列未攜帶、不可讀數量；Android 未實作，目前沒有執行期計數可回報。

## 核心與身分

| 情境 | 起始與操作 | 預期 |
|------|------------|------|
| `core_first_delivery` | A 持有 `m_a_only`、`m_shared`；B 持有 `m_shared`、`m_b_only`，各為 2 觀測。先交換彼此交換前匯出的包，再各自重播兩包。 | 起始兩端各 1/2/2/0。交換後兩端各 1/3/4/0；時間軸 `m_a_only → m_shared → m_b_only`；來源 `m_a_only=[A]`、`m_shared=[A,B]`、`m_b_only=[B]`。重播兩端各新增 0 則、0 觀測，仍 1/3/4/0。 |
| `same_name_accounts` | 兩帳號的同名群組共用原始 thread id `family`。A 有個人帳號的 `m_personal_p1` 與工作帳號的 `m_work_w1`；B 有 `m_personal_p2`、`m_work_w2`。交換後嘗試跨帳號手動合併。 | 交換後兩端各 2 房間/4 則/4 觀測/0；個人房只有 `m_personal_p1,m_personal_p2`，工作房只有 `m_work_w1,m_work_w2`。跨帳號手動關聯回 `CROSS_ACCOUNT_LINK_REFUSED`，仍 2/4/4/0。 |
| `relogin_same_account` | 同一帳號重登前後由 A 取得 `m_relogin_pre`、`m_relogin_post`（`session_id` 不同），B 取得後續 `m_relogin_b`。交換。 | 兩端各 1 房間/3 則/3 觀測/0；時間軸 `pre → post → b`。工作階段變更不拆房、不新增重複訊息。 |
| `same_text_multiples` | 六筆都是寄件人 `[SYNTH] 乙`、內文 `[SYNTH] 好`、來源時間相同的群組訊息。A 有兩筆無可靠 ID、兩筆不同可靠 ID；B 有兩筆無可靠 ID。交換；在 A 手動配對 A1↔B1，再撤回。 | 起始 A 1/4/4/0、B 1/2/2/0。交換後兩端 1/6/6/0，六筆全留，可靠 ID 不同的兩筆不因同文合併。A 配對後 1/5/6/0，`linked_groups=[[A-sametext-001,B-sametext-001]]`，另四筆未動；撤回後 1/6/6/0、無配對。B 不因 A 的本地配對而變。 |
| `unknown_account_attribution` | 兩端各有核心兩則，另各有一筆缺帳號的「家人群」觀測 `A-unknown-001`、`B-unknown-001`。交換；在 A 手動把 A 的未歸屬觀測指定到個人房，再解除。 | 起始各 1/3/3/1。交換後各 1/5/6/2；個人房仍只有三則核心訊息，兩筆未歸屬各自保留。A 手動歸屬後 A 1/5/6/1、個人房四則，B 仍 1/5/6/2；A 解除後回 1/5/6/2、個人房三則。 |
| `out_of_order_clocks` | A 收到順序為來源時間 503000、501000、502000；B 兩筆都是 502000，且 B 本機收到時間較早。以 A 先、B 先兩種匯入順序各跑一次。 | 起始 A 來源時間序列 `[501000,502000,503000]`、B `[502000,502000]`。交換後兩端各 1/5/5/0，時間戳 `[501000,502000,502000,502000,503000]`；同秒三筆穩定順序 `m_clock_middle,m_clock_tie_B1,m_clock_tie_B2`，不隨匯入順序或本機時鐘改變。 |

## 原子性與錯誤

以下五個情境的 B 起始都只有自己的 `m_shared`、`m_b_only`：1 房間/2 則/2 觀測/0 未歸屬/0 墓碑。每次失敗後這五項與既有資料列都必須不變。

| 情境 | 操作 | 預期 |
|------|------|------|
| `wrong_password_atomic` | 以錯通關語匯入 A 核心初始包。 | `WRONG_PASSWORD_OR_TAMPERED`，B 狀態完全不變。 |
| `tampered_or_truncated_atomic` | 分別去掉 A 核心包最後 8 bytes、改動密文一個位元後匯入。 | 兩次都 `WRONG_PASSWORD_OR_TAMPERED`，B 狀態完全不變。 |
| `unsupported_version_atomic` | 先匯入已產生的 `future-header-v2.picbox`；新格式存在後，再匯入「只改 payload 版本、用合成測試金鑰重新認證」的封包。 | 兩次都 `UNSUPPORTED_VERSION`，B 狀態完全不變；不得猜測或降級。 |
| `mid_transaction_interruption_atomic` | 在交易中寫入第一筆新觀測後注入故障。另列實體殺程序測 WAL。 | 故障後 `INTERRUPTED_ROLLBACK`，B 狀態完全不變；無部分新房間、訊息、觀測或墓碑。無故障重試同一包成功：1/3/4/0，時間軸 `m_a_only → m_shared → m_b_only`。實體斷電目前 `NOT TESTED`，需模擬器或真機的隔離測試程序。 |
| `insufficient_capacity_atomic` | 先讓匯入前可用空間為 0；再於交易中注入 SQLite full；最後恢復容量重試。 | 前兩次都 `INSUFFICIENT_CAPACITY`，B 狀態完全不變；恢復後重試成功：1/3/4/0。 |

## 刪除、舊包、升級

以下刪除起始的 A、B 都已有四筆核心觀測（1 房間/3 則/4 觀測/0 未歸屬/0 墓碑）。

| 情境 | 操作 | 預期 |
|------|------|------|
| `local_delete_old_bundle_replay` | B 只在本機刪除 `m_shared`；把 B 刪除後的匯出包給 A；再把 A、B 各一份交換前舊包重播到兩端。 | 刪除後 A 不變 1/3/4/0/0；B 為 1/2/2/0，墓碑 1、可匯出墓碑 0，隱藏 `m_shared`。B 的刪除後包匯入 A 後 A 仍 1/3/4/0/0。重播舊包後 A 仍 1/3/4/0/0；B 仍 1/2/2/0、墓碑 1、隱藏 `m_shared`，不復活。 |
| `both_end_delete_old_bundle_replay` | B 對 `m_shared` 執行兩端刪除；把 B 刪除後的匯出包給 A；再把兩份舊包重播到兩端，之後重匯入刪除後包。 | 刪除後 A 仍 1/3/4/0/0；B 為 1/2/2/0、墓碑 1、可匯出墓碑 1、隱藏 `m_shared`。A 匯入後兩端都 1/2/2/0、墓碑 1、隱藏 `m_shared`。重播舊包與重匯入刪除後包後兩端仍 1/2/2/0、墓碑 1；可見只剩 `m_a_only,m_b_only`。 |
| `legacy_v1_import_replay_and_delete` | B 起始只有自己的核心兩則。用 A 合成通關語匯入舊 `a_v1_old_family.picbox`；重播同一舊包；手動把舊觀測歸屬到個人房；B 本機刪除後再重播舊包。另以全新的 A、B 核心狀態，B 匯入並歸屬舊觀測後做兩端刪除，把墓碑匯出到 A，再在 A 重播舊 V1 包。 | 首次匯入 `LEGACY_V1_UNATTRIBUTED`，B 為 1 已知房/3 則/3 觀測/1 未歸屬，個人房仍只有核心兩則。重播新增 0 則、0 觀測，仍 1/3/3/1。手動歸屬後 1/3/3/0、個人房三則。B 本機刪除舊觀測後 1/2/2/0、墓碑 1、隱藏 `m_legacy_v1_old`，重播舊包不復活。兩端刪除分支：A、B 都 1/2/2/0、墓碑 1、隱藏同一舊觀測，A 上重播舊包也不復活。 |
| `upgrade_restore_no_silent_loss` | B 起始有 10 筆涵蓋核心、兩帳號同名房、重登、同文多筆、缺帳號、亂序時鐘的合成資料，但把它們當成**既有 v6 資料列**：v6 沒有來源帳號、原始平台訊息 ID 或 thread ID。加法升級到新 schema；再把升級後可攜的 legacy 觀測匯出、匯入全新的隔離 store。 | 升級後 B 保留全部 10 列，每列回填一筆 legacy 未歸屬觀測：0 已知房/10 則/10 觀測/10 未歸屬，`attribution=LEGACY_UNATTRIBUTED`。不能由共用標題猜出兩個帳號。新 store 還原後仍 0/10/10/10。舊列在本機 canonical 檢視的保留由 UI 另呈現，不等於同步層取得帳號。這是加密邏輯匯入，不是 DB/WAL 複製。 |
| `restore_new_format_attributed_no_silent_loss` | B 起始有同樣 10 筆語意資料，但當成**新格式下捕獲**，所以帳號、thread 與來源觀測 ID 都存在；其中一筆缺帳號。把可攜狀態完整邏輯匯出、匯入全新的隔離 store。 | B 起始 2 已知房/10 則/10 觀測/1 未歸屬；新 store 還原後仍是 2/10/10/1。新格式的兩端墓碑與原始來源觀測可攜；只在本機的墓碑與手動配對不承諾可攜，UI 要明示。不能把此結果冒充舊 v6 列升級後也認得帳號。 |

## 尚未被這份準備物證明的項目

- App 端任何一列：新格式的加解密、預覽、交易、UI、聊天室續接、刪除墓碑、v6→新 schema 遷移都還沒寫；必須在 #5 正常合入、回讀 SHA 後從主線分支實作與執行。
- 物理斷電、Android 程序被系統殺掉後的 WAL 恢復：需模擬器或真機的隔離測試程序；故障注入只證明交易回滾路徑。
- 真機通知能否提供帳號／原訊息／thread 線索，以及正式簽章 APK 的安裝與操作：需真機與正式核准；不得以 CI 臨時簽章覆蓋手機，不得宣稱已完成。
- 無來源時間訊息、附件、編輯訊息、衝突內文合併：未納入這批最小切片；若產品要宣稱支援，需另加 fixture 與測試，不能用此矩陣代替。
