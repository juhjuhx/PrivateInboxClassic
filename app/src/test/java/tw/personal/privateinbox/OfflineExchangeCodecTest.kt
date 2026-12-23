package tw.personal.privateinbox

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tw.personal.privateinbox.dhc.DhcExporter
import java.util.Base64

class OfflineExchangeCodecTest {
    private val app = "jp.naver.line.android"
    private val account = "acct_synth_personal"
    private val thread = "family"
    private val roomKey = OfflineSyncIdentity.roomKey(app, account, thread)!!
    private val room = SyncRoom(roomKey, app, account, thread, "[SYNTH] 家人群")

    private fun observation(id: String, origin: String, platform: String?, body: String, received: Long, attachment: SyncAttachment? = null): SyncObservation {
        val p = SyncPayload("[SYNTH] 家人群", "[SYNTH] 甲", body, "GROUP_MESSAGE", attachment != null, attachment)
        val baseLogical = if (platform != null) OfflineSyncIdentity.platformLogicalKey(app, account, thread, platform)!!
        else OfflineSyncIdentity.ownLogicalKey(id)
        return SyncObservation(
            id, origin, origin.takeLast(1), if (platform != null) OfflineSyncIdentity.KIND_PLATFORM else OfflineSyncIdentity.KIND_NO_ID,
            app, account, thread, platform, baseLogical, roomKey, received - 100, received, "GROUP_MESSAGE", p
        )
    }

