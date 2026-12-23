# 工單 #6：T3／T4 同步身分、交易與介面契約（提案）

> 狀態：**PROPOSED / NOT IMPLEMENTED / NOT TESTED**。盤點基準是 `integration/dsh-v040` 的 `8e31810`；PR #5 正常合入後必須先重讀主線，再決定是否有變更。本文只約束可觀察語意與安全邊界，不宣稱任何 App 程式碼已存在或已通過驗收。機器可讀預期仍是 `synthetic-ab/dataset.json`。

## 1. 最小切片與邊界

- 保留 SQLite 與 `CryptoStore` 的 Keystore 欄位加密。新增的同步內容用同一個 AES-256-GCM 金鑰 `seal`，AAD 使用不同 domain，不新增金鑰、不匯出裝置金鑰、不改簽章、不新增執行期依賴。
- 新同步資料只放 additive 的 `sync_*` 表；**匯入的遠端訊息不插入既有 `messages` 表**。既有收件匣仍只讀本機擷取列，新同步聊天室讀同步表。這樣不需改舊列的 fingerprint／conversation key，也不會讓同一個遠端訊息在舊收件匣多出一個假本機對話。
- 本機擷取仍寫 `messages`；同步 observation 以 `local_message_id` 指向它，並另存一份密封的 observation payload。既有刪除入口、保留期限清理必須改走同一個交易刪除服務，否則會留下可被舊包匯入的同步資料或已刪訊息的同步副本。
- 交換只經使用者用 SAF 選定的單一離線檔。沒有自動配對、網路、帳號、relay、即時狀態或遠端撤銷。圖片、附件、編輯事件、撤回事件不在這個切片；不能把「同步」說成完整平台歷史。
- 真通知是否提供可靠平台訊息 ID／帳號／原始 thread 未驗證。擷取 adapter 只傳平台真的給的值；缺就是缺。合成測試注入是獨立的 debug-only 入口，不能當成正式通知已有這些欄位。

## 2. 識別碼：內容不是身分

下列雜湊只是公開的決定性識別，不是簽章或秘密；輸入用 UTF-8，以 NUL 分隔，取 SHA-256 前 18 bytes 做無 padding base64url。前綴區分命名空間。不要用 `CryptoStore.fingerprint`、`messages.id`、標題、內文或時間來跨裝置配對。

| 名稱 | 定義 | 用途 |
|------|------|------|
| `room_key` = `r1_…` | `hash("pic-room-v1", source_application, account_id, thread_id)`；三者皆非空才存在 | 已知房間的唯一鍵；顯示標題可改，不進鍵 |
| `platform_logical_key` = `p1_…` | `hash("pic-msg-v1", source_application, account_id, thread_id, platform_message_id)`；四者皆非空且來源宣稱是可靠平台訊息 ID | 同一原訊息的多端觀測 |
| observation 自己的 `o1_…` | `"o1_" + observation_id` | 沒有可靠平台 ID、缺帳號／thread、legacy V1、舊 v6 回填的每筆獨立邏輯訊息 |
| `observation_id` | 新擷取：`obs_` + 16 random bytes 的 base64url，只在來源產生一次 | 永久來源觀測身分；重匯入不改寫 |

- 有 `platform_message_id` 但缺帳號或 thread：仍是 `o1_`，不放進任何已知房間，不與另一端的同 ID 自動合併。日後手動指定房間只改本機歸屬，不改 base logical key。
- 舊 V1 的 `message_id` 是內容雜湊，**不是**可靠平台訊息 ID。匯入時 `observation_id = "legacy_v1_" + hash("pic-legacy-v1-obs-v1", bundle.source_device_id, legacy_message_id)`；缺來源裝置或 ID 的 V1 包是格式錯誤。同一來源裝置的同一舊包重播得到同一 observation；不同來源裝置的舊包各自保留，即使內容相同也不自動合併。
- v6 回填的 observation：`"legacy_v6_" + hash("pic-legacy-v6-obs-v1", local_device_id, hex(messages.fingerprint))`，`source_kind=LEGACY_V6`，沒有帳號、thread 或平台訊息 ID。fingerprint 是裝置本機 HMAC，只用來讓同一裝置重跑遷移冪等，不拿去跨裝置比對。
- 新格式 observation 若宣告 `source_kind=PLATFORM_MESSAGE_ID`，receiver 必須重算 `p1_` 並拒絕不一致的 `base_logical_key`；`NO_RELIABLE_ID`／legacy 只能對應自己的 `o1_`。未知 kind 是格式錯誤。

