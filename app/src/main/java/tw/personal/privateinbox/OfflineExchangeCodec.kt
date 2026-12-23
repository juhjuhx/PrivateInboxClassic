package tw.personal.privateinbox

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tw.personal.privateinbox.dhc.DhcExporter
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Versioned exchange payload inside the existing PICBOX01 container. The
 * PBKDF2/AES-GCM parameters and outer header stay byte-compatible with the
 * existing exporter; only the authenticated inner format is new.
 */
object OfflineExchangeCodec {
    const val INNER_SCHEMA = "PRIVATE_INBOX_EXCHANGE_V1"
    const val INNER_VERSION = 1
    const val MAX_CONTAINER_BYTES = 16 * 1024 * 1024
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024
    private const val MAX_ITEMS = 10_000
    private const val MAX_TEXT_CHARS = 1_000_000
    private const val MAX_ITERATIONS = 2_000_000
    private const val TAG_BYTES = 16

    private fun fail(code: String, cause: Throwable? = null): Nothing = throw SyncFailure(code, code, cause)

    fun encode(bundle: ExchangeBundle, passphrase: CharArray): ByteArray {
        if (passphrase.isEmpty()) fail("EMPTY_PASSPHRASE")
        val inner = JSONObject()
        inner.put("schema_name", INNER_SCHEMA)
        inner.put("schema_version", INNER_VERSION)
        inner.put("export_id", bundle.exportId)
        inner.put("source_device_id", bundle.sourceDeviceId)
        inner.put("export_created_at", bundle.exportCreatedAt)
        val rooms = JSONArray()
        for (room in bundle.rooms) {
            rooms.put(JSONObject().apply {
                put("room_key", room.roomKey)
                put("source_application", room.sourceApplication)
                put("account_id", room.accountId)
                put("thread_id", room.threadId)
                put("title", room.title)
            })
        }
        inner.put("rooms", rooms)
        val observations = JSONArray()
        for (obs in bundle.observations) {
            val o = JSONObject()
            o.put("observation_id", obs.observationId)
            o.put("origin_device_id", obs.originDeviceId)
            o.put("origin_label", obs.originLabel)
            o.put("source_kind", obs.sourceKind)
            o.put("source_application", obs.sourceApplication)
            o.put("account_id", obs.accountId ?: JSONObject.NULL)
            o.put("thread_id", obs.threadId ?: JSONObject.NULL)
            o.put("platform_message_id", obs.platformMessageId ?: JSONObject.NULL)
            o.put("base_logical_key", obs.baseLogicalKey)
            o.put("base_room_key", obs.baseRoomKey ?: JSONObject.NULL)
            o.put("source_timestamp", obs.sourceTimestamp ?: JSONObject.NULL)
            o.put("received_at", obs.receivedAt)
            o.put("message_kind", obs.messageKind)
            o.put("sender", obs.payload.sender)
            o.put("body", obs.payload.body)
            o.put("attachment_expected", obs.payload.attachmentExpected)
            val att = obs.payload.attachment
            if (att != null) {
                o.put("attachment", JSONObject().apply {
                    put("name", att.name)
                    put("mime_type", att.mimeType)
                    put("sha256", att.sha256)
                    put("bytes_base64", Base64.getEncoder().encodeToString(att.bytes ?: ByteArray(0)))
                })
            }
            observations.put(o)
        }
        inner.put("observations", observations)
        val tombstones = JSONArray()
        for (t in bundle.tombstones) {
            tombstones.put(JSONObject().apply {
                put("target_logical_key", t.targetLogicalKey)
                put("scope", t.scope)
                put("deleted_at", t.deletedAt)
            })
        }
        inner.put("tombstones", tombstones)
        return DhcExporter.encryptBundle(inner.toString().toByteArray(Charsets.UTF_8), passphrase)
    }

    fun decode(container: ByteArray, passphrase: CharArray): ExchangeBundle {
        if (container.isEmpty()) fail("WRONG_PASSWORD_OR_TAMPERED")
        if (container.size > MAX_CONTAINER_BYTES) fail("BUNDLE_TOO_LARGE")
        val plaintext = openOuter(container, passphrase)
        val root = try {
            JSONObject(String(plaintext, Charsets.UTF_8))
        } catch (e: Exception) {
            fail("MALFORMED_BUNDLE", e)
        }
        try {
            return parseInner(root)
        } catch (e: SyncFailure) {
            throw e
        } catch (e: JSONException) {
            fail("MALFORMED_BUNDLE", e)
        } catch (e: IllegalArgumentException) {
            fail("MALFORMED_BUNDLE", e)
        }
    }

