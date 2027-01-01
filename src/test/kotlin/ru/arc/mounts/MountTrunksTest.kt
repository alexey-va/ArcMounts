package ru.arc.mounts

import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.Test
import ru.arc.TestBase
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BukkitTaskScheduler
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MountTrunksTest : TestBase() {
    private fun trunks(io: BoundedAsyncExecutor) = MountTrunks(plugin, dataPath, io, BukkitTaskScheduler(plugin))

    private fun settle(io: BoundedAsyncExecutor) {
        repeat(2) {
            io.submit { Unit }.get(5, TimeUnit.SECONDS)
            paper.performTicks(2)
        }
    }

    @Test
    fun `jet and submarine keep separate persistent cargo across shutdown for the same pilot`() {
        val pilot = server.addPlayer("Pilot")
        val friend = server.addPlayer("Guest")
        val cargo = mapOf(Craft.JET to ItemStack.of(Material.FEATHER, 7), Craft.SUBMARINE to ItemStack.of(Material.KELP, 42))
        BoundedAsyncExecutor("craft-trunks-test").use { io ->
            trunks(io).use { trunks ->
                for ((craft, item) in cargo) {
                    trunks.open(pilot, craft.id, { true }) {} shouldBe true
                    settle(io)
                    val chest = pilot.openInventory.topInventory
                    chest.size shouldBe craft.trunkSize
                    chest.isEmpty shouldBe true
                    chest.setItem(chest.size - 1, item.clone())
                    pilot.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                    settle(io)
                }
            }
            trunks(io).use { trunks ->
                for ((craft, item) in cargo) {
                    trunks.open(pilot, craft.id, { true }) {} shouldBe true
                    trunks.open(friend, craft.id, { true }) {} shouldBe true
                    settle(io)
                    pilot.openInventory.topInventory.getItem(craft.trunkSize - 1) shouldBe item
                    friend.openInventory.topInventory.isEmpty shouldBe true
                    trunks.closeFor(pilot.uniqueId)
                    trunks.closeFor(friend.uniqueId)
                    settle(io)
                }
            }
        }
    }

    @Test
    fun `ordinary close and shutdown keep separate native stacks per owner and vehicle`() {
        val owner = server.addPlayer("RoadOwner")
        val friend = server.addPlayer("RoadFriend")
        val lids = mutableListOf<Boolean>()
        val item = ItemStack.of(Material.DIAMOND, 3).apply { editMeta { it.displayName(Component.text("Груз")) } }
        BoundedAsyncExecutor("trunk-close-test").use { io ->
            trunks(io).use { trunks ->
                trunks.open(owner, "horse", { true }) {} shouldBe false
                repeat(2) { trunks.open(owner, "ducati", { true }) { lids.add(it) } shouldBe true }
                settle(io)
                lids shouldBe listOf(true)
                val chest = owner.openInventory.topInventory
                chest.size shouldBe 9
                chest.setItem(8, item.clone())
                owner.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                settle(io)
                lids shouldBe listOf(true, false)
                trunks.open(owner, "vesta", { true }) {} shouldBe true
                trunks.open(friend, "ducati", { true }) {} shouldBe true
                settle(io)
                owner.openInventory.topInventory.size shouldBe 27
                owner.openInventory.topInventory.getItem(8) shouldBe null
                friend.openInventory.topInventory.size shouldBe 9
                friend.openInventory.topInventory.getItem(8) shouldBe null
                owner.openInventory.topInventory.setItem(26, ItemStack.of(Material.EMERALD, 5))
            }
            trunks(io).use { trunks ->
                trunks.open(owner, "ducati", { true }) {} shouldBe true
                settle(io)
                owner.openInventory.topInventory.getItem(8) shouldBe item
                trunks.closeFor(owner.uniqueId)
                trunks.open(owner, "vesta", { true }) {} shouldBe true
                settle(io)
                owner.openInventory.topInventory.getItem(26) shouldBe ItemStack.of(Material.EMERALD, 5)
            }
        }
    }

    @Test
    fun `a cancelled or invalidated checkout cannot reopen a stale view or admit a late click`() {
        val player = server.addPlayer("RoadVisit")
        val lids = mutableListOf<Boolean>()
        var parked = true
        BoundedAsyncExecutor("trunk-visit-test").use { io ->
            trunks(io).use { trunks ->
                val release = CountDownLatch(1)
                io.submit { release.await(5, TimeUnit.SECONDS) }
                try {
                    trunks.open(player, "ducati", { parked }) { lids.add(it) } shouldBe true
                    trunks.closeFor(player.uniqueId)
                    trunks.open(player, "ducati", { parked }) { lids.add(it) } shouldBe false
                    paper.performTicks(1)
                    lids.isEmpty() shouldBe true
                } finally {
                    release.countDown()
                }
                settle(io)
                lids.isEmpty() shouldBe true
                trunks.open(player, "ducati", { parked }) { lids.add(it) } shouldBe true
                settle(io)
                val view = player.openInventory
                val click = InventoryClickEvent(
                    view, InventoryType.SlotType.CONTAINER, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL,
                )
                trunks.onClick(click)
                click.isCancelled shouldBe false
                view.topInventory.setItem(0, ItemStack.of(Material.GOLD_INGOT, 7))
                settle(io)
                Files.exists(dataPath.resolve("data/mount-trunks/${player.uniqueId}/ducati.bin")) shouldBe true
                parked = false
                trunks.onClick(click)
                click.isCancelled shouldBe true
                settle(io)
                lids shouldBe listOf(true, false)
                (player.openInventory === view) shouldBe false
                parked = true
                trunks.open(player, "ducati", { parked }) { lids.add(it) } shouldBe true
                settle(io)
                player.openInventory.topInventory.getItem(0) shouldBe ItemStack.of(Material.GOLD_INGOT, 7)
            }
        }
    }

    @Test
    fun `shutdown saves the last view even when gameplay write admission was rejected`() {
        val player = server.addPlayer("RoadQueue")
        val item = ItemStack.of(Material.DIAMOND, 12)
        BoundedAsyncExecutor("trunk-rejection-test", capacity = 1).use { io ->
            trunks(io).use { trunks ->
                trunks.open(player, "ducati", { true }) {} shouldBe true
                settle(io)
                player.openInventory.topInventory.setItem(4, item.clone())
                val busy = CountDownLatch(1)
                val release = CountDownLatch(1)
                io.submit {
                    busy.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                try {
                    busy.await(5, TimeUnit.SECONDS) shouldBe true
                    io.submit { Unit }
                    player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
                    trunks.open(player, "ducati", { true }) {} shouldBe false
                } finally {
                    release.countDown()
                }
            }
            io.closeAsync().get(5, TimeUnit.SECONDS)
        }
        BoundedAsyncExecutor("trunk-readback-test").use { io ->
            trunks(io).use { trunks ->
                trunks.open(player, "ducati", { true }) {} shouldBe true
                settle(io)
                player.openInventory.topInventory.getItem(4) shouldBe item
            }
        }
    }

    @Test
    fun `a replaced player snapshot cannot inherit the receipt from an older open window`() {
        val player = server.addPlayer("RoadSnapshot")
        val key = NamespacedKey(plugin, "local_trunk_ducati")
        val replacement = UUID.randomUUID().toString()
        val flags = mutableListOf<Boolean>()
        BoundedAsyncExecutor("trunk-profile-test").use { io ->
            trunks(io).use { trunks ->
                trunks.open(player, "ducati", { true }) { flags.add(it) } shouldBe true
                settle(io)
                player.openInventory.topInventory.setItem(0, ItemStack.of(Material.DIAMOND))
                player.persistentDataContainer.set(key, PersistentDataType.STRING, replacement)
                settle(io)
                flags shouldBe listOf(true, false)
                player.persistentDataContainer.get(key, PersistentDataType.STRING) shouldBe replacement
                trunks.open(player, "ducati", { true }) { flags.add(it) } shouldBe true
                settle(io)
                flags shouldBe listOf(true, false)
            }
        }
    }

    @Test
    fun `creative drag spends the cursor and cannot clone a stack into the trunk`() {
        val player = server.addPlayer("RoadDrag")
        player.gameMode = GameMode.CREATIVE
        BoundedAsyncExecutor("trunk-drag-test").use { io ->
            trunks(io).use { trunks ->
                trunks.open(player, "ducati", { true }) {} shouldBe true
                settle(io)
                val view = player.openInventory
                val cursor = ItemStack.of(Material.DIAMOND, 3)
                view.topInventory.setItem(0, ItemStack.of(Material.DIAMOND, 2))
                fun drag(amount: Int, left: Int) = InventoryDragEvent(
                    view, ItemStack.of(Material.DIAMOND, left), cursor, false,
                    mapOf(0 to ItemStack.of(Material.DIAMOND, amount)),
                ).also(trunks::onDrag)
                drag(4, 1).isCancelled shouldBe false
                drag(64, 3).isCancelled shouldBe true
            }
        }
    }

    @Test
    fun `a read failure leaves the damaged vehicle closed and its neighbor usable`() {
        val player = server.addPlayer("RoadCorrupt")
        val bad = dataPath.resolve("data/mount-trunks/${player.uniqueId}/ducati.bin")
        Files.createDirectories(bad.parent)
        Files.writeString(bad, "unreadable")
        BoundedAsyncExecutor("trunk-read-test").use { io ->
            trunks(io).use { trunks ->
                val lids = mutableListOf<Boolean>()
                trunks.open(player, "ducati", { true }) { lids.add(it) } shouldBe true
                settle(io)
                lids.isEmpty() shouldBe true
                Files.readString(bad) shouldBe "unreadable"
                trunks.open(player, "vesta", { true }) { lids.add(it) } shouldBe true
                settle(io)
                lids shouldBe listOf(true)
                player.openInventory.topInventory.size shouldBe 27
            }
        }
    }
}
