package dev.entree.vchest.session

import dev.entree.vchest.dbms.ChestLease
import dev.entree.vchest.dbms.ChestRepository
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.*

enum class SessionState {
    /** The fetch is running, or its result is not shown yet. */
    OPENING,

    /** The viewer can edit the inventory. */
    OPEN,

    /** One save attempt is running. */
    SAVING,

    /** The last save attempt failed. The lease is kept until a retry succeeds. */
    FAILED,

    /** The contents never reached the viewer; the lease is being given back. */
    RELEASING,

    /** Another session owns the chest now. */
    LOST,
}

enum class OpenResult { OPENED, CANCELLED, LOCKED, FAILED }

/**
 * One open of one chest, from the start of its fetch until it is saved, released or lost.
 *
 * Mutable state may only be touched on the main thread.
 */
class ChestSession(
    /** The repository that granted the lease; a config reload does not change it. */
    val repository: ChestRepository,
    val owner: UUID,
    val num: Int,
    var viewer: UUID,
    onClose: ((Result<IntArray>) -> Unit)?,
    val leaseId: UUID = UUID.randomUUID(),
    val fetchStartedNanos: Long = System.nanoTime(),
) {
    val lease: ChestLease = ChestLease(num, owner, leaseId)

    /** Called once with the final result of the close. A chest that was reopened after a failure has several. */
    val onClose: MutableList<(Result<IntArray>) -> Unit> = listOfNotNull(onClose).toMutableList()

    /** Called once with whether the running or next save attempt succeeded. */
    val saveWaiters: MutableList<(Boolean) -> Unit> = mutableListOf()

    var state: SessionState = SessionState.OPENING
    var inventory: Inventory? = null

    /** What the GUI showed when the chest was read from the database. */
    var initialItems: Map<Int, ItemStack> = emptyMap()

    /** Stored bytes of the slots that do not fit in the GUI. They are saved back unchanged. */
    var hiddenItems: Map<Int, ByteArray> = emptyMap()

    /** Null until the whole inventory was serialized; never changes after that. */
    var frozenItems: Map<Int, ByteArray>? = null

    /** True if an earlier save may have been committed although it reported a failure. */
    var unknownOutcome: Boolean = false

    /** True while a release request is running. */
    var releaseRunning: Boolean = false
    var nextRetryNanos: Long = fetchStartedNanos

    /** When the last successful renewal, or the fetch, was requested. */
    var renewedNanos: Long = fetchStartedNanos

    /** When the last renewal was requested, successful or not. */
    var renewRequestedNanos: Long = fetchStartedNanos

    override fun toString(): String = "chest #$num of $owner (viewer $viewer, lease $leaseId)"
}
