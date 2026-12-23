# 工單 #6：合成 A/B 驗收資料

這是一份**實作前的驗收準備物**，不是 T2–T6 的完成報告。資料集只描述可觀察的輸入與預期結果，不綁定新交換格式的類別、資料表或檔名；新格式必須等 PR #5 合入、回讀主線 SHA 後，才從該 SHA 的產品分支實作。

逐項證據見 `ACCEPTANCE-MATRIX.md` 的「逐項證據標記」：舊 V1 欄只列本次實際跑過的容器行為或明寫讀碼；16 個情境的計數、順序、墓碑與回滾都是**參考模型預期**；Android 全部仍是 **NOT IMPLEMENTED / NOT TESTED**。附件不在這批切片：24 筆合成觀測皆無附件，可驗證內容的已攜帶附件數為 0，不能把中繼資料當成附件已同步。

## 目前狀態（2026-12-23，Asia/Taipei）

| 項目 | 狀態 | 證據 |
|------|------|------|
| 合成資料集與情境 oracle | PASS | `dataset.json` 通過 `--check-only`：2 裝置、2 帳號、2 房間、24 觀測、23 個自動可辨識的邏輯訊息、16 情境 |
| 舊版 PICBOX01/V1 重播包產生器 | PASS | `python -m unittest discover -s scripts\issue6 -p 'test_*.py' -v`：19 tests OK（其中 14 個測資料集／產生器）；解出內容等於 oracle，錯密碼、截斷、改位元、未知 header 版本皆如預期失敗 |
| 純記憶體參考模型（準備工具，不是 App） | PASS | 同一次 unittest：5 個模型測試 OK，16 個情境逐項比對期望；`python scripts\issue6\reference_model.py` 輸出 `reference model matched 16 synthetic scenarios`。沒有 SQLite、Keystore、SAF、UI 或真實加密交易，不能當 T2–T6 產品驗收 |
| 舊包實檔 | 已產生於未追蹤的 `out/issue6-synthetic-ab/` | 1 個 V1 舊包、3 個負向包（截斷、改位元、future header v2）；預設 210,000 次 KDF iterations 的本地合成驗收檔 |
| App 匯入、交換格式、聊天室 UI、刪除 | NOT IMPLEMENTED | 尚未開始產品程式碼；等 #5 合入後從主線 SHA 開分支 |
| Android 真機／模擬器、物理斷電 | NOT TESTED | 本機找不到 Android SDK；目前沒有任何 App 行為可宣稱通過 |
| PR #5 合入閘門 | BLOCKED | 最後核對 head `903ae0462b111ce78bbca25820e94248f6eadb39`、CI 成功，但非作者正式 review 數為 0；不可自行合入或冒用作者身分審查 |

既有 DHC Python 測試的本地基準不是全綠：27 tests 中 1 failure、4 errors，分別是 Windows 上 POSIX `chmod 600` 語意（mode 666）與 `TemporaryDirectory` 清理 SQLite 路徑的 `WinError 267`。這是未改動 DHC 程式碼的環境基準；本準備物的測試不依賴那條 SQLite 清理路徑，也不宣稱 DHC 全套通過。

## 檔案

| 檔案 | 用途 |
|------|------|
| `docs/verification/issue6/synthetic-ab/dataset.json` | 合成裝置、帳號、房間、觀測、舊 V1 包定義、16 情境的起始狀態與預期 |
| `docs/verification/issue6/synthetic-ab/ACCEPTANCE-MATRIX.md` | 每個情境的操作、計數與錯誤碼對照 |
| `scripts/issue6/prepare_synthetic_ab.py` | 驗證資料集；只用既有 `integrations/dhc/protocol/contract.py` 與 `crypto.py` 產生舊 V1 包、負向包、manifest 與 oracle |
| `scripts/issue6/test_prepare_synthetic_ab.py` | 產生器與 oracle 的 unittest；不測 App，也不測新格式 |
| `scripts/issue6/reference_model.py` | 可執行的純記憶體語意 oracle：識別、手動關聯、墓碑、匯入冪等與故障注入；只為核對 fixture 期望，不是新交換格式、序列化實作或 Android 程式碼 |
| `scripts/issue6/test_reference_model.py` | 逐項跑 16 情境，另明測手動配對／歸屬不匯出、LOCAL 墓碑攔截遲到舊觀測且不匯出、跨帳號拒絕且狀態不變 |

