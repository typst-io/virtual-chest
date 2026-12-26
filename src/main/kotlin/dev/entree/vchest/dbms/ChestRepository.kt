package dev.entree.vchest.dbms

import java.io.Closeable
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture

interface ChestRepository : Closeable {
    /**
     * Takes the lease [leaseId] on the chest and returns its contents, or `null` if another session is using it.
     * Repeating the call with the same [leaseId] extends the lease and returns the same contents.
     */
    fun fetchChest(
        playerUuid: UUID,
        num: Int,
        leaseId: UUID,
        playerName: String? = null,
    ): CompletableFuture<List<SlotDAO>?>

    /**
     * Replaces the contents of the chest and ends the lease.
     *
     * Fails with [LeaseLostException] or [ChestNotSavedException] if nothing was written.
     * After any other failure it is unknown whether the contents were saved, and the same call may be repeated.
     */
    fun upsertChest(
        playerUuid: UUID,
        num: Int,
        items: Map<Int, ByteArray>,
        leaseId: UUID,
    ): CompletableFuture<IntArray>

    /** Ends the lease without changing the contents. Returns `false` if the chest belongs to another lease. */
    fun releaseChest(playerUuid: UUID, num: Int, leaseId: UUID): CompletableFuture<Boolean>

    fun renewLeases(leases: Set<ChestLease>): CompletableFuture<LeaseRenewal>

    fun getOrCreatePlayer(uuid: UUID, name: String?): CompletableFuture<PlayerDAO>

    /** Fails if any chest is in use. Slots counted by [countUnmigrated] are not included. */
    fun getWholeSnapshot(): CompletableFuture<DatabaseSnapshotDAO>

    /** Replaces all slots with those of [snapshot]. Fails without changing anything if any chest is in use. */
    fun setWholeSnapshot(snapshot: DatabaseSnapshotDAO): CompletableFuture<Int>

    /** Lists the items kept aside because their lease expired. */
    fun listRecovery(playerUuid: UUID): CompletableFuture<List<ChestRecovery>>

    /** Puts the items back into the chest they came from, which must be empty and not in use. */
    fun restoreRecovery(playerUuid: UUID, recoveryId: UUID): CompletableFuture<RecoveryResult>

    /** Number of slots that [getWholeSnapshot] leaves behind. */
    fun countUnmigrated(): CompletableFuture<Int>

    /** Rejects new work, waits for the accepted work, and closes the connections. */
    fun close(timeout: Duration)

    override fun close() = close(Duration.ofSeconds(10))
}
