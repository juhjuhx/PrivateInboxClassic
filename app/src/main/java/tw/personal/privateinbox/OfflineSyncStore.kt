package tw.personal.privateinbox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import org.json.JSONException
import org.json.JSONObject
import tw.personal.privateinbox.dhc.DhcExporter
import java.io.Closeable
import java.security.SecureRandom
import java.util.Base64

/**
 * Offline exchange state lives in the app's existing inbox.db as additive
 * sync_* tables. Message bodies, titles and attachment bytes in these tables
 * are sealed with the Android Keystore. Portable files are produced only by
 * the explicit export operation; no database, WAL or Keystore blob is copied.
 */
class OfflineSyncStore(
    context: Context,
    private val inbox: InboxDatabase = InboxDatabase(context)
) : Closeable {
    private val context: Context = context.applicationContext
    private val db: SQLiteDatabase = inbox.writableDatabase
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    companion object {
        const val PREFS = "offline_exchange_state"
        const val OBS_AAD_PREFIX = "tw.personal.privateinbox:sync-observation:v1:"
        const val ROOM_AAD_PREFIX = "tw.personal.privateinbox:sync-room:v1:"
        const val SCOPE_LOCAL = "LOCAL"
        const val SCOPE_BOTH = "BOTH"

        /** Remove derived exchange state when the archive is erased as a whole. */
        fun clearPersistedData(db: SQLiteDatabase) {
            val tables = listOf(
                "sync_manual_members", "sync_manual_groups", "sync_room_assignments",
                "sync_observations", "sync_tombstones", "sync_rooms", "sync_meta"
            )
            val present = HashSet<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) present.add(c.getString(0))
            }
            for (table in tables) {
                if (table in present) db.delete(table, null, null)
            }
        }
    }

    init {
        ensureSchema()
        backfillLegacyV6Once()
    }

    private fun ensureSchema() {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS sync_rooms (
                room_key TEXT PRIMARY KEY,
                source_application TEXT NOT NULL,
                account_id TEXT NOT NULL,
                thread_id TEXT NOT NULL,
                sealed_title BLOB NOT NULL,
                created_at INTEGER NOT NULL,
                UNIQUE(source_application, account_id, thread_id)
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS sync_observations (
                observation_id TEXT PRIMARY KEY,
                origin_device_id TEXT NOT NULL,
                origin_label TEXT NOT NULL DEFAULT '',
                source_kind TEXT NOT NULL,
                source_application TEXT NOT NULL,
                account_id TEXT,
                thread_id TEXT,
                platform_message_id TEXT,
                base_logical_key TEXT NOT NULL,
                base_room_key TEXT,
                source_timestamp INTEGER,
                received_at INTEGER NOT NULL,
                message_kind TEXT NOT NULL,
                sealed_payload BLOB NOT NULL,
                content_digest TEXT NOT NULL,
                local_message_id INTEGER,
                imported_at INTEGER NOT NULL
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS sync_obs_logical_idx ON sync_observations(base_logical_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS sync_obs_room_idx ON sync_observations(base_room_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS sync_obs_local_idx ON sync_observations(local_message_id)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_manual_groups(group_id TEXT PRIMARY KEY, created_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_manual_members(logical_key TEXT PRIMARY KEY, group_id TEXT NOT NULL, created_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_room_assignments(observation_id TEXT PRIMARY KEY, room_key TEXT NOT NULL, created_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_tombstones(target_logical_key TEXT PRIMARY KEY, scope TEXT NOT NULL, created_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    }

    fun deviceId(): String {
        prefs.getString("device_id", null)?.let { return it }
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val id = "dev_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    fun localDeviceLabel(): String = prefs.getString("device_label", null) ?: "本機"

    private fun now(): Long = System.currentTimeMillis()

    private fun meta(key: String): String? =
        db.rawQuery("SELECT value FROM sync_meta WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun setMeta(key: String, value: String) {
        val cv = ContentValues().apply { put("key", key); put("value", value) }
        db.insertWithOnConflict("sync_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun sealTitle(roomKey: String, title: String): ByteArray =
        CryptoStore.seal(ROOM_AAD_PREFIX + roomKey, title.toByteArray(Charsets.UTF_8))

    private fun openTitle(roomKey: String, blob: ByteArray): String? {
        val res = CryptoStore.openWithState(ROOM_AAD_PREFIX + roomKey, blob)
        return res.plaintext?.toString(Charsets.UTF_8)
    }

    private fun sealPayload(observationId: String, payload: SyncPayload): ByteArray {
        val o = JSONObject()
        o.put("title", payload.title)
        o.put("sender", payload.sender)
        o.put("body", payload.body)
        o.put("message_kind", payload.messageKind)
        o.put("attachment_expected", payload.attachmentExpected)
        val att = payload.attachment
        if (att != null) {
            o.put("attachment", JSONObject().apply {
                put("name", att.name)
                put("mime_type", att.mimeType)
                put("sha256", att.sha256)
                put("bytes_base64", Base64.getEncoder().encodeToString(att.bytes ?: ByteArray(0)))
            })
        }
        return CryptoStore.seal(OBS_AAD_PREFIX + observationId, o.toString().toByteArray(Charsets.UTF_8))
    }

    private fun openPayload(observationId: String, blob: ByteArray): SyncPayload {
        val res = CryptoStore.openWithState(OBS_AAD_PREFIX + observationId, blob)
        val plain = res.plaintext ?: throw SyncFailure("UNREADABLE_LOCAL_DATA")
        try {
            val o = JSONObject(String(plain, Charsets.UTF_8))
            val expected = o.optBoolean("attachment_expected", false)
            var att: SyncAttachment? = null
            if (o.has("attachment") && !o.isNull("attachment")) {
                val a = o.getJSONObject("attachment")
                val sha = a.getString("sha256")
                val raw = try {
                    Base64.getDecoder().decode(a.getString("bytes_base64"))
                } catch (_: IllegalArgumentException) {
                    null
                }
                att = SyncAttachment(
                    a.getString("name"), a.getString("mime_type"), sha,
                    raw?.takeIf { OfflineSyncIdentity.sha256Hex(it) == sha }
                )
            }
            return SyncPayload(
                o.optString("title", ""), o.getString("sender"), o.getString("body"),
                o.optString("message_kind", "UNKNOWN"), expected || att != null, att
            )
        } catch (e: Exception) {
            throw SyncFailure("UNREADABLE_LOCAL_DATA", "unreadable local payload", e)
        }
    }

    private fun insertRoomIfMissing(room: SyncRoom) {
        val cv = ContentValues().apply {
            put("room_key", room.roomKey)
            put("source_application", room.sourceApplication)
            put("account_id", room.accountId)
            put("thread_id", room.threadId)
            put("sealed_title", sealTitle(room.roomKey, room.title))
            put("created_at", now())
        }
        db.insertWithOnConflict("sync_rooms", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun insertObservationIfMissing(obs: SyncObservation, localMessageId: Long? = null, imported: Boolean = false): Boolean {
        val cv = ContentValues().apply {
            put("observation_id", obs.observationId)
            put("origin_device_id", obs.originDeviceId)
            put("origin_label", obs.originLabel)
            put("source_kind", obs.sourceKind)
            put("source_application", obs.sourceApplication)
            if (obs.accountId == null) putNull("account_id") else put("account_id", obs.accountId)
            if (obs.threadId == null) putNull("thread_id") else put("thread_id", obs.threadId)
            if (obs.platformMessageId == null) putNull("platform_message_id") else put("platform_message_id", obs.platformMessageId)
            put("base_logical_key", obs.baseLogicalKey)
            if (obs.baseRoomKey == null) putNull("base_room_key") else put("base_room_key", obs.baseRoomKey)
            if (obs.sourceTimestamp == null) putNull("source_timestamp") else put("source_timestamp", obs.sourceTimestamp)
            put("received_at", obs.receivedAt)
            put("message_kind", obs.messageKind)
            put("sealed_payload", sealPayload(obs.observationId, obs.payload))
            put("content_digest", obs.contentDigest)
            if (localMessageId == null) putNull("local_message_id") else put("local_message_id", localMessageId)
            put("imported_at", now())
        }
        return db.insertWithOnConflict("sync_observations", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    private fun isTombstoned(baseLogicalKey: String): Boolean =
        db.rawQuery("SELECT 1 FROM sync_tombstones WHERE target_logical_key=?", arrayOf(baseLogicalKey)).use { it.moveToFirst() }

    private fun backfillLegacyV6Once() {
        if (meta("legacy_backfill_done") == "1") return
        var unreadable = 0
        db.beginTransaction()
        try {
            val device = deviceId()
            db.rawQuery(
                "SELECT id, package_name, received_at, source_ts, message_kind, fingerprint, sealed_content FROM messages ORDER BY id",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val rowId = c.getLong(0)
                    val pkg = c.getString(1)
                    val receivedAt = c.getLong(2)
                    val sourceTs = c.getLong(3)
                    val kind = c.getString(4)
                    val fp = hex(c.getBlob(5))
                    val blob = c.getBlob(6)
                    val res = CryptoStore.openWithState(pkg, blob)
                    val plain = res.plaintext
                    if (plain == null) {
                        unreadable++
                        continue
                    }
                    val payload = try {
                        val o = JSONObject(String(plain, Charsets.UTF_8))
                        SyncPayload(
                            o.optString("title", ""), o.optString("sender", ""), o.optString("body", ""), kind
                        )
                    } catch (_: Exception) {
                        unreadable++
                        continue
                    }
                    val obsId = OfflineSyncIdentity.legacyV6ObservationId(device, fp)
                    val obs = SyncObservation(
                        obsId, device, localDeviceLabel(), OfflineSyncIdentity.KIND_LEGACY_V6, pkg,
                        null, null, null, OfflineSyncIdentity.ownLogicalKey(obsId), null,
                        if (sourceTs > 0) sourceTs else null, receivedAt, kind, payload
                    )
                    insertObservationIfMissing(obs, localMessageId = rowId)
                }
            }
            setMeta("legacy_backfill_done", "1")
            setMeta("legacy_unreadable_count", unreadable.toString())
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** New notifications remain local captures without invented account/thread IDs. */
    fun capturePendingLocalMessages() {
        val device = deviceId()
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT m.id, m.package_name, m.received_at, m.source_ts, m.message_kind, m.fingerprint, m.sealed_content " +
                    "FROM messages m LEFT JOIN sync_observations s ON s.local_message_id=m.id " +
                    "WHERE s.observation_id IS NULL ORDER BY m.id", null
            ).use { c ->
                while (c.moveToNext()) {
                    val rowId = c.getLong(0)
                    val pkg = c.getString(1)
                    val receivedAt = c.getLong(2)
                    val sourceTs = c.getLong(3)
                    val kind = c.getString(4)
                    val fp = hex(c.getBlob(5))
                    val res = CryptoStore.openWithState(pkg, c.getBlob(6))
                    val plain = res.plaintext ?: continue
                    val payload = try {
                        val o = JSONObject(String(plain, Charsets.UTF_8))
                        SyncPayload(o.optString("title", ""), o.optString("sender", ""), o.optString("body", ""), kind)
                    } catch (_: Exception) {
                        continue
                    }
                    val obsId = OfflineSyncIdentity.localCaptureObservationId(device, rowId, fp)
                    val baseLogical = OfflineSyncIdentity.ownLogicalKey(obsId)
                    if (isTombstoned(baseLogical)) continue
                    insertObservationIfMissing(
                        SyncObservation(
                            obsId, device, localDeviceLabel(), OfflineSyncIdentity.KIND_NO_ID, pkg,
                            null, null, null, baseLogical, null,
                            if (sourceTs > 0) sourceTs else null, receivedAt, kind, payload
                        ), localMessageId = rowId
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun renameRoom(roomKey: String, newTitle: String) {
        val title = newTitle.trim()
        if (title.isEmpty()) throw SyncFailure("EMPTY_TITLE")
        val cv = ContentValues().apply { put("sealed_title", sealTitle(roomKey, title)) }
        if (db.update("sync_rooms", cv, "room_key=?", arrayOf(roomKey)) != 1) throw SyncFailure("ROOM_NOT_FOUND")
    }

    private fun roomMap(): Map<String, SyncRoom> {
        val rooms = LinkedHashMap<String, SyncRoom>()
        db.rawQuery("SELECT room_key, source_application, account_id, thread_id, sealed_title FROM sync_rooms", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val title = openTitle(key, c.getBlob(4)) ?: "[無法解密聊天室名稱]"
                rooms[key] = SyncRoom(key, c.getString(1), c.getString(2), c.getString(3), title)
            }
        }
        return rooms
    }

    private fun allObservations(): Pair<List<SyncObservation>, Int> {
        val out = ArrayList<SyncObservation>()
        var unreadable = 0
        db.rawQuery(
            "SELECT observation_id, origin_device_id, origin_label, source_kind, source_application, account_id, thread_id, " +
                "platform_message_id, base_logical_key, base_room_key, source_timestamp, received_at, message_kind, sealed_payload, content_digest " +
                "FROM sync_observations ORDER BY received_at, observation_id", null
        ).use { c ->
            while (c.moveToNext()) {
                try {
                    val obsId = c.getString(0)
                    val payload = openPayload(obsId, c.getBlob(13))
                    val sourceTs = if (c.isNull(10)) null else c.getLong(10)
                    out.add(
                        SyncObservation(
                            obsId, c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                            if (c.isNull(5)) null else c.getString(5),
                            if (c.isNull(6)) null else c.getString(6),
                            if (c.isNull(7)) null else c.getString(7),
                            c.getString(8), if (c.isNull(9)) null else c.getString(9),
                            sourceTs, c.getLong(11), c.getString(12), payload, c.getString(14)
                        )
                    )
                } catch (_: Exception) {
                    unreadable++
                }
            }
        }
        return Pair(out, unreadable)
    }

    private fun manualMembers(): Map<String, String> {
        val out = HashMap<String, String>()
        db.rawQuery("SELECT logical_key, group_id FROM sync_manual_members", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        return out
    }

    private fun assignments(): Map<String, String> {
        val out = HashMap<String, String>()
        db.rawQuery("SELECT observation_id, room_key FROM sync_room_assignments", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1)
        }
        return out
    }

    fun snapshot(): SyncSnapshot {
        val rooms = roomMap()
        val members = manualMembers()
        val assigned = assignments()
        val (observations, readErrors) = allObservations()
        val grouped = LinkedHashMap<String, MutableList<SyncObservation>>()
        for (obs in observations) {
            val gk = OfflineSyncIdentity.effectiveGroupKey(obs.baseLogicalKey, members)
            grouped.getOrPut(gk) { ArrayList() }.add(obs)
        }
        val groups = ArrayList<SyncGroup>()
        for ((groupKey, list) in grouped) {
            val canonical = list.minWithOrNull(compareBy<SyncObservation> { it.receivedAt }.thenBy { it.observationId })!!
            val manual = list.any { members.containsKey(it.baseLogicalKey) }
            val reliable = list.any { it.sourceKind == OfflineSyncIdentity.KIND_PLATFORM }
            val roomKey = canonical.baseRoomKey ?: assigned[canonical.observationId]
                ?: list.firstNotNullOfOrNull { it.baseRoomKey ?: assigned[it.observationId] }
            val ts = canonical.sourceTimestamp ?: canonical.receivedAt
            groups.add(
                SyncGroup(
                    groupKey, list.map { it.baseLogicalKey }.distinct().sorted(), list, canonical,
                    manual, reliable, roomKey, ts, canonical.sourceTimestamp == null
                )
            )
        }
        val timelineOrder = compareBy<SyncGroup> { it.timestamp }
            .thenBy { it.usedReceivedFallback }
            .thenBy { it.canonical.platformMessageId?.let { p -> "p:$p" } ?: "o:${it.canonical.observationId}" }
        val sorted = groups.sortedWith(timelineOrder)
        val unresolved = sorted.filter { it.effectiveRoomKey == null || !rooms.containsKey(it.effectiveRoomKey) }
        val views = rooms.values.filter { room -> sorted.any { it.effectiveRoomKey == room.roomKey } }
            .sortedWith(compareBy<SyncRoom> { it.title }.thenBy { it.accountId }.thenBy { it.roomKey })
            .map { room ->
                SyncRoomView(room, sorted.filter { it.effectiveRoomKey == room.roomKey }, emptyList())
            }
        val legacyUnreadable = meta("legacy_unreadable_count")?.toIntOrNull() ?: 0
        return SyncSnapshot(
            knownRooms = views.size,
            liveLogicalMessages = groups.size,
            liveObservations = observations.size,
            unresolvedEntries = unresolved.size,
            manualLinkedGroups = groups.count { it.manualLinked },
            roomViews = views,
            unresolvedGroups = unresolved,
            unreadableLocalRows = legacyUnreadable + readErrors
        )
    }

    fun buildExportBundle(createdAt: Long = now()): ExchangeBundle {
        capturePendingLocalMessages()
        val rooms = roomMap()
        val (observations, unreadable) = allObservations()
        if (unreadable > 0) throw SyncFailure("UNREADABLE_LOCAL_DATA")
        val exportedRooms = LinkedHashMap<String, SyncRoom>()
        for (obs in observations) {
            val key = obs.baseRoomKey ?: continue
            rooms[key]?.let { exportedRooms[key] = it }
        }
        val tombstones = ArrayList<SyncTombstone>()
        db.rawQuery("SELECT target_logical_key, scope, created_at FROM sync_tombstones WHERE scope=?", arrayOf(SCOPE_BOTH)).use { c ->
            while (c.moveToNext()) tombstones.add(SyncTombstone(c.getString(0), c.getString(1), c.getLong(2)))
        }
        val bytes = ByteArray(12).also { random.nextBytes(it) }
        return ExchangeBundle(
            "exp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
            deviceId(), createdAt, exportedRooms.values.toList(), observations, tombstones
        )
    }

    fun exportEncrypted(passphrase: CharArray, createdAt: Long = now()): Pair<ExchangeBundle, ByteArray> {
        val bundle = buildExportBundle(createdAt)
        val ciphertext = OfflineExchangeCodec.encode(bundle, passphrase)
        val snapshot = snapshot()
        val verifiedAttachments = bundle.observations.count { it.payload.attachment?.verified == true }
        prefs.edit()
            .putLong("last_export_at", createdAt)
            .putInt("last_export_observations", snapshot.liveObservations)
            .putInt("last_export_messages", snapshot.liveLogicalMessages)
            .putInt("last_export_attachments", verifiedAttachments)
            .apply()
        return Pair(bundle, ciphertext)
    }

    fun readStatus(): LocalExchangeStatus {
        fun long(k: String): Long? = if (prefs.contains(k)) prefs.getLong(k, 0L) else null
        return LocalExchangeStatus(
            long("last_export_at"), prefs.getInt("last_export_observations", 0),
            prefs.getInt("last_export_messages", 0), prefs.getInt("last_export_attachments", 0),
            long("last_import_at"), prefs.getInt("last_import_new_observations", 0),
            prefs.getInt("last_import_new_messages", 0), prefs.getInt("last_import_existing_messages", 0),
            prefs.getInt("last_import_pending", 0), prefs.getInt("last_import_attachments_verified", 0),
            prefs.getInt("last_import_attachments_missing", 0), prefs.getInt("last_import_attachments_unreadable", 0)
        )
    }

    fun preview(bundle: ExchangeBundle): PreviewCounts {
        val existing = HashMap<String, String>()
        db.rawQuery("SELECT observation_id, content_digest FROM sync_observations", null).use { c ->
            while (c.moveToNext()) existing[c.getString(0)] = c.getString(1)
        }
        val logical = HashSet<String>()
        db.rawQuery("SELECT DISTINCT base_logical_key FROM sync_observations", null).use { c ->
            while (c.moveToNext()) logical.add(c.getString(0))
        }
        val tomb = HashSet<String>()
        db.rawQuery("SELECT target_logical_key FROM sync_tombstones", null).use { c ->
            while (c.moveToNext()) tomb.add(c.getString(0))
        }
        var newLogical = 0
        var newObs = 0
        var existingLogical = 0
        var existingObs = 0
        var pending = 0
        var skipped = 0
        var attTotal = 0
        var attVerified = 0
        var attMissing = 0
        var attUnreadable = 0
        val seenLogical = HashSet<String>()
        for (obs in bundle.observations.sortedBy { it.observationId }) {
            val oldDigest = existing[obs.observationId]
            if (oldDigest != null) {
                if (oldDigest != obs.contentDigest) throw SyncFailure("CONFLICTING_OBSERVATION")
                existingObs++
                if (seenLogical.add(obs.baseLogicalKey)) existingLogical++
                continue
            }
            if (tomb.contains(obs.baseLogicalKey)) {
                skipped++
                continue
            }
            newObs++
            if (seenLogical.add(obs.baseLogicalKey)) {
                if (logical.add(obs.baseLogicalKey)) newLogical++ else existingLogical++
            }
            if (obs.sourceKind != OfflineSyncIdentity.KIND_PLATFORM) pending++
            val att = obs.payload.attachment
            if (att != null) {
                attTotal++
                if (att.verified) attVerified++ else attUnreadable++
            } else if (obs.payload.attachmentExpected) {
                attTotal++
                attMissing++
            }
        }
        return PreviewCounts(
            newLogical, newObs, existingLogical, existingObs, pending, skipped,
            attTotal, attVerified, attMissing, attUnreadable
        )
    }

    fun commit(bundle: ExchangeBundle, pendingFromPreview: Int = preview(bundle).pendingManual): ImportOutcome {
        val before = preview(bundle)
        var outcome: ImportOutcome? = null
        try {
            db.beginTransaction()
            try {
                val tomb = HashSet<String>()
                db.rawQuery("SELECT target_logical_key FROM sync_tombstones", null).use { c ->
                    while (c.moveToNext()) tomb.add(c.getString(0))
                }
                for (t in bundle.tombstones) {
                    if (t.scope != SCOPE_BOTH) continue
                    db.delete("sync_observations", "base_logical_key=?", arrayOf(t.targetLogicalKey))
                    db.delete("sync_manual_members", "logical_key=?", arrayOf(t.targetLogicalKey))
                    val cv = ContentValues().apply {
                        put("target_logical_key", t.targetLogicalKey)
                        put("scope", SCOPE_BOTH)
                        put("created_at", t.deletedAt)
                    }
                    db.insertWithOnConflict("sync_tombstones", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    tomb.add(t.targetLogicalKey)
                }
                for (room in bundle.rooms) insertRoomIfMissing(room)
                val logical = HashSet<String>()
                db.rawQuery("SELECT DISTINCT base_logical_key FROM sync_observations", null).use { c ->
                    while (c.moveToNext()) logical.add(c.getString(0))
                }
                val existing = HashMap<String, String>()
                db.rawQuery("SELECT observation_id, content_digest FROM sync_observations", null).use { c ->
                    while (c.moveToNext()) existing[c.getString(0)] = c.getString(1)
                }
                var newLogical = 0
                var newObs = 0
                var existingObs = 0
                var skipped = 0
                var attVerified = 0
                var attMissing = 0
                var attUnreadable = 0
                for (obs in bundle.observations.sortedBy { it.observationId }) {
                    val old = existing[obs.observationId]
                    if (old != null) {
                        if (old != obs.contentDigest) throw SyncFailure("CONFLICTING_OBSERVATION")
                        existingObs++
                        continue
                    }
                    if (tomb.contains(obs.baseLogicalKey)) {
                        skipped++
                        continue
                    }
                    if (insertObservationIfMissing(obs, imported = true)) {
                        newObs++
                        if (logical.add(obs.baseLogicalKey)) newLogical++
                        val att = obs.payload.attachment
                        if (att != null) {
                            if (att.verified) attVerified++ else attUnreadable++
                        } else if (obs.payload.attachmentExpected) attMissing++
                    }
                }
                outcome = ImportOutcome(newLogical, newObs, existingObs, skipped, attVerified, attMissing, attUnreadable)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (e: SyncFailure) {
            throw e
        } catch (e: SQLiteFullException) {
            throw SyncFailure("INSUFFICIENT_CAPACITY", "storage full; transaction rolled back", e)
        } catch (e: SQLiteException) {
            val msg = e.message?.lowercase() ?: ""
            if (msg.contains("full") || msg.contains("disk is full")) {
                throw SyncFailure("INSUFFICIENT_CAPACITY", "storage full; transaction rolled back", e)
            }
            throw SyncFailure("INTERRUPTED_ROLLBACK", "SQLite rolled back the whole import", e)
        } catch (e: Exception) {
            throw SyncFailure("INTERRUPTED_ROLLBACK", "import rolled back", e)
        }
        val result = outcome ?: throw SyncFailure("INTERRUPTED_ROLLBACK")
        prefs.edit()
            .putLong("last_import_at", now())
            .putInt("last_import_new_observations", result.newObservations)
            .putInt("last_import_new_messages", result.newLogicalMessages)
            .putInt("last_import_existing_messages", before.existingLogicalMessages)
            .putInt("last_import_pending", pendingFromPreview)
            .putInt("last_import_attachments_verified", result.attachmentsCarriedVerified)
            .putInt("last_import_attachments_missing", result.attachmentsNotCarried)
            .putInt("last_import_attachments_unreadable", result.attachmentsUnreadable)
            .apply()
        return result
    }

    /** Local deletion only: creates a non-exportable tombstone and never touches peer devices. */
    fun deleteGroupLocally(groupKey: String) {
        val snap = snapshot()
        val group = (snap.roomViews.flatMap { it.messages } + snap.unresolvedGroups).firstOrNull { it.groupKey == groupKey }
            ?: return
        db.beginTransaction()
        try {
            for (base in group.baseLogicalKeys) {
                db.delete("sync_observations", "base_logical_key=?", arrayOf(base))
                db.delete("sync_manual_members", "logical_key=?", arrayOf(base))
                val cv = ContentValues().apply {
                    put("target_logical_key", base)
                    put("scope", SCOPE_LOCAL)
                    put("created_at", now())
                }
                db.insertWithOnConflict("sync_tombstones", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.delete("sync_manual_groups", "group_id=?", arrayOf(groupKey))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun linkGroups(firstKey: String, secondKey: String) {
        val snap = snapshot()
        val all = snap.roomViews.flatMap { it.messages } + snap.unresolvedGroups
        val a = all.firstOrNull { it.groupKey == firstKey } ?: throw SyncFailure("GROUP_NOT_FOUND")
        val b = all.firstOrNull { it.groupKey == secondKey } ?: throw SyncFailure("GROUP_NOT_FOUND")
        if (a.groupKey == b.groupKey) return
        if (a.reliableIdentity || b.reliableIdentity) throw SyncFailure("RELIABLE_ID_LINK_REFUSED")
        if (a.effectiveRoomKey == null || b.effectiveRoomKey == null) throw SyncFailure("UNRESOLVED_LINK_REFUSED")
        if (a.effectiveRoomKey != b.effectiveRoomKey) throw SyncFailure("CROSS_ACCOUNT_LINK_REFUSED")
        val canonical = minOf(a.groupKey, b.groupKey)
        val keys = (a.baseLogicalKeys + b.baseLogicalKeys).distinct()
        db.beginTransaction()
        try {
            db.delete("sync_manual_groups", "group_id IN (?,?)", arrayOf(a.groupKey, b.groupKey))
            db.delete("sync_manual_members", "group_id IN (?,?)", arrayOf(a.groupKey, b.groupKey))
            val groupCv = ContentValues().apply { put("group_id", canonical); put("created_at", now()) }
            db.insertWithOnConflict("sync_manual_groups", null, groupCv, SQLiteDatabase.CONFLICT_REPLACE)
            for (key in keys) {
                val cv = ContentValues().apply {
                    put("logical_key", key); put("group_id", canonical); put("created_at", now())
                }
                db.insertWithOnConflict("sync_manual_members", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun unlinkGroup(groupKey: String) {
        db.beginTransaction()
        try {
            db.delete("sync_manual_members", "group_id=?", arrayOf(groupKey))
            db.delete("sync_manual_groups", "group_id=?", arrayOf(groupKey))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun attributeGroup(groupKey: String, roomKey: String) {
        val snap = snapshot()
        val group = (snap.roomViews.flatMap { it.messages } + snap.unresolvedGroups).firstOrNull { it.groupKey == groupKey }
            ?: throw SyncFailure("GROUP_NOT_FOUND")
        if (snap.roomViews.none { it.room.roomKey == roomKey }) throw SyncFailure("ROOM_NOT_FOUND")
        db.beginTransaction()
        try {
            for (obs in group.observations) {
                val cv = ContentValues().apply {
                    put("observation_id", obs.observationId); put("room_key", roomKey); put("created_at", now())
                }
                db.insertWithOnConflict("sync_room_assignments", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun unattributeGroup(groupKey: String) {
        val snap = snapshot()
        val group = (snap.roomViews.flatMap { it.messages } + snap.unresolvedGroups).firstOrNull { it.groupKey == groupKey } ?: return
        db.beginTransaction()
        try {
            for (obs in group.observations) db.delete("sync_room_assignments", "observation_id=?", arrayOf(obs.observationId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Remove the sync copy linked to an original inbox row without touching that archive row. */
    fun tombstoneForDeletedLocalMessage(localMessageId: Long) {
        val exists = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='sync_observations'", null).use { it.moveToFirst() }
        if (!exists) return
        val logicalKeys = ArrayList<String>()
        db.rawQuery("SELECT DISTINCT base_logical_key FROM sync_observations WHERE local_message_id=?", arrayOf(localMessageId.toString())).use { c ->
            while (c.moveToNext()) logicalKeys.add(c.getString(0))
        }
        if (logicalKeys.isEmpty()) return
        db.beginTransaction()
        try {
            for (base in logicalKeys) {
                db.delete("sync_observations", "base_logical_key=?", arrayOf(base))
                val cv = ContentValues().apply {
                    put("target_logical_key", base); put("scope", SCOPE_LOCAL); put("created_at", now())
                }
                db.insertWithOnConflict("sync_tombstones", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Synthetic data is available only in the isolated devtest package. ----
    fun seedSynthetic(role: String) {
        require(role == "A" || role == "B")
        val app = "jp.naver.line.android"
        val account = "acct_synth_personal"
        val thread = "family"
        val title = "[SYNTH] 家人群"
        val roomKey = OfflineSyncIdentity.roomKey(app, account, thread)!!
        insertRoomIfMissing(SyncRoom(roomKey, app, account, thread, title))
        val device = deviceId()
        val label = if (role == "A") "A 手機" else "B 手機"
        val sharedPlatform = "line:personal:family:0002"
        val sharedBody = "[SYNTH] 兩端都收到的共同訊息"
        val sharedTs = 1760000002000L
        val ownPlatform = if (role == "A") "line:personal:family:0001" else "line:personal:family:0003"
        val ownBody = if (role == "A") "[SYNTH] A 手機才收到的獨有訊息" else "[SYNTH] B 手機才收到的獨有訊息"
        val ownTs = if (role == "A") 1760000001000L else 1760000003000L
        val receivedShared = if (role == "A") 1760000009300L else 1760000008700L
        val receivedOwn = if (role == "A") 1760000009000L else 1760000008800L
        val png = try {
            Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        } catch (_: Exception) {
            ByteArray(0)
        }
        val attachment = SyncAttachment("synthetic-known.png", "image/png", OfflineSyncIdentity.sha256Hex(png), png)
        val ownPayload = SyncPayload(title, "[SYNTH] 甲", ownBody, "GROUP_MESSAGE", role == "A", if (role == "A") attachment else null)
        val sharedPayload = SyncPayload(title, "[SYNTH] 甲", sharedBody, "GROUP_MESSAGE")
        val ownObs = SyncObservation(
            "obs_synth_${role}_only", device, label, OfflineSyncIdentity.KIND_PLATFORM, app, account, thread, ownPlatform,
            OfflineSyncIdentity.platformLogicalKey(app, account, thread, ownPlatform)!!, roomKey, ownTs, receivedOwn, "GROUP_MESSAGE", ownPayload
        )
        val sharedObs = SyncObservation(
            "obs_synth_${role}_shared", device, label, OfflineSyncIdentity.KIND_PLATFORM, app, account, thread, sharedPlatform,
            OfflineSyncIdentity.platformLogicalKey(app, account, thread, sharedPlatform)!!, roomKey, sharedTs, receivedShared, "GROUP_MESSAGE", sharedPayload
        )
        db.beginTransaction()
        try {
            insertObservationIfMissing(ownObs)
            insertObservationIfMissing(sharedObs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Two independent same-text observations with no reliable platform ID. */
    fun seedSyntheticPendingPair() {
        val app = "jp.naver.line.android"
        val account = "acct_synth_personal"
        val thread = "family"
        val title = "[SYNTH] 家人群"
        val roomKey = OfflineSyncIdentity.roomKey(app, account, thread)!!
        insertRoomIfMissing(SyncRoom(roomKey, app, account, thread, title))
        val device = deviceId()
        val payload = SyncPayload(title, "[SYNTH] 乙", "[SYNTH] 同文、同秒、無可靠原訊息 ID", "GROUP_MESSAGE")
        db.beginTransaction()
        try {
            for (i in 1..2) {
                val id = "obs_synth_A_pending_$i"
                val obs = SyncObservation(
                    id, device, "A 手機", OfflineSyncIdentity.KIND_NO_ID, app, account, thread, null,
                    OfflineSyncIdentity.ownLogicalKey(id), roomKey, 1760000300000L,
                    1760000300000L + i * 100L, "GROUP_MESSAGE", payload
                )
                insertObservationIfMissing(obs)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        runCatching { inbox.close() }
    }
}