`out/` 已由共同 git dir 的 `info/exclude` 排除。產物全是合成資料，不進版本控制；每次加密使用新 salt/nonce，所以重跑後 manifest 的 sha256 會變，應比較解密後的內容，不是比較密文雜湊。

相關準備文件：`docs/verification/issue6/T2-STORAGE-TRANSPORT-DECISION.md`（威脅模型與為何保留 SQLite＋Keystore 欄位加密）、`docs/verification/issue6/T3-T4-SYNC-CONTRACT-PROPOSAL.md`（識別、交易、墓碑、聊天室介面的提案）。兩者都是 **PROPOSED / NOT IMPLEMENTED**，不是產品驗收；實作前先重讀 #5 合入後的主線。

## 執行方式

在準備工作樹根目錄執行：

```powershell
python scripts\issue6\prepare_synthetic_ab.py --check-only
python scripts\issue6\prepare_synthetic_ab.py
python scripts\issue6\reference_model.py
python -m unittest discover -s scripts\issue6 -p 'test_*.py' -v
```

- 參考模型只用 Python 記憶體中的物件；它把密碼、版本、容量與交易中斷當成邊界錯誤或注入點，不驗證真的 AEAD、SQLite rollback、WAL、磁碟 fsync、SAF 或 Android Keystore。它的 `PASS` 只表示 16 個情境的預期計數／順序／墓碑在提案語意下彼此一致。
- 模型對跑時抓到並修正一個 fixture 算術錯誤：`unknown_account_attribution` 起始是 A 三筆＋B 三筆，共同訊息仍是兩筆來源觀測，因此交換後各端應保留六筆觀測（一房間、五則訊息、六筆觀測、兩筆未歸屬），不是舊稿的五筆。已更新 `dataset.json` 與對照表；這不改變產品尚未實作的狀態。

- 預設 KDF iterations 是既有容器的 `210000`；`--iterations` 不得低於 `50000`。目前 `out/` 內是本機預設 `210000` 的合成測試檔；unittest 會另用 `50000` 的暫存輸出，manifest 會明示。
- `--out <目錄>` 可改輸出位置；`--check-only` 不寫任何檔案。
- 產生器只讀 `dataset.json`，不會連網、讀取正式 App 資料、Keystore 或任何真機檔案。通關語只來自資料集的 `SYNTHETIC-ONLY-*` 字串。
- `manifest.json` 記錄資料集 sha256、每個舊包與負向包的 sha256/bytes、KDF 次數、來源裝置與預期錯誤；`legacy-v1-expected.json` 是解密後可比的 V1 oracle。兩者都在 `out/`，不是正式簽章或備份。

## 合成邊界

- 兩個帳號 `acct_synth_personal`、`acct_synth_work` 都屬於 `jp.naver.line.android`。兩個房間的顯示標題都是 `[SYNTH] 家人群`，原始 `thread_id` 都刻意設成 `family`，只有帳號不同。若實作只用標題、套件或原始 thread id 當全域鍵，這個 fixture 會抓到誤併。
- 所有標題、寄件人、內文都有 `[SYNTH` 前綴；裝置與通關語也標明合成。舊 V1 包由既有 Android `ConversationIdentity.key` 格式 `package\0(shortcutId or title)\0title` 計算 conversation id，再用既有 `compute_message_id`、PBKDF2-HMAC-SHA256、AES-256-GCM 加密。
- `session_id` 只是擷取工作階段的中繼資料，不是房間或訊息身分。`relogin_same_account` 中同一帳號重登前後仍在同一房間。
- 正式 LINE 通知是否真的提供穩定的帳號 ID、原始訊息 ID 或 thread ID，不在這份合成資料的已驗證範圍。缺帳號時必須留在未歸屬區，不能拿這份 fixture 當成「已能從真通知取得帳號」的證據。

## 計數與身分語意

