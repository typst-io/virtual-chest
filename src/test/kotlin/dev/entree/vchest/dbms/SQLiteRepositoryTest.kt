package dev.entree.vchest.dbms

import com.zaxxer.hikari.HikariDataSource
import dev.entree.vchest.JDBCContext
import dev.entree.vchest.JDBCUtils
import dev.entree.vchest.OpenChestContext
import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.support.DatabaseFixture
import dev.entree.vchest.support.PluginTestScope
import org.bukkit.inventory.ItemStack
import org.jooq.SQLDialect
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.`when`
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/** Uses the production connection settings, migrations and executor, unlike DatabaseFixture. */
class SQLiteRepositoryTest {
    @TempDir lateinit var directory: Path

    private fun PluginTestScope.repository(): ChestRepository = JDBCChestRepository.create(
        plugin, JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "repository", directory.toFile())
    )

    private fun PluginTestScope.namedPlayer(): UUID {
        val player = player()
        `when`(player.name).thenReturn("owner")
        return player.uniqueId
    }

    private fun <A> CompletableFuture<A>.await(): A = get(30, TimeUnit.SECONDS)

    @Test
    fun `a chest saved through the real repository survives a restart`() {
        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            scope.repository().use { repository ->
                val lease = UUID.randomUUID()
                assertEquals(emptyList<SlotDAO>(), repository.fetchChest(owner, 1, lease).await())
                assertNull(repository.fetchChest(owner, 1, UUID.randomUUID()).await(), "The chest must be locked")
                val saved = repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(42)), lease).await()
                assertTrue(saved.isNotEmpty())
            }
            assertTrue(directory.resolve("repository.db").toFile().isFile, "The database must be in the given folder")
            scope.repository().use { restarted ->
                val slots = restarted.fetchChest(owner, 1, UUID.randomUUID()).await()
                assertArrayEquals(byteArrayOf(42), slots!!.single().itemBytes)
            }
        }
    }

    @Test
    fun `a chest that could not be shown keeps its contents and leaves no recovery record`() {
        PluginTestScope(queued = true).use { scope ->
            val owner = scope.namedPlayer()
            scope.repository().use { repository ->
                scope.plugin.repository = repository
                val lease = UUID.randomUUID()
                assertNotNull(repository.fetchChest(owner, 1, lease).await())
                repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(42)), lease).await()

                mockStatic(ItemStack::class.java).use { items ->
                    items.`when`<ItemStack> { ItemStack.deserializeBytes(any(ByteArray::class.java)) }
                        .thenThrow(IllegalStateException("simulated unreadable item"))
                    val opening = ChestCommand.openChest(OpenChestContext(scope.players.getValue(owner), 1))
                    scope.drainUntil("the chest is released") {
                        opening.isDone && scope.plugin.sessions.all.isEmpty()
                    }
                    assertFalse(opening.join())
                }
                val slots = repository.fetchChest(owner, 1, UUID.randomUUID()).await()
                assertArrayEquals(byteArrayOf(42), slots!!.single().itemBytes)
            }
        }
        DatabaseFixture.sqlite(directory.resolve("repository.db")).use { assertEquals(0, it.count("chest_recovery")) }
    }

    @Test
    fun `a normal shutdown stores the open chest and leaves no recovery record`() {
        PluginTestScope(queued = true).use { scope ->
            val owner = scope.namedPlayer()
            scope.repository().use { repository ->
                scope.plugin.repository = repository
                val opening = ChestCommand.openChest(OpenChestContext(scope.players.getValue(owner), 1))
                scope.drainUntil("the chest is open") { opening.isDone }
                assertTrue(opening.join())
                scope.inventories.single().setItem(0, scope.item(byteArrayOf(42)))
                scope.receivesEvents = false
                scope.plugin.onDisable()
            }
            scope.repository().use { restarted ->
                val slots = restarted.fetchChest(owner, 1, UUID.randomUUID()).await()
                assertArrayEquals(byteArrayOf(42), slots!!.single().itemBytes)
            }
        }
        DatabaseFixture.sqlite(directory.resolve("repository.db")).use { assertEquals(0, it.count("chest_recovery")) }
    }

    @Test
    fun `a save that outlasts the close is still stored and then frees the file`() {
        val file = directory.resolve("repository.db")
        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            val repository = scope.repository()
            val lease = UUID.randomUUID()
            assertNotNull(repository.fetchChest(owner, 1, lease).await())
            val saving = DatabaseFixture.sqlite(file).use { other ->
                // The save now waits for this writer, for less than its busy timeout of five seconds.
                other.dsl.execute("BEGIN IMMEDIATE")
                val saving = repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(42)), lease)
                repository.close(Duration.ofSeconds(1))
                assertFalse(saving.isDone, "The save must still be running when the close times out")
                other.dsl.execute("COMMIT")
                saving
            }
            assertTrue(saving.await().isNotEmpty())
        }
        // Windows refuses to rename a file that is still open.
        val moved = directory.resolve("moved.db")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            try {
                Files.move(file, moved)
                break
            } catch (ex: IOException) {
                if (System.nanoTime() >= deadline) throw ex
                Thread.sleep(50)
            }
        }
        DatabaseFixture.sqlite(moved).use { assertArrayEquals(byteArrayOf(42), it.slotBytes()) }
    }

    @Test
    fun `concurrent opens through separate pools give exactly one lease`() {
        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            scope.repository().use { first ->
                scope.repository().use { second ->
                    val opens = (1..8).map { index ->
                        (if (index % 2 == 0) first else second).fetchChest(owner, 1, UUID.randomUUID())
                    }
                    val results = opens.map { it.await() }
                    assertEquals(1, results.count { it != null }, "Exactly one session may hold the chest")
                }
            }
        }
    }

    @Test
    fun `a save failure before commit is wrapped as ChestNotSavedException and leaves stored items intact`() {
        val file = directory.resolve("repository.db")
        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            scope.repository().use { repository ->
                val initialLease = UUID.randomUUID()
                assertNotNull(repository.fetchChest(owner, 1, initialLease).await())
                repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(1)), initialLease).await()

                val lease = UUID.randomUUID()
                assertNotNull(repository.fetchChest(owner, 1, lease).await())
                DatabaseFixture.sqlite(file).use {
                    it.dsl.execute(
                        "CREATE TRIGGER fail_slot_insert BEFORE INSERT ON slot " +
                                "BEGIN SELECT RAISE(ABORT, 'simulated failure before commit'); END"
                    )
                }

                val failure = assertThrows(ExecutionException::class.java) {
                    repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(2)), lease).await()
                }.cause
                assertInstanceOf(ChestNotSavedException::class.java, failure)
                assertTrue(
                    generateSequence(failure) { it.cause }.any { it.message?.contains("simulated failure before commit") == true }
                )
            }
        }
        DatabaseFixture.sqlite(file).use { assertArrayEquals(byteArrayOf(1), it.slotBytes()) }
    }

    @Test
    fun `a save failure after commit started is not wrapped as ChestNotSavedException and is not retried`() {
        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            val ctx = JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "repository", directory.toFile())
            val raw = JDBCUtils.getDataSource(ctx)
            JDBCUtils.initDatabase(raw, ctx.classLoader, ctx.protocol)
            val commits = AtomicInteger()
            val failCommit = AtomicBoolean(false)
            val dataSource = object : HikariDataSource() {
                override fun getConnection(): Connection {
                    val real = raw.connection
                    return Proxy.newProxyInstance(
                        Connection::class.java.classLoader,
                        arrayOf(Connection::class.java)
                    ) { _, method, args ->
                        if (method.name == "commit" && failCommit.get()) {
                            commits.incrementAndGet()
                            // Error code 5 is SQLITE_BUSY; once commit started, even a lock code must not retry.
                            throw SQLException("simulated commit failure", "HY000", 5)
                        }
                        try {
                            if (args == null) method.invoke(real) else method.invoke(real, *args)
                        } catch (ex: InvocationTargetException) {
                            throw ex.targetException
                        }
                    } as Connection
                }

                override fun close() = raw.close()
            }

            JDBCChestRepository(scope.plugin, dataSource, SQLDialect.SQLITE, 60).use { repository ->
                val lease = UUID.randomUUID()
                assertNotNull(repository.fetchChest(owner, 1, lease).await())
                failCommit.set(true)
                val failure = assertThrows(ExecutionException::class.java) {
                    repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(42)), lease).await()
                }.cause
                assertFalse(failure is ChestNotSavedException, "An uncertain commit must not report ChestNotSavedException")
                assertEquals(1, commits.get(), "A save whose commit started must not be retried")
                assertTrue(
                    generateSequence(failure) { it.cause }.any { it.message?.contains("simulated commit failure") == true }
                )
            }
        }
    }

    @Test
    fun `close timeout lets an active interruptible save finish while rejecting queued saves`() {
        val file = directory.resolve("repository.db")
        val saveStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val blockNextConnection = AtomicBoolean(false)

        PluginTestScope().use { scope ->
            val owner = scope.namedPlayer()
            val ctx = JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "repository", directory.toFile())
            val raw = JDBCUtils.getDataSource(ctx)
            JDBCUtils.initDatabase(raw, ctx.classLoader, ctx.protocol)
            val dataSource = object : HikariDataSource() {
                override fun getConnection(): Connection {
                    if (blockNextConnection.compareAndSet(true, false)) {
                        saveStarted.countDown()
                        try {
                            assertTrue(allowFinish.await(30, TimeUnit.SECONDS))
                        } catch (ex: InterruptedException) {
                            interrupted.set(true)
                            Thread.currentThread().interrupt()
                            throw SQLException("interrupted while saving", ex)
                        }
                    }
                    return raw.connection
                }

                override fun close() = raw.close()
            }

            val repository = JDBCChestRepository(scope.plugin, dataSource, SQLDialect.SQLITE, 60)
            val lease1 = UUID.randomUUID()
            val lease2 = UUID.randomUUID()
            assertNotNull(repository.fetchChest(owner, 1, lease1).await())
            assertNotNull(repository.fetchChest(owner, 2, lease2).await())

            blockNextConnection.set(true)
            val runningSave = repository.upsertChest(owner, 1, mapOf(0 to byteArrayOf(11)), lease1)
            try {
                assertTrue(saveStarted.await(10, TimeUnit.SECONDS))
                val queuedSave = repository.upsertChest(owner, 2, mapOf(0 to byteArrayOf(22)), lease2)

                repository.close(Duration.ofMillis(200))

                // Immediately after timeout: queued work is rejected, while the active save is still waiting un-interrupted.
                assertTrue(queuedSave.isDone, "Queued work must fail immediately after close times out")
                val queuedFailure = assertThrows(ExecutionException::class.java) { queuedSave.await() }.cause
                assertInstanceOf(ChestNotSavedException::class.java, queuedFailure)
                assertInstanceOf(RejectedExecutionException::class.java, queuedFailure!!.cause)
                assertFalse(runningSave.isDone, "The running save must not be interrupted by close timeout")
            } finally {
                allowFinish.countDown()
            }
            assertTrue(runningSave.await().isNotEmpty())
            assertFalse(interrupted.get(), "The database worker must not be interrupted")
        }

        // Wait until whenTerminated closes the pool and frees the file handle on Windows.
        val moved = directory.resolve("moved-after-low1.db")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            try {
                Files.move(file, moved)
                break
            } catch (ex: IOException) {
                if (System.nanoTime() >= deadline) throw ex
                Thread.sleep(50)
            }
        }
        DatabaseFixture.sqlite(moved).use { assertArrayEquals(byteArrayOf(11), it.slotBytes()) }
    }
}
