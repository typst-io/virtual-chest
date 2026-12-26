package dev.entree.vchest.session

import dev.entree.vchest.*
import dev.entree.vchest.api.ChestOpenEvent
import dev.entree.vchest.dbms.*
import dev.entree.vchest.inventory.InventoryEngine
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/**
 * Every chest this server currently holds a lease for, by lease id.
 *
 * Main thread only. Database threads receive nothing but immutable bytes.
 */
class ChestSessions(private val plugin: ChestPlugin) {
    /** One call of [open], which may have to wait for an earlier session to be saved. */
    private class OpenRequest(val ctx: OpenChestContext) {
        val result: CompletableFuture<OpenResult> = CompletableFuture()

        /** Set on quit, because a [Player] that rejoined looks online through its old object too. */
        var viewerLeft: Boolean = false
        val isViewerGone: Boolean get() = viewerLeft || !ctx.viewer.isOnline
    }

    private val sessions = linkedMapOf<UUID, ChestSession>()
    private val requests = linkedSetOf<OpenRequest>()
    private val closeAllResults = mutableListOf<CompletableFuture<Boolean>>()

    /** Repositories with a renewal request that has not finished. */
    private val renewing = mutableSetOf<ChestRepository>()

    /** Replaced repositories that are still waiting to be closed. */
    private val retired = linkedSetOf<ChestRepository>()

    /** While true, no chest can be opened. */
    var migrating: Boolean = false

    /** True once [shutdown] was called. */
    var isShutdown: Boolean = false
        private set

    /** A copy, so that callers may change sessions while iterating. */
    val all: List<ChestSession> get() = sessions.values.toList()

    private val leaseNanos: Long
        get() = TimeUnit.SECONDS.toNanos(plugin.timeoutSecond.coerceAtLeast(ChestPlugin.MIN_LEASE_SECONDS).toLong())

    private val retryNanos: Long get() = if (isShutdown) SHUTDOWN_RETRY_NANOS else RETRY_NANOS

    fun find(owner: UUID, num: Int): ChestSession? =
        sessions.values.find { it.owner == owner && it.num == num }

    fun isUsed(repository: ChestRepository): Boolean = sessions.values.any { it.repository === repository }

    // region open
    /**
     * Opens a chest. The returned future never fails; the viewer was already told about every result
     * except [OpenResult.CANCELLED].
     */
    fun open(ctx: OpenChestContext): CompletableFuture<OpenResult> {
        val request = OpenRequest(ctx)
        requests += request
        guarded(request) {
            when {
                ctx.num < 1 -> finish(request, OpenResult.FAILED, INVALID_NUM_MESSAGE)
                isShutdown -> finish(request, OpenResult.FAILED)
                migrating -> finish(request, OpenResult.LOCKED)
                ctx.isOwnerPlayer && isCancelledByEvent(ctx) -> finish(request, OpenResult.CANCELLED)
                else -> openOrWait(request)
            }
        }
        return request.result
    }

    private fun isCancelledByEvent(ctx: OpenChestContext): Boolean {
        val event = ChestOpenEvent(ctx.num, ctx.viewer)
        Bukkit.getPluginManager().callEvent(event)
        return event.isCancelled
    }

    private fun openOrWait(request: OpenRequest) {
        val ctx = request.ctx
        val previous = find(ctx.target.uniqueId, ctx.num) ?: return fetch(request)
        val isOperator = ctx.viewer.hasPermission(ChestPlugin.perm)
        val isViewer = ctx.viewer.uniqueId == previous.viewer
        if (!isOperator && !isViewer && !ctx.isOwnerPlayer) return finish(request, OpenResult.LOCKED)
        when (previous.state) {
            SessionState.OPENING, SessionState.RELEASING, SessionState.LOST -> finish(request, OpenResult.LOCKED)
            SessionState.SAVING -> waitForSave(previous, request)
            SessionState.OPEN -> {
                // Even the owner may not take the chest away from an operator.
                if (!isOperator && !isViewer) return finish(request, OpenResult.LOCKED)
                waitForSave(previous, request)
                closeAndSave(previous)
            }

            SessionState.FAILED -> {
                if (previous.frozenItems == null) {
                    reopen(previous, request)
                } else {
                    waitForSave(previous, request)
                    save(previous)
                }
            }
        }
    }

