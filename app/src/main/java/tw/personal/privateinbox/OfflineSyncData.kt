package tw.personal.privateinbox

class SyncFailure(val code: String, message: String = code, cause: Throwable? = null) :
    Exception(message, cause)

data class SyncAttachment(
    val name: String,
    val mimeType: String,
    val sha256: String,
    val bytes: ByteArray?
) {
    val verified: Boolean get() = bytes != null && OfflineSyncIdentity.sha256Hex(bytes) == sha256
}

data class SyncPayload(
    val title: String,
    val sender: String,
    val body: String,
    val messageKind: String,
    val attachmentExpected: Boolean = false,
    val attachment: SyncAttachment? = null
) {
    val contentDigest: String
        get() = OfflineSyncIdentity.payloadDigest(sender, body, messageKind, attachment?.sha256, attachmentExpected)
}

data class SyncRoom(
    val roomKey: String,
    val sourceApplication: String,
    val accountId: String,
    val threadId: String,
    val title: String
)

data class SyncObservation(
    val observationId: String,
    val originDeviceId: String,
    val originLabel: String,
    val sourceKind: String,
    val sourceApplication: String,
    val accountId: String?,
    val threadId: String?,
    val platformMessageId: String?,
    val baseLogicalKey: String,
    val baseRoomKey: String?,
    val sourceTimestamp: Long?,
    val receivedAt: Long,
    val messageKind: String,
    val payload: SyncPayload,
    val contentDigest: String = payload.contentDigest
)

data class SyncTombstone(val targetLogicalKey: String, val scope: String, val deletedAt: Long)

data class ExchangeBundle(
    val exportId: String,
    val sourceDeviceId: String,
    val exportCreatedAt: Long,
    val rooms: List<SyncRoom>,
    val observations: List<SyncObservation>,
    val tombstones: List<SyncTombstone>
)

data class PreviewCounts(
    val newLogicalMessages: Int,
    val newObservations: Int,
    val existingLogicalMessages: Int,
    val existingObservations: Int,
    val pendingManual: Int,
    val skippedTombstoned: Int,
    val attachmentsTotal: Int,
    val attachmentsCarriedVerified: Int,
    val attachmentsNotCarried: Int,
    val attachmentsUnreadable: Int
)

data class ImportOutcome(
    val newLogicalMessages: Int,
    val newObservations: Int,
    val existingObservations: Int,
    val skippedTombstoned: Int,
    val attachmentsCarriedVerified: Int,
    val attachmentsNotCarried: Int,
    val attachmentsUnreadable: Int
)

data class SyncGroup(
    val groupKey: String,
    val baseLogicalKeys: List<String>,
    val observations: List<SyncObservation>,
    val canonical: SyncObservation,
    val manualLinked: Boolean,
    val reliableIdentity: Boolean,
    val effectiveRoomKey: String?,
    val timestamp: Long,
    val usedReceivedFallback: Boolean
)

data class SyncRoomView(
    val room: SyncRoom,
    val messages: List<SyncGroup>,
    val unresolved: List<SyncGroup>
)

data class SyncSnapshot(
    val knownRooms: Int,
    val liveLogicalMessages: Int,
    val liveObservations: Int,
    val unresolvedEntries: Int,
    val manualLinkedGroups: Int,
    val roomViews: List<SyncRoomView>,
    val unresolvedGroups: List<SyncGroup>,
    val unreadableLocalRows: Int
)

data class LocalExchangeStatus(
    val lastExportAt: Long?,
    val lastExportObservations: Int,
    val lastExportMessages: Int,
    val lastExportAttachments: Int,
    val lastImportAt: Long?,
    val lastImportNewObservations: Int,
    val lastImportNewMessages: Int,
    val lastImportExistingMessages: Int,
    val lastImportPending: Int,
    val lastImportAttachmentsVerified: Int,
    val lastImportAttachmentsMissing: Int,
    val lastImportAttachmentsUnreadable: Int
)
