package tw.personal.privateinbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineSyncIdentityTest {
    private val app = "jp.naver.line.android"

    @Test fun roomKeySeparatesSameNamedAccounts() {
        val personal = OfflineSyncIdentity.roomKey(app, "acct_personal", "family")!!
        val work = OfflineSyncIdentity.roomKey(app, "acct_work", "family")!!
        assertNotEquals(personal, work)
        assertEquals(personal, OfflineSyncIdentity.roomKey(app, "acct_personal", "family"))
        assertEquals(work, OfflineSyncIdentity.roomKey(app, "acct_work", "family"))
    }

    @Test fun missingAccountOrThreadNeverInventsRoom() {
        assertNull(OfflineSyncIdentity.roomKey(app, null, "family"))
        assertNull(OfflineSyncIdentity.roomKey(app, "", "family"))
        assertNull(OfflineSyncIdentity.roomKey(app, "acct", null))
        assertNull(OfflineSyncIdentity.roomKey("", "acct", "family"))
    }

    @Test fun reliablePlatformKeyRequiresAllFields() {
        val full = OfflineSyncIdentity.platformLogicalKey(app, "acct", "family", "line:0002")!!
        assertEquals(full, OfflineSyncIdentity.platformLogicalKey(app, "acct", "family", "line:0002"))
        assertNotEquals(full, OfflineSyncIdentity.platformLogicalKey(app, "acct2", "family", "line:0002"))
        assertNotEquals(full, OfflineSyncIdentity.platformLogicalKey(app, "acct", "family", "line:0003"))
        assertNull(OfflineSyncIdentity.platformLogicalKey(app, null, "family", "line:0002"))
        assertNull(OfflineSyncIdentity.platformLogicalKey(app, "acct", null, "line:0002"))
        assertNull(OfflineSyncIdentity.platformLogicalKey(app, "acct", "family", null))
        assertNull(OfflineSyncIdentity.platformLogicalKey(app, "acct", "family", " "))
    }

    @Test fun independentNoIdObservationsStaySeparate() {
        val a = OfflineSyncIdentity.ownLogicalKey("obs_synth_A_pending_1")
        val b = OfflineSyncIdentity.ownLogicalKey("obs_synth_A_pending_2")
        assertNotEquals(a, b)
        assertFalse(a.startsWith("p1_"))
        assertEquals(a, OfflineSyncIdentity.effectiveGroupKey(a, emptyMap()))
        assertEquals("g", OfflineSyncIdentity.effectiveGroupKey(a, mapOf(a to "g")))
    }

    @Test fun legacyIdentityIsSourceScoped() {
        val a = OfflineSyncIdentity.legacyV1ObservationId("dev_A", "msg_same")
        val b = OfflineSyncIdentity.legacyV1ObservationId("dev_B", "msg_same")
        assertNotEquals(a, b)
        assertEquals(a, OfflineSyncIdentity.legacyV1ObservationId("dev_A", "msg_same"))
        val fp1 = OfflineSyncIdentity.legacyV6ObservationId("dev_local", "aa")
        val fp2 = OfflineSyncIdentity.legacyV6ObservationId("dev_local", "bb")
        assertNotEquals(fp1, fp2)
        assertFalse(fp1.startsWith("p1_"))
    }

    @Test fun payloadDigestDetectsContentOrAttachmentChange() {
        val base = OfflineSyncIdentity.payloadDigest("[SYNTH] 甲", "body", "GROUP_MESSAGE", "abc", true)
        assertEquals(base, OfflineSyncIdentity.payloadDigest("[SYNTH] 甲", "body", "GROUP_MESSAGE", "abc", true))
        assertNotEquals(base, OfflineSyncIdentity.payloadDigest("[SYNTH] 乙", "body", "GROUP_MESSAGE", "abc", true))
        assertNotEquals(base, OfflineSyncIdentity.payloadDigest("[SYNTH] 甲", "body2", "GROUP_MESSAGE", "abc", true))
        assertNotEquals(base, OfflineSyncIdentity.payloadDigest("[SYNTH] 甲", "body", "GROUP_MESSAGE", "def", true))
        assertNotEquals(base, OfflineSyncIdentity.payloadDigest("[SYNTH] 甲", "body", "GROUP_MESSAGE", "abc", false))
    }

    @Test fun sha256HexIsKnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            OfflineSyncIdentity.sha256Hex("abc".toByteArray()))
    }
}
