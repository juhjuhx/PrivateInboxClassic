package tw.personal.privateinbox

import java.security.MessageDigest
import java.util.Base64

/**
 * Pure identity rules for the offline exchange. None of these values is a key
 * or an authentication token: they are deterministic, public fingerprints over
 * immutable source identity fields.
 */
object OfflineSyncIdentity {
    const val ROOM_DOMAIN = "pic-room-v1"
    const val MESSAGE_DOMAIN = "pic-msg-v1"
    const val LEGACY_V1_DOMAIN = "pic-legacy-v1-obs-v1"
    const val LEGACY_V6_DOMAIN = "pic-legacy-v6-obs-v1"
    const val LOCAL_CAPTURE_DOMAIN = "pic-local-capture-v1"

    const val KIND_PLATFORM = "PLATFORM_MESSAGE_ID"
    const val KIND_NO_ID = "NO_RELIABLE_ID"
    const val KIND_LEGACY_V1 = "LEGACY_V1"
    const val KIND_LEGACY_V6 = "LEGACY_V6"

    fun digestId(domain: String, vararg parts: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(domain.toByteArray(Charsets.UTF_8))
        md.update(0)
        for (part in parts) {
            md.update(part.toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(md.digest().copyOf(18))
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun roomKey(app: String, accountId: String?, threadId: String?): String? {
        if (app.isBlank() || accountId.isNullOrBlank() || threadId.isNullOrBlank()) return null
        return "r1_" + digestId(ROOM_DOMAIN, app, accountId, threadId)
    }

    fun platformLogicalKey(
        app: String,
        accountId: String?,
        threadId: String?,
        platformMessageId: String?
    ): String? {
        if (app.isBlank() || accountId.isNullOrBlank() || threadId.isNullOrBlank() ||
            platformMessageId.isNullOrBlank()
        ) return null
        return "p1_" + digestId(MESSAGE_DOMAIN, app, accountId, threadId, platformMessageId)
    }

    fun ownLogicalKey(observationId: String): String = "o1_$observationId"

    fun legacyV1ObservationId(sourceDeviceId: String, legacyMessageId: String): String =
        "legacy_v1_" + digestId(LEGACY_V1_DOMAIN, sourceDeviceId, legacyMessageId)

    fun legacyV6ObservationId(localDeviceId: String, fingerprintHex: String): String =
        "legacy_v6_" + digestId(LEGACY_V6_DOMAIN, localDeviceId, fingerprintHex)

    fun localCaptureObservationId(localDeviceId: String, rowId: Long, fingerprintHex: String): String =
        "obs_local_" + digestId(LOCAL_CAPTURE_DOMAIN, localDeviceId, rowId.toString(), fingerprintHex)

    fun payloadDigest(
        sender: String,
        body: String,
        messageKind: String,
        attachmentSha256: String?,
        attachmentExpected: Boolean
    ): String = sha256Hex(
        listOf(sender, body, messageKind, attachmentSha256 ?: "", attachmentExpected.toString())
            .joinToString("\u0000").toByteArray(Charsets.UTF_8)
    )

    /** Manual links are local-only and must never coalesce a reliable-ID group. */
    fun effectiveGroupKey(logicalKey: String, manualMembers: Map<String, String>): String =
        manualMembers[logicalKey] ?: logicalKey
}
