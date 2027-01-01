package ru.arc.mounts

import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.core.whenCompleteSync
import ru.arc.paper.playerstate.NativePaperItemStackBinaryCodec
import java.nio.file.Path
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

/** Paper owns the window and native NBT codec. Only detached frames cross into the storage worker. */
internal class MountTrunks(
    private val plugin: Plugin,
    private val dataPath: Path,
    private val io: BoundedAsyncExecutor,
    scheduler: TaskScheduler,
    private val config: MountModuleConfig? = null,
) : Listener, AutoCloseable {
    private val tasks = LifecycleTaskScope(scheduler)
    private val receipts = try {
        val husk = plugin.server.pluginManager.getPlugin("HuskSync")
        if (husk == null) MountTrunkLocalReceipts(plugin)
        else {
            check(husk.isEnabled)
            MountTrunkHuskReceipts(plugin, dataPath, io, tasks)
        }
    } catch (failure: Exception) {
        plugin.logger.severe("Trunk profile service unavailable: ${failure.javaClass.simpleName}")
        null
    } catch (failure: LinkageError) {
        plugin.logger.severe("Trunk profile API unavailable: ${failure.javaClass.simpleName}")
        null
    }
    private val visits = mutableMapOf<UUID, Visit>()
    private val saves = mutableMapOf<MountTrunkKey, Save>()
    private val reported = mutableSetOf<MountTrunkKey>()
    private val chests = Collections.newSetFromMap(WeakHashMap<Inventory, Boolean>())
    private var watch: ScheduledTask? = null
    private var closed = false

    private class Visit(
        val key: MountTrunkKey,
        val player: Player,
        val parked: () -> Boolean,
        val lid: (Boolean) -> Unit,
        val receipt: UUID?,
        val load: CompletableFuture<MountTrunkStore>,
    ) {
        val previous = player.openInventory
        var chest: Inventory? = null
        var view: InventoryView? = null
        var original: List<ItemStack?>? = null
        var edited = false
        var dirty = false
        var checkpoint = CompletableFuture.completedFuture(Unit)
    }

    /** Retain the detached stacks until the final write succeeds, including rejected admission. */
    private class Save(visit: Visit) {
        val key = visit.key
        val load = visit.load
        val checkpoint = visit.checkpoint
        val items = visit.view?.topInventory?.contents?.map { it?.clone() }
        val revision = if (items != null && (visit.edited || items != visit.original)) UUID.randomUUID() else null
        var result: CompletableFuture<Unit>? = null
        var reported = false

        fun encode() = items?.let(NativePaperItemStackBinaryCodec::encodeItems)
    }

    init {
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    /** Returns request admission. Opening and lid movement wait for the exclusive durable checkout. */
    fun open(player: Player, mountId: String, stillParked: () -> Boolean, lid: (Boolean) -> Unit): Boolean {
        val type = MountVehicle.entries.firstOrNull { it.id == mountId } ?: return false
        if (closed || !player.isOnline || player.isDead || !stillParked()) return false
        val key = MountTrunkKey(player.uniqueId, type)
        visits[key.owner]?.let { return it.player === player && it.key == key }
        saves[key]?.let { save ->
            val result = save.result
            if (result != null && result.isDone && !result.isCompletedExceptionally) {
                saves.remove(key)
            } else {
                if (result?.isCompletedExceptionally == true) {
                    submit(save)
                    player.sendActionBar(message("save-failed", SAVE_FAILED))
                } else {
                    player.sendActionBar(message("busy", "<#ff9f0f>Багажник сохраняется. Попробуйте ещё раз."))
                }
                return false
            }
        }
        val receipt = try { checkNotNull(receipts).read(player, type) } catch (failure: Exception) {
            if (reported.add(key)) report(key, "profile", failure)
            player.sendActionBar(message("unavailable", UNAVAILABLE))
            return false
        }
        val token = tasks.token()
        val load = io.submit { MountTrunkStore(dataPath, key).checkout(receipt) }
        val visit = Visit(key, player, stillParked, lid, receipt, load)
        visits[key.owner] = visit
        load.whenCompleteSync(tasks, token) { store, problem ->
            if (visits[key.owner] !== visit) return@whenCompleteSync
            if (store == null) {
                forget(visit)
                unavailable(visit, problem)
                return@whenCompleteSync
            }
            try {
                if (valid(visit) && player.openInventory === visit.previous) show(visit, store)
            } catch (failure: Exception) {
                unavailable(visit, failure)
            } finally {
                if (visit.view == null) finish(visit)
            }
        }
        return true
    }

    private fun show(visit: Visit, store: MountTrunkStore) {
        val type = visit.key.type
        val title = message("${type.id}-title", "<#20252b>${type.id.replaceFirstChar(Char::uppercase)} · на этом сервере")
        val chest = plugin.server.createInventory(null, type.trunkSize, title)
        store.initialContents()?.let { bytes ->
            val items = NativePaperItemStackBinaryCodec.decodeItems(bytes)
            require(items.size == chest.size)
            validateTrunkFrame(bytes, chest.size) { items[it] != null }
            chest.contents = items.toTypedArray()
        }
        visit.chest = chest
        visit.original = chest.contents.map { it?.clone() }
        chests += chest
        val view = visit.player.openInventory(chest) ?: return
        if (view.topInventory !== chest || visit.player.openInventory !== view) return
        if (!valid(visit)) {
            view.close()
            return
        }
        visit.view = view
        reported.remove(visit.key)
        if (watch == null) watch = tasks.runTimer(1L, 1L, ::tick)
        notifyLid(visit, true)
    }

    private fun valid(visit: Visit): Boolean {
        if (closed || visits[visit.key.owner] !== visit || !visit.player.isOnline || visit.player.isDead ||
            plugin.server.getPlayer(visit.key.owner) !== visit.player) return false
        return try {
            visit.parked() && checkNotNull(receipts).read(visit.player, visit.key.type) == visit.receipt
        } catch (failure: Exception) {
            if (reported.add(visit.key)) report(visit.key, "permission", failure)
            false
        }
    }

    private fun tick() {
        for (visit in visits.values.toList()) {
            val view = visit.view ?: continue
            try {
                if (!valid(visit) || visit.player.openInventory !== view || visit.checkpoint.isCompletedExceptionally) {
                    closeFor(visit.key.owner)
                } else if (visit.dirty && visit.checkpoint.isDone) {
                    // Click/drag events precede the native transfer. Coalesce on the next tick.
                    val bytes = NativePaperItemStackBinaryCodec.encodeItems(view.topInventory.contents.toList())
                    val store = visit.load.resultNow()
                    visit.dirty = false
                    visit.checkpoint = io.submit { store.checkpoint(bytes) }
                }
            } catch (failure: Exception) {
                unavailable(visit, failure)
                closeFor(visit.key.owner)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        if (event.view.topInventory !in chests) return
        val visit = visits[event.player.uniqueId]
        if (visit == null || visit.player !== event.player || visit.view != null ||
            visit.chest !== event.view.topInventory || !valid(visit)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onClick(event: InventoryClickEvent) {
        if (event.view.topInventory !in chests) return
        val visit = editing(event.view)
        if (visit == null || event is InventoryCreativeEvent || event.click == ClickType.CREATIVE ||
            event.click == ClickType.UNKNOWN || event.action == InventoryAction.UNKNOWN ||
            event.action == InventoryAction.CLONE_STACK) {
            event.isCancelled = true
        } else if (event.rawSlot in 0 until event.view.topInventory.size ||
            event.action == InventoryAction.MOVE_TO_OTHER_INVENTORY || event.action == InventoryAction.COLLECT_TO_CURSOR) {
            visit.edited = true
            visit.dirty = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) {
        if (event.view.topInventory !in chests) return
        val visit = editing(event.view)
        if (visit == null || (visit.player.gameMode == GameMode.CREATIVE && createsItems(event))) {
            event.isCancelled = true
        } else if (event.rawSlots.any { it in 0 until event.view.topInventory.size }) {
            visit.edited = true
            visit.dirty = true
        }
    }

    private fun createsItems(event: InventoryDragEvent): Boolean {
        val added = event.newItems.entries.sumOf { (slot, item) -> item.amount - (event.view.getItem(slot)?.amount ?: 0) }
        return added > event.oldCursor.amount - (event.cursor?.amount ?: 0)
    }

    private fun editing(view: InventoryView): Visit? = visits[view.player.uniqueId]?.takeIf {
        it.view === view && it.player === view.player && it.player.openInventory === view && valid(it)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        val visit = visits[event.player.uniqueId] ?: return
        if (visit.player === event.player && visit.view === event.view) finish(visit)
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onQuit(event: PlayerQuitEvent) {
        if (visits[event.player.uniqueId]?.player === event.player) closeFor(event.player.uniqueId)
        reported.removeIf { it.owner == event.player.uniqueId }
    }

    fun closeFor(playerId: UUID) {
        val visit = visits[playerId] ?: return
        try {
            finish(visit)
        } finally {
            visit.view?.takeIf { visit.player.openInventory === it }?.close()
        }
    }

    private fun forget(visit: Visit) {
        visits.remove(visit.key.owner, visit)
        if (visits.isEmpty()) {
            watch?.cancel()
            watch = null
        }
    }

    private fun finish(visit: Visit) {
        if (visits[visit.key.owner] !== visit) return
        val save = Save(visit)
        forget(visit)
        saves[save.key] = save
        if (save.revision != null) {
            try {
                // A forced profile replacement may itself have caused this close. Never stamp
                // the new player's inventory as if it had participated in the old window.
                val current = plugin.server.getPlayer(save.key.owner)
                check(current == null || current === visit.player)
                val profiles = checkNotNull(receipts)
                check(profiles.read(visit.player, visit.key.type) == visit.receipt)
                profiles.stamp(visit.player, visit.key.type, save.revision)
            } catch (failure: Exception) {
                // Still store the final view with a nonmatching receipt. Never issue stale inventory.
                report(save.key, "profile stamp", failure)
                visit.player.sendMessage(message("save-failed", SAVE_FAILED))
            }
        }
        if (visit.view != null) notifyLid(visit, false)
        if (!closed) submit(save)
    }

    private fun submit(save: Save) {
        val token = tasks.token()
        val result = try {
            val bytes = save.encode()
            // An abandoned load still owns its marker. It must retire even when the UI is gone.
            save.load.handle { store, _ -> store }.thenCombine(save.checkpoint.handle { _, _ -> Unit }) { store, _ -> store }
                .thenCompose { store ->
                    if (store == null) CompletableFuture.completedFuture(Unit)
                    else io.submit { store.finish(bytes, save.revision) }
                }
        } catch (failure: Exception) {
            CompletableFuture.failedFuture(failure)
        }
        save.result = result
        result.whenCompleteSync(tasks, token) { _, problem ->
            if (saves[save.key] !== save || save.result !== result) return@whenCompleteSync
            if (problem == null) saves.remove(save.key)
            else if (!save.reported) {
                save.reported = true
                report(save.key, "save", problem)
                plugin.server.getPlayer(save.key.owner)?.sendMessage(message("save-failed", SAVE_FAILED))
                tasks.runLater(5L) { if (saves[save.key] === save && save.result === result) submit(save) }
            }
        }
    }

    /** Administrative reload/full shutdown only. Every waited stage finishes without a Paper callback. */
    override fun close() {
        if (closed) return
        closed = true
        tasks.close()
        HandlerList.unregisterAll(this)
        var problem: Exception? = null
        fun attempt(key: MountTrunkKey, action: () -> Unit) {
            try { action() } catch (failure: Exception) {
                report(key, "shutdown", failure)
                if (problem == null) problem = failure else problem.addSuppressed(failure)
            }
        }
        for (visit in visits.values.toList()) attempt(visit.key) { closeFor(visit.key.owner) }
        for (save in saves.values) attempt(save.key) {
            val saved = save.result?.handle { _, failure -> failure == null }?.join() == true
            if (!saved) {
                val store = save.load.handle { value, _ -> value }.join() ?: return@attempt
                save.checkpoint.handle { _, _ -> Unit }.join()
                store.finish(save.encode(), save.revision)
            }
        }
        receipts?.close()
        problem?.let { throw it }
        saves.clear()
    }

    private fun notifyLid(visit: Visit, open: Boolean) {
        try { visit.lid(open) } catch (failure: Exception) { report(visit.key, "lid", failure) }
    }

    private fun unavailable(visit: Visit, problem: Throwable?) {
        if (reported.add(visit.key)) report(visit.key, "access", problem)
        if (visit.player.isOnline) visit.player.sendActionBar(message("unavailable", UNAVAILABLE))
    }

    private fun report(key: MountTrunkKey, action: String, failure: Throwable?) {
        val cause = if (failure is CompletionException) failure.cause else failure
        plugin.logger.severe("Trunk $action failed for ${key.owner}/${key.type.id}: ${cause?.javaClass?.simpleName}")
    }

    private fun message(key: String, fallback: String) = mountText(config?.message("trunk.$key", fallback) ?: fallback)

    private companion object {
        const val SAVE_FAILED = "<#ff9f0f>Багажник не сохранён. Сообщите администрации."
        const val UNAVAILABLE = "<#ff9f0f>Не удалось открыть багажник."
    }
}