    private fun sample(): ExchangeBundle {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1, 2, 3, 4)
        val attachment = SyncAttachment("synthetic.png", "image/png", OfflineSyncIdentity.sha256Hex(png), png)
        return ExchangeBundle(
            "exp_test", "dev_synth_A", 1760000010000L, listOf(room),
            listOf(
                observation("obs_a_only", "dev_synth_A", "line:personal:family:0001", "[SYNTH] A 獨有", 1760000009000L, attachment),
                observation("obs_a_shared", "dev_synth_A", "line:personal:family:0002", "[SYNTH] 共同", 1760000009300L),
                observation("obs_a_no_id", "dev_synth_A", null, "[SYNTH] 無可靠 ID", 1760000009400L)
            ),
            listOf(SyncTombstone("p1_old", "BOTH", 1760000011000L))
        )
    }

    @Test fun roundTripPreservesIdentityContentAndAttachmentBytes() {
        val pass = "SYNTHETIC-ONLY-codec-test".toCharArray()
        val bundle = sample()
        val encrypted = OfflineExchangeCodec.encode(bundle, pass)
        val decoded = OfflineExchangeCodec.decode(encrypted, pass)
        assertEquals(bundle.exportId, decoded.exportId)
        assertEquals(bundle.sourceDeviceId, decoded.sourceDeviceId)
        assertEquals(bundle.exportCreatedAt, decoded.exportCreatedAt)
        assertEquals(bundle.rooms, decoded.rooms)
        assertEquals(3, decoded.observations.size)
        val only = decoded.observations.first { it.observationId == "obs_a_only" }
        assertTrue(only.payload.attachment!!.verified)
        assertArrayEquals(bundle.observations[0].payload.attachment!!.bytes, only.payload.attachment!!.bytes)
        assertEquals(bundle.observations[0].contentDigest, only.contentDigest)
        val noId = decoded.observations.first { it.observationId == "obs_a_no_id" }
        assertEquals(OfflineSyncIdentity.KIND_NO_ID, noId.sourceKind)
        assertNull(noId.platformMessageId)
        assertEquals(1, decoded.tombstones.size)
        assertEquals("BOTH", decoded.tombstones[0].scope)
    }

    @Test fun wrongPassphraseIsRejectedBeforeAnyPayloadIsReturned() {
        val encrypted = OfflineExchangeCodec.encode(sample(), "SYNTHETIC-ONLY-correct".toCharArray())
        try {
            OfflineExchangeCodec.decode(encrypted, "SYNTHETIC-ONLY-wrong".toCharArray())
            fail("wrong passphrase must fail")
        } catch (e: SyncFailure) {
            assertEquals("WRONG_PASSWORD_OR_TAMPERED", e.code)
        }
    }

    @Test fun truncatedAndTamperedContainersAreRejected() {
        val encrypted = OfflineExchangeCodec.encode(sample(), "SYNTHETIC-ONLY-correct".toCharArray())
        for (bad in listOf(encrypted.copyOf(encrypted.size - 1), encrypted.copyOf(encrypted.size - 20))) {
            try {
                OfflineExchangeCodec.decode(bad, "SYNTHETIC-ONLY-correct".toCharArray())
                fail("truncated container must fail")
            } catch (e: SyncFailure) {
                assertEquals("WRONG_PASSWORD_OR_TAMPERED", e.code)
            }
        }
        val tampered = encrypted.copyOf()
        tampered[tampered.size - 20] = (tampered[tampered.size - 20].toInt() xor 1).toByte()
        try {
            OfflineExchangeCodec.decode(tampered, "SYNTHETIC-ONLY-correct".toCharArray())
            fail("tampered ciphertext must fail")
        } catch (e: SyncFailure) {
            assertEquals("WRONG_PASSWORD_OR_TAMPERED", e.code)
        }
    }

    @Test fun unsupportedOuterVersionIsExplicit() {
        val header = JSONObject().apply {
            put("schema_version", 2)
            put("kdf", DhcExporter.KDF_ALGORITHM)
            put("kdf_iterations", 50000)
            put("kdf_salt", Base64.getEncoder().encodeToString(ByteArray(16)))
            put("nonce", Base64.getEncoder().encodeToString(ByteArray(12)))
            put("cipher", DhcExporter.CIPHER_ALGORITHM)
            put("body_length", 0)
        }.toString().toByteArray()
        val magic = DhcExporter.MAGIC.toByteArray()
        val len = byteArrayOf((header.size shr 24).toByte(), (header.size shr 16).toByte(), (header.size shr 8).toByte(), header.size.toByte())
        val container = magic + len + header + ByteArray(16)
        try {
            OfflineExchangeCodec.decode(container, "SYNTHETIC-ONLY-correct".toCharArray())
            fail("future outer version must be explicit")
        } catch (e: SyncFailure) {
            assertEquals("UNSUPPORTED_VERSION", e.code)
        }
    }

    @Test fun unsupportedInnerVersionIsExplicitAfterDecryption() {
        val inner = JSONObject().apply {
            put("schema_name", "PRIVATE_INBOX_EXCHANGE_V99")
            put("schema_version", 99)
        }.toString().toByteArray()
        val encrypted = DhcExporter.encryptBundle(inner, "SYNTHETIC-ONLY-correct".toCharArray(), 50_000)
        try {
            OfflineExchangeCodec.decode(encrypted, "SYNTHETIC-ONLY-correct".toCharArray())
            fail("future inner version must be explicit")
        } catch (e: SyncFailure) {
            assertEquals("UNSUPPORTED_VERSION", e.code)
        }
    }

    @Test fun attachmentWithWrongBytesIsCountedUnreadableNotVerified() {
        val png = byteArrayOf(1, 2, 3)
        val claimed = SyncAttachment("synthetic.png", "image/png", OfflineSyncIdentity.sha256Hex(png), png)
        val bundle = ExchangeBundle("exp_bad_att", "dev_A", 1L, listOf(room),
            listOf(observation("obs_bad_att", "dev_A", "line:0001", "[SYNTH] bad attachment", 1000L, claimed)), emptyList())
        val encrypted = OfflineExchangeCodec.encode(bundle, "SYNTHETIC-ONLY-correct".toCharArray())
        // Flip a Base64 byte in the JSON only by rebuilding the inner bundle with different bytes but old SHA.
        val badClaim = SyncAttachment("synthetic.png", "image/png", OfflineSyncIdentity.sha256Hex(byteArrayOf(9, 9, 9)), byteArrayOf(1, 2, 3))
        val forged = bundle.copy(observations = listOf(observation("obs_bad_att", "dev_A", "line:0001", "[SYNTH] bad attachment", 1000L, badClaim)))
        val decoded = OfflineExchangeCodec.decode(OfflineExchangeCodec.encode(forged, "SYNTHETIC-ONLY-correct".toCharArray()), "SYNTHETIC-ONLY-correct".toCharArray())
        val att = decoded.observations.single().payload.attachment!!
        assertFalse(att.verified)
        assertNull(att.bytes)
        assertTrue(encrypted.isNotEmpty())
    }
}