    private fun openOuter(container: ByteArray, passphrase: CharArray): ByteArray {
        if (passphrase.isEmpty()) fail("EMPTY_PASSPHRASE")
        val magic = DhcExporter.MAGIC.toByteArray(Charsets.US_ASCII)
        if (container.size < magic.size + 4 + TAG_BYTES) fail("WRONG_PASSWORD_OR_TAMPERED")
        for (i in magic.indices) if (container[i] != magic[i]) fail("WRONG_PASSWORD_OR_TAMPERED")
        val p = magic.size
        val headerLen = ((container[p].toInt() and 0xff) shl 24) or
            ((container[p + 1].toInt() and 0xff) shl 16) or
            ((container[p + 2].toInt() and 0xff) shl 8) or
            (container[p + 3].toInt() and 0xff)
        if (headerLen <= 0 || headerLen > MAX_HEADER_BYTES || container.size < p + 4 + headerLen + TAG_BYTES) {
            fail("WRONG_PASSWORD_OR_TAMPERED")
        }
        val headerEnd = p + 4 + headerLen
        val header = try {
            JSONObject(String(container.copyOfRange(p + 4, headerEnd), Charsets.UTF_8))
        } catch (e: Exception) {
            fail("WRONG_PASSWORD_OR_TAMPERED", e)
        }
        val version = header.optInt("schema_version", -1)
        if (version != 1) fail("UNSUPPORTED_VERSION")
        if (header.optString("kdf") != DhcExporter.KDF_ALGORITHM ||
            header.optString("cipher") != DhcExporter.CIPHER_ALGORITHM
        ) fail("UNSUPPORTED_VERSION")
        val iterations = header.optInt("kdf_iterations", -1)
        if (iterations < DhcExporter.MIN_ITERATIONS || iterations > MAX_ITERATIONS) fail("UNSUPPORTED_VERSION")
        val salt = try {
            Base64.getDecoder().decode(header.getString("kdf_salt"))
        } catch (e: Exception) {
            fail("MALFORMED_BUNDLE", e)
        }
        val nonce = try {
            Base64.getDecoder().decode(header.getString("nonce"))
        } catch (e: Exception) {
            fail("MALFORMED_BUNDLE", e)
        }
        if (salt.size != 16 || nonce.size != 12) fail("MALFORMED_BUNDLE")
        val cipherLength = container.size - headerEnd
        if (header.optLong("body_length", -1L) != (cipherLength - TAG_BYTES).toLong()) {
            fail("WRONG_PASSWORD_OR_TAMPERED")
        }
        val key = DhcExporter.deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(container.copyOfRange(0, headerEnd))
            return cipher.doFinal(container.copyOfRange(headerEnd, container.size))
        } catch (e: Exception) {
            fail("WRONG_PASSWORD_OR_TAMPERED", e)
        } finally {
            key.fill(0)
        }
    }

    private fun requiredText(o: JSONObject, key: String, max: Int = MAX_TEXT_CHARS): String {
        val value = o.getString(key)
        if (value.length > max) fail("MALFORMED_BUNDLE")
        return value
    }

    private fun nonBlank(o: JSONObject, key: String, max: Int = 4096): String {
        val value = requiredText(o, key, max)
        if (value.isBlank()) fail("MALFORMED_BUNDLE")
        return value
    }

    private fun optionalText(o: JSONObject, key: String, max: Int = MAX_TEXT_CHARS): String? =
        if (!o.has(key) || o.isNull(key)) null else requiredText(o, key, max)

    private fun optionalLong(o: JSONObject, key: String): Long? =
        if (!o.has(key) || o.isNull(key)) null else o.getLong(key)

    private fun parseInner(root: JSONObject): ExchangeBundle {
        val schema = root.optString("schema_name", "")
        if (schema != INNER_SCHEMA || root.optInt("schema_version", -1) != INNER_VERSION) {
            fail("UNSUPPORTED_VERSION")
        }
        val exportId = nonBlank(root, "export_id", 256)
        val sourceDeviceId = nonBlank(root, "source_device_id", 256)
        val createdAt = root.getLong("export_created_at")
        if (createdAt < 0) fail("MALFORMED_BUNDLE")

        val roomArray = root.getJSONArray("rooms")
        if (roomArray.length() > MAX_ITEMS) fail("MALFORMED_BUNDLE")
        val rooms = LinkedHashMap<String, SyncRoom>()
        for (i in 0 until roomArray.length()) {
            val o = roomArray.getJSONObject(i)
            val app = nonBlank(o, "source_application", 512)
            val account = nonBlank(o, "account_id", 1024)
            val thread = nonBlank(o, "thread_id", 1024)
            val title = requiredText(o, "title", 4096)
            val key = nonBlank(o, "room_key", 256)
            if (key != OfflineSyncIdentity.roomKey(app, account, thread)) fail("MALFORMED_BUNDLE")
            if (rooms.containsKey(key)) fail("MALFORMED_BUNDLE")
            rooms[key] = SyncRoom(key, app, account, thread, title)
        }

        val obsArray = root.getJSONArray("observations")
        if (obsArray.length() > MAX_ITEMS) fail("MALFORMED_BUNDLE")
        val observations = ArrayList<SyncObservation>(obsArray.length())
        val seenIds = HashSet<String>()
        var totalAttachmentBytes = 0
        for (i in 0 until obsArray.length()) {
            val o = obsArray.getJSONObject(i)
            val obsId = nonBlank(o, "observation_id", 512)
            if (!seenIds.add(obsId)) fail("MALFORMED_BUNDLE")
            val originId = nonBlank(o, "origin_device_id", 256)
            val originLabel = requiredText(o, "origin_label", 128)
            val kind = nonBlank(o, "source_kind", 64)
            if (kind !in setOf(
                    OfflineSyncIdentity.KIND_PLATFORM, OfflineSyncIdentity.KIND_NO_ID,
                    OfflineSyncIdentity.KIND_LEGACY_V1, OfflineSyncIdentity.KIND_LEGACY_V6
                )
            ) fail("MALFORMED_BUNDLE")
            val app = nonBlank(o, "source_application", 512)
            val account = optionalText(o, "account_id", 1024)
            val thread = optionalText(o, "thread_id", 1024)
            val platformId = optionalText(o, "platform_message_id", 1024)
            val baseLogical = nonBlank(o, "base_logical_key", 512)
            val baseRoom = optionalText(o, "base_room_key", 256)
            val expectedLogical = if (kind == OfflineSyncIdentity.KIND_PLATFORM) {
                OfflineSyncIdentity.platformLogicalKey(app, account, thread, platformId)
                    ?: fail("MALFORMED_BUNDLE")
            } else OfflineSyncIdentity.ownLogicalKey(obsId)
            if (baseLogical != expectedLogical) fail("MALFORMED_BUNDLE")
            if (baseRoom != null) {
                if (baseRoom != OfflineSyncIdentity.roomKey(app, account, thread)) fail("MALFORMED_BUNDLE")
                if (!rooms.containsKey(baseRoom)) fail("MALFORMED_BUNDLE")
            }
            if (kind == OfflineSyncIdentity.KIND_PLATFORM && baseRoom == null) fail("MALFORMED_BUNDLE")
            val sourceTs = optionalLong(o, "source_timestamp")
            if (sourceTs != null && sourceTs < 0) fail("MALFORMED_BUNDLE")
            val receivedAt = o.getLong("received_at")
            if (receivedAt < 0) fail("MALFORMED_BUNDLE")
            val messageKind = nonBlank(o, "message_kind", 64)
            val sender = requiredText(o, "sender")
            val body = requiredText(o, "body")
            val expected = o.optBoolean("attachment_expected", false)
            var attachment: SyncAttachment? = null
            if (o.has("attachment") && !o.isNull("attachment")) {
                val a = o.getJSONObject("attachment")
                val name = nonBlank(a, "name", 512)
                val mime = nonBlank(a, "mime_type", 256)
                val sha = nonBlank(a, "sha256", 128)
                if (sha.length != 64 || !sha.all { it in "0123456789abcdef" }) fail("MALFORMED_BUNDLE")
                val encoded = a.getString("bytes_base64")
                if (encoded.length > (MAX_ATTACHMENT_BYTES * 4 / 3 + 16)) fail("BUNDLE_TOO_LARGE")
                val raw = try {
                    Base64.getDecoder().decode(encoded)
                } catch (e: IllegalArgumentException) {
                    null
                }
                totalAttachmentBytes += raw?.size ?: 0
                if (totalAttachmentBytes > MAX_CONTAINER_BYTES) fail("BUNDLE_TOO_LARGE")
                val verifiedBytes = raw?.takeIf { OfflineSyncIdentity.sha256Hex(it) == sha }
                attachment = SyncAttachment(name, mime, sha, verifiedBytes)
            }
            val payload = SyncPayload(
                title = rooms[baseRoom]?.title ?: "",
                sender = sender,
                body = body,
                messageKind = messageKind,
                attachmentExpected = expected || attachment != null,
                attachment = attachment
            )
            observations.add(
                SyncObservation(
                    obsId, originId, originLabel, kind, app, account, thread, platformId,
                    baseLogical, baseRoom, sourceTs, receivedAt, messageKind, payload,
                    payload.contentDigest
                )
            )
        }

        val tombArray = root.getJSONArray("tombstones")
        if (tombArray.length() > MAX_ITEMS) fail("MALFORMED_BUNDLE")
        val tombstones = ArrayList<SyncTombstone>()
        val seenTargets = HashSet<String>()
        for (i in 0 until tombArray.length()) {
            val t = tombArray.getJSONObject(i)
            val target = nonBlank(t, "target_logical_key", 512)
            val scope = nonBlank(t, "scope", 16)
            if (scope != "LOCAL" && scope != "BOTH") fail("MALFORMED_BUNDLE")
            val deletedAt = t.getLong("deleted_at")
            if (deletedAt < 0 || !seenTargets.add(target)) fail("MALFORMED_BUNDLE")
            tombstones.add(SyncTombstone(target, scope, deletedAt))
        }
        return ExchangeBundle(exportId, sourceDeviceId, createdAt, rooms.values.toList(), observations, tombstones)
    }
}
