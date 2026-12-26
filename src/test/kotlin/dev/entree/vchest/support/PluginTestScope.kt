package dev.entree.vchest.support

import dev.entree.vchest.ChestPlugin
import dev.entree.vchest.ChestViewContext
import dev.entree.vchest.MainThreadQueue
import dev.entree.vchest.config.PluginConfig
import dev.entree.vchest.dbms.ChestLease
import dev.entree.vchest.dbms.ChestRepository
import dev.entree.vchest.dbms.LeaseRenewal
import dev.entree.vchest.dbms.SlotDAO
import dev.entree.vchest.inventory.InventoryEngine
import dev.entree.vchest.session.ChestSessions
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitScheduler
import org.mockito.MockedStatic
import org.mockito.Mockito.*
import org.mockito.stubbing.Answer
import java.io.Closeable
import java.io.File
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Only Bukkit boundaries are mocked; plugin methods, sessions and query implementations remain real.
 *
 * With [queued], results reach the main thread through the real [MainThreadQueue], as on a server; the test
 * thread is the main thread and has to drain it. Otherwise they run directly where they arrive.
 */
class PluginTestScope(
    dataFolder: File? = null,
    queued: Boolean = false,
    val ioExecutor: ExecutorService = TestExecutor(),
) : Closeable {
    class SavedChest(val owner: UUID, val num: Int, val items: Map<Int, ByteArray>, val leaseId: UUID)

    val plugin: ChestPlugin = mock(ChestPlugin::class.java, CALLS_REAL_METHODS)
    val players = mutableMapOf<UUID, Player>()
    val openingChests = mutableMapOf<UUID, ChestViewContext>()
    val manager: PluginManager = mock(PluginManager::class.java)
    val scheduler: BukkitScheduler = mock(BukkitScheduler::class.java)
    val logs = CopyOnWriteArrayList<LogRecord>()
    val mainThreadQueue: MainThreadQueue

    // What the mocked repository was asked for, and how it answers.
    val fetches = mutableListOf<ChestLease>()
    val saves = mutableListOf<SavedChest>()
    val releases = mutableListOf<ChestLease>()
    val renewals = mutableListOf<Set<ChestLease>>()
    var onFetch: (ChestLease) -> CompletableFuture<List<SlotDAO>?> = { CompletableFuture.completedFuture(emptyList()) }
    var onSave: (SavedChest) -> CompletableFuture<IntArray> = {
        CompletableFuture.completedFuture(IntArray(it.items.size.coerceAtLeast(1)) { 1 })
    }
    var onRelease: (ChestLease) -> CompletableFuture<Boolean> = { CompletableFuture.completedFuture(true) }
    var onRenew: (Set<ChestLease>) -> CompletableFuture<LeaseRenewal> = {
        CompletableFuture.completedFuture(LeaseRenewal(it, emptySet(), emptySet()))
    }
    val repository: ChestRepository = mock(ChestRepository::class.java, Answer<Any?> { call ->
        when (call.method.name) {
            "fetchChest" -> lease(call.getArgument(0), call.getArgument(1), call.getArgument(2))
                .let { fetches += it; onFetch(it) }

            "upsertChest" -> SavedChest(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3))
                .let { saves += it; onSave(it) }

            "releaseChest" -> lease(call.getArgument(0), call.getArgument(1), call.getArgument(2))
                .let { releases += it; onRelease(it) }

            "renewLeases" -> call.getArgument<Set<ChestLease>>(0).toSet().let { renewals += it; onRenew(it) }
            else -> RETURNS_DEFAULTS.answer(call)
        }
    })

    /** False while the plugin is being disabled: Bukkit then calls none of its listeners. */
    var receivesEvents = true

    /** Every chest GUI that was created, oldest first. */
    val inventories = mutableListOf<Inventory>()
    private val views = mutableMapOf<UUID, InventoryView>()
    private var itemReader: MockedStatic<ItemStack>? = null

    val bukkit = mockStatic(Bukkit::class.java)
    private val javaPlugin = mockStatic(JavaPlugin::class.java)

    init {
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    logs += record
                }

                override fun flush() {}
                override fun close() {}
            })
        }
        mainThreadQueue = MainThreadQueue { logger }
        doReturn(logger).`when`(plugin).logger
        doReturn("VirtualChest").`when`(plugin).name
        doReturn(false).`when`(plugin).isEnabled
        if (dataFolder != null) doReturn(dataFolder).`when`(plugin).dataFolder
        // The initializers of a mock never ran.
        setField("openingChests", openingChests)
        setField("mainThreadQueue", mainThreadQueue)
        setField("syncExecutor", if (queued) mainThreadQueue else Executor(Runnable::run))
        setField("ioExecutor", ioExecutor)
        setField("sessions", ChestSessions(plugin))
        plugin.pluginConfig = PluginConfig(dbPassword = "test-password")
        plugin.timeoutSecond = 60
        plugin.repository = repository
        javaPlugin.`when`<ChestPlugin> { JavaPlugin.getPlugin(ChestPlugin::class.java) }.thenReturn(plugin)
        bukkit.`when`<PluginManager> { Bukkit.getPluginManager() }.thenReturn(manager)
        bukkit.`when`<BukkitScheduler> { Bukkit.getScheduler() }.thenReturn(scheduler)
        bukkit.`when`<Collection<Player>> { Bukkit.getOnlinePlayers() }.thenAnswer { players.values.toList() }
        bukkit.`when`<Player?> { Bukkit.getPlayer(any(UUID::class.java)) }
            .thenAnswer { players[it.getArgument<UUID>(0)] }
        bukkit.`when`<Inventory> {
            Bukkit.createInventory(any(InventoryHolder::class.java), anyInt(), anyString())
        }.thenAnswer { createInventory(it.getArgument(0), it.getArgument(1)).also(inventories::add) }
    }

    private fun lease(owner: UUID, num: Int, leaseId: UUID) = ChestLease(num, owner, leaseId)

    fun player(id: UUID = UUID.randomUUID()): Player = mock(Player::class.java).also { player ->
        `when`(player.uniqueId).thenReturn(id)
        `when`(player.name).thenReturn("player")
        `when`(player.isOnline).thenReturn(true)
        doAnswer { show(player, it.getArgument(0)) }.`when`(player).openInventory(any(Inventory::class.java))
        doAnswer { closeInventory(player); null }.`when`(player).closeInventory()
        players[id] = player
    }

    /** An item that is stored as [bytes] and similar to every other item with the same bytes. */
    fun item(bytes: ByteArray, amount: Int = 1): ItemStack = mock(ItemStack::class.java).also { item ->
        var currentAmount = amount
        `when`(item.type).thenReturn(Material.DIAMOND)
        `when`(item.serializeAsBytes()).thenReturn(bytes)
        `when`(item.amount).thenAnswer { currentAmount }
        doAnswer { currentAmount = it.getArgument(0); null }.`when`(item).setAmount(anyInt())
        doAnswer { bytes.contentEquals(it.getArgument<ItemStack?>(0)?.serializeAsBytes()) }
            .`when`(item).isSimilar(any())
        doAnswer { item(bytes, currentAmount) }.`when`(item).clone()
    }

    /** Item deserialization requires a server implementation; from now on it returns [item]s instead. */
    fun readStoredItems() {
        itemReader = mockStatic(ItemStack::class.java).apply {
            `when`<ItemStack> { ItemStack.deserializeBytes(any(ByteArray::class.java)) }
                .thenAnswer { item(it.getArgument(0)) }
        }
    }

    private fun createInventory(holder: InventoryHolder, size: Int): Inventory {
        val slots = arrayOfNulls<ItemStack>(size)
        val inventory = mock(Inventory::class.java)
        doReturn(holder).`when`(inventory).holder
        doAnswer { slots.clone() }.`when`(inventory).contents
        doAnswer { slots[it.getArgument<Int>(0)] = it.getArgument<ItemStack?>(1); null }
            .`when`(inventory).setItem(anyInt(), any())
        doAnswer { slots.fill(null); null }.`when`(inventory).clear()
        doAnswer {
            val viewers: List<HumanEntity> = views.filterValues { it.topInventory === inventory }.keys.map(players::getValue)
            viewers
        }.`when`(inventory).viewers
        return inventory
    }

    private fun show(player: Player, inventory: Inventory): InventoryView {
        closeInventory(player)
        val view = mock(InventoryView::class.java)
        doReturn(inventory).`when`(view).topInventory
        doReturn(player).`when`(view).player
        views[player.uniqueId] = view
        return view
    }

    fun isViewing(player: Player): Boolean = player.uniqueId in views

    /** What happens when [player] presses escape, or when the server closes the GUI. */
    fun closeInventory(player: Player) {
        val view = views.remove(player.uniqueId) ?: return
        if (receivesEvents) InventoryEngine.onClose(InventoryCloseEvent(view))
    }

    /** Works as the main thread until [condition] holds. For scopes that are queued. */
    fun drainUntil(description: String, timeout: Duration = Duration.ofSeconds(60), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting until $description; logged: ${logs.map { it.message }}" }
            mainThreadQueue.drainFor(Duration.ofMillis(20))
        }
    }

    private fun setField(name: String, value: Any) {
        ChestPlugin::class.java.getDeclaredField(name).apply { isAccessible = true }.set(plugin, value)
    }

    override fun close() {
        ioExecutor.shutdownNow()
        itemReader?.close()
        javaPlugin.close()
        bukkit.close()
    }
}