    /** Fetches the chest again, but only after the save of [previous] has finished. */
    private fun waitForSave(previous: ChestSession, request: OpenRequest) {
        previous.saveWaiters.add { saved ->
            guarded(request) {
                when {
                    !saved || isShutdown || request.isViewerGone -> finish(request, OpenResult.FAILED)
                    // Somebody else may have been waiting for the same save.
                    migrating || find(previous.owner, previous.num) != null -> finish(request, OpenResult.LOCKED)
                    else -> fetch(request)
                }
            }
        }
    }

    private fun fetch(request: OpenRequest) {
        val ctx = request.ctx
        val session = ChestSession(plugin.repository, ctx.target.uniqueId, ctx.num, ctx.viewer.uniqueId, ctx.onClose)
        val ownerName: String? = ctx.target.name
        sessions[session.leaseId] = session
        attempt {
            session.repository.fetchChest(session.owner, session.num, session.leaseId, ownerName)
        }.onMain { slots, failure ->
            if (sessions[session.leaseId] !== session) return@onMain
            when {
                failure != null -> {
                    severe("Could not load $session", failure)
                    // The lease may have been committed anyway.
                    giveBack(session)
                    finish(request, OpenResult.FAILED)
                }

                slots == null -> {
                    remove(session)
                    finish(request, OpenResult.LOCKED)
                }

                isShutdown || request.isViewerGone -> {
                    giveBack(session)
                    finish(request, OpenResult.FAILED)
                }

                migrating -> {
                    giveBack(session)
                    finish(request, OpenResult.LOCKED)
                }

                System.nanoTime() - session.fetchStartedNanos >= leaseNanos / 2 -> {
                    warning("Loading $session took too long; it was not opened")
                    giveBack(session)
                    finish(request, OpenResult.FAILED)
                }

                else -> show(session, request, slots)
            }
        }
    }

    private fun show(session: ChestSession, request: OpenRequest, slots: List<SlotDAO>) {
        val ctx = request.ctx
        val shown = try {
            prepare(session, ctx, slots) && display(session, ctx.viewer)
        } catch (ex: Throwable) {
            severe("Could not show $session", ex)
            false
        }
        // A listener may already have closed the inventory again, which started the save.
        if (session.state == SessionState.SAVING || session.state == SessionState.FAILED || sessions[session.leaseId] !== session) {
            finish(request, OpenResult.OPENED)
            return
        }
        if (!shown) {
            // First, so that the close event does not start a save.
            giveBack(session)
            closeGui(session)
            finish(request, OpenResult.FAILED)
            return
        }
        if (session.hiddenItems.isNotEmpty()) {
            tell(ctx.viewer, HIDDEN_ITEMS_MESSAGE.replace("%count%", session.hiddenItems.size.toString()))
        }
        finish(request, OpenResult.OPENED)
    }

    /** Builds the inventory, or returns false if a stored item cannot be read. */
    private fun prepare(session: ChestSession, ctx: OpenChestContext, slots: List<SlotDAO>): Boolean {
        val config = plugin.pluginConfig
        val row = config.chestSizeRow.coerceIn(1, 6)
        val items = linkedMapOf<Int, ItemStack>()
        val hidden = linkedMapOf<Int, ByteArray>()
        val unreadable = mutableListOf<Int>()
        var cause: Throwable? = null
        for (slot in slots) {
            val bytes = slot.itemBytes
            if (bytes.isEmpty()) continue
            if (slot.slot !in 0 until row * 9) {
                hidden[slot.slot] = bytes
                continue
            }
            try {
                val item: ItemStack? = ItemStack.deserializeBytes(bytes)
                // An item type unknown to the server is read as air; saving that would delete the item.
                if (item == null || item.type == Material.AIR) unreadable += slot.slot else items[slot.slot] = item
            } catch (ex: Throwable) {
                unreadable += slot.slot
                cause = cause ?: ex
            }
        }
        if (unreadable.isNotEmpty()) {
            severe("Could not read the items in slots $unreadable of $session; the stored items were not changed", cause)
            return false
        }
        val title = ctx.title.ifEmpty { config.chestTitle.replace("%num%", session.num.toString()).colorize() }
        session.initialItems = items
        session.hiddenItems = hidden
        session.inventory = InventoryEngine.createChest(session, title, row, items)
        return true
    }

    private fun display(session: ChestSession, viewer: Player): Boolean {
        val inventory = session.inventory ?: return false
        // Before showing it, so that a close during the call is saved like any other.
        session.moveTo(SessionState.OPEN)
        return viewer.openInventory(inventory) != null
    }