| 名詞 | 定義 |
|------|------|
| `live_messages` | 目前可見的邏輯訊息數；同一原訊息的多端觀測只算一則，手動配對的觀測組也算一則 |
| `live_observations` | 實際保留的來源觀測數；A、B 各收到一次共同訊息就是兩筆觀測、一則訊息 |
| `known_rooms` | 已能依可靠帳號與房間身分歸屬的房間數 |
| `unresolved_entries` | 缺帳號、無法自動歸屬的觀測數；每一筆各自保留，不自動與另一端或同名房間合併 |
| `provenance` | 擷取來源裝置的集合，不是檔案傳遞路徑；A 獨有的訊息匯入 B 後，在 B 上仍標示來自 A |
| `tombstones` | 已隱藏的邏輯訊息墓碑數；`exportable_tombstones` 只計可傳給另一端的兩端刪除墓碑 |
| `linked_groups` | 使用者在該裝置手動配對的觀測組，只在該裝置生效，可撤回 |
| `timeline_refs` | 依來源時間排序後可見的邏輯訊息；不是資料庫插入順序 |

規則：

1. 可靠的原平台訊息 ID 必須同時放進「來源套件＋帳號＋原始房間」的範圍。同一個 ID 字串在不同帳號或房間不是同一則訊息。
2. 同帳號、同房間、同一個可靠原訊息 ID 的多筆觀測指向同一邏輯訊息，重複匯入只增加零列；內文、寄件人或時間不一致時不能自動選一邊合併，也不能默默丟棄，產品需明示衝突（這份 fixture 的共同訊息欄位一致）。
3. 原平台沒有可靠 ID 時，每筆觀測各自是一個邏輯訊息，即使內文、寄件人、秒數相同也不自動合併。A 的四筆與 B 的兩筆「好」共六則；手動配對一組後變五則、六筆觀測；撤回後回到六則。手動配對不複製到另一端，也不在匯出時變成對方必須接受的合併。
4. 有可靠但不同的兩個 ID 時，即使同文、同寄件人、同時間也保持兩則。訊息身分不能用內容雜湊取代。
5. 房間身分用穩定帳號與平台房間鍵，不用顯示名稱。跨帳號手動關聯必須以 `CROSS_ACCOUNT_LINK_REFUSED` 拒絕，維持兩個房間各兩則。
6. 缺帳號線索時不猜、不因同名就放入已知房間，也不把 A、B 的未歸屬訊息自動視為同一筆。手動指定房間只在該裝置生效，可解除；解除後回到未歸屬區。
7. 排序用原平台來源時間，不用本機收到時間或匯入順序。相同來源時間需有跨匯入順序穩定的決勝鍵；`out_of_order_clocks` 的三筆同秒預期順序是 `m_clock_middle`、`m_clock_tie_B1`、`m_clock_tie_B2`（與其可靠原平台 ID 的遞增順序一致），不能因先匯入 B 就變成 B 的兩則在前。沒有來源時間時，產品提案以來源裝置收到時間暫排並標示時間不確定；此 fallback 尚未放入 fixture。

## 原子性與錯誤碼

`dataset.json` 的錯誤碼是驗收用的穩定代碼；UI 可加本地化訊息，但日誌只記代碼、階段、時間、例外型別與計數，不記內文、寄件人、標題、通關語或完整識別碼。

| 代碼 | 觸發 | 必要結果 |
|------|------|----------|
| `WRONG_PASSWORD_OR_TAMPERED` | 錯通關語、密文被改、包被截斷 | AEAD 驗證失敗；不新增、不改既有房間、訊息、觀測或墓碑；不得以部分明文寫入 |
| `UNSUPPORTED_VERSION` | 未知容器 header 版本或已驗證的未知 payload 版本 | 在交易前拒絕；不猜測、不降級解讀、不寫入 |
| `INSUFFICIENT_CAPACITY` | 匯入前可用空間不足，或交易中 SQLite full | 交易完整回滾；原資料不變；空間恢復後同一包可重試成功 |
| `INTERRUPTED_ROLLBACK` | 交易中注入中斷，例如寫完第一筆新觀測後失敗 | 新房間、訊息、觀測、關聯、墓碑全部回滾；原資料完整；重試成功 |
| `LEGACY_V1_UNATTRIBUTED` | 舊 V1 包通過解密與格式檢查 | 以未歸屬舊觀測匯入並警告；不自動塞進同名房間；重播不增列 |
| `CROSS_ACCOUNT_LINK_REFUSED` | 嘗試把不同帳號的房間手動合併 | 拒絕，原房間與訊息數不變 |