## 3. 加法資料模型（v7 草案）

所有時間欄位是 Unix epoch milliseconds（`source_timestamp` 可 null）；`scope` 只允許 `LOCAL`／`BOTH`。

| 表 | 必要欄位 | 說明 |
|----|----------|------|
| `sync_observations` | `observation_id TEXT PK`, `origin_device_id`, `source_kind`, `source_application`, `account_id NULL`, `thread_id NULL`, `platform_message_id NULL`, `base_logical_key`, `base_room_key NULL`, `source_timestamp NULL`, `received_at`, `sealed_payload BLOB NOT NULL`, `local_message_id INTEGER NULL`, `imported_at` | `local_message_id` 只在該觀測有本機 `messages` 列時存在，不當跨裝置 ID。查詢用的識別與時間可明文索引；sender、body、kind、title 在密封 payload。 |
| `sync_logical_messages` | `logical_key TEXT PK`, `base_room_key NULL`, `canonical_observation_id`, `created_at` | 每個 base group 一列。`p1_` 的所有觀測共用；`o1_` 只有一筆。canonical 選來源擷取中最早 `received_at`，再以 `observation_id` 決定性決勝；同組欄位不同時保留所有觀測並標 `conflict`，不自動選邊或丟棄。 |
| `sync_rooms` | `room_key TEXT PK`, `source_application`, `account_id`, `thread_id`, `sealed_title BLOB NOT NULL`, `created_at`, `UNIQUE(source_application, account_id, thread_id)` | 只建可靠三欄齊全的房間。同名／同 thread 不同帳號是不同列。 |
| `sync_manual_groups` | `group_id TEXT PK`, `created_at` | 只在本機的手動配對組。 |
| `sync_manual_members` | `logical_key TEXT PK`, `group_id TEXT NOT NULL`, `created_at` | 一個 base logical 最多屬一組；只能配對同一有效房間、同帳號、`o1_` 的獨立觀測。可靠的 `p1_` 不同 ID 永不手動合併。 |
| `sync_room_assignments` | `observation_id TEXT PK`, `room_key TEXT NOT NULL`, `created_at` | 只給 base 未歸屬的 `o1_` 作本機手動歸屬；不改原始 payload、不匯出。解除即刪列。 |
| `sync_tombstones` | `target_logical_key TEXT PK`, `scope TEXT NOT NULL`, `created_at` | `LOCAL` 只在本機生效；`BOTH` 可匯出。墓碑只存識別、範圍、時間，不存內文。 |

- `sealed_payload` 明文是小型 JSON：`schema`, `title`, `sender`, `body`, `message_kind`, `source_timestamp`, `received_at`；另可鏡射平台識別供交叉檢查。以 `CryptoStore.seal("tw.personal.privateinbox:sync-observation:v1:" + observation_id, json)` 密封，解密用同一 AAD。AAD 綁 observation，不能把 ciphertext 搬到另一列。這是既有單一 AES 金鑰的 domain separation，不是新密碼協定。
- 不需要把 sender/body 放進 SQLite 明文索引。時間軸在記憶體解密後排序；既有搜尋／載入上限與鎖屏清除政策要沿用到新畫面。
- 舊 v6 列升級只加表、回填 observation／logical，**不刪不改**舊 `messages` 列或 blob。回填結果必為 legacy 未歸屬；v6 沒有足夠資料重建帳號或平台訊息 ID。新格式已有歸屬的資料其後升級（v7→v8…）才需保持 room／logical。

