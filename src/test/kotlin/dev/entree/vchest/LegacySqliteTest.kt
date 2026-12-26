package dev.entree.vchest

import dev.entree.vchest.dbms.JDBCChestRepository
import dev.entree.vchest.support.DatabaseFixture
import dev.entree.vchest.support.PluginTestScope
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Older versions stored the database in the working directory, under the URL-encoded path of the real file. */
class LegacySqliteTest {
    @TempDir lateinit var directory: Path

    private val owner = UUID.randomUUID()
    private lateinit var workingDir: Path
    private lateinit var target: Path
    private lateinit var legacy: Path

    @BeforeEach
    fun setUp() {
        workingDir = Files.createDirectory(directory.resolve("w"))
        target = directory.resolve("d").resolve("chest.db").toAbsolutePath()
        legacy = workingDir.resolve(encode(target))
    }

    private fun encode(path: Path): String = URLEncoder.encode(path.toString(), StandardCharsets.UTF_8)

    private fun createDatabase(path: Path, item: Byte? = null) {
        Files.createDirectories(path.parent)
        DatabaseFixture.sqlite(path).use { db ->
            db.migrate(2)
            if (item != null) {
                db.seedPlayer(owner)
                db.putChest(1, 1, byteArrayOf(item))
            }
        }
    }

    private fun storedItem(path: Path): ByteArray? = DatabaseFixture.sqlite(path).use { it.slotBytes() }

    private fun migrate() = JDBCUtils.migrateLegacySqlite(workingDir, target.toFile())

    private fun assertRefusedWithoutChanges() {
        val files = listOf(legacy, target).filter(Files::exists)
        val before = files.map(Files::readAllBytes)
        val failure = assertThrows(IllegalStateException::class.java) { migrate() }
        for ((file, bytes) in files.zip(before)) {
            assertArrayEquals(bytes, Files.readAllBytes(file), "$file was changed")
            assertTrue(failure.message!!.contains(file.toString()), "$file is not mentioned: ${failure.message}")
        }
    }

    @Test
    fun `nothing happens without old data`() {
        migrate()
        assertFalse(Files.exists(target))
        Files.createFile(legacy)
        migrate()
        assertFalse(Files.exists(target))
        assertTrue(Files.exists(legacy))
    }

    @Test
    fun `an old database is moved and kept as a backup`() {
        createDatabase(legacy, 42)
        // Left behind by an interrupted attempt.
        Files.createDirectories(target.parent)
        val temporary = target.resolveSibling("chest.db.migrating")
        Files.write(temporary, byteArrayOf(1, 2, 3))

        migrate()
        assertArrayEquals(byteArrayOf(42), storedItem(target))
        assertFalse(Files.exists(legacy))
        assertFalse(Files.exists(temporary))
        assertArrayEquals(byteArrayOf(42), storedItem(legacy.resolveSibling("${legacy.fileName}.migrated")))
    }

    @Test
    fun `changes that are only in the write-ahead log are moved too`() {
        val source = directory.resolve("s.db")
        createDatabase(source)
        DatabaseFixture.sqlite(source).use { db ->
            db.connection.createStatement().use {
                it.execute("PRAGMA journal_mode = WAL")
                it.execute("PRAGMA wal_autocheckpoint = 0")
            }
            db.seedPlayer(owner)
            db.putChest(1, 1, byteArrayOf(42))
            // What a crash leaves on the disk.
            Files.copy(source, legacy)
            Files.copy(directory.resolve("s.db-wal"), workingDir.resolve("${legacy.fileName}-wal"))
        }
        assertTrue(Files.size(workingDir.resolve("${legacy.fileName}-wal")) > 0)
        migrate()
        assertArrayEquals(byteArrayOf(42), storedItem(target))
    }

    @Test
    fun `an existing database with data is never overwritten`() {
        createDatabase(legacy, 1)
        createDatabase(target, 2)
        migrate()
        assertArrayEquals(byteArrayOf(1), storedItem(legacy))
        assertArrayEquals(byteArrayOf(2), storedItem(target))
    }

    @Test
    fun `an empty database is used if the old one is empty too`() {
        createDatabase(legacy)
        createDatabase(target)
        assertDoesNotThrow { migrate() }
        assertTrue(Files.exists(legacy))
    }

    @Test
    fun `a database without rows does not hide old data`() {
        createDatabase(legacy, 42)
        createDatabase(target)
        assertRefusedWithoutChanges()
    }

    @Test
    fun `an empty file does not hide old data`() {
        createDatabase(legacy, 42)
        Files.createDirectories(target.parent)
        Files.createFile(target)
        assertRefusedWithoutChanges()
    }

    @Test
    fun `a database without tables does not hide old data`() {
        createDatabase(legacy, 42)
        Files.createDirectories(target.parent)
        DatabaseFixture.sqlite(target).use { it.dsl.execute("CREATE TABLE unrelated (id INTEGER)") }
        assertRefusedWithoutChanges()
    }

    @Test
    fun `the database of a relocated server is reported`() {
        val relocated = workingDir.resolve(encode(directory.resolve("old").resolve("chest.db").toAbsolutePath()))
        createDatabase(relocated, 42)
        val failure = assertThrows(IllegalStateException::class.java) { migrate() }
        assertTrue(failure.message!!.contains(relocated.toString()), failure.message)
        assertTrue(failure.message!!.contains(target.toString()), failure.message)
        assertFalse(Files.exists(target))
        assertArrayEquals(byteArrayOf(42), storedItem(relocated))
    }

    @Test
    fun `a failed move keeps the old database and can be repeated`() {
        createDatabase(legacy, 42)
        val before = Files.readAllBytes(legacy)
        Files.createFile(target.parent) // A file where the folder should be
        assertThrows(IllegalStateException::class.java) { migrate() }
        assertArrayEquals(before, Files.readAllBytes(legacy))

        Files.delete(target.parent)
        migrate()
        assertArrayEquals(byteArrayOf(42), storedItem(target))
    }

    @Test
    fun `a damaged old database stops the start`() {
        Files.write(legacy, ByteArray(4096) { 1 })
        assertRefusedWithoutChanges()
        assertFalse(Files.exists(target))
    }

    @Test
    fun `creating the repository uses the old data from the working directory`() {
        val oldFile = Path.of("").toAbsolutePath().resolve(encode(target))
        val backup = oldFile.resolveSibling("${oldFile.fileName}.migrated")
        try {
            createDatabase(oldFile, 42)
            PluginTestScope().use { scope ->
                val context = JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "chest", target.parent.toFile())
                JDBCChestRepository.create(scope.plugin, context).use { repository ->
                    val slots = repository.fetchChest(owner, 1, UUID.randomUUID()).get(30, TimeUnit.SECONDS)
                    assertArrayEquals(byteArrayOf(42), slots!!.single().itemBytes)
                }
            }
            assertTrue(Files.exists(backup))
        } finally {
            Files.deleteIfExists(oldFile)
            Files.deleteIfExists(backup)
        }
    }
}
