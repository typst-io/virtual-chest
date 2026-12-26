package dev.entree.vchest.dbms

import org.jooq.*
import org.jooq.impl.DSL
import java.time.LocalDateTime
import java.util.*
import java.util.logging.Level
import java.util.logging.Logger

/** The generated tables of one database. */
internal class ChestTables(
    val player: Table<out Record>,
    val playerId: Field<Int>,
    val playerUuid: Field<String>,
    val playerName: Field<String>,
    val chest: Table<out Record>,
    val chestNum: Field<Int>,
    val chestPlayerId: Field<Int>,
    val chestExpiresAt: Field<LocalDateTime>,
    val slot: Table<out Record>,
    val slotSlot: Field<Int>,
    val slotChestNum: Field<Int>,
    val slotPlayerId: Field<Int>,
    val slotItemBytes: Field<ByteArray>,
)

/**
 * The lease rules, shared by both databases so that they cannot drift apart.
 *
 * Every operation locks the chest row before judging its state. Rows are locked in the order
 * player, chest, slot, recovery. With [lockRows], reads that follow a lock are locking reads as well,
 * because a plain read could still see the state from before the lock was granted.
 */
abstract class ChestQueries internal constructor(
    private val t: ChestTables,
    private val lockRows: Boolean,
) {
    private companion object {
        val logger: Logger = Logger.getLogger("VirtualChest")
    }

    /** Runs [body] in one transaction in which all reads see the same state of the database. */
    internal abstract fun <T> consistentTransaction(ctx: DSLContext, body: (DSLContext) -> T): T

    /** Returns `null` only if another session is using the chest. */
    fun popChest(
        ctx: DSLContext,
        uuid: UUID,
        num: Int,
        leaseId: UUID,
        leaseSeconds: Int,
        playerName: String?,
    ): List<SlotDAO>? {
        var expiredLease: String? = null
        var moved = 0
        val slots = ctx.transactionResult<List<SlotDAO>?> { trx ->
            val dsl = trx.dsl()
            val playerId = ensurePlayer(dsl, uuid, playerName).id
            val lock = ensureChest(dsl, playerId, num)
            val owned = lock.isOwnedBy(leaseId)
            if (lock.state == LockState.HELD && !owned) {
                return@transactionResult null
            }

            if (lock.isWithdrawn && !owned) {
                expiredLease = lock.lastLeaseId
                moved = moveToRecovery(dsl, uuid, playerId, num, lock.lastLeaseId!!)
            }
            dsl.update(t.chest)
                .set(t.chestExpiresAt, ChestLock.expiresAfter(leaseSeconds))
                .set(ChestLock.LEASE_ID, leaseId.toString())
                .where(t.chestPlayerId.eq(playerId))
                .and(t.chestNum.eq(num))
                .execute()
            fetchSlots(dsl, playerId, num)
        }
        if (moved > 0) {
            logger.warning(
                "Chest #$num of $uuid was opened under the lease $expiredLease but never saved. " +
                        "Its $moved slots were moved to chest_recovery."
            )
        }
        return slots
    }

    /** [beforeCommit] is called when everything is written and only the commit is left. */
    fun upsertChest(
        ctx: DSLContext,
        uuid: UUID,
        num: Int,
        items: Map<Int, ByteArray>,
        leaseId: UUID,
        beforeCommit: () -> Unit = {},
    ): IntArray {
        return ctx.transactionResult<IntArray> { trx ->
            val dsl = trx.dsl()
            val playerId = findPlayer(dsl, uuid)?.id
            val lock = playerId?.let { lockChest(dsl, it, num) }
            if (playerId == null || lock == null || !lock.isOwnedBy(leaseId)) {
                throw LeaseLostException("Chest #$num of $uuid is not leased by $leaseId")
            }

            // A free chest was already saved by an earlier attempt whose result did not arrive.
            if (lock.state != LockState.FREE) {
                deleteSlots(dsl, playerId, num)
                insertSlots(dsl, items.map { (slot, itemBytes) -> SlotDAO(slot, num, playerId, itemBytes) })
                freeChest(dsl, playerId, num)
            }
            val result = if (items.isEmpty()) intArrayOf(0) else IntArray(items.size) { 1 }
            beforeCommit()
            result
        }
    }

    fun releaseChest(ctx: DSLContext, uuid: UUID, num: Int, leaseId: UUID): Boolean {
        return ctx.transactionResult<Boolean> { trx ->
            val dsl = trx.dsl()
            val playerId = findPlayer(dsl, uuid)?.id ?: return@transactionResult false
            val lock = lockChest(dsl, playerId, num)
            if (lock == null || !lock.isOwnedBy(leaseId)) {
                return@transactionResult false
            }
            if (lock.state != LockState.FREE) {
                freeChest(dsl, playerId, num)
            }
            true
        }
    }

    /** Renews each lease in its own transaction, so that one failure does not affect the others. */
    fun renewLeases(ctx: DSLContext, leases: Set<ChestLease>, leaseSeconds: Int): LeaseRenewal {
        val renewed = mutableSetOf<ChestLease>()
        val lost = mutableSetOf<ChestLease>()
        val failed = mutableSetOf<ChestLease>()
        for (lease in leases) {
            try {
                when (renewLease(ctx, lease, leaseSeconds)) {
                    true -> renewed += lease
                    false -> lost += lease
                    null -> {}
                }
            } catch (ex: Exception) {
                logger.log(Level.WARNING, "Failed to renew $lease", ex)
                failed += lease
            }
        }
        return LeaseRenewal(renewed, lost, failed)
    }

    /** Returns `null` if the lease was already saved or released. */
    private fun renewLease(ctx: DSLContext, lease: ChestLease, leaseSeconds: Int): Boolean? {
        return ctx.transactionResult<Boolean?> { trx ->
            val dsl = trx.dsl()
            val playerId = findPlayer(dsl, lease.playerUuid)?.id ?: return@transactionResult false
            val lock = lockChest(dsl, playerId, lease.num)
            if (lock == null || !lock.isOwnedBy(lease.leaseId)) {
                return@transactionResult false
            }
            if (lock.state == LockState.FREE) {
                return@transactionResult null
            }
            dsl.update(t.chest)
                .set(t.chestExpiresAt, ChestLock.expiresAfter(leaseSeconds))
                .where(t.chestPlayerId.eq(playerId))
                .and(t.chestNum.eq(lease.num))
                .execute()
            true
        }
    }

    fun getOrCreatePlayer(ctx: DSLContext, uuid: UUID, name: String?): PlayerDAO {
        return ctx.transactionResult<PlayerDAO> { trx ->
            val dsl = trx.dsl()
            val player = ensurePlayer(dsl, uuid, name)
            if (name == null || name == player.name) {
                player
            } else {
                renamePlayer(dsl, player.id, name)
                player.copy(name = name)
            }
        }
    }

    fun getWholeSnapshot(ctx: DSLContext): DatabaseSnapshotDAO {
        return consistentTransaction(ctx) { dsl ->
            val locks = dsl.select(t.chestPlayerId, t.chestNum, LockState.field(t.chestExpiresAt), ChestLock.LEASE_ID)
                .from(t.chest)
                .fetch { ChestDAO(it.value2(), it.value1()) to ChestLock(it.value3(), it.value4()) }
            requireNotHeld(locks)

            val withdrawn = locks.filter { it.second.isWithdrawn }.map { it.first }.toSet()
            DatabaseSnapshotDAO(
                players = dsl.select(t.playerId, t.playerUuid, t.playerName)
                    .from(t.player)
                    .fetch { PlayerDAO(it.value1(), UUID.fromString(it.value2()), it.value3()) },
                chests = locks.map { it.first },
                slots = dsl.select(t.slotSlot, t.slotChestNum, t.slotPlayerId, t.slotItemBytes)
                    .from(t.slot)
                    .fetch { SlotDAO(it.value1(), it.value2(), it.value3(), it.value4()) }
                    .filter { ChestDAO(it.chestNum, it.playerId) !in withdrawn },
            )
        }
    }

    /** Returns the number of players, chests and slots that were written. */
    fun setWholeSnapshot(ctx: DSLContext, x: DatabaseSnapshotDAO): Int {
        return consistentTransaction(ctx) { dsl ->
            val locks = dsl.select(t.chestPlayerId, t.chestNum, LockState.field(t.chestExpiresAt), ChestLock.LEASE_ID)
                .from(t.chest)
                .orderBy(t.chestPlayerId, t.chestNum)
                .locked()
                .fetch { ChestDAO(it.value2(), it.value1()) to ChestLock(it.value3(), it.value4()) }
            requireNotHeld(locks)

            // Expired chests: keep what was handed out, and invalidate the leases of the old sessions.
            val previousPlayers = fetchPlayers(dsl)
            val uuidById = previousPlayers.associate { it.id to it.uuid }
            for ((chest, lock) in locks) {
                if (lock.state != LockState.EXPIRED) continue
                if (lock.isWithdrawn) {
                    val uuid = checkNotNull(uuidById[chest.playerId]) {
                        "Chest #${chest.num} belongs to the unknown player ${chest.playerId}"
                    }
                    moveToRecovery(dsl, uuid, chest.playerId, chest.num, lock.lastLeaseId!!)
                }
                dsl.update(t.chest)
                    .set(t.chestExpiresAt, null as LocalDateTime?)
                    .set(ChestLock.LEASE_ID, null as String?)
                    .where(t.chestPlayerId.eq(chest.playerId))
                    .and(t.chestNum.eq(chest.num))
                    .execute()
            }
            dsl.deleteFrom(t.slot).execute()

            // The two databases number their players independently, so only the UUID identifies them.
            val previousByUuid = previousPlayers.associateBy { it.uuid }
            val targetIds = HashMap<Int, Int>()
            for (player in x.players) {
                val target = previousByUuid[player.uuid] ?: ensurePlayer(dsl, player.uuid, player.name)
                if (target.name != player.name) {
                    renamePlayer(dsl, target.id, player.name)
                }
                targetIds[player.id] = target.id
            }
            fun targetId(sourceId: Int): Int = requireNotNull(targetIds[sourceId]) {
                "The snapshot has a chest or an item of the unknown player $sourceId"
            }

            val slots = x.slots.map { it.copy(playerId = targetId(it.playerId)) }
            val chests = LinkedHashSet<ChestDAO>()
            x.chests.mapTo(chests) { ChestDAO(it.num, targetId(it.playerId)) }
            slots.mapTo(chests) { ChestDAO(it.chestNum, it.playerId) }
            val existing = locks.map { it.first }.toSet()
            for (chest in chests) {
                if (chest !in existing) {
                    insertChest(dsl, chest.playerId, chest.num)
                }
            }
            insertSlots(dsl, slots)

            x.players.size + chests.size + slots.size
        }
    }

    fun listRecovery(ctx: DSLContext, uuid: UUID): List<ChestRecovery> {
        val movedAt = DSL.min(RecoveryTable.MOVED_AT)
        return ctx.select(RecoveryTable.ID, RecoveryTable.CHEST_NUM, DSL.count(), movedAt)
            .from(RecoveryTable.TABLE)
            .where(RecoveryTable.PLAYER_UUID.eq(uuid.toString()))
            .groupBy(RecoveryTable.ID, RecoveryTable.CHEST_NUM)
            .orderBy(movedAt.desc(), RecoveryTable.ID)
            .fetch { ChestRecovery(UUID.fromString(it.value1()), it.value2(), it.value3(), it.value4()) }
    }

    fun restoreRecovery(ctx: DSLContext, uuid: UUID, recoveryId: UUID): RecoveryResult {
        val isRequested = RecoveryTable.ID.eq(recoveryId.toString())
            .and(RecoveryTable.PLAYER_UUID.eq(uuid.toString()))
        return ctx.transactionResult<RecoveryResult> { trx ->
            val dsl = trx.dsl()
            val num = dsl.selectDistinct(RecoveryTable.CHEST_NUM)
                .from(RecoveryTable.TABLE)
                .where(isRequested)
                .fetchOne { it.value1() } ?: return@transactionResult RecoveryResult.NOT_FOUND

            val playerId = ensurePlayer(dsl, uuid, null).id
            val lock = ensureChest(dsl, playerId, num)
            // Somebody else may have restored it while this transaction waited for the chest.
            val stillThere = dsl.select(RecoveryTable.SLOT)
                .from(RecoveryTable.TABLE)
                .where(isRequested)
                .locked()
                .fetch { it.value1() }
            if (stillThere.isEmpty()) {
                return@transactionResult RecoveryResult.NOT_FOUND
            }
            if (lock.state != LockState.FREE) {
                return@transactionResult RecoveryResult.CHEST_IN_USE
            }
            if (fetchSlots(dsl, playerId, num).isNotEmpty()) {
                return@transactionResult RecoveryResult.CHEST_NOT_EMPTY
            }

            dsl.insertInto(t.slot, t.slotSlot, t.slotChestNum, t.slotPlayerId, t.slotItemBytes)
                .select(
                    dsl.select(RecoveryTable.SLOT, DSL.inline(num), DSL.inline(playerId), RecoveryTable.ITEM_BYTES)
                        .from(RecoveryTable.TABLE)
                        .where(isRequested)
                )
                .execute()
            dsl.deleteFrom(RecoveryTable.TABLE)
                .where(isRequested)
                .execute()
            RecoveryResult.RESTORED
        }
    }

    /** Counts the slots that [getWholeSnapshot] leaves behind. */
    fun countUnmigrated(ctx: DSLContext): Int {
        return consistentTransaction(ctx) { dsl ->
            val withdrawn = dsl.selectCount()
                .from(t.slot)
                .join(t.chest)
                .on(t.chestPlayerId.eq(t.slotPlayerId).and(t.chestNum.eq(t.slotChestNum)))
                .where(LockState.field(t.chestExpiresAt).eq(DSL.inline(LockState.EXPIRED.ordinal)))
                .and(ChestLock.LEASE_ID.isNotNull)
                .fetchSingle { it.value1() }
            withdrawn + dsl.fetchCount(RecoveryTable.TABLE)
        }
    }

    private fun <R : Record> SelectForUpdateStep<R>.locked(): ResultQuery<R> {
        return if (lockRows) forUpdate() else this
    }

    private fun requireNotHeld(locks: List<Pair<ChestDAO, ChestLock>>) {
        val held = locks.count { it.second.state == LockState.HELD }
        check(held == 0) { "$held chests are in use, possibly by another server" }
    }

    private fun fetchPlayers(dsl: DSLContext): List<PlayerDAO> {
        return dsl.select(t.playerId, t.playerUuid, t.playerName)
            .from(t.player)
            .orderBy(t.playerId)
            .locked()
            .fetch { PlayerDAO(it.value1(), UUID.fromString(it.value2()), it.value3()) }
    }

    private fun findPlayer(dsl: DSLContext, uuid: UUID, lock: Boolean = false): PlayerDAO? {
        val query = dsl.select(t.playerId, t.playerName)
            .from(t.player)
            .where(t.playerUuid.eq(uuid.toString()))
        return (if (lock) query.locked() else query)
            .fetchOne { PlayerDAO(it.value1(), uuid, it.value2()) }
    }

    /** [name] is only used if the player does not exist yet. */
    private fun ensurePlayer(dsl: DSLContext, uuid: UUID, name: String?): PlayerDAO {
        findPlayer(dsl, uuid)?.let { return it }
        // Another connection may insert the same player first; then its row is used unchanged.
        dsl.insertInto(t.player, t.playerUuid, t.playerName)
            .values(uuid.toString(), name ?: "")
            .onConflict(t.playerUuid)
            .doUpdate()
            .set(t.playerUuid, t.playerUuid)
            .execute()
        return checkNotNull(findPlayer(dsl, uuid, lock = true)) { "The player $uuid was not created" }
    }

    private fun renamePlayer(dsl: DSLContext, playerId: Int, name: String) {
        dsl.update(t.player)
            .set(t.playerName, name)
            .where(t.playerId.eq(playerId))
            .execute()
    }

    /** Locks the chest row until the end of the transaction. */
    private fun lockChest(dsl: DSLContext, playerId: Int, num: Int): ChestLock? {
        return dsl.select(LockState.field(t.chestExpiresAt), ChestLock.LEASE_ID)
            .from(t.chest)
            .where(t.chestPlayerId.eq(playerId))
            .and(t.chestNum.eq(num))
            .locked()
            .fetchOne { ChestLock(it.value1(), it.value2()) }
    }

    private fun ensureChest(dsl: DSLContext, playerId: Int, num: Int): ChestLock {
        // A locking read of a missing row would only lock the gap, and two such readers would deadlock.
        val exists = dsl.fetchExists(
            dsl.select(t.chestNum)
                .from(t.chest)
                .where(t.chestPlayerId.eq(playerId))
                .and(t.chestNum.eq(num))
        )
        if (!exists) {
            insertChest(dsl, playerId, num)
        }
        return checkNotNull(lockChest(dsl, playerId, num)) { "Chest #$num of the player $playerId was not created" }
    }

    private fun insertChest(dsl: DSLContext, playerId: Int, num: Int) {
        dsl.insertInto(t.chest, t.chestPlayerId, t.chestNum)
            .values(playerId, num)
            .onConflict(t.chestPlayerId, t.chestNum)
            .doUpdate()
            .set(t.chestNum, t.chestNum)
            .execute()
    }

    /** Ends the lease but keeps its ID, which tells a repeated call apart from a lost lease. */
    private fun freeChest(dsl: DSLContext, playerId: Int, num: Int) {
        dsl.update(t.chest)
            .set(t.chestExpiresAt, null as LocalDateTime?)
            .where(t.chestPlayerId.eq(playerId))
            .and(t.chestNum.eq(num))
            .execute()
    }

    private fun fetchSlots(dsl: DSLContext, playerId: Int, num: Int): List<SlotDAO> {
        return dsl.select(t.slotSlot, t.slotItemBytes)
            .from(t.slot)
            .where(t.slotPlayerId.eq(playerId))
            .and(t.slotChestNum.eq(num))
            .locked()
            .fetch { SlotDAO(it.value1(), num, playerId, it.value2()) }
    }

    private fun deleteSlots(dsl: DSLContext, playerId: Int, num: Int) {
        dsl.deleteFrom(t.slot)
            .where(t.slotPlayerId.eq(playerId))
            .and(t.slotChestNum.eq(num))
            .execute()
    }

    private fun insertSlots(dsl: DSLContext, slots: List<SlotDAO>) {
        if (slots.isEmpty()) return
        val batch = dsl.batch(
            dsl.insertInto(t.slot, t.slotSlot, t.slotChestNum, t.slotPlayerId, t.slotItemBytes)
                .values(
                    DSL.param(t.slotSlot.dataType),
                    DSL.param(t.slotChestNum.dataType),
                    DSL.param(t.slotPlayerId.dataType),
                    DSL.param(t.slotItemBytes.dataType),
                )
        )
        for (slot in slots) {
            batch.bind(slot.slot, slot.chestNum, slot.playerId, slot.itemBytes)
        }
        batch.execute()
    }

    /** Returns the number of slots that were moved. */
    private fun moveToRecovery(dsl: DSLContext, uuid: UUID, playerId: Int, num: Int, expiredLease: String): Int {
        val moved = dsl
            .insertInto(
                RecoveryTable.TABLE,
                RecoveryTable.ID,
                RecoveryTable.SLOT,
                RecoveryTable.PLAYER_UUID,
                RecoveryTable.CHEST_NUM,
                RecoveryTable.ITEM_BYTES,
            )
            .select(
                dsl.select(
                    DSL.inline(expiredLease),
                    t.slotSlot,
                    DSL.inline(uuid.toString()),
                    DSL.inline(num),
                    t.slotItemBytes,
                )
                    .from(t.slot)
                    .where(t.slotPlayerId.eq(playerId))
                    .and(t.slotChestNum.eq(num))
            )
            .execute()
        deleteSlots(dsl, playerId, num)
        return moved
    }
}