## 4. 新交換封包

外層仍是既有 `PICBOX01`：PBKDF2-HMAC-SHA256（預設 210,000、最低 50,000）、AES-256-GCM、每次新隨機 salt16/nonce12、header 版本 1。**不要另創 KDF、密碼規則、金鑰或簽章**。解密後才看內層；外層 header 未知版本 → `UNSUPPORTED_VERSION`；AEAD／截斷／改位元 → `WRONG_PASSWORD_OR_TAMPERED`。既有 `decryptBundle` 把所有失敗收成 null，實作需先檢查外層 header 再解密，才能區分兩者。

內層 UTF-8 JSON（認證加密範圍內）概念形狀：

```json
{
  "schema_name": "PRIVATE_INBOX_EXCHANGE_V1",
  "schema_version": 1,
  "export_id": "exp_…",
  "source_device_id": "dev_…",
  "export_created_at": 1760000900000,
  "manifest": {"observations": 2, "tombstones": 1},
  "observations": [{
    "observation_id": "obs_…", "origin_device_id": "dev_…", "source_kind": "PLATFORM_MESSAGE_ID",
    "source_application": "jp.naver.line.android", "account_id": "acct_synth_personal", "thread_id": "family",
    "platform_message_id": "line:personal:family:0002", "title": "[SYNTH] 家人群", "sender": "[SYNTH] 甲",
    "body": "[SYNTH AB] 兩端共同收到的訊息", "message_kind": "GROUP_MESSAGE",
    "source_timestamp": 1760000002000, "received_at": 1760000002500
  }],
  "tombstones": [{"target_logical_key": "p1_…", "scope": "BOTH", "deleted_at": 1760000900000}]
}
```

- 只匯出目前活著的 observation，以及 `scope=BOTH` 的墓碑。`LOCAL` 墓碑、手動配對、手動房間歸屬不進封包；原始 legacy 未歸屬欄位即使本機曾手動歸屬也不改寫。
- `origin_device_id` 是來源標籤，不是認證；AEAD 只證明持有同一個通關語且密文完整，不證明對方裝置身分。不能把匯入包當成經簽章的正式資料。
- 匯出是已提交狀態的邏輯快照：先讀取並在記憶體序列化，再加密、寫入 SAF 新檔。來源資料不改。SAF 目的地失敗可留下部分密文檔，匯入端必拒絕截斷包；來源 App 資料不受影響。
- **目的地限制**：匯出與匯入只接受可辨認的離線本機或 USB 儲存 SAF provider（實作時以 provider authority／文件 URI 判定並用裝置測試確認）；不可辨認、雲端或網路 provider 要明確拒絕，不改用其他通道、不背景上傳。取得 content URI 不等於目的地在本機，不能只憑使用者選過就當成離線。
- **附件界線**：這個最小切片不攜帶圖片或其他附件位元組，也不能用 `hasAttachment`／`attachment_metadata` 宣稱內容已同步。預覽與結果要分列附件總數、已攜帶且實際解碼／比對成功的數量、未攜帶數量、不可讀數量；任何未實際驗證內容的附件都計入未攜帶或不可讀。合成 fixture 的 24 筆觀測皆無附件，故可驗證的已攜帶附件數為 0；Android 未實作，尚無執行期計數。
- 舊 V1 `.picbox` 解密後是 `PRIVATE_INBOX_EXPORT_V1`，沒有新標記；只能走 legacy 匯入並警告 `LEGACY_V1_UNATTRIBUTED`。不能把 V1 的內容雜湊 ID 餵進新 `p1_` 規則。舊 V1 是單向舊包，不承諾保留 canonical 分組或手動關聯。

## 5. 匯入：先完整驗證，再單一交易

