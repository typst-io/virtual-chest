package dev.entree.vchest.cmd

import dev.entree.vchest.*
import dev.entree.vchest.api.ChestOpenEvent
import dev.entree.vchest.dbms.ChestRepository
import dev.entree.vchest.dbms.JDBCChestRepository
import dev.entree.vchest.dbms.RecoveryResult
import dev.entree.vchest.session.ChestSessions
import dev.entree.vchest.session.OpenResult
import io.typst.command.Argument
import io.typst.command.Command
import io.typst.command.CommandCancellationException
import io.typst.command.StandardArguments.intArg
import io.typst.command.StandardArguments.strArg
import io.typst.command.bukkit.BukkitArguments.playerArg
import io.typst.command.bukkit.BukkitCommandConfig
import io.typst.command.bukkit.BukkitCommandHelp
import io.typst.command.bukkit.BukkitCommands
import io.typst.command.bukkit.BukkitControlFlows.getPlayerOrThrow
import io.typst.command.kotlin.command
import io.typst.command.kotlin.commandMap
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import org.jooq.SQLDialect
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Level

sealed interface ChestCommand {
    data class OpenChest(val numO: Optional<Int>) : ChestCommand
    data class OpenChestOthers(val player: Player, val num: Int) : ChestCommand
    data class DataMigration(val dataType: String) : ChestCommand
    data class Recovery(val player: Player, val recoveryIdO: Optional<String>) : ChestCommand

