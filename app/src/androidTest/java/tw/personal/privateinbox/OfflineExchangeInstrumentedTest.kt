package tw.personal.privateinbox

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Device-side checks against the real SQLite database and Android Keystore of the isolated devtest package. */
@RunWith(AndroidJUnit4::class)
class OfflineExchangeInstrumentedTest {
    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val passA = "SYNTHETIC-ONLY-A-passphrase-v1".toCharArray()
    private val passB = "SYNTHETIC-ONLY-B-passphrase-v1".toCharArray()

    @Before
    fun onlyIsolatedDevtestPackage() {
        assertTrue("only the isolated devtest package may run destructive fixture setup", ctx.packageName.endsWith(".devtest"))
        assertTrue(DestructiveOperationGuard.mayDestroyData(ctx.packageName))
        clearSyntheticStore()
    }

    private fun clearSyntheticStore() {
        TestDataIsolation.clearDatabase(ctx)
        ctx.getSharedPreferences(OfflineSyncStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun withStore(block: (OfflineSyncStore) -> Unit) {
        val store = OfflineSyncStore(ctx)
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    private fun assertFailure(code: String, block: () -> Unit) {
        val error = assertThrows(SyncFailure::class.java) { block() }
        assertEquals(code, error.code)
    }

    @Test
    fun coreJourneyBothDirectionsIsIdempotentAndVerifiesAttachmentBytes() {
        var bundleA: ExchangeBundle? = null
        var bytesA: ByteArray? = null
        withStore { a ->
            a.seedSynthetic("A")
            val before = a.snapshot()
            assertEquals(1, before.knownRooms)
            assertEquals(2, before.liveLogicalMessages)
            assertEquals(2, before.liveObservations)
            val (bundle, bytes) = a.exportEncrypted(passA, 1760000010000L)
            bundleA = bundle
            bytesA = bytes
            val status = a.readStatus()
            assertEquals(1760000010000L, status.lastExportAt)
            assertEquals(2, status.lastExportObservations)
            assertEquals(1, status.lastExportAttachments)
            assertNull(status.lastImportAt)
        }
        clearSyntheticStore()
        var bytesB: ByteArray? = null
        withStore { b ->
            b.seedSynthetic("B")
            val exportedB = b.exportEncrypted(passB, 1760000020000L)
            bytesB = exportedB.second
            val incoming = OfflineExchangeCodec.decode(bytesA!!, passA)
            val preview = b.preview(incoming)
            assertEquals(1, preview.newLogicalMessages)
            assertEquals(2, preview.newObservations)
            assertEquals(1, preview.existingLogicalMessages)
            assertEquals(0, preview.pendingManual)
            assertEquals(1, preview.attachmentsTotal)
            assertEquals(1, preview.attachmentsCarriedVerified)
            assertEquals(0, preview.attachmentsNotCarried)
            assertEquals(0, preview.attachmentsUnreadable)
            assertEquals(2, b.snapshot().liveObservations)

            val outcome = b.commit(incoming, preview.pendingManual)
            assertEquals(1, outcome.newLogicalMessages)
            assertEquals(2, outcome.newObservations)
            assertEquals(1, outcome.attachmentsCarriedVerified)
            val after = b.snapshot()
            assertEquals(1, after.knownRooms)
            assertEquals(3, after.liveLogicalMessages)
            assertEquals(4, after.liveObservations)
            assertEquals(0, after.unresolvedEntries)
            val messages = after.roomViews.single().messages
            assertEquals(
                listOf("[SYNTH] A 手機才收到的獨有訊息", "[SYNTH] 兩端都收到的共同訊息", "[SYNTH] B 手機才收到的獨有訊息"),
                messages.map { it.canonical.payload.body }
            )
            assertEquals(listOf("A 手機"), messages[0].observations.map { it.originLabel })
            assertEquals(setOf("A 手機", "B 手機"), messages[1].observations.map { it.originLabel }.toSet())
            assertEquals(2, messages[1].observations.size)
            assertEquals(listOf("B 手機"), messages[2].observations.map { it.originLabel })
            val attachment = messages[0].canonical.payload.attachment
            assertNotNull(attachment)
            assertTrue(attachment!!.verified)
            assertTrue(attachment.bytes!!.size > 8)
            assertEquals(0x89.toByte(), attachment.bytes!![0])
            assertEquals(0x50.toByte(), attachment.bytes!![1])
            assertTrue(messages[1].canonical.payload.attachment == null)
            val status = b.readStatus()
            assertEquals(1760000020000L, status.lastExportAt)
            assertEquals(2, status.lastImportNewObservations)
            assertEquals(1, status.lastImportNewMessages)
            assertEquals(1, status.lastImportExistingMessages)
            assertEquals(1, status.lastImportAttachmentsVerified)
            assertNotNull(status.lastImportAt)

            val repeat = b.commit(OfflineExchangeCodec.decode(bytesA!!, passA))
            assertEquals(0, repeat.newObservations)
            assertEquals(0, repeat.newLogicalMessages)
            assertEquals(2, repeat.existingObservations)
            val unchanged = b.snapshot()
            assertEquals(3, unchanged.liveLogicalMessages)
            assertEquals(4, unchanged.liveObservations)
        }
        clearSyntheticStore()
        withStore { a ->
            a.seedSynthetic("A")
            val incoming = OfflineExchangeCodec.decode(bytesB!!, passB)
            val preview = a.preview(incoming)
            assertEquals(1, preview.newLogicalMessages)
            assertEquals(2, preview.newObservations)
            assertEquals(0, preview.attachmentsTotal)
            val outcome = a.commit(incoming, preview.pendingManual)
            assertEquals(2, outcome.newObservations)
            val both = a.snapshot()
            assertEquals(3, both.liveLogicalMessages)
            assertEquals(4, both.liveObservations)
            assertEquals(
                listOf("[SYNTH] A 手機才收到的獨有訊息", "[SYNTH] 兩端都收到的共同訊息", "[SYNTH] B 手機才收到的獨有訊息"),
                both.roomViews.single().messages.map { it.canonical.payload.body }
            )
            val repeat = a.commit(incoming)
            assertEquals(0, repeat.newObservations)
            assertEquals(0, repeat.newLogicalMessages)
            assertEquals(2, repeat.existingObservations)
            val final = a.snapshot()
            assertEquals(3, final.liveLogicalMessages)
            assertEquals(4, final.liveObservations)
            assertEquals(1, final.roomViews.size)
        }
    }

    @Test
    fun sameNameDifferentAccountsStaySeparateAndCannotBeManuallyLinked() {
        val app = "jp.naver.line.android"
        val personal = room(app, "acct_synth_personal", "family", "[SYNTH] 家人群")
        val work = room(app, "acct_synth_work", "family", "[SYNTH] 家人群")
        val bundle = ExchangeBundle(
            "exp_same_name_test", "dev_remote_synthetic", 1760000100000L,
            listOf(personal, work),
            listOf(
                noIdObs("obs_same_name_personal", app, "acct_synth_personal", "family", "[SYNTH] 私人帳號的訊息", personal.roomKey, 1760000101000L),
                noIdObs("obs_same_name_work", app, "acct_synth_work", "family", "[SYNTH] 工作帳號的訊息", work.roomKey, 1760000102000L)
            ),
            emptyList()
        )
        val wire = OfflineExchangeCodec.encode(bundle, passA)
        withStore { store ->
            val decoded = OfflineExchangeCodec.decode(wire, passA)
            val preview = store.preview(decoded)
            assertEquals(2, preview.newLogicalMessages)
            assertEquals(2, preview.newObservations)
            assertEquals(2, preview.pendingManual)
            store.commit(decoded, preview.pendingManual)
            val snap = store.snapshot()
            assertEquals(2, snap.knownRooms)
            assertEquals(2, snap.liveLogicalMessages)
            assertEquals(2, snap.liveObservations)
            assertEquals(0, snap.unresolvedEntries)
            val views = snap.roomViews.associateBy { it.room.accountId }
            assertEquals("[SYNTH] 私人帳號的訊息", views.getValue("acct_synth_personal").messages.single().canonical.payload.body)
            assertEquals("[SYNTH] 工作帳號的訊息", views.getValue("acct_synth_work").messages.single().canonical.payload.body)
            assertTrue(personal.roomKey != work.roomKey)
            assertEquals(personal.roomKey, views.getValue("acct_synth_personal").room.roomKey)
            assertEquals(work.roomKey, views.getValue("acct_synth_work").room.roomKey)
            val p = views.getValue("acct_synth_personal").messages.single()
            val w = views.getValue("acct_synth_work").messages.single()
            assertFailure("CROSS_ACCOUNT_LINK_REFUSED") { store.linkGroups(p.groupKey, w.groupKey) }
            assertEquals(2, store.snapshot().liveLogicalMessages)
            assertEquals(0, store.snapshot().manualLinkedGroups)
            store.renameRoom(personal.roomKey, "[SYNTH] 只改私人帳號的顯示名稱")
            val renamed = store.snapshot()
            assertEquals(2, renamed.liveLogicalMessages)
            assertEquals(2, renamed.liveObservations)
            assertEquals("[SYNTH] 只改私人帳號的顯示名稱", renamed.roomViews.first { it.room.accountId == "acct_synth_personal" }.room.title)
            assertEquals("[SYNTH] 家人群", renamed.roomViews.first { it.room.accountId == "acct_synth_work" }.room.title)
        }
    }

    @Test
    fun manualPairingIsLocalOnlyRevocableAndNeverExportsTheLink() {
        var exported: ByteArray? = null
        withStore { store ->
            store.seedSyntheticPendingPair()
            val before = store.snapshot()
            assertEquals(1, before.knownRooms)
            assertEquals(2, before.liveLogicalMessages)
            assertEquals(2, before.liveObservations)
            val groups = before.roomViews.single().messages
            assertEquals(2, groups.size)
            assertTrue(groups.none { it.reliableIdentity })
            assertEquals(groups[0].canonical.payload.body, groups[1].canonical.payload.body)
            store.linkGroups(groups[0].groupKey, groups[1].groupKey)
            val linked = store.snapshot()
            assertEquals(2, linked.liveObservations)
            assertEquals(1, linked.liveLogicalMessages)
            assertEquals(1, linked.manualLinkedGroups)
            assertTrue(linked.roomViews.single().messages.single().manualLinked)
            exported = store.exportEncrypted(passA).second
            store.unlinkGroup(linked.roomViews.single().messages.single().groupKey)
            val unlinked = store.snapshot()
            assertEquals(2, unlinked.liveLogicalMessages)
            assertEquals(2, unlinked.liveObservations)
            assertEquals(0, unlinked.manualLinkedGroups)
        }
        clearSyntheticStore()
        withStore { other ->
            val incoming = OfflineExchangeCodec.decode(exported!!, passA)
            val preview = other.preview(incoming)
            assertEquals(2, preview.newLogicalMessages)
            assertEquals(2, preview.pendingManual)
            other.commit(incoming, preview.pendingManual)
            val snap = other.snapshot()
            assertEquals(2, snap.liveLogicalMessages)
            assertEquals(2, snap.liveObservations)
            assertEquals(0, snap.manualLinkedGroups)
            assertTrue(snap.roomViews.single().messages.none { it.manualLinked })
        }
    }

    @Test
    fun wrongPasswordAndTamperedOrTruncatedBundlesDoNotMutateState() {
        var bytes: ByteArray? = null
        withStore { a ->
            a.seedSynthetic("A")
            bytes = a.exportEncrypted(passA).second
        }
        withStore { b ->
            b.seedSynthetic("B")
            val before = b.snapshot()
            assertFailure("WRONG_PASSWORD_OR_TAMPERED") { OfflineExchangeCodec.decode(bytes!!, "SYNTHETIC-ONLY-WRONG-passphrase-v1".toCharArray()) }
            val flipped = bytes!!.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
            assertFailure("WRONG_PASSWORD_OR_TAMPERED") { OfflineExchangeCodec.decode(flipped, passA) }
            assertFailure("WRONG_PASSWORD_OR_TAMPERED") { OfflineExchangeCodec.decode(bytes!!.copyOf(bytes!!.size - 5), passA) }
            assertFailure("WRONG_PASSWORD_OR_TAMPERED") { OfflineExchangeCodec.decode(ByteArray(0), passA) }
            val after = b.snapshot()
            assertEquals(before.liveLogicalMessages, after.liveLogicalMessages)
            assertEquals(before.liveObservations, after.liveObservations)
            assertNull(b.readStatus().lastImportAt)
        }
    }

    @Test
    fun interruptedTransactionRollsBackWholeBundleAndRetrySucceeds() {
        var bytesA: ByteArray? = null
        withStore { a ->
            a.seedSynthetic("A")
            bytesA = a.exportEncrypted(passA).second
        }
        clearSyntheticStore()
        withStore { b ->
            b.seedSynthetic("B")
            val before = b.snapshot()
            val raw = InboxDatabase(ctx)
            raw.writableDatabase.execSQL(
                "CREATE TRIGGER synthetic_interrupt BEFORE INSERT ON sync_observations " +
                    "WHEN NEW.observation_id='obs_synth_A_shared' BEGIN SELECT RAISE(ABORT,'synthetic interruption'); END"
            )
            raw.close()
            val incoming = OfflineExchangeCodec.decode(bytesA!!, passA)
            assertFailure("INTERRUPTED_ROLLBACK") { b.commit(incoming) }
            val after = b.snapshot()
            assertEquals(before.liveLogicalMessages, after.liveLogicalMessages)
            assertEquals(before.liveObservations, after.liveObservations)
            assertEquals(listOf("[SYNTH] 兩端都收到的共同訊息", "[SYNTH] B 手機才收到的獨有訊息"), after.roomViews.single().messages.map { it.canonical.payload.body })
            assertNull(b.readStatus().lastImportAt)
            val cleanup = InboxDatabase(ctx)
            cleanup.writableDatabase.execSQL("DROP TRIGGER synthetic_interrupt")
            cleanup.close()
            val retry = b.commit(incoming)
            assertEquals(2, retry.newObservations)
            assertEquals(1, retry.newLogicalMessages)
            assertEquals(3, b.snapshot().liveLogicalMessages)
            assertEquals(4, b.snapshot().liveObservations)
        }
    }

    @Test
    fun fullStorageSignalRollsBackWholeBundleAndRetrySucceeds() {
        var bytesA: ByteArray? = null
        withStore { a ->
            a.seedSynthetic("A")
            bytesA = a.exportEncrypted(passA).second
        }
        clearSyntheticStore()
        withStore { b ->
            b.seedSynthetic("B")
            val raw = InboxDatabase(ctx)
            raw.writableDatabase.execSQL(
                "CREATE TRIGGER synthetic_disk_full BEFORE INSERT ON sync_observations " +
                    "WHEN NEW.observation_id='obs_synth_A_shared' BEGIN SELECT RAISE(ABORT,'database or disk is full'); END"
            )
            raw.close()
            val incoming = OfflineExchangeCodec.decode(bytesA!!, passA)
            assertFailure("INSUFFICIENT_CAPACITY") { b.commit(incoming) }
            assertEquals(2, b.snapshot().liveObservations)
            assertEquals(2, b.snapshot().liveLogicalMessages)
            assertNull(b.readStatus().lastImportAt)
            val cleanup = InboxDatabase(ctx)
            cleanup.writableDatabase.execSQL("DROP TRIGGER synthetic_disk_full")
            cleanup.close()
            val retry = b.commit(incoming)
            assertEquals(2, retry.newObservations)
            assertEquals(3, b.snapshot().liveLogicalMessages)
            assertEquals(4, b.snapshot().liveObservations)
        }
    }

    @Test
    fun localDeleteBlocksOldBundleReplayAndBothEndTombstonePropagates() {
        var bytesA0: ByteArray? = null
        withStore { a ->
            a.seedSynthetic("A")
            bytesA0 = a.exportEncrypted(passA).second
        }
        clearSyntheticStore()
        var bytesB0: ByteArray? = null
        var bothBundle: ExchangeBundle? = null
        withStore { b ->
            b.seedSynthetic("B")
            bytesB0 = b.exportEncrypted(passB).second
            b.commit(OfflineExchangeCodec.decode(bytesA0!!, passA))
            assertEquals(3, b.snapshot().liveLogicalMessages)
            assertEquals(4, b.snapshot().liveObservations)
            val shared = b.snapshot().roomViews.single().messages.first { it.canonical.payload.body == "[SYNTH] 兩端都收到的共同訊息" }
            b.deleteGroupLocally(shared.groupKey)
            val local = b.snapshot()
            assertEquals(1, local.knownRooms)
            assertEquals(2, local.liveLogicalMessages)
            assertEquals(2, local.liveObservations)
            assertEquals(2, local.roomViews.single().messages.size)
            assertTrue(local.roomViews.single().messages.none { it.canonical.payload.body == "[SYNTH] 兩端都收到的共同訊息" })
            val raw = InboxDatabase(ctx)
            raw.writableDatabase.rawQuery("SELECT scope FROM sync_tombstones", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("LOCAL", c.getString(0))
                assertEquals(1, c.count)
            }
            raw.close()
            val afterLocalExport = b.exportEncrypted(passB).first
            assertTrue(afterLocalExport.tombstones.isEmpty())
            val replayB = b.commit(OfflineExchangeCodec.decode(bytesB0!!, passB))
            assertEquals(0, replayB.newObservations)
            assertEquals(0, replayB.newLogicalMessages)
            assertEquals(1, replayB.skippedTombstoned)
            val replayA = b.commit(OfflineExchangeCodec.decode(bytesA0!!, passA))
            assertEquals(0, replayA.newObservations)
            assertEquals(1, replayA.skippedTombstoned)
            assertEquals(2, b.snapshot().liveLogicalMessages)
            assertEquals(2, b.snapshot().liveObservations)

            val target = shared.baseLogicalKeys.single()
            val tombstoneOnly = ExchangeBundle("exp_tombstone_only", "dev_other_synthetic", 1760000200000L, emptyList(), emptyList(), listOf(SyncTombstone(target, "BOTH", 1760000200000L)))
            bothBundle = OfflineExchangeCodec.decode(OfflineExchangeCodec.encode(tombstoneOnly, passB), passB)
            b.commit(bothBundle!!)
            val exportedBoth = b.exportEncrypted(passB).first
            assertEquals(listOf(target), exportedBoth.tombstones.map { it.targetLogicalKey })
            assertEquals("BOTH", exportedBoth.tombstones.single().scope)
        }
        clearSyntheticStore()
        withStore { a ->
            a.seedSynthetic("A")
            a.commit(OfflineExchangeCodec.decode(bytesB0!!, passB))
            assertEquals(3, a.snapshot().liveLogicalMessages)
            assertEquals(4, a.snapshot().liveObservations)
            a.commit(bothBundle!!)
            val afterBoth = a.snapshot()
            assertEquals(2, afterBoth.liveLogicalMessages)
            assertEquals(2, afterBoth.liveObservations)
            assertEquals(listOf("[SYNTH] A 手機才收到的獨有訊息", "[SYNTH] B 手機才收到的獨有訊息"), afterBoth.roomViews.single().messages.map { it.canonical.payload.body })
            val replay = a.commit(OfflineExchangeCodec.decode(bytesA0!!, passA))
            assertEquals(0, replay.newObservations)
            assertEquals(1, replay.skippedTombstoned)
            assertEquals(2, a.snapshot().liveLogicalMessages)
            assertEquals(2, a.snapshot().liveObservations)
        }
    }

    @Test
    fun legacyV6RowsSurviveUpgradeAsUnattributedAndLocalDeleteDoesNotResurrect() {
        var exported: ByteArray? = null
        val legacyId: Long
        val legacy = InboxDatabase(ctx)
        val saved = legacy.save(
            "jp.naver.line.android", 1759999999000L, 1759999998000L, "[SYNTH] 家人群",
            "[SYNTH] 乙", "[SYNTH V1] 升級前只有 A 收到的舊訊息", null, "jp.naver.line.android\u0000family\u0000[SYNTH] 家人群",
            "GROUP_MESSAGE", "synthetic-legacy"
        )
        assertTrue(saved is InboxDatabase.SaveResult.NEW)
        legacyId = (saved as InboxDatabase.SaveResult.NEW).id
        legacy.close()
        withStore { store ->
            val snap = store.snapshot()
            assertEquals(0, snap.knownRooms)
            assertEquals(1, snap.liveLogicalMessages)
            assertEquals(1, snap.liveObservations)
            assertEquals(1, snap.unresolvedEntries)
            assertEquals(0, snap.unreadableLocalRows)
            val obs = snap.unresolvedGroups.single().canonical
            assertEquals(OfflineSyncIdentity.KIND_LEGACY_V6, obs.sourceKind)
            assertNull(obs.accountId)
            assertNull(obs.platformMessageId)
            assertEquals("[SYNTH V1] 升級前只有 A 收到的舊訊息", obs.payload.body)
            exported = store.exportEncrypted(passA).second
            val archive = InboxDatabase(ctx)
            assertEquals(1, archive.countRows())
            assertEquals(1, archive.readAllForExport().size)
            assertEquals("[SYNTH V1] 升級前只有 A 收到的舊訊息", archive.readAllForExport().single().body)
            archive.close()
            store.tombstoneForDeletedLocalMessage(legacyId)
            val archive2 = InboxDatabase(ctx)
            archive2.deleteMessage(legacyId)
            archive2.close()
            val afterDelete = store.buildExportBundle(1760000300000L)
            assertTrue(afterDelete.observations.isEmpty())
            assertTrue(afterDelete.tombstones.isEmpty())
        }
        clearSyntheticStore()
        withStore { fresh ->
            val incoming = OfflineExchangeCodec.decode(exported!!, passA)
            val preview = fresh.preview(incoming)
            assertEquals(1, preview.newLogicalMessages)
            assertEquals(1, preview.pendingManual)
            fresh.commit(incoming, preview.pendingManual)
            val restored = fresh.snapshot()
            assertEquals(0, restored.knownRooms)
            assertEquals(1, restored.liveLogicalMessages)
            assertEquals(1, restored.liveObservations)
            assertEquals(1, restored.unresolvedEntries)
            assertEquals("[SYNTH V1] 升級前只有 A 收到的舊訊息", restored.unresolvedGroups.single().canonical.payload.body)
        }
    }

    private fun room(app: String, account: String, thread: String, title: String): SyncRoom =
        SyncRoom(OfflineSyncIdentity.roomKey(app, account, thread)!!, app, account, thread, title)

    private fun noIdObs(
        id: String,
        app: String,
        account: String,
        thread: String,
        body: String,
        roomKey: String?,
        receivedAt: Long
    ): SyncObservation = SyncObservation(
        id, "dev_remote_synthetic", "遠端合成裝置", OfflineSyncIdentity.KIND_NO_ID,
        app, account, thread, null, OfflineSyncIdentity.ownLogicalKey(id), roomKey,
        receivedAt, receivedAt, "GROUP_MESSAGE",
        SyncPayload("[SYNTH] 家人群", "[SYNTH] 乙", body, "GROUP_MESSAGE")
    )
}