1. 使用者選檔 → 有界讀取密文（檔案大小上限，不能依檔內宣告無限制配置）→ 外層版本檢查 → 解密。錯密碼／tamper 在這裡結束，零資料庫變更。
2. 嚴格解析 JSON：schema 名與版本、必要欄位型別、observation ID 前綴／重算一致、時間合理範圍、`scope` 僅 BOTH、manifest 數量與實際陣列相符、同包 observation 不重複、同平台邏輯鍵的欄位衝突要保留並標示而非覆蓋。未知內層版本 → `UNSUPPORTED_VERSION`；格式錯 → `MALFORMED_BUNDLE`。全部只在記憶體。
3. 容量預檢：以 App 私有資料目錄的可用空間、估計新增列與 payload bytes、保留安全餘量判斷；不足 → `INSUFFICIENT_CAPACITY`，不改任何列。交易中的 SQLite full／磁碟 full 也整筆回滾並映射同一代碼。
4. 產生唯讀預覽：新 observation 數、已存在數、將新增房間／邏輯訊息、將套用／已存在的墓碑、將隱藏數、legacy 警告。預覽不得插入 staging 列或寫明文暫存。使用者取消 → 零變更。
5. 提交時單一 SQLite 交易，**先處理墓碑，再依穩定 observation_id 順序處理觀測**。任何一列失敗（含注入故障）→ rollback，新舊房間、觀測、訊息、配對、墓碑全部不變；回報 `INTERRUPTED_ROLLBACK`。只有交易成功回傳後才更新「上次匯入」狀態。
6. 對每個 observation：若其 base logical key 已有墓碑 → 不儲存內容（墓碑先到、原訊息後到也不復活）；若 observation_id 已存在 → 零新增，保留本機手動歸屬／配對；否則插入密封 observation、按需要建 room／logical。`p1_` 指向已存在 logical 時只加觀測，不加第二個邏輯訊息。若 observation_id 已存在但解密後欄位不同，整包以 `CONFLICTING_OBSERVATION` 拒絕、零變更，不能覆蓋原列；同一 `p1_` 的不同 observation 欄位不同則保留全部並標衝突，不默默挑選。
7. 對每個 BOTH 墓碑：插入或把既有 LOCAL 升為 BOTH；若目標已存在，於同一交易移除其所有 observation、logical、本機對應 `messages` 列與手動配對成員。純墓碑包也可提交。回傳實際新增／略過／隱藏／墓碑數；重播只會得到略過或已套用。

程序在交易中被實體殺掉的 WAL 恢復需真機／模擬器測試；故障注入只證明交易回滾路徑，兩者不可混稱。

## 6. 刪除與重播

- **只在此裝置刪除**：同一交易移除選定有效邏輯訊息的所有觀測、logical、本機 `messages` 列（若有）及手動成員；留下 `scope=LOCAL` 墓碑。其他裝置不變，匯出不含此墓碑。之後同裝置任何舊包／新包帶回同 target key 都被墓碑擋住。已存在的 LOCAL 可日後升級為 BOTH（只改墓碑範圍，不需內容）。
- **兩端刪除**：同上但墓碑 `scope=BOTH`，可被另一端匯入。對可靠 `p1_` 目標是 platform logical key；對獨立 `o1_` 目標是該 observation 的 logical key；對本機手動配對組，對每個成員的 base logical key 各留一個墓碑（同一交易）。手動群組本身不匯出。
- 兩端刪除只影響有收到墓碑的裝置；未連線、未匯入、已清除 App 資料或不同通關語的副本不會被遠端銷毀。舊包重播回歸必須涵蓋「本機刪除不影響 A」「BOTH 墓碑先到」「刪除後包重播」「舊包重播」。
- 既有 v6 刪除入口原本只刪 `messages`；新格式上線後必須呼叫同步刪除服務，否則本機捕獲的 observation 仍活著。自動保留期限 prune 對已連結的同步訊息同樣留 LOCAL 墓碑，避免保留政策被舊包重播繞過。`clear()` 清除全部同步表與墓碑屬使用者清空 App，不在遠端撤銷承諾內。

## 7. 讀模型與 T4 介面