    /** Shows the inventory again that could not be serialized. */
    private fun reopen(session: ChestSession, request: OpenRequest) {
        val ctx = request.ctx
        val previousViewer = session.viewer
        session.viewer = ctx.viewer.uniqueId
        ctx.onClose?.let { session.onClose += it }
        val shown = try {
            display(session, ctx.viewer)
        } catch (ex: Throwable) {
            severe("Could not show $session", ex)
            false
        }
        if (!shown && session.state == SessionState.OPEN) {
            closeGuiAfterFailedReopen(session)
            session.viewer = previousViewer
            ctx.onClose?.let { session.onClose -= it }
            finish(request, OpenResult.FAILED)
            return
        }
        finish(request, OpenResult.OPENED)
    }

    private fun closeGuiAfterFailedReopen(session: ChestSession) {
        // Not OPEN any more, so the close event does not start a save.
        session.moveTo(SessionState.FAILED)
        closeGui(session)
    }

    /** Completes [request] once and tells the viewer why the chest did not open. */
    private fun finish(request: OpenRequest, result: OpenResult, failedMessage: String = OPEN_FAILED_MESSAGE) {
        if (!requests.remove(request)) return
        if (!request.isViewerGone) {
            when (result) {
                OpenResult.LOCKED ->
                    tell(request.ctx.viewer, plugin.pluginConfig.alreadyOpenedChestMessage.colorize())

                OpenResult.FAILED -> tell(request.ctx.viewer, failedMessage)
                OpenResult.OPENED, OpenResult.CANCELLED -> {}
            }
        }
        request.result.complete(result)
    }

    private fun guarded(request: OpenRequest, f: () -> Unit) {
        try {
            f()
        } catch (ex: Throwable) {
            severe("Error while opening chest #${request.ctx.num} of ${request.ctx.target.uniqueId}", ex)
            finish(request, OpenResult.FAILED)
        }
    }
    // endregion

    // region close and save
    /** Called for every close of a chest inventory; only the viewer of an open session matters. */
    fun onInventoryClosed(session: ChestSession, viewer: UUID) {
        if (session.state != SessionState.OPEN || session.viewer != viewer) return
        freezeAndSave(session)
    }

    fun onQuit(viewer: UUID) {
        requests.filter { it.ctx.viewer.uniqueId == viewer }.forEach { it.viewerLeft = true }
        all.filter { it.viewer == viewer && it.state == SessionState.OPEN }.forEach(::closeAndSave)
    }

    /** Starts the save before closing the GUI, because no close event arrives while the plugin is disabled. */
    private fun closeAndSave(session: ChestSession) {
        freezeAndSave(session)
        closeGui(session)
    }

    private fun freezeAndSave(session: ChestSession) {
        if (session.frozenItems == null) {
            val bytes = serialize(session)
            if (bytes == null) {
                session.moveTo(SessionState.FAILED)
                tellViewer(session, NOT_SERIALIZED_MESSAGE)
                notifySaveWaiters(session, false)
                completeCloseAll()
                return
            }
            session.frozenItems = bytes
            session.inventory?.clear()
        }
        save(session)
    }

    /** All bytes to store, or null if any item could not be serialized. */
    private fun serialize(session: ChestSession): Map<Int, ByteArray>? {
        val inventory = session.inventory ?: return null
        val result = LinkedHashMap(session.hiddenItems)
        val failedSlots = mutableListOf<Int>()
        var cause: Throwable? = null
        try {
            for ((slot, item) in inventory.contents.withIndex()) {
                if (item == null || item.type == Material.AIR) continue
                try {
                    result[slot] = item.serializeAsBytes()
                } catch (ex: Throwable) {
                    failedSlots += slot
                    cause = cause ?: ex
                }
            }
        } catch (ex: Throwable) {
            severe("Could not read the inventory of $session; nothing was saved", ex)
            return null
        }
        if (failedSlots.isNotEmpty()) {
            severe("Could not serialize the items in slots $failedSlots of $session; nothing was saved", cause)
            return null
        }
        return result
    }

    private fun save(session: ChestSession) {
        val bytes = session.frozenItems ?: return
        session.moveTo(SessionState.SAVING)
        attempt {
            session.repository.upsertChest(session.owner, session.num, bytes, session.leaseId)
        }.onMain { counts, failure ->
            if (sessions[session.leaseId] !== session) return@onMain
            when {
                failure == null && counts != null -> {
                    remove(session)
                    notifySaveWaiters(session, true)
                    notifyClosed(session, Result.success(counts))
                }

                failure is LeaseLostException -> lose(session, failure)
                else -> {
                    if (failure !is ChestNotSavedException) session.unknownOutcome = true
                    session.nextRetryNanos = System.nanoTime() + retryNanos
                    session.moveTo(SessionState.FAILED)
                    warning("Could not save $session; it will be tried again", failure)
                    notifySaveWaiters(session, false)
                }
            }
        }
    }