匯入流程必須先完整驗證，再用單一資料庫交易提交；不得邊解密邊提交，也不得把明文寫到暫存檔。完整預覽（新增／已存在／將隱藏／警告）在提交前顯示；取消預覽不改變任何列。App 程序被實體殺掉的 WAL 恢復屬真機／模擬器項目，目前 `NOT TESTED`；故障注入測試不能冒充物理斷電已驗證。

## 刪除與舊包

- **只在此裝置刪除**：隱藏本機訊息並留下本機墓碑，不影響另一端、不隨匯出傳播。此裝置日後收到任何包含同一原訊息的舊包或新包都不能讓它復活；另一端仍可保有自己的訊息。
- **兩端刪除**：留下可匯出的墓碑。另一端匯入後也隱藏該訊息並保留墓碑；之後任何一端重播刪除前的舊包、或重播同一刪除後包，都不能復活。墓碑先到、原訊息後到時，後到訊息同樣被隱藏。
- 墓碑屬於可靠邏輯訊息識別；不能靠內文比對去刪另一筆同文訊息。無可靠 ID、尚未手動配對的獨立觀測只刪自己那一筆。
- 舊 V1 包只當成「未歸屬的舊版觀測」匯入，警告後由使用者手動歸屬。其舊內容雜湊式 ID 放在 legacy 命名空間，不能與新格式的訊息 ID 混用，也不能用來把同文、同秒或不同帳號的訊息自動合併。手動歸屬後，本機刪除或兩端刪除的墓碑仍要攔住舊 V1 重播；兩端刪除的墓碑也要能傳到另一端攔住同一舊包。

## 升級、備份與 manifest

- **升級不補造歸屬**：v6 的訊息列只有密文內容、套件、時間與舊 conversation key，沒有來源帳號、原始平台訊息 ID 或 thread ID。`upgrade_restore_no_silent_loss` 把 B 的 10 筆起始資料當成既有 v6 列：加法遷移必須保留全部 10 列，逐列回填一筆 legacy 未歸屬觀測；不能從共用標題猜出兩個帳號房間。如實預期是 0 已知房／10 則／10 觀測／10 未歸屬，匯出再還原到新 store 仍是 0/10/10/10。舊列在原本的本機 canonical 檢視如何保留由產品介面另行呈現，但不得因此宣稱同步層已知道帳號。
- **新格式的歸屬還原另測**：`restore_new_format_attributed_no_silent_loss` 把同一組 10 筆語意資料當成在新格式下捕獲，所以帳號與房間中繼資料確實存在。B 起始與完整邏輯匯入新 store 後都是 2 已知房／10 則／10 觀測／1 未歸屬。這是加密邏輯匯出／匯入，不是複製 DB、WAL、`-shm` 或裝置金鑰；不能拿新格式還原結果冒充舊列升級後也認得帳號。
- 新格式的兩端刪除墓碑與原始來源觀測要能隨邏輯匯出／匯入保存；只在本機的墓碑與手動配對不承諾跨裝置可攜，還原後不得假裝已同步。從舊 v6 回填的 legacy 觀測沒有可攜的兩端墓碑來源。
- 匯入後要能核對 manifest 的格式版本、來源裝置、匯出時間、訊息／墓碑數量，以及解密後內容與計數一致；不能只相信明文 manifest 或只看 UI 綠燈。既有 PICBOX01 的 AEAD 完整性與新 payload 的版本、必要欄位檢查都要過。

## 後續產品分支的完成定義

第一個可交付切片至少讓 `core_first_delivery` 在 App／隔離 store 真正通過：A 匯出到 B、B 匯出到 A，兩端各看到同一房間的三則訊息（A 獨有、共同、B 獨有），共同訊息有兩筆來源觀測，重播兩包零新增；A 獨有與 B 獨有在另一端仍保有各自來源。之後才擴到其餘原子性、刪除、舊包、介面與升級情境。實作後的文件只能填實際執行過的指令、輸出與裝置狀態；未跑的就寫 `NOT TESTED`，不能用本準備文件的 PASS 代替產品驗收。