- 新聊天室頁用框架原生 views，維持 `FLAG_SECURE`。唯讀、不能傳訊；只顯示本機已收到或匯入的資料。頂部顯示房間名與本機離線狀態／上次匯入匯出時間；不得顯示「已同步到對方」或線上綠點。
- 有效邏輯群組：若 base logical 屬手動群組，整個群組是一則；否則 base logical 本身。群組 canonical observation 依第 3 節；每則顯示其所有來源裝置標籤（A、B，或本機擷取）、衝突／時間不確定徽章、本機手動歸屬徽章。已知房間只收該帳號的列；未歸屬區每筆獨立顯示，不因同名放入任何房間。
- 時間軸：有 `source_timestamp` 者依它升序；同時間依 canonical observation 的可靠平台訊息 ID 升序，無平台 ID 用 observation_id 決勝。這讓 `out_of_order_clocks` 同秒三筆固定為 middle、B1、B2，不隨匯入順序或本機時鐘改變。沒有來源時間者才用來源 `received_at` 暫排並明示不確定；此 fallback 未列入 fixture。手動群組只用 canonical 一列，不重複顯示成員。
- 同步房間列表分「已歸屬」與「未歸屬」。房間列顯示有效活躍訊息數；空房間可隱藏。同標題不同帳號各自一列，可顯示來源套件／帳號標籤，但不顯示完整識別到日誌。
- 未歸屬卡片提供「指定到房間」「配對重複觀測」「撤回手動關聯」。不同帳號或任一未歸屬的跨房／跨帳號合併以 `CROSS_ACCOUNT_LINK_REFUSED`／明確不可配對訊息拒絕；配對與歸屬只改本機表、立即重算清單，撤回恢復原分組。可靠但不同的 `p1_` 不提供合併。
- 設定提供「匯出同步包」「匯入同步包」：選檔 → 通關語 → 預覽（新增／已存在／將隱藏／警告）→ 明確確認才提交。錯密碼、版本、容量、格式、中斷各顯示可行動的本地化訊息，保留原資料與原選檔；不自動重試無限次。成功顯示實際計數與來源檔標籤。日誌只記階段、代碼、時間、例外型別、計數；不記標題、寄件人、內文、通關語、完整 ID。

## 8. 實作後必須補的測試層次

1. **純 JVM／決定性核心**：識別、房間隔離、`p1_` vs `o1_`、手動配對／撤回、時間軸 tie-break、墓碑範圍與先後順序、預覽差值、v6 回填 legacy。不能只測 UI。
2. **Android 隔離 instrumentation／devtest**：真正使用 SQLiteOpenHelper、Keystore、CryptoStore、SAF 流的兩份 store；跑 `dataset.json` 16 情境。交易注入故障後查所有表；SQLite full 與容量預檢分開測；實體程序殺死另列。
3. **介面**：以框架 views 的實際操作驗證交換後房間可開、時間軸三則、來源徽章、未歸屬手動歸屬／解除、同步預覽取消零變更、刪除後重播不復活。截圖或文字結果只能證明該次執行的隔離 build。
4. **交付限制**：任何 Android／真機／正式簽章未實際跑就寫 `NOT TESTED`／`BLOCKED`，不用本文件或合成 oracle 的 PASS 代替。正式版資料、正式簽章、手機安裝狀態不可被測試流程改動。

## 9. 準備階段的 executable oracle（不是產品實作）

`scripts/issue6/reference_model.py` 把第 1 節的識別、手動群組、房間歸屬、墓碑範圍與交易提交順序寫成純 Python 記憶體模型，只為對跑 `dataset.json`。`python scripts\issue6\reference_model.py` 與 `scripts\issue6/test_reference_model.py` 只證明 16 個情境的計數、時間軸、來源、墓碑與錯誤後狀態在提案語意下自洽；模型沒有持久化、密碼學、SAF、Android Keystore、SQLite 或 UI。故障是呼叫邊界上的注入，不是資料庫交易或物理斷電測試。實作時可拿它當行為對照，但不得把它的 `PASS` 寫成 T2–T6 的產品或裝置通過。
