package dev.entree.vchest.support

import dev.entree.vchest.dbms.*
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import java.io.Closeable
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.*

class DatabaseFixture(val connection: Connection, val dialect: SQLDialect) : Closeable {
    val dsl = DSL.using(connection, dialect, Settings().withRenderSchema(false))
    private val queries: ChestQueries = if (dialect == SQLDialect.SQLITE) SQLiteQueries else MySQLQueries

    companion object {
        const val LEASE_SECONDS = 60
        private val MIGRATIONS = listOf("V1__init.sql", "V2__lock.sql", "V3__lease.sql", "V4__recovery.sql")

        fun sqlite(path: Path): DatabaseFixture = DatabaseFixture(
            DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}"), SQLDialect.SQLITE
        ).apply { dsl.execute("PRAGMA foreign_keys = ON") }
    }

    /** Applies the shipped migrations up to [version], without a Flyway history. */
    fun migrate(version: Int = MIGRATIONS.size) {
        val protocol = if (dialect == SQLDialect.SQLITE) "sqlite" else "mysql"
        for (migration in MIGRATIONS.take(version)) {
            val sql = checkNotNull(javaClass.getResourceAsStream("/db/migration/$protocol/$migration"))
                .bufferedReader().use { it.readText() }
            sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach(dsl::execute)
        }
    }

    fun seedPlayer(uuid: UUID, id: Int = 1, name: String = "owner") {
        dsl.execute("INSERT INTO player(player_id, player_uuid, player_name) VALUES (?, ?, ?)", id, uuid.toString(), name)
    }

    /** Stores [bytes] in the first slot of a chest that nobody has opened. */
    fun putChest(playerId: Int, num: Int, bytes: ByteArray) {
        dsl.execute("INSERT INTO chest(chest_num, chest_player_id) VALUES (?, ?)", num, playerId)
        dsl.execute(
            "INSERT INTO slot(slot_slot, slot_chest_num, slot_player_id, slot_item_bytes) VALUES (?, ?, ?, ?)",
            0, num, playerId, bytes
        )
    }

    fun open(uuid: UUID, num: Int = 1, leaseId: UUID = UUID.randomUUID()): List<SlotDAO>? =
        queries.popChest(dsl, uuid, num, leaseId, LEASE_SECONDS, "owner")

    fun save(uuid: UUID, items: Map<Int, ByteArray>, num: Int = 1, leaseId: UUID): IntArray =
        queries.upsertChest(dsl, uuid, num, items, leaseId)

    fun release(uuid: UUID, leaseId: UUID, num: Int = 1): Boolean = queries.releaseChest(dsl, uuid, num, leaseId)

    fun renew(uuid: UUID, leaseId: UUID, num: Int = 1): LeaseRenewal =
        queries.renewLeases(dsl, setOf(ChestLease(num, uuid, leaseId)), LEASE_SECONDS)

    fun expireLease() {
        // Move the DB lease into the past without sleeping or changing the machine's clock.
        dsl.execute("UPDATE chest SET chest_expires_at = '2000-01-01 00:00:00'")
    }

    fun snapshot(): DatabaseSnapshotDAO = queries.getWholeSnapshot(dsl)

    fun restore(snapshot: DatabaseSnapshotDAO): Int = queries.setWholeSnapshot(dsl, snapshot)

    fun recoveries(uuid: UUID): List<ChestRecovery> = queries.listRecovery(dsl, uuid)

    fun recover(uuid: UUID, recoveryId: UUID): RecoveryResult = queries.restoreRecovery(dsl, uuid, recoveryId)

    /** The raw contents of chest_recovery, by the ID of the expired lease. */
    fun recoveryBytes(): Map<UUID, List<ByteArray>> =
        dsl.fetch("SELECT recovery_id, recovery_item_bytes FROM chest_recovery ORDER BY recovery_id, recovery_slot")
            .groupBy({ UUID.fromString(it.get(0, String::class.java)) }, { it.get(1, ByteArray::class.java) })

    fun count(table: String): Int = dsl.fetchOne("SELECT COUNT(*) FROM $table")!!.get(0, Int::class.java)

    fun slotOwner(): UUID = UUID.fromString(dsl.fetchOne(
        "SELECT p.player_uuid FROM slot s JOIN player p ON p.player_id = s.slot_player_id"
    )!!.get(0, String::class.java))

    fun slotBytes(): ByteArray? = dsl.fetchOne("SELECT slot_item_bytes FROM slot")?.get(0, ByteArray::class.java)

    override fun close() = connection.close()
}
