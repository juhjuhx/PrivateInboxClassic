package tw.personal.privateinbox

import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** Native-view, offline-only exchange and continuation surface for issue #6. */
class OfflineExchangeActivity : ComponentActivity() {
    private companion object {
        const val BLUE = 0xff5682A3.toInt()
        const val BLUE_DARK = 0xff497799.toInt()
        const val INK = 0xff212121.toInt()
        const val SECONDARY = 0xff757575.toInt()
        const val BG = 0xffE7EBF0.toInt()
        const val LINE = 0xffE0E0E0.toInt()
        const val WARN_BG = 0xfffff3e0.toInt()
        val LOCAL_PROVIDERS = setOf(
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents"
        )
    }

    private lateinit var frame: FrameLayout
    private val io = Executors.newSingleThreadExecutor()
    private var store: OfflineSyncStore? = null
    private var pendingPassphrase: CharArray? = null
    private var pendingBundle: ExchangeBundle? = null
    private var pendingPreview: PreviewCounts? = null
    private var selectedPair: String? = null
    private var screen = "home"

    private val exportDestination = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> onExportDestination(uri) }

    private val importSource = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> onImportSource(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.statusBarColor = BLUE_DARK
        frame = FrameLayout(this).apply { setBackgroundColor(BG) }
        setContentView(frame)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (screen == "preview") {
                    pendingBundle = null
                    pendingPreview = null
                    refreshHome()
                } else finish()
            }
        })
        showLoading()
        io.execute {
            try {
                val opened = OfflineSyncStore(applicationContext)
                runOnUiThread {
                    if (isFinishing || isDestroyed) opened.close() else {
                        store = opened
                        refreshHome()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { showFatal(e) }
            }
        }
    }

    override fun onDestroy() {
        pendingPassphrase?.fill('\u0000')
        pendingPassphrase = null
        pendingBundle = null
        store?.close()
        store = null
        io.shutdown()
        super.onDestroy()
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density + .5f).toInt()

    private fun tv(value: String, sp: Float, color: Int = INK, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = sp
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(0f, 1.12f)
            setTextIsSelectable(false)
        }

    private fun rounded(color: Int, radius: Int = 8, border: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.dp().toFloat()
            if (border != null) setStroke(1.dp(), border)
        }

    private fun action(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 15f
            isAllCaps = false
            minHeight = 48.dp()
            minimumHeight = 48.dp()
            setTextColor(Color.WHITE)
            background = rounded(BLUE, 8)
            setOnClickListener { onClick() }
        }

    private fun secondaryAction(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            minHeight = 48.dp()
            minimumHeight = 48.dp()
            setTextColor(BLUE_DARK)
            background = rounded(Color.WHITE, 8, BLUE)
            setOnClickListener { onClick() }
        }

    private fun add(column: LinearLayout, view: View, height: Int = -2, top: Int = 0, bottom: Int = 0) {
        column.addView(view, LinearLayout.LayoutParams(-1, height).apply {
            topMargin = top.dp(); bottomMargin = bottom.dp()
        })
    }

    private fun card(column: LinearLayout, color: Int = Color.WHITE, border: Int = LINE): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color)
            background = rounded(color, 10, border)
            setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
        }
        column.addView(box, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 10.dp() })
        return box
    }

    private fun toolbar(title: String, onBack: () -> Unit): LinearLayout {
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BLUE)
            elevation = 3.dp().toFloat()
        }
        bar.addView(tv("‹", 31f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            contentDescription = "返回"
            setOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(52.dp(), 56.dp()))
        bar.addView(tv(title, 20f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, 56.dp(), 1f))
        return bar
    }

    private fun page(title: String, onBack: () -> Unit, body: LinearLayout): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        root.addView(toolbar(title, onBack), LinearLayout.LayoutParams(-1, 56.dp()))
        val scroller = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(BG)
            addView(body)
        }
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
        return root
    }

    private fun setPage(title: String, onBack: () -> Unit, body: LinearLayout) {
        frame.removeAllViews()
        frame.addView(page(title, onBack, body), FrameLayout.LayoutParams(-1, -1))
    }

    private fun showLoading() {
        screen = "loading"
        frame.removeAllViews()
        frame.addView(tv("正在開啟本機離線資料…", 17f, SECONDARY).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(-1, -1))
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

    private fun friendly(code: String): String = when (code) {
        "WRONG_PASSWORD_OR_TAMPERED" -> "通關語不正確，或封包已損壞／被截斷。沒有寫入任何資料。"
        "UNSUPPORTED_VERSION" -> "此交換包版本或加密參數不受支援。沒有寫入任何資料。"
        "MALFORMED_BUNDLE" -> "交換包內容格式不完整或不一致。沒有寫入任何資料。"
        "CONFLICTING_OBSERVATION" -> "同一個來源觀測 ID 卻有不同內容，整批拒絕，沒有覆寫。"
        "INSUFFICIENT_CAPACITY" -> "儲存空間不足；交易已回滾，沒有半套匯入。"
        "INTERRUPTED_ROLLBACK" -> "匯入交易中斷，已回滾；可重新嘗試。"
        "UNSUPPORTED_DESTINATION" -> "只允許可辨識的離線本機或 USB 目的地；雲端／網路來源已拒絕。"
        "UNSUPPORTED_SOURCE" -> "只允許可辨識的離線本機或 USB 來源；雲端／網路來源已拒絕。"
        "BUNDLE_TOO_LARGE" -> "檔案超過本切片的大小上限，未載入。"
        "RELIABLE_ID_LINK_REFUSED" -> "具有可靠平台訊息 ID 的來源不可人工合併。"
        "UNRESOLVED_LINK_REFUSED" -> "未歸屬的項目要先指定聊天室，才能做人工關聯。"
        "CROSS_ACCOUNT_LINK_REFUSED" -> "不同帳號／聊天室不可關聯；同名不等於同一間。"
        "UNREADABLE_LOCAL_DATA" -> "本機有無法解密的資料，未匯出，也沒有刪除原資料。"
        "EMPTY_PASSPHRASE" -> "通關語不可空白。"
        else -> "未完成（$code）。既有本機資料未被清除。"
    }

    private fun showInfo(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("好", null).show()
    }

    private fun showFailure(e: Exception) {
        val code = (e as? SyncFailure)?.code ?: e.javaClass.simpleName
        showInfo("操作未完成", friendly(code) + "\n\n代碼：$code")
    }

    private fun showFatal(e: Exception) {
        frame.removeAllViews()
        frame.addView(tv("無法開啟離線交換資料（${e.javaClass.simpleName}）。原始通知資料沒有被更動。", 17f, INK)
            .apply { setPadding(24.dp(), 60.dp(), 24.dp(), 24.dp()) }, FrameLayout.LayoutParams(-1, -1))
    }

    private fun askPassphrase(title: String, hintText: String, onOk: (CharArray) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            setPrivateImeOptions("disableSuggestions")
            setSaveEnabled(false)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            hint = "通關語"
            textSize = 17f
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(hintText)
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("繼續") { _, _ ->
                val chars = input.text.toString().toCharArray()
                input.text?.clear()
                onOk(chars)
            }.show()
    }

    private fun allowedProvider(uri: Uri?): Boolean =
        uri != null && uri.scheme == "content" && uri.authority in LOCAL_PROVIDERS

    private fun refreshHome() {
        val s = store ?: return
        screen = "home"
        io.execute {
            try {
                val snap = s.snapshot()
                val status = s.readStatus()
                runOnUiThread { if (!isFinishing && !isDestroyed) renderHome(snap, status) }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) showFailure(e) }
            }
        }
    }

    private fun renderHome(snap: SyncSnapshot, status: LocalExchangeStatus) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 14.dp(), 14.dp(), 28.dp())
        }
        val intro = card(body, 0xffeaf2f8.toInt(), 0xffc8d9e8.toInt())
        intro.addView(tv("離線接續，不是即時同步", 17f, BLUE_DARK, true))
        intro.addView(tv("只在使用者選定的離線本機／USB 檔案交換。兩台沒連線時，下面只顯示本機上次成功匯出／匯入的事實；不會下載或補回兩台都沒收到的平台通知。", 14f, INK).apply {
            setPadding(0, 6.dp(), 0, 0)
        })
        intro.addView(tv("本機交換時間線\n${snap.knownRooms} 間聊天室 · ${snap.liveLogicalMessages} 則邏輯訊息 · ${snap.liveObservations} 筆來源觀測 · ${snap.unresolvedEntries} 則未歸屬", 16f, INK, true).apply {
            setPadding(0, 10.dp(), 0, 0)
        })
        if (snap.unreadableLocalRows > 0) {
            intro.addView(tv("另有 ${snap.unreadableLocalRows} 筆舊本機資料目前不可讀；原資料仍保留，未刪除。", 14f, 0xffb35c00.toInt()).apply {
                setPadding(0, 8.dp(), 0, 0)
            })
        }

        val statusBox = card(body)
        statusBox.addView(tv("上次本機成功匯出", 14f, SECONDARY, true))
        statusBox.addView(tv(
            if (status.lastExportAt == null) "尚未匯出"
            else "${formatTime(status.lastExportAt)} · ${status.lastExportMessages} 則訊息／${status.lastExportObservations} 筆觀測\n已驗證並攜帶的附件 ${status.lastExportAttachments} 件；只表示已寫出，不代表對方已收到。",
            15f, INK
        ))
        statusBox.addView(tv("上次本機成功匯入", 14f, SECONDARY, true).apply { setPadding(0, 10.dp(), 0, 0) })
        statusBox.addView(tv(
            if (status.lastImportAt == null) "尚未匯入"
            else "${formatTime(status.lastImportAt)}\n新增 ${status.lastImportNewMessages} 則邏輯訊息／${status.lastImportNewObservations} 筆來源觀測；既有邏輯訊息 ${status.lastImportExistingMessages} 則；待人工核對 ${status.lastImportPending} 筆。\n本次新增且已驗證附件 ${status.lastImportAttachmentsVerified} 件 · 未攜帶 ${status.lastImportAttachmentsMissing} 件 · 不可讀 ${status.lastImportAttachmentsUnreadable} 件。",
            15f, INK
        ))

        add(body, action("匯出離線交換包（.picbox）") { beginExport() }, top = 2, bottom = 6)
        add(body, action("匯入並先看預覽") { importSource.launch(arrayOf("application/octet-stream", "*/*")) }, bottom = 12)

        if (selectedPair != null) {
            val hint = card(body, WARN_BG, 0xffffcc80.toInt())
            hint.addView(tv("已選取一則無可靠 ID 的項目。請在另一則按「與已選取配對」，或按取消選取。不同聊天室／帳號會被拒絕。", 14f, INK))
        }

        for (view in snap.roomViews) {
            val room = view.room
            val roomBox = card(body, 0xfff7f9fb.toInt(), LINE)
            roomBox.addView(tv(room.title.ifBlank { "（無顯示名稱）" }, 19f, INK, true))
            roomBox.addView(tv("${room.sourceApplication} · 帳號 ${room.accountId} · thread ${room.threadId}", 13f, SECONDARY).apply {
                setPadding(0, 4.dp(), 0, 0)
            })
            val rename = secondaryAction("重新命名（不改身分）") { askRename(room) }
            add(roomBox, rename, top = 8, bottom = 6)
            for (group in view.messages) add(roomBox, messageCard(group, true), top = 6)
            if (view.messages.isEmpty()) roomBox.addView(tv("這間聊天室目前沒有可顯示的訊息。", 14f, SECONDARY))
        }

        if (snap.unresolvedGroups.isNotEmpty()) {
            val box = card(body, WARN_BG, 0xffffcc80.toInt())
            box.addView(tv("未歸屬／待核對", 18f, INK, true))
            box.addView(tv("缺帳號、缺可靠原訊息 ID，或只有舊版資料。保留每一筆來源，不按名稱、內文或秒數自動合併。", 14f, INK).apply {
                setPadding(0, 4.dp(), 0, 6.dp())
            })
            for (group in snap.unresolvedGroups) add(box, messageCard(group, false), top = 6)
        }

        if (packageName.endsWith(".devtest")) {
            val dev = card(body, 0xfffff8e1.toInt(), 0xffffd54f.toInt())
            dev.addView(tv("僅 devtest：合成測試資料", 16f, INK, true))
            dev.addView(tv("每台手機只載入自己的角色。合成 A 的獨有訊息含已知內容的 PNG 附件；共同訊息兩端都有可靠平台 ID。重複載入不新增。正式版不顯示此區。", 14f, INK).apply {
                setPadding(0, 6.dp(), 0, 8.dp())
            })
            add(dev, action("此機作為合成 A，載入 A 起始資料") { seed("A") }, bottom = 6)
            add(dev, action("此機作為合成 B，載入 B 起始資料") { seed("B") }, bottom = 6)
            add(dev, secondaryAction("加入兩則同文、同秒、無可靠 ID（測人工關聯）") { seedPending() })
        }
        setPage("離線交換", { finish() }, body)
    }

    private fun messageCard(group: SyncGroup, inRoom: Boolean): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 8, LINE)
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
        }
        val labels = group.observations.map { it.originLabel.ifBlank { "來源" } }.distinct()
        val provenance = when {
            group.reliableIdentity -> "可靠平台 ID"
            group.manualLinked -> "人工關聯（僅本機、可撤回）"
            else -> "無可靠原訊息 ID"
        }
        box.addView(tv("$provenance · ${labels.joinToString(" + ")} · ${group.observations.size} 筆來源觀測", 12f, BLUE_DARK, true))
        val o = group.canonical
        box.addView(tv(o.payload.sender.ifBlank { "（無寄件人）" }, 15f, BLUE_DARK, true).apply { setPadding(0, 5.dp(), 0, 0) })
        box.addView(tv(o.payload.body, 17f, INK).apply { setPadding(0, 2.dp(), 0, 4.dp()) })
        val fallback = if (group.usedReceivedFallback) "（無來源時間，使用接收時間）" else ""
        box.addView(tv("${formatTime(group.timestamp)} $fallback", 12f, SECONDARY))
        val atts = group.observations.mapNotNull { it.payload.attachment }.distinctBy { it.sha256 + it.name }
        var missing = 0
        for (obs in group.observations) {
            if (obs.payload.attachmentExpected && obs.payload.attachment == null) missing++
        }
        for (att in atts) {
            if (att.verified) {
                box.addView(tv("附件：${att.name} · 已攜帶且解碼驗證成功 · ${att.bytes!!.size} bytes", 13f, 0xff2e7d32.toInt(), true).apply {
                    setPadding(0, 5.dp(), 0, 0)
                })
                add(box, secondaryAction("檢視附件實際內容") { showAttachment(att) }, top = 3)
            } else {
                box.addView(tv("附件：${att.name} · 不可讀（內容驗證失敗），不計入已驗證", 13f, 0xffb00020.toInt(), true).apply {
                    setPadding(0, 5.dp(), 0, 0)
                })
            }
        }
        if (missing > 0) {
            box.addView(tv("附件：未攜帶 $missing 件（只有中繼資料，沒有可驗證內容）", 13f, 0xffb35c00.toInt(), true).apply {
                setPadding(0, 5.dp(), 0, 0)
            })
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8.dp(), 0, 0)
        }
        actions.addView(secondaryAction("只在本機刪除此訊息") { confirmDelete(group) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = 5.dp() })
        if (!group.reliableIdentity) {
            val label: String
            val enabled: Boolean
            when {
                group.manualLinked -> { label = "撤回人工關聯"; enabled = true }
                selectedPair == null -> { label = "選取人工關聯"; enabled = true }
                selectedPair == group.groupKey -> { label = "取消選取"; enabled = true }
                else -> { label = "與已選取配對"; enabled = true }
            }
            if (enabled) {
                actions.addView(secondaryAction(label) { onManual(group.groupKey) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = 5.dp() })
            }
        }
        add(box, actions)
        if (!group.reliableIdentity && !group.manualLinked && group.effectiveRoomKey == null) {
            add(box, secondaryAction("由我指定聊天室（僅本機、可撤回）") { chooseRoom(group.groupKey) }, top = 4)
        } else if (!group.reliableIdentity && group.canonical.baseRoomKey == null && group.effectiveRoomKey != null) {
            add(box, secondaryAction("撤回本機聊天室歸屬") { mutate("已撤回歸屬") { it.unattributeGroup(group.groupKey) } }, top = 4)
        }
        if (!inRoom) {
            box.addView(tv("尚無可顯示的聊天室歸屬。", 12f, SECONDARY).apply { setPadding(0, 4.dp(), 0, 0) })
        }
        return box
    }

    private fun onManual(groupKey: String) {
        val s = store ?: return
        val chosen = selectedPair
        when {
            chosen == null -> { selectedPair = groupKey; refreshHome() }
            chosen == groupKey -> { selectedPair = null; refreshHome() }
            else -> {
                selectedPair = null
                io.execute {
                    try {
                        s.linkGroups(chosen, groupKey)
                        runOnUiThread { if (!isFinishing) { Toast.makeText(this, "已建立僅本機的人工關聯；匯出不會帶走這個連結。", Toast.LENGTH_LONG).show(); refreshHome() } }
                    } catch (e: Exception) {
                        runOnUiThread { if (!isFinishing) showFailure(e) }
                    }
                }
            }
        }
    }

    private fun chooseRoom(groupKey: String) {
        val snap = store?.snapshot() ?: return
        if (snap.roomViews.isEmpty()) { showInfo("尚無聊天室", "目前沒有已知帳號的聊天室可指定；請先匯入另一端的資料。"); return }
        val rooms = snap.roomViews.map { it.room }
        val labels = rooms.map { "${it.title} · ${it.sourceApplication} · 帳號 ${it.accountId} · thread ${it.threadId}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("由我指定歸屬（不猜測）").setItems(labels) { _, which ->
            mutate("已指定聊天室；只在本機生效") { it.attributeGroup(groupKey, rooms[which].roomKey) }
        }.setNegativeButton("取消", null).show()
    }

    private fun askRename(room: SyncRoom) {
        val input = EditText(this).apply {
            setText(room.title)
            setSingleLine(true)
            textSize = 17f
            hint = "新的顯示名稱"
        }
        AlertDialog.Builder(this).setTitle("重新命名顯示名稱")
            .setMessage("只改顯示名稱；聊天室 key（平台、帳號、thread）不變，來源觀測與附件不會遺失。")
            .setView(input).setNegativeButton("取消", null)
            .setPositiveButton("儲存") { _, _ ->
                val value = input.text.toString()
                mutate("顯示名稱已更新，資料未變") { it.renameRoom(room.roomKey, value) }
            }.show()
    }

    private fun mutate(success: String, block: (OfflineSyncStore) -> Unit) {
        val s = store ?: return
        io.execute {
            try {
                block(s)
                runOnUiThread { if (!isFinishing) { Toast.makeText(this, success, Toast.LENGTH_SHORT).show(); refreshHome() } }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) { showFailure(e); refreshHome() } }
            }
        }
    }

    private fun confirmDelete(group: SyncGroup) {
        AlertDialog.Builder(this).setTitle("只在本機刪除這則？")
            .setMessage("會移除本機交換時間線中這則邏輯訊息的所有來源觀測，並寫下不可匯出的本機墓碑。另一台裝置不受影響；原始通知封存也不變。之後重播舊包不會讓它復活；兩台之後仍可交換其他訊息。")
            .setNegativeButton("取消", null)
            .setPositiveButton("只刪除本機副本") { _, _ ->
                selectedPair = null
                mutate("已只在本機刪除；重播舊包會被墓碑阻擋") { it.deleteGroupLocally(group.groupKey) }
            }.show()
    }

    private fun showAttachment(att: SyncAttachment) {
        val bytes = att.bytes ?: run { showInfo("附件不可讀", "沒有可驗證的位元組。"); return }
        val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } catch (_: Exception) { null }
        if (bmp == null) { showInfo("附件不可讀", "位元組存在，但影像解碼失敗，因此不列為已驗證。"); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(20.dp(), 16.dp(), 20.dp(), 8.dp()) }
        val image = ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = 160.dp()
            minimumHeight = 120.dp()
            setBackgroundColor(0xffe0e0e0.toInt())
            contentDescription = "合成附件實際解碼內容"
        }
        box.addView(image, LinearLayout.LayoutParams(-1, 180.dp()))
        box.addView(tv("${att.name} · ${bmp.width}×${bmp.height} · ${bytes.size} bytes\nSHA-256 ${att.sha256.take(16)}…\n實際位元組解碼成功，且屬於此訊息。", 13f, INK).apply { setPadding(0, 10.dp(), 0, 0) })
        AlertDialog.Builder(this).setTitle("附件內容").setView(box).setPositiveButton("關閉", null).show()
    }

    private fun beginExport() {
        askPassphrase("匯出離線交換包", "設定此次 .picbox 的通關語。它不會被儲存或記錄；另一端匯入時要輸入相同通關語。") { pass ->
            if (pass.isEmpty()) { pass.fill('\u0000'); showInfo("需要通關語", friendly("EMPTY_PASSPHRASE")); return@askPassphrase }
            pendingPassphrase?.fill('\u0000')
            pendingPassphrase = pass
            exportDestination.launch("private-inbox-exchange-${System.currentTimeMillis()}.picbox")
        }
    }

    private fun onExportDestination(uri: Uri?) {
        val pass = pendingPassphrase
        pendingPassphrase = null
        if (uri == null || pass == null) { pass?.fill('\u0000'); Toast.makeText(this, "已取消匯出", Toast.LENGTH_SHORT).show(); return }
        if (!allowedProvider(uri)) {
            pass.fill('\u0000')
            showInfo("目的地不是可辨識的離線本機／USB", friendly("UNSUPPORTED_DESTINATION"))
            return
        }
        val s = store ?: run { pass.fill('\u0000'); return }
        io.execute {
            try {
                val result = s.exportEncrypted(pass)
                pass.fill('\u0000')
                val out = contentResolver.openOutputStream(uri, "w") ?: throw SyncFailure("DESTINATION_UNAVAILABLE")
                out.use { it.write(result.second); it.flush() }
                val bytes = result.second.size
                val snap = s.snapshot()
                runOnUiThread {
                    if (!isFinishing) {
                        showInfo("已匯出本機交換包", "已寫出 ${bytes} bytes：${snap.liveLogicalMessages} 則邏輯訊息／${snap.liveObservations} 筆來源觀測。\n這只證明本機已寫出；請用離線媒介交給另一台，另一台仍需選檔、預覽、確認。")
                        refreshHome()
                    }
                }
            } catch (e: Exception) {
                pass.fill('\u0000')
                runOnUiThread { if (!isFinishing) { showFailure(e); refreshHome() } }
            }
        }
    }

    private fun readBounded(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri) ?: throw SyncFailure("SOURCE_UNAVAILABLE")
        input.use { stream ->
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(chunk)
                if (n < 0) break
                total += n
                if (total > OfflineExchangeCodec.MAX_CONTAINER_BYTES) throw SyncFailure("BUNDLE_TOO_LARGE")
                buffer.write(chunk, 0, n)
            }
            return buffer.toByteArray()
        }
    }

    private fun onImportSource(uri: Uri?) {
        if (uri == null) return
        if (!allowedProvider(uri)) { showInfo("來源不是可辨識的離線本機／USB", friendly("UNSUPPORTED_SOURCE")); return }
        io.execute {
            try {
                val container = readBounded(uri)
                runOnUiThread {
                    if (!isFinishing) askPassphrase("匯入離線交換包", "先解密並在記憶體檢查版本、完整性與內容；看到預覽前不會寫入任何資料。") { pass ->
                        if (pass.isEmpty()) { pass.fill('\u0000'); showInfo("需要通關語", friendly("EMPTY_PASSPHRASE")); return@askPassphrase }
                        io.execute {
                            try {
                                val bundle = OfflineExchangeCodec.decode(container, pass)
                                pass.fill('\u0000')
                                val preview = store?.preview(bundle) ?: throw SyncFailure("STORE_UNAVAILABLE")
                                runOnUiThread {
                                    if (!isFinishing) {
                                        pendingBundle = bundle
                                        pendingPreview = preview
                                        renderPreview(bundle, preview)
                                    }
                                }
                            } catch (e: Exception) {
                                pass.fill('\u0000')
                                runOnUiThread { if (!isFinishing) { showFailure(e); refreshHome() } }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) showFailure(e) }
            }
        }
    }

    private fun renderPreview(bundle: ExchangeBundle, p: PreviewCounts) {
        screen = "preview"
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp(), 14.dp(), 14.dp(), 28.dp())
        }
        val box = card(body, 0xffeaf2f8.toInt(), 0xffc8d9e8.toInt())
        box.addView(tv("匯入預覽：尚未寫入", 19f, BLUE_DARK, true))
        box.addView(tv("來源裝置標籤：${bundle.sourceDeviceId.take(12)}…\n封包建立時間：${formatTime(bundle.exportCreatedAt)}", 13f, SECONDARY).apply { setPadding(0, 5.dp(), 0, 0) })
        box.addView(tv("新增\n• 邏輯訊息：${p.newLogicalMessages} 則\n• 來源觀測：${p.newObservations} 筆\n• 待人工核對（無可靠平台 ID）：${p.pendingManual} 筆", 16f, INK, true).apply { setPadding(0, 10.dp(), 0, 0) })
        box.addView(tv("既有／重複\n• 已存在的共同訊息邏輯：${p.existingLogicalMessages} 則\n• 已存在的來源觀測（略過）：${p.existingObservations} 筆\n• 已被本機墓碑阻擋（略過）：${p.skippedTombstoned} 筆", 16f, INK, true).apply { setPadding(0, 10.dp(), 0, 0) })
        box.addView(tv("附件（只計本次新增）\n• 此包新增訊息附件總數：${p.attachmentsTotal} 件\n• 已攜帶且位元組解碼／SHA-256 驗證成功：${p.attachmentsCarriedVerified} 件\n• 明示預期但未攜帶：${p.attachmentsNotCarried} 件\n• 已攜帶但不可讀：${p.attachmentsUnreadable} 件", 16f, INK, true).apply { setPadding(0, 10.dp(), 0, 0) })
        box.addView(tv("只有中繼資料不算已同步；只有經過驗證的附件內容會列為已攜帶。", 13f, SECONDARY).apply { setPadding(0, 6.dp(), 0, 0) })
        add(body, action("確認：以單一交易提交這一批") { confirmImport() }, top = 4, bottom = 6)
        add(body, secondaryAction("取消，不寫入") { pendingBundle = null; pendingPreview = null; refreshHome() })
        setPage("匯入預覽", { pendingBundle = null; pendingPreview = null; refreshHome() }, body)
    }

    private fun confirmImport() {
        val bundle = pendingBundle ?: return
        val preview = pendingPreview ?: return
        val s = store ?: return
        io.execute {
            try {
                val outcome = s.commit(bundle, preview.pendingManual)
                runOnUiThread {
                    if (!isFinishing) {
                        pendingBundle = null; pendingPreview = null
                        showInfo("匯入交易已提交", "新增 ${outcome.newLogicalMessages} 則邏輯訊息／${outcome.newObservations} 筆來源觀測。\n既有來源觀測 ${outcome.existingObservations} 筆未重複寫入；墓碑略過 ${outcome.skippedTombstoned} 筆。\n本次新增且已驗證附件 ${outcome.attachmentsCarriedVerified} 件；未攜帶 ${outcome.attachmentsNotCarried} 件；不可讀 ${outcome.attachmentsUnreadable} 件。")
                        refreshHome()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) showFailure(e) }
            }
        }
    }

    private fun seed(role: String) {
        val s = store ?: return
        io.execute {
            try {
                s.seedSynthetic(role)
                runOnUiThread { if (!isFinishing) { Toast.makeText(this, "已載入合成 $role 起始資料（重複載入不新增）", Toast.LENGTH_LONG).show(); refreshHome() } }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) showFailure(e) }
            }
        }
    }

    private fun seedPending() {
        val s = store ?: return
        io.execute {
            try {
                s.seedSyntheticPendingPair()
                runOnUiThread { if (!isFinishing) { Toast.makeText(this, "已加入兩則待人工核對的合成同文訊息", Toast.LENGTH_LONG).show(); refreshHome() } }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) showFailure(e) }
            }
        }
    }
}