    companion object {
        private const val CLOSE_ALL_TIMEOUT_SECONDS: Long = 30

        val dataSourceTypeArg: Argument<String> = strArg.withName("type").withTabCompletes {
            listOf("sqlite", "mysql")
        }
        val node: Command<ChestCommand> = commandMap(
            "open" to command(::OpenChestOthers, playerArg, intArg.withName("num"))
                .withPermission(ChestPlugin.perm),
            "migration" to command(::DataMigration, dataSourceTypeArg).withPermission(ChestPlugin.perm),
            "recovery" to command(::Recovery, playerArg, strArg.withName("recoveryId").asOptional())
                .withPermission(ChestPlugin.perm)
        ).withFallback(command(::OpenChest, intArg.withName("num").asOptional()))
        val nodeKr: Command<ChestCommand> = commandMap(
            "열기" to command(::OpenChestOthers, playerArg, intArg.withName("번호"))
                .withPermission(ChestPlugin.perm),
            "데이터이전" to command(::DataMigration, dataSourceTypeArg).withPermission(ChestPlugin.perm),
            "복구" to command(::Recovery, playerArg, strArg.withName("복구ID").asOptional())
                .withPermission(ChestPlugin.perm)
        ).withFallback(command(::OpenChest, intArg.withName("번호").asOptional()))

        fun getDialectOrThrow(xs: String): SQLDialect {
            return if (xs == "sqlite") {
                SQLDialect.SQLITE
            } else if (xs == "mysql") {
                SQLDialect.MYSQL
            } else throw CommandCancellationException("§cUnknown database type. Available: sqlite, mysql")
        }

        fun register(plugin: JavaPlugin) {
            val cmdConfig = BukkitCommandConfig.empty.withFormatter { help ->
                val newHelp = if (chestPlugin.pluginConfig.overrideLocale.isNotEmpty()) {
                    help.withLanguage(chestPlugin.pluginConfig.overrideLocale)
                } else {
                    help
                }
                BukkitCommandHelp.format(newHelp)
            }
            BukkitCommands.registerPrime("vc", node, ::execute, { _, _ -> emptyList<String>() }, cmdConfig, plugin)
            BukkitCommands.registerPrime("창고", nodeKr, ::execute, { _, _ -> emptyList<String>() }, cmdConfig, plugin)
        }

        /**
         * Opens a chest and completes with whether it was shown. The future never fails: the cause of a failure
         * is logged and the viewer is told about it. Use [ChestSessions.open] to tell the results apart.
         *
         * Main thread only. The target must be online.
         */
        fun openChest(ctx: OpenChestContext): CompletableFuture<Boolean> {
            return chestPlugin.sessions.open(ctx).thenApply { it == OpenResult.OPENED }
        }

        /** The chest is always read from the current repository of the plugin, not from [repository]. */
        @Suppress("UNUSED_PARAMETER")
        @Deprecated("Use openChest(OpenChestContext) instead.")
        fun openChest(viewer: Player, target: Player, num: Int, repository: ChestRepository) {
            openChest(OpenChestContext(viewer, num, target))
        }

        /**
         * Fires [ChestOpenEvent] event. Returns false if the chest is already known not to open.
         *
         * The chest is always read from the current repository of the plugin, not from [repository].
         */
        @Suppress("UNUSED_PARAMETER")
        @Deprecated("Use openChest(OpenChestContext) instead.")
        fun openChest(player: Player, num: Int, repository: ChestRepository): Boolean {
            return openChest(OpenChestContext(player, num)).getNow(true)
        }

        fun execute(sender: CommandSender, x: ChestCommand) {
            when (x) {
                is OpenChest -> {
                    val num = x.numO.orElse(1)
                    val player = getPlayerOrThrow(sender)
                    requireValidNum(num)
                    val perm = "virtualchest.chest.${num}"
                    if (!player.hasPermission(perm)) {
                        throw CommandCancellationException(
                            chestPlugin.pluginConfig.noPermissionMessage.replace(
                                "%perm%",
                                perm
                            ).colorize()
                        )
                    }
                    openByCommand(OpenChestContext(player, num))
                }

                is DataMigration -> migrate(sender, x.dataType)

                is OpenChestOthers -> {
                    val player = getPlayerOrThrow(sender)
                    requireValidNum(x.num)
                    openByCommand(OpenChestContext(player, x.num, x.player))
                }

                is Recovery -> {
                    if (x.recoveryIdO.isPresent) {
                        restoreRecovery(sender, x.player, x.recoveryIdO.get())
                    } else {
                        listRecovery(sender, x.player)
                    }
                }
            }
        }

        private fun requireValidNum(num: Int) {
            if (num < 1) throw CommandCancellationException(ChestSessions.INVALID_NUM_MESSAGE)
        }

        private fun openByCommand(ctx: OpenChestContext) {
            chestPlugin.sessions.open(ctx).thenAcceptSync {
                if (it == OpenResult.CANCELLED) {
                    ctx.viewer.sendMessage("§cCancelled by the system.")
                }
            }
        }

        private fun migrate(sender: CommandSender, dataType: String) {
            val plugin = chestPlugin
            getDialectOrThrow(dataType)
            if (plugin.pluginConfig.dbProtocol == dataType) {
                throw CommandCancellationException("§cCannot migration from the same db type: $dataType")
            }
            if (plugin.sessions.migrating) {
                throw CommandCancellationException("§cA migration is already running.")
            }
            val targetCtx = plugin.getJDBCContext(plugin.pluginConfig.copy(dbProtocol = dataType))
            val source = plugin.repository
            val leaseSeconds = plugin.timeoutSecond
            plugin.sessions.migrating = true
            try {
                sender.sendMessage("§eMigration to $dataType started. Chests cannot be opened until it ends.")
                plugin.sessions.closeAll()
                    .completeOnTimeout(false, CLOSE_ALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .flatMap { closed ->
                        check(closed) { "Some chests could not be saved and closed" }
                        source.getWholeSnapshot().thenCombine(source.countUnmigrated()) { snapshot, unmigrated ->
                            snapshot to unmigrated
                        }
                    }
                    .thenApplyAsync({ (snapshot, unmigrated) ->
                        JDBCChestRepository.create(plugin, targetCtx, leaseSeconds).use { target ->
                            target.setWholeSnapshot(snapshot).get()
                        }
                        unmigrated
                    }, plugin.ioExecutor)
                    .thenAcceptSyncPrime { result ->
                        plugin.sessions.migrating = false
                        reportMigration(sender, dataType, result)
                    }
            } catch (ex: Throwable) {
                plugin.sessions.migrating = false
                throw ex
            }
        }

        private fun reportMigration(sender: CommandSender, dataType: String, result: Result<Int>) {
            val logger = chestPlugin.logger
            val failure = result.exceptionOrNull()
            if (failure != null) {
                logger.log(Level.SEVERE, "Migration to $dataType failed", failure)
                sender.sendMessage("§cMigration to $dataType failed: ${failure.message ?: failure}")
                return
            }
            logger.info("migration done!")
            sender.sendMessage("migration done!")
            sender.sendMessage(
                "§eSet dbProtocol to $dataType in config.yml to use the new database. " +
                        "Changes made before that are not copied."
            )
            val unmigrated = result.getOrThrow()
            if (unmigrated > 0) {
                val message = "$unmigrated slot(s) of expired chests were not copied and remain in the old database."
                logger.warning(message)
                sender.sendMessage("§e$message")
            }
        }

        private fun listRecovery(sender: CommandSender, target: Player) {
            val name = target.name
            chestPlugin.repository.listRecovery(target.uniqueId).thenAcceptSyncPrime { result ->
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    chestPlugin.logger.log(Level.SEVERE, "Could not list the recovery records of $name", failure)
                    sender.sendMessage("§cCould not read the recovery records. See the server log.")
                    return@thenAcceptSyncPrime
                }
                val records = result.getOrThrow()
                if (records.isEmpty()) {
                    sender.sendMessage("§e$name has no items to recover.")
                    return@thenAcceptSyncPrime
                }
                sender.sendMessage("§eItems kept for $name:")
                for (record in records) {
                    sender.sendMessage(
                        "§f${record.recoveryId}§7 - chest #${record.chestNum}, " +
                                "${record.slotCount} slot(s), kept since ${record.movedAt}"
                    )
                }
                sender.sendMessage(
                    "§cIf the player took these items out before the server crashed, restoring them duplicates them."
                )
            }
        }

        private fun restoreRecovery(sender: CommandSender, target: Player, idText: String) {
            val recoveryId = try {
                UUID.fromString(idText)
            } catch (_: IllegalArgumentException) {
                throw CommandCancellationException("§cInvalid recovery id: $idText")
            }
            if (chestPlugin.sessions.migrating) {
                throw CommandCancellationException("§cItems cannot be restored during a migration.")
            }
            val description = "recovery $recoveryId of ${target.name} (${target.uniqueId}), requested by ${sender.name}"
            chestPlugin.repository.restoreRecovery(target.uniqueId, recoveryId).thenAcceptSyncPrime { result ->
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    chestPlugin.logger.log(Level.SEVERE, "Failed: $description", failure)
                    sender.sendMessage("§cCould not restore the items. See the server log, then check the list again.")
                    return@thenAcceptSyncPrime
                }
                val outcome = result.getOrThrow()
                chestPlugin.logger.info("$outcome: $description")
                sender.sendMessage(
                    when (outcome) {
                        RecoveryResult.RESTORED -> "§aThe items were put back into the chest."
                        RecoveryResult.NOT_FOUND -> "§cThere is no such recovery record for this player."
                        RecoveryResult.CHEST_IN_USE ->
                            "§cThe chest is in use. Close it and try again. " +
                                    "After a crash, open and close it once first."

                        RecoveryResult.CHEST_NOT_EMPTY -> "§cThe chest is not empty. Empty it and try again."
                    }
                )
            }
        }
    }
}
