package dev.entree.vchest.dbms

import dev.entree.vchest.support.DatabaseFixture
import org.junit.jupiter.api.Assertions.*
import java.util.*

/** Lease rules that must hold on every supported database. Each scenario needs a freshly migrated database. */
object LeaseScenarios {
    private val item = byteArrayOf(42)
    private val otherItem = byteArrayOf(99)

    private fun DatabaseFixture.ownerWithItem(): UUID = UUID.randomUUID().also {
        seedPlayer(it)
        putChest(1, 1, item)
    }

    /** Opens the first chest of [owner] and lets the lease expire, as after a crash. Returns the lease. */
    private fun DatabaseFixture.crashWhileOpen(owner: UUID): UUID = UUID.randomUUID().also {
        assertNotNull(open(owner, leaseId = it))
        expireLease()
    }

    private fun DatabaseFixture.assertKept(lease: UUID) {
        val kept = recoveryBytes()
        assertEquals(setOf(lease), kept.keys)
        assertArrayEquals(item, kept.getValue(lease).single(), "Withdrawn items must be kept for an operator")
    }

    fun withdrawnContentsNeverReturn(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lost = UUID.randomUUID()
        assertArrayEquals(item, db.open(owner, leaseId = lost)!!.single().itemBytes)
        db.expireLease()
        val next = UUID.randomUUID()
        assertEquals(emptyList<SlotDAO>(), db.open(owner, leaseId = next), "Withdrawn items must not be returned")
        db.assertKept(lost)
        assertTrue(db.release(owner, next))
        assertEquals(emptyList<SlotDAO>(), db.open(owner), "Releasing must not bring withdrawn items back")
        db.assertKept(lost)
    }

    fun releaseKeepsContents(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lease = UUID.randomUUID()
        assertNotNull(db.open(owner, leaseId = lease))
        assertFalse(db.release(owner, UUID.randomUUID()), "Only the holder may release")
        assertNull(db.open(owner), "A rejected release must leave the chest locked")
        assertTrue(db.release(owner, lease))
        assertArrayEquals(item, db.open(owner)!!.single().itemBytes, "Released contents were never handed out")
    }

    fun expiredLockFromBeforeLeasesKeepsContents(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        db.expireLease() // No lease id is stored, exactly like a row locked before V3.
        assertArrayEquals(item, db.open(owner)!!.single().itemBytes)
    }

    fun snapshotExcludesWithdrawnContents(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        assertNotNull(db.open(owner))
        db.expireLease()
        db.putChest(1, 2, otherItem)
        val snapshot = db.snapshot()
        assertEquals(setOf(1, 2), snapshot.chests.map { it.num }.toSet())
        val slot = snapshot.slots.single()
        assertEquals(2, slot.chestNum, "Withdrawn items must not be migrated")
        assertArrayEquals(otherItem, slot.itemBytes)
    }

    fun staleLeaseIsRejectedAndCurrentLeaseIsRenewed(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val stale = UUID.randomUUID()
        val current = UUID.randomUUID()
        assertNotNull(db.open(owner, leaseId = stale))
        db.expireLease()
        assertNotNull(db.open(owner, leaseId = current))
        assertThrows(LeaseLostException::class.java) { db.save(owner, mapOf(0 to item), leaseId = stale) }
        assertEquals(LeaseRenewal(emptySet(), setOf(ChestLease(1, owner, stale)), emptySet()), db.renew(owner, stale))

        db.expireLease()
        assertEquals(LeaseRenewal(setOf(ChestLease(1, owner, current)), emptySet(), emptySet()), db.renew(owner, current))
        assertNull(db.open(owner), "A renewal must move the expiration into the future")
        db.save(owner, mapOf(0 to otherItem), leaseId = current)
        assertArrayEquals(otherItem, db.open(owner)!!.single().itemBytes)
    }

    fun recoveryIsRestoredOnlyOnce(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lost = db.crashWhileOpen(owner)
        val next = UUID.randomUUID()
        assertEquals(emptyList<SlotDAO>(), db.open(owner, leaseId = next))
        val record = db.recoveries(owner).single()
        assertEquals(listOf(lost, 1, 1), listOf(record.recoveryId, record.chestNum, record.slotCount))

        assertEquals(RecoveryResult.CHEST_IN_USE, db.recover(owner, lost))
        assertTrue(db.release(owner, next))
        assertEquals(RecoveryResult.NOT_FOUND, db.recover(UUID.randomUUID(), lost), "It belongs to another player")
        db.assertKept(lost)

        assertEquals(RecoveryResult.RESTORED, db.recover(owner, lost))
        assertEquals(RecoveryResult.NOT_FOUND, db.recover(owner, lost), "A second run must not duplicate the items")
        assertEquals(0, db.count("chest_recovery"))
        assertArrayEquals(item, db.open(owner)!!.single().itemBytes)
    }

    fun recoveryDoesNotTouchAnOccupiedChest(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lost = db.crashWhileOpen(owner)
        val next = UUID.randomUUID()
        assertNotNull(db.open(owner, leaseId = next))
        db.save(owner, mapOf(0 to otherItem), leaseId = next)
        assertEquals(RecoveryResult.CHEST_NOT_EMPTY, db.recover(owner, lost))
        db.assertKept(lost)
        assertArrayEquals(otherItem, db.open(owner)!!.single().itemBytes)
    }

    fun importKeepsExpiredContentsAndEndsTheirLease(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lost = db.crashWhileOpen(owner)
        db.restore(
            DatabaseSnapshotDAO(
                listOf(PlayerDAO(5, owner, "owner")),
                listOf(ChestDAO(1, 5)),
                listOf(SlotDAO(0, 1, 5, otherItem)),
            )
        )
        db.assertKept(lost)
        assertThrows(LeaseLostException::class.java) { db.save(owner, mapOf(0 to item), leaseId = lost) }
        assertArrayEquals(otherItem, db.open(owner)!!.single().itemBytes, "Imported items must be visible")
        db.assertKept(lost)
    }

    fun importIntoAUsedDatabaseChangesNothing(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lease = UUID.randomUUID()
        assertNotNull(db.open(owner, leaseId = lease))
        assertThrows(IllegalStateException::class.java) {
            db.restore(DatabaseSnapshotDAO(emptyList(), emptyList(), emptyList()))
        }
        assertArrayEquals(item, db.slotBytes())
        assertTrue(db.release(owner, lease), "The running session must keep its lease")
    }

    fun repeatedSaveSucceedsUntilTheChestIsReopened(db: DatabaseFixture) {
        val owner = db.ownerWithItem()
        val lease = UUID.randomUUID()
        assertNotNull(db.open(owner, leaseId = lease))
        db.save(owner, mapOf(0 to otherItem), leaseId = lease)
        // The result of the first commit did not arrive, so the same bytes are sent again.
        assertArrayEquals(intArrayOf(1), db.save(owner, mapOf(0 to otherItem), leaseId = lease))
        assertEquals(1, db.count("slot"))

        val next = UUID.randomUUID()
        assertArrayEquals(otherItem, db.open(owner, leaseId = next)!!.single().itemBytes)
        db.save(owner, emptyMap(), leaseId = next)
        assertThrows(LeaseLostException::class.java) { db.save(owner, mapOf(0 to otherItem), leaseId = lease) }
        assertEquals(0, db.count("slot"), "A late retry must not bring back items that were taken since")
        assertEquals(0, db.count("chest_recovery"))
    }
}