    private fun notifySaveWaiters(session: ChestSession, saved: Boolean) {
        val waiters = session.saveWaiters.toList()
        session.saveWaiters.clear()
        waiters.forEach { it(saved) }
    }

    private fun notifyClosed(session: ChestSession, result: Result<IntArray>) {
        val callbacks = session.onClose.toList()
        session.onClose.clear()
        for (callback in callbacks) {
            try {
                callback(result)
            } catch (ex: Throwable) {
                warning("Error in the close callback of $session", ex)
            }
        }
    }

    private fun closeGui(session: ChestSession) {
        val inventory = session.inventory ?: return
        for (viewer in inventory.viewers.toList()) {
            try {
                viewer.closeInventory()
            } catch (ex: Throwable) {
                severe("Could not close the inventory of $session for ${viewer.uniqueId}", ex)
            }
        }
    }
    // endregion

    // region release
    /** Gives the lease back without writing, because the viewer never got the contents. */
    private fun giveBack(session: ChestSession) {
        session.moveTo(SessionState.RELEASING)
        session.inventory?.clear()
        release(session)
    }

    private fun release(session: ChestSession) {
        if (session.releaseRunning) return
        session.releaseRunning = true
        attempt {
            session.repository.releaseChest(session.owner, session.num, session.leaseId)
        }.onMain { _, failure ->
            session.releaseRunning = false
            if (sessions[session.leaseId] !== session) return@onMain
            if (failure == null) {
                // False means that this lease does not hold the chest, so there is nothing to give back.
                remove(session)
            } else {
                session.nextRetryNanos = System.nanoTime() + retryNanos
                warning("Could not release $session; it will be tried again", failure)
            }
        }
    }
    // endregion

    // region lost
    private fun lose(session: ChestSession, cause: LeaseLostException) {
        val added = if (session.unknownOutcome) emptyList() else addedItems(session)
        session.moveTo(SessionState.LOST)
        session.inventory?.clear()
        closeGui(session)
        remove(session)
        if (session.unknownOutcome) {
            warning("Lost the lease of $session. An earlier save may have succeeded, so no items were given back", cause)
        } else {
            warning("Lost the lease of $session; it was not saved", cause)
            returnItems(session, added)
        }
        tellViewer(session, LEASE_LOST_MESSAGE)
        notifySaveWaiters(session, false)
        notifyClosed(session, Result.failure(cause))
    }

    /** Copies of what the viewer put in on top of the initial contents. */
    private fun addedItems(session: ChestSession): List<ItemStack> {
        val initial = session.initialItems.values.map { it to intArrayOf(it.amount) }
        val added = mutableListOf<ItemStack>()
        for (item in currentItems(session)) {
            var amount = item.amount
            for ((initialItem, left) in initial) {
                if (amount == 0) break
                if (left[0] == 0 || !initialItem.isSimilar(item)) continue
                val same = minOf(amount, left[0])
                amount -= same
                left[0] -= same
            }
            if (amount > 0) added += item.clone().also { it.amount = amount }
        }
        return added
    }

    private fun currentItems(session: ChestSession): List<ItemStack> {
        val frozen = session.frozenItems
            ?: return session.inventory?.contents.orEmpty().filterNotNull().filter { it.type != Material.AIR }
        return frozen.filterKeys { it !in session.hiddenItems }.mapNotNull { (slot, bytes) ->
            try {
                ItemStack.deserializeBytes(bytes)
            } catch (ex: Throwable) {
                severe("Could not read slot $slot of lost $session: ${encode(bytes)}", ex)
                null
            }
        }
    }

    private fun returnItems(session: ChestSession, items: List<ItemStack>) {
        val viewer = if (isShutdown) null else Bukkit.getPlayer(session.viewer)?.takeIf { it.isOnline }
        for (item in items) {
            if (viewer == null) {
                logUnreturned(session, item)
                continue
            }
            try {
                viewer.giveItemOrDrop(item)
            } catch (ex: Throwable) {
                logUnreturned(session, item, ex)
            }
        }
    }

