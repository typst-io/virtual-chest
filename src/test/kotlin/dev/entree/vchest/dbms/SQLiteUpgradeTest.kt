package dev.entree.vchest.dbms

import dev.entree.vchest.JDBCContext
import dev.entree.vchest.support.DatabaseFixture
import dev.entree.vchest.support.PluginTestScope
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Upgrades databases of older versions through the production repository. */
class SQLiteUpgradeTest {
    @TempDir lateinit var directory: Path

    private val owner = UUID.randomUUID()
    private val item = byteArrayOf(42)
    private val file: Path get() = directory.resolve("upgrade.db")

    private fun DatabaseFixture.seed() {
        seedPlayer(owner)
        putChest(1, 1, item)
    }

    /** Starts the plugin's repository twice: the second start must find nothing left to do. */
    private fun assertUpgradeKeepsContents() {
        PluginTestScope().use { scope ->
            repeat(2) {
                JDBCChestRepository.create(
                    scope.plugin, JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "upgrade", directory.toFile())
                ).use { repository ->
                    val lease = UUID.randomUUID()
                    val slots = repository.fetchChest(owner, 1, lease).get(30, TimeUnit.SECONDS)
                    assertArrayEquals(item, slots!!.single().itemBytes)
                    assertTrue(repository.releaseChest(owner, 1, lease).get(30, TimeUnit.SECONDS))
                }
            }
        }
        DatabaseFixture.sqlite(file).use { db ->
            val versions = db.dsl.fetch("SELECT version FROM flyway_schema_history WHERE success = 1")
                .map { it.get(0, String::class.java) }
            assertTrue("4" in versions, "Applied versions: $versions")
            assertEquals(0, db.count("chest_recovery"))
        }
    }

    private fun upgradeWithoutHistory(version: Int) {
        DatabaseFixture.sqlite(file).use {
            it.migrate(version)
            it.seed()
        }
        assertUpgradeKeepsContents()
    }

    @Test
    fun `a version 1 database without a history is upgraded`() = upgradeWithoutHistory(1)

    @Test
    fun `a version 2 database without a history is upgraded`() = upgradeWithoutHistory(2)

    @Test
    fun `a version 3 database without a history is upgraded`() = upgradeWithoutHistory(3)

    @Test
    fun `a version 2 database with a history is upgraded`() {
        Flyway.configure()
            .dataSource("jdbc:sqlite:${file.toAbsolutePath()}", null, null)
            .locations("classpath:db/migration/sqlite")
            .target("2")
            .load()
            .migrate()
        DatabaseFixture.sqlite(file).use { it.seed() }
        assertUpgradeKeepsContents()
    }
}
