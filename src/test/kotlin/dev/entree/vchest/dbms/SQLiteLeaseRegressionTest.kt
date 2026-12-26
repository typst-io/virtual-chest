package dev.entree.vchest.dbms

import dev.entree.vchest.support.DatabaseFixture
import dev.entree.vchest.support.PluginTestScope
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.*

class SQLiteLeaseRegressionTest {
    @TempDir lateinit var directory: Path

    private fun scenario(run: (DatabaseFixture) -> Unit) = PluginTestScope().use {
        DatabaseFixture.sqlite(directory.resolve("scenario.db")).use { db ->
            db.migrate()
            run(db)
        }
    }

    @Test
    fun `withdrawn contents never return after expiry and release`() =
        scenario(LeaseScenarios::withdrawnContentsNeverReturn)

    @Test
    fun `releasing an unopened chest keeps its contents`() = scenario(LeaseScenarios::releaseKeepsContents)

    @Test
    fun `an expired lock from before leases keeps its contents`() =
        scenario(LeaseScenarios::expiredLockFromBeforeLeasesKeepsContents)

    @Test
    fun `migration does not copy withdrawn contents`() = scenario(LeaseScenarios::snapshotExcludesWithdrawnContents)

    @Test
    fun `a stale lease is rejected and the current lease is renewed`() =
        scenario(LeaseScenarios::staleLeaseIsRejectedAndCurrentLeaseIsRenewed)

    @Test
    fun `recovery restores the items only once`() = scenario(LeaseScenarios::recoveryIsRestoredOnlyOnce)

    @Test
    fun `recovery does not touch an occupied chest`() = scenario(LeaseScenarios::recoveryDoesNotTouchAnOccupiedChest)

    @Test
    fun `an import keeps expired contents and ends their lease`() =
        scenario(LeaseScenarios::importKeepsExpiredContentsAndEndsTheirLease)

    @Test
    fun `an import into a used database changes nothing`() =
        scenario(LeaseScenarios::importIntoAUsedDatabaseChangesNothing)

    @Test
    fun `a repeated save succeeds until the chest is reopened`() =
        scenario(LeaseScenarios::repeatedSaveSucceedsUntilTheChestIsReopened)

    @Test
    fun `heartbeat executes on SQLite`() {
        PluginTestScope().use {
            DatabaseFixture.sqlite(directory.resolve("heartbeat.db")).use { db ->
                db.migrate()
                val owner = UUID.randomUUID()
                db.seedPlayer(owner)
                val leaseId = UUID.randomUUID()
                assertNotNull(db.open(owner, leaseId = leaseId))
                db.expireLease()
                assertDoesNotThrow { db.renew(owner, leaseId) }
                assertNull(db.open(owner), "The heartbeat must actually extend the expiration")
            }
        }
    }

    @Test
    fun `opening before the player row exists still takes a lease`() {
        PluginTestScope().use {
            DatabaseFixture.sqlite(directory.resolve("missing-player.db")).use { db ->
                db.migrate()
                val owner = UUID.randomUUID()
                assertEquals(emptyList<SlotDAO>(), db.open(owner), "The first open must succeed")
                assertNull(db.open(owner), "Two sessions must not both open the same chest")
            }
        }
    }
}