    private fun logUnreturned(session: ChestSession, item: ItemStack, cause: Throwable? = null) {
        val content = try {
            encode(item.serializeAsBytes())
        } catch (ex: Throwable) {
            "$item (not serializable: $ex)"
        }
        severe("Could not give back an item that was put in lost $session: $content", cause)
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    // endregion

    // region tick
    /** Renews leases and repeats failed work. Called every tick. */
    fun tick(nowNanos: Long = System.nanoTime()) {
        for (session in all) {
            try {
                tickSession(session, nowNanos)
            } catch (ex: Throwable) {
                severe("Error while updating $session", ex)
            }
        }
        renew(nowNanos)
    }

    private fun tickSession(session: ChestSession, nowNanos: Long) {
        val retryDue = nowNanos - session.nextRetryNanos >= 0
        when (session.state) {
            SessionState.OPEN -> if (nowNanos - session.renewedNanos >= leaseNanos / 4 * 3) {
                warning("The lease of $session could not be renewed in time; closing it")
                closeAndSave(session)
                tellViewer(session, RENEWAL_FAILED_MESSAGE)
            }

            SessionState.FAILED -> if (retryDue) save(session)
            SessionState.RELEASING -> if (retryDue) release(session)
            SessionState.OPENING, SessionState.SAVING, SessionState.LOST -> {}
        }
    }

    private fun renew(nowNanos: Long) {
        // The row of an opening chest may not exist yet, which would look like a lost lease.
        val groups = sessions.values.filter { it.state != SessionState.OPENING }.groupBy { it.repository }
        for ((repository, members) in groups) {
            if (repository in renewing) continue
            if (members.none { nowNanos - it.renewRequestedNanos >= leaseNanos / 4 }) continue
            members.forEach { it.renewRequestedNanos = nowNanos }
            renewing += repository
            attempt {
                repository.renewLeases(members.mapTo(linkedSetOf()) { it.lease })
            }.onMain { renewal, failure ->
                renewing -= repository
                if (renewal == null) {
                    warning("Could not renew ${members.size} chest leases", failure)
                } else {
                    applyRenewal(renewal, nowNanos)
                }
            }
        }
    }

    private fun applyRenewal(renewal: LeaseRenewal, requestedNanos: Long) {
        renewal.renewed.forEach { sessions[it.leaseId]?.renewedNanos = requestedNanos }
        if (renewal.failed.isNotEmpty()) {
            warning("Could not renew ${renewal.failed.size} chest leases")
        }
        for (lease in renewal.lost) {
            val session = sessions[lease.leaseId] ?: continue
            when (session.state) {
                SessionState.OPEN, SessionState.FAILED ->
                    lose(session, LeaseLostException("The lease of $session belongs to another session"))

                SessionState.RELEASING -> if (!session.releaseRunning) remove(session)
                // The running save reports the lost lease itself, or it was committed before the loss.
                SessionState.SAVING, SessionState.OPENING, SessionState.LOST -> {}
            }
        }
    }
    // endregion

    // region close all and shutdown
    /**
     * Closes every chest. Completes with true once no session is left, or with false once only chests
     * remain that cannot be serialized. Failed saves are repeated until then, so callers should set a time limit.
     */
    fun closeAll(): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        closeAllResults += result
        finishAllSessions()
        completeCloseAll()
        return result
    }

    private fun finishAllSessions() {
        for (session in all) {
            try {
                when (session.state) {
                    SessionState.OPEN -> closeAndSave(session)
                    SessionState.FAILED -> freezeAndSave(session)
                    SessionState.RELEASING -> release(session)
                    SessionState.OPENING, SessionState.SAVING, SessionState.LOST -> {}
                }
            } catch (ex: Throwable) {
                severe("Error while closing $session", ex)
            }
        }
    }

    private fun isStuck(session: ChestSession): Boolean =
        session.state == SessionState.FAILED && session.frozenItems == null

    private fun completeCloseAll() {
        if (!sessions.values.all(::isStuck)) return
        val results = closeAllResults.toList()
        closeAllResults.clear()
        results.forEach { it.complete(sessions.isEmpty()) }
    }

    /** Closes [repository] as soon as no session uses it. */
    fun retire(repository: ChestRepository) {
        retired += repository
        closeRetired()
    }

