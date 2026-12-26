package dev.entree.vchest

import dev.entree.vchest.cmd.ChestCommand
import dev.entree.vchest.dbms.ChestRecovery
import dev.entree.vchest.dbms.RecoveryResult
import dev.entree.vchest.support.PluginTestScope
import io.typst.command.CommandCancellationException
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.*
import java.sql.SQLException
import java.time.LocalDateTime
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.logging.Level

class RecoveryCommandTest {
    private val recoveryId = UUID.randomUUID()

    private fun messagesOf(player: Player): List<String> = mutableListOf<String>().also { messages ->
        doAnswer { messages += it.getArgument<String>(0); null }.`when`(player).sendMessage(anyString())
    }

    private fun restore(answer: CompletableFuture<RecoveryResult>): String = PluginTestScope().use { scope ->
        val operator = scope.player()
        val target = scope.player()
        val messages = messagesOf(operator)
        // The target is a mock too, so it must not be called while the stubbing is unfinished.
        val targetId = target.uniqueId
        doReturn(answer).`when`(scope.repository).restoreRecovery(targetId, recoveryId)
        ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.of(recoveryId.toString())))
        messages.single()
    }

    @Test
    fun `every outcome of a recovery is reported`() {
        val messages = RecoveryResult.values().associateWith { restore(CompletableFuture.completedFuture(it)) }
        assertTrue(messages.getValue(RecoveryResult.RESTORED).startsWith("§a"))
        assertTrue((messages - RecoveryResult.RESTORED).values.all { it.startsWith("§c") }, "$messages")
        assertEquals(messages.size, messages.values.toSet().size, "The outcomes must be distinguishable: $messages")
    }

    @Test
    fun `a failed recovery is not reported as a success`() {
        assertTrue(restore(CompletableFuture.failedFuture(SQLException("simulated outage"))).startsWith("§c"))
    }

    @Test
    fun `nothing is restored for an invalid id or during a migration`() {
        PluginTestScope().use { scope ->
            val operator = scope.player()
            val target = scope.player()
            assertThrows(CommandCancellationException::class.java) {
                ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.of("not-an-id")))
            }
            scope.plugin.sessions.migrating = true
            assertThrows(CommandCancellationException::class.java) {
                ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.of(recoveryId.toString())))
            }
            verifyNoInteractions(scope.repository)
        }
    }

    @Test
    fun `listing recovery records shows each record and the duplication warning`() {
        PluginTestScope().use { scope ->
            val operator = scope.player()
            val target = scope.player()
            val targetId = target.uniqueId
            val messages = messagesOf(operator)
            val movedAt = LocalDateTime.of(2026, 1, 2, 3, 4, 5)
            val records = listOf(ChestRecovery(recoveryId, chestNum = 2, slotCount = 3, movedAt = movedAt))
            doReturn(CompletableFuture.completedFuture(records)).`when`(scope.repository).listRecovery(targetId)

            ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.empty()))

            assertEquals(3, messages.size, "Unexpected messages: $messages")
            assertTrue("player" in messages[0], messages[0])
            assertAll(
                { assertTrue(recoveryId.toString() in messages[1], messages[1]) },
                { assertTrue("chest #2" in messages[1], messages[1]) },
                { assertTrue("3 slot(s)" in messages[1], messages[1]) },
                { assertTrue(movedAt.toString() in messages[1], messages[1]) }
            )
            assertTrue(messages[2].startsWith("§c") && "duplicates" in messages[2], messages[2])
        }
    }

    @Test
    fun `listing recovery records reports an empty list and failures`() {
        PluginTestScope().use { scope ->
            val operator = scope.player()
            val target = scope.player()
            val targetId = target.uniqueId
            val messages = messagesOf(operator)
            doReturn(CompletableFuture.completedFuture(emptyList<ChestRecovery>()))
                .`when`(scope.repository).listRecovery(targetId)

            ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.empty()))
            assertEquals(1, messages.size, "Unexpected messages: $messages")
            assertTrue("no items to recover" in messages.single(), messages.single())
        }

        PluginTestScope().use { scope ->
            val operator = scope.player()
            val target = scope.player()
            val targetId = target.uniqueId
            val messages = messagesOf(operator)
            doReturn(CompletableFuture.failedFuture<List<ChestRecovery>>(SQLException("simulated outage")))
                .`when`(scope.repository).listRecovery(targetId)

            ChestCommand.execute(operator, ChestCommand.Recovery(target, Optional.empty()))
            assertEquals(1, messages.size, "Unexpected messages: $messages")
            assertTrue(messages.single().startsWith("§c"), messages.single())
            assertTrue(scope.logs.any { it.level == Level.SEVERE })
        }
    }
}