    private fun closeRetired() {
        // During shutdown the plugin closes them together with the current repository.
        if (isShutdown) return
        val logger = plugin.logger
        for (repository in retired.filterNot(::isUsed)) {
            try {
                plugin.ioExecutor.execute {
                    try {
                        repository.close()
                    } catch (ex: Throwable) {
                        logger.log(Level.WARNING, "Could not close the previous chest repository", ex)
                    }
                }
                retired -= repository
            } catch (ex: Throwable) {
                logger.log(Level.WARNING, "Could not start closing the previous chest repository", ex)
            }
        }
    }

    /** Hands over the replaced repositories that are not closed yet. For use after [shutdown]. */
    fun takeRetired(): List<ChestRepository> = retired.toList().also { retired.clear() }

    /** Saves every chest and waits for it on the main thread, for at most [timeout]. */
    fun shutdown(timeout: Duration) {
        val deadline = System.nanoTime() + timeout.toNanos()
        isShutdown = true
        finishAllSessions()
        while (!sessions.values.all(::isStuck)) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) break
            plugin.mainThreadQueue.drainFor(Duration.ofNanos(minOf(remaining, SHUTDOWN_POLL_NANOS)))
            tick()
        }
        for (session in all) {
            severe(
                "Could not finish chest #${session.num} of ${session.owner} before the shutdown " +
                        "(lease ${session.leaseId}, state ${session.state})"
            )
            remove(session)
            notifySaveWaiters(session, false)
            notifyClosed(session, Result.failure(IllegalStateException("The server stopped before $session was saved")))
        }
        requests.toList().forEach { finish(it, OpenResult.FAILED) }
    }
    // endregion

    // region helpers
    private fun remove(session: ChestSession) {
        sessions.remove(session.leaseId)
        updateOpeningChests(session.owner)
        closeRetired()
        completeCloseAll()
    }

    private fun ChestSession.moveTo(newState: SessionState) {
        state = newState
        updateOpeningChests(owner)
    }

    /** Keeps the public [ChestPlugin.openingChests] in line with the open sessions. */
    private fun updateOpeningChests(owner: UUID) {
        val latest = sessions.values.lastOrNull { it.owner == owner && it.state == SessionState.OPEN }
        if (latest == null) {
            plugin.openingChests.remove(owner)
        } else {
            plugin.openingChests[owner] = ChestViewContext(owner, latest.num, latest.viewer)
        }
    }

    /** Runs [f] on the main thread with the result, or with the failure as the repository threw it. */
    private fun <A> CompletableFuture<A>.onMain(f: (A?, Throwable?) -> Unit) {
        val callback: (A?, Throwable?) -> Unit = { value, failure ->
            try {
                f(value, failure?.unwrapCompletion())
            } catch (ex: Throwable) {
                severe("Error while handling a chest result", ex)
            }
        }
        whenCompleteAsync(callback, plugin.syncExecutor)
    }

    /** Turns an exception thrown while starting database work into a failed future. */
    private fun <A> attempt(f: () -> CompletableFuture<A>): CompletableFuture<A> {
        return try {
            f()
        } catch (ex: Throwable) {
            CompletableFuture.failedFuture(ex)
        }
    }

    private fun tell(player: Player, message: String) {
        if (player.isOnline) player.sendMessage(message)
    }

    private fun tellViewer(session: ChestSession, message: String) {
        Bukkit.getPlayer(session.viewer)?.let { tell(it, message) }
    }

    private fun warning(message: String, cause: Throwable? = null) {
        plugin.logger.log(Level.WARNING, message, cause)
    }

    private fun severe(message: String, cause: Throwable? = null) {
        plugin.logger.log(Level.SEVERE, message, cause)
    }
    // endregion

    companion object {
        const val RETRY_NANOS: Long = 5_000_000_000L
        private const val SHUTDOWN_RETRY_NANOS: Long = 1_000_000_000L
        private const val SHUTDOWN_POLL_NANOS: Long = 50_000_000L
        const val INVALID_NUM_MESSAGE: String = "§cThe chest number must be 1 or higher."
        const val OPEN_FAILED_MESSAGE: String = "§cThe chest could not be opened. Please try again later."
        private const val HIDDEN_ITEMS_MESSAGE: String =
            "§e%count% stored item(s) do not fit in this chest. They are kept, but not shown."
        private const val NOT_SERIALIZED_MESSAGE: String =
            "§cThe chest could not be saved. Its items are kept; open it again to change them."
        private const val RENEWAL_FAILED_MESSAGE: String =
            "§cThe chest was closed because the database does not respond."
        private const val LEASE_LOST_MESSAGE: String =
            "§cThe chest was closed without saving because it is in use elsewhere."
    }
}
