package ru.arc.mounts

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryType
import org.junit.jupiter.api.Test
import ru.arc.TestBase
import ru.arc.core.BukkitTaskScheduler
import java.time.Duration
import java.util.concurrent.CompletableFuture

class MountGuiControllerTest : TestBase() {
    @Test
    fun `escape from nested screen restores actual list parent`() {
        val mounts = (0 until 60).map { index -> testMount().copy(id = "escape-$index", displayName = "Маунт $index") }
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(mounts) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = mockk(relaxed = true),
        )
        val player = server.addPlayer("EscapeRider")
        controller.start()
        try {
            controller.openList(player)
            controller.onClick(clickEvent(player.openInventory, 53))
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            controller.onClick(clickEvent(player.openInventory, 6))
            player.openInventory.topInventory.size shouldBe 54
            server.scheduler.performOneTick()
            player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
            server.scheduler.performOneTick()
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 1 → 2"
            server.scheduler.performOneTick()
            player.closeInventory(InventoryCloseEvent.Reason.PLAYER)
            server.scheduler.performOneTick()
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 45"
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `locked mount cannot open transfer packing from detail`() {
        val mount = testMount()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val transfer = mockk<MountTransferController>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = mockk(relaxed = true),
            transfers = { transfer },
        )
        val player = server.addPlayer("LockedTransferRider")
        controller.start()
        try {
            controller.openDetail(player, mount.id)
            controller.onClick(clickEvent(player.openInventory, 38))
            verify(exactly = 0) { transfer.confirm(any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `detail menu selects a favorite and recovers one reusable whistle`() {
        val mount = testMount()
        var favoriteMountId: String? = null
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } answers { favoriteMountId }
            every { setFavoriteMount(any(), mount) } answers {
                favoriteMountId = mount.id
                CompletableFuture.completedFuture(null)
            }
        }
        val config = mockk<MountModuleConfig> {
            every { detailTitle } returns "Маунт: <mount>"
            every { sessionDuration } returns Duration.ofHours(12)
            every { idleTimeout } returns Duration.ofMinutes(5)
            every { purchasesEnabled } returns true
            every { quickSummonSneakSwapHands } returns true
            every { quickSummonWhistle } returns true
            every { motionTiming } returns MountMotionTiming(Duration.ofMillis(250), Duration.ZERO, Duration.ofMillis(200))
            every { tuning } returns
                MountTuningDefinition(
                    speedPercentages = listOf(50, 65, 80, 90, 100),
                    walkingStepHeightsHundredths = listOf(110, 150, 200, 300, 400),
                    walkingMaxStepHeightByLevelHundredths = listOf(110, 200, 400),
                )
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
            every { message(any(), any()) } answers { secondArg() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 1_000_000L },
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("FavoriteChooser")

        controller.start()
        try {
            controller.openDetail(player, mount.id)
            player.openInventory.topInventory.getItem(27) shouldBe null
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(1)) shouldBe "Выбрать любимым"
            plainName(player.openInventory.topInventory.getItem(2)) shouldBe "Свисток недоступен"

            controller.onClick(clickEvent(player.openInventory, 1))
            server.scheduler.performOneTick()
            favoriteMountId shouldBe mount.id
            plainName(player.openInventory.topInventory.getItem(1)) shouldBe "Любимый маунт"
            plainName(player.openInventory.topInventory.getItem(2)) shouldBe "Получить свисток"

            controller.onClick(clickEvent(player.openInventory, 2))
            player.inventory.contents.count { it?.type == Material.GOAT_HORN } shouldBe 1
            controller.onClick(clickEvent(player.openInventory, 2))
            player.inventory.contents.count { it?.type == Material.GOAT_HORN } shouldBe 1
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection prioritizes unlocked mounts while preserving catalog order inside each group`() {
        val firstLocked = testMount().copy(id = "locked-first", displayName = "Первый закрытый")
        val firstOwned = testMount().copy(id = "owned-first", displayName = "Первый полученный")
        val secondLocked = testMount().copy(id = "locked-second", displayName = "Второй закрытый")
        val secondOwned = testMount().copy(id = "owned-second", displayName = "Второй полученный")
        val profiles = mapOf(
            firstLocked.id to MountProfile(0, false, false),
            firstOwned.id to MountProfile(1, false, false),
            secondLocked.id to MountProfile(0, false, false),
            secondOwned.id to MountProfile(2, false, false),
        )

        prioritizeUnlockedMounts(listOf(firstLocked, firstOwned, secondLocked, secondOwned)) {
            checkNotNull(profiles[it.id])
        }.map(MountDefinition::id).shouldContainExactly(
            "owned-first",
            "owned-second",
            "locked-first",
            "locked-second",
        )
    }

    @Test
    fun `favorite leads owned list and catalog preserves filter and refuses locked actions`() {
        val locked = testMount().copy(id = "locked", displayName = "Закрытый")
        val owned = testMount().copy(id = "owned", displayName = "Первый")
        val favorite = testMount().copy(id = "favorite", displayName = "Любимый")
        val config = interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400)))
        val sessions = mockk<MountSessionController>(relaxed = true)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(1, false, false)
            every { profile(any(), locked) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns favorite.id
        }
        val controller = mountGuiController(
            configProvider = { config },
            catalogProvider = { MountCatalog(listOf(locked, owned, favorite)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = sessions,
        )
        val player = server.addPlayer("FavoriteRider")
        fun slot(index: Int) = player.openInventory.topInventory.getItem(index)
        controller.start()
        try {
            controller.openList(player)
            plainName(slot(0)) shouldBe "★ Любимый"
            plainName(slot(1)) shouldBe "Первый"
            slot(2) shouldBe null
            controller.onClick(clickEvent(player.openInventory, 12))
            controller.onClick(clickEvent(player.openInventory, 16))
            plainName(slot(2)) shouldBe "Закрытый"
            plainName(slot(12)) shouldBe "Воздух · 3"
            controller.onClick(clickEvent(player.openInventory, 2))
            controller.onClick(clickEvent(player.openInventory, 2, ClickType.RIGHT))
            verify(exactly = 0) { sessions.spawn(any(), any(), any(), any()) }
            plainName(slot(2)) shouldBe "Закрытый"
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            plainName(slot(29)) shouldBe "Уровень 1 → 2"
            controller.onClick(clickEvent(player.openInventory, 27))
            slot(12)?.itemMeta?.enchantmentGlintOverride shouldBe true
            plainName(slot(2)) shouldBe "Закрытый"
            controller.onClick(clickEvent(player.openInventory, 16))
            slot(2) shouldBe null
            plainName(slot(0)) shouldBe "★ Любимый"
            plainName(slot(12)) shouldBe "Воздух · 2"
            every { ownership.profile(any(), favorite) } returns MountProfile(0, false, false)
            controller.onClick(clickEvent(player.openInventory, 0))
            verify(exactly = 0) { sessions.spawn(any(), any(), any(), any()) }
            plainName(slot(0)) shouldBe "Первый"
            slot(1) shouldBe null
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection renders the available mount first with calm separated lore`() {
        val locked = testMount().copy(id = "locked", displayName = "Закрытый")
        val owned = testMount().copy(id = "owned", displayName = "Полученный")
        val tuning =
            MountTuningDefinition(
                speedPercentages = listOf(50, 65, 80, 90, 100),
                walkingStepHeightsHundredths = listOf(110, 150, 200, 300, 400),
                walkingMaxStepHeightByLevelHundredths = listOf(110, 200, 400),
            )
        val ownership = mockk<MountOwnership> {
            every { profile(any(), locked) } returns MountProfile(0, false, false)
            every { profile(any(), owned) } returns MountProfile(2, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val config = mockk<MountModuleConfig> {
            every { listTitle } returns "Коллекция маунтов"
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(locked, owned)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 1_000_000L },
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("LoreRider")

        controller.start()
        try {
            controller.openList(player)

            val first = checkNotNull(player.openInventory.topInventory.getItem(0))
            plainName(first) shouldBe "Полученный"
            val lore = checkNotNull(first.itemMeta.lore()).map(PlainTextComponentSerializer.plainText()::serialize)
            lore.none { "●" in it } shouldBe true
            lore.first(String::isNotEmpty) shouldBe "Летающий · Уровень 2/3"
            lore.any { "Получен" in it } shouldBe false
            val footer = checkNotNull(first.itemMeta.lore()).takeLast(2)
            footer.map(::controlKeys) shouldBe listOf(listOf("arc.ui.control.lmb"), listOf("arc.ui.control.rmb"))
            player.openInventory.topInventory.size shouldBe 18
            player.openInventory.topInventory.getItem(1) shouldBe null
            player.openInventory.topInventory.getItem(4) shouldBe null
            plainName(player.openInventory.topInventory.getItem(16)) shouldBe "Каталог маунтов"
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection summarizes one feature and detail explains innate abilities and active behaviors`() {
        val base = testMount()
        val mount =
            base.copy(
                abilities =
                    MountAbilities(
                        passives =
                            listOf(
                                MountPassiveAbilityDefinition(
                                    "armor",
                                    "Живая броня",
                                    MountAbilityEffect.RESISTANCE,
                                    description = listOf("Снижает входящий урон."),
                                ),
                            ),
                    ),
                behaviors =
                    listOf(
                        MountTrampleBehavior(
                            "trample",
                            "Топот",
                            description = listOf("Бьёт врагов под корпусом."),
                        ),
                    ),
            )
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller =
            mountGuiController(
                configProvider = {
                    interactionConfig(
                        MountTuningDefinition(
                            listOf(50, 100),
                            listOf(110, 200, 400),
                            listOf(110, 200, 400),
                        ),
                    )
                },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("FeatureLoreRider")

        controller.start()
        try {
            controller.openList(player)
            val lore =
                    checkNotNull(player.openInventory.topInventory.getItem(0)?.itemMeta?.lore())
                    .map(PlainTextComponentSerializer.plainText()::serialize)

            lore.any { "Живая броня" in it } shouldBe true
            lore.any { "Топот" in it || "входящий урон" in it || "под корпусом" in it } shouldBe false
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            val detail = checkNotNull(player.openInventory.topInventory.getItem(4)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
            detail.any { "Живая броня" in it } shouldBe true
            detail.any { "Снижает входящий урон." in it } shouldBe true
            detail.any { "Топот" in it } shouldBe true
            detail.any { "Бьёт врагов под корпусом." in it } shouldBe true
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection shows every unowned mount with acquisition details`() {
        val pricedUnowned = testMount().copy(
            id = "priced",
            displayName = "Доступный",
            acquisition = "Гектор во дворе маунтов на спавне",
        )
        val lockedBase = testMount().copy(acquisition = "Гектор во дворе маунтов на спавне")
        val trulyLocked =
            lockedBase.copy(
                id = "truly-locked",
                displayName = "Закрытый",
                levels = lockedBase.levels.mapIndexed { index, level -> if (index == 0) level.copy(price = null) else level },
            )
        val tuning = MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))
        val config = interactionConfig(tuning)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), pricedUnowned) } returns MountProfile(0, false, false)
            every { profile(any(), trulyLocked) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(pricedUnowned, trulyLocked)) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("AcquisitionRider")

        controller.start()
        try {
            controller.openList(player)
            val pricedItem = checkNotNull(player.openInventory.topInventory.getItem(0))
            val lockedItem = checkNotNull(player.openInventory.topInventory.getItem(1))
            pricedItem.type shouldBe Material.RED_DYE
            lockedItem.type shouldBe Material.RED_DYE
            plainName(pricedItem) shouldBe "Доступный"
            plainName(lockedItem) shouldBe "Закрытый"
            pricedItem.itemMeta?.lore()?.map(PlainTextComponentSerializer.plainText()::serialize).orEmpty()
                .any { "Гектор во дворе маунтов на спавне" in it } shouldBe true
            pricedItem.itemMeta?.lore()?.map(PlainTextComponentSerializer.plainText()::serialize).orEmpty()
                .any { it.startsWith("Цена:") && it.contains("монет") } shouldBe true
            lockedItem.itemMeta?.lore()?.map(PlainTextComponentSerializer.plainText()::serialize).orEmpty()
                .any { "Гектор во дворе маунтов на спавне" in it } shouldBe true
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection lists every locked catalog mount without a spawn egg`() {
        val mounts =
            (0 until 60).map { index ->
                testMount().copy(
                    id = "locked-$index",
                    displayName = "Закрытый $index",
                    acquisition = "Гектор во дворе маунтов на спавне",
                )
            }
        val config = interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400)))
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(mounts) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("LockedCatalogRider")

        controller.start()
        try {
            controller.openList(player)
            repeat(2) { page ->
                val inventory = player.openInventory.topInventory
                val contentSlots = 0 until inventory.size - 9
                val cards = contentSlots.mapNotNull { inventory.getItem(it) }.filter { it.type == Material.RED_DYE }
                cards.size shouldBe if (page == 0) 45 else 15
                cards.forEach { card ->
                    card.type shouldBe Material.RED_DYE
                    card.type shouldNotBe Material.BEE_SPAWN_EGG
                    checkNotNull(card.itemMeta?.lore()).map(PlainTextComponentSerializer.plainText()::serialize).any {
                        it.contains("Гектор во дворе маунтов на спавне")
                    } shouldBe true
                }
                // Empty content cells are genuinely empty; no category filler is painted over them.
                contentSlots.count { inventory.getItem(it) == null } shouldBe if (page == 0) 0 else 3
                inventory.getItem(0) shouldNotBe null
                if (page == 0) controller.onClick(clickEvent(player.openInventory, 53))
            }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `page arrows use active and disabled pack models on full and compact pages`() {
        val mounts = (0 until 60).map { index -> testMount().copy(id = "triangle-$index", displayName = "Маунт $index") }
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller =
            mountGuiController(
                configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
                catalogProvider = { MountCatalog(mounts) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("TriangleRider")

        controller.start()
        try {
            controller.openList(player)
            val first = player.openInventory.topInventory
            first.getItem(45)?.type shouldBe Material.ARROW
            first.getItem(45)?.customModelDataOrNull shouldBe 51812
            first.getItem(53)?.type shouldBe Material.ARROW
            first.getItem(53)?.customModelDataOrNull shouldBe 51811
            first.getItem(45)?.itemMeta?.lore().orEmpty().flatMap(::controlKeys) shouldBe emptyList()
            first.getItem(53)?.itemMeta?.lore().orEmpty().flatMap(::controlKeys) shouldBe listOf("arc.ui.control.lmb")
            controller.onClick(clickEvent(player.openInventory, 45))
            player.openInventory.topInventory shouldBe first
            controller.onClick(clickEvent(player.openInventory, 53))
            val last = player.openInventory.topInventory
            last.size shouldBe 27
            last.getItem(18)?.customModelDataOrNull shouldBe 51810
            last.getItem(18)?.type shouldBe Material.ARROW
            last.getItem(26)?.customModelDataOrNull shouldBe 51813
            controller.onClick(clickEvent(player.openInventory, 26))
            player.openInventory.topInventory shouldBe last
            controller.onClick(clickEvent(player.openInventory, 18))
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 0"
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `illustrated menus keep unused cells clear and standard children retain their backgrounds`() {
        val mount = testMount().copy(displayName = "Вредина")
        val profile = MountProfile(1, false, false)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns profile
            every { favoriteMountId(any()) } returns null
        }
        val controller =
            mountGuiController(
                configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("LayoutRider")

        fun assertCard() {
            val inventory = player.openInventory.topInventory
            inventory.size shouldBe 36
            val occupied = setOf(1, 2, 4, 6, 7, 12, 14, 22, 27, 29, 31, 33)
            (0 until inventory.size).filter { inventory.getItem(it) != null }.toSet() shouldBe occupied
            plainName(inventory.getItem(4)) shouldBe "Вредина"
            plainName(inventory.getItem(27)) shouldBe "Назад"
        }

        controller.start()
        try {
            controller.openList(player)
            val root = player.openInventory.topInventory
            (0 until root.size).filter { root.getItem(it) != null } shouldBe listOf(0, 9, 11, 12, 13, 14, 16, 17)
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            assertCard()
            controller.onClick(clickEvent(player.openInventory, 29))
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 1 → 2"
            assertCard()
            controller.onClick(clickEvent(player.openInventory, 6))
            val skins = player.openInventory.topInventory
            (2..44).forEach { skins.getItem(it) shouldBe null }
            (45..53).forEach { skins.getItem(it) shouldNotBe null }
            controller.onClick(clickEvent(player.openInventory, 45))
            assertCard()
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `vehicle cards adjust steering while a normal pig keeps its rider view toggle`() {
        val config = MountModuleConfig.load(dataPath)
        val catalog = config.catalog()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(2, false, false, riderViewAutoHide = true)
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { config },
            catalogProvider = { catalog },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = purchases,
            sessions = mockk(relaxed = true),
        )
        val player = server.addPlayer("RoadRider")
        player.addAttachment(plugin, "arc.mounts.use", true)
        controller.start()
        try {
            for (vehicle in MountVehicle.entries) {
                controller.openDetail(player, vehicle.id)
                val inventory = player.openInventory.topInventory
                val road = vehicle is RoadVehicle
                inventory.size shouldBe if (road) 36 else 27
                val toggle = inventory.size - 3
                val button = checkNotNull(inventory.getItem(toggle))
                plainName(button) shouldBe "Управление клавишами"
                checkNotNull(button.itemMeta.lore()).flatMap(::controlKeys) shouldBe listOf("arc.ui.control.lmb")
                val occupied = listOf(1, 2, 4, 11, 12, 13, 14, 15) +
                    if (road) listOf(20, 22, 24, 29, 31) else listOf(20, 22)
                (0 until inventory.size).filter { inventory.getItem(it) != null } shouldBe occupied + toggle
                controller.onClick(clickEvent(player.openInventory, toggle))
                verify(exactly = 1) { purchases.setSteerByLook(any(), checkNotNull(catalog[vehicle.id]), true, any()) }
            }
            verify(exactly = 0) { purchases.setRiderViewAutoHide(any(), any(), any(), any()) }

            val pig = checkNotNull(catalog["pig"])
            controller.openDetail(player, pig.id)
            val inventory = player.openInventory.topInventory
            val toggle = inventory.size - 3
            plainName(inventory.getItem(toggle)) shouldBe "Корпус: скрывается"
            controller.onClick(clickEvent(player.openInventory, toggle))
            verify(exactly = 1) { purchases.setRiderViewAutoHide(any(), pig, false, any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `road steps replace old selections and bind only the displayed unlocked heights`() {
        val config = MountModuleConfig.load(dataPath)
        val car = checkNotNull(config.catalog()["vesta"])
        val catalog = MountCatalog(listOf(car))
        var profile = MountProfile(2, false, false, selectedStepHeightHundredths = 150)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), car) } answers { profile }
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        every { purchases.setStepHeightTuning(any(), car, any(), any(), any()) } answers {
            profile = profile.copy(selectedStepHeightHundredths = arg(3))
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        val controller = mountGuiController({ config }, { catalog }, ownership, mockk(relaxed = true), purchases, mockk(relaxed = true))
        val player = server.addPlayer("StepRider")
        player.addAttachment(plugin, "arc.mounts.use", true)
        fun button(slot: Int) = checkNotNull(player.openInventory.topInventory.getItem(slot))
        fun click(slot: Int) = controller.onClick(clickEvent(player.openInventory, slot))
        controller.start()
        try {
            controller.openDetail(player, car.id)
            val slots = listOf(20, 22, 24)
            slots.map { plainName(button(it)) } shouldBe listOf("Подъём: 2.00 блока", "Подъём: 3.00 блока", "Подъём: 4.00 блока")
            slots.map { button(it).itemMeta.enchantmentGlintOverride } shouldBe listOf(true, false, false)
            for (slot in slots) checkNotNull(button(slot).itemMeta.lore()).flatMap(::controlKeys) shouldBe emptyList()
            for (slot in 20..24) click(slot)
            profile = profile.copy(level = 3)
            controller.openDetail(player, car.id)
            for (slot in listOf(20, 21, 23)) click(slot)
            verify(exactly = 0) { purchases.setStepHeightTuning(any(), any(), any(), any(), any()) }
            for ((slot, height) in listOf(22 to 300, 24 to 400, 20 to 200)) {
                checkNotNull(button(slot).itemMeta.lore()).flatMap(::controlKeys) shouldBe listOf("arc.ui.control.lmb")
                click(slot)
                profile.selectedStepHeightHundredths shouldBe height
                slots.filter { button(it).itemMeta.enchantmentGlintOverride } shouldBe listOf(slot)
                click(slot)
            }
            verify(exactly = 3) { purchases.setStepHeightTuning(any(), car, any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `a test rider can only change steering without unlocking the vehicle`() {
        val config = MountModuleConfig.load(dataPath)
        val bike = checkNotNull(config.catalog()["ducati"])
        val catalog = MountCatalog(listOf(bike))
        var profile = MountProfile(0, false, false)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), bike) } answers { profile }
            every { favoriteMountId(any()) } returns null
        }
        val sessions = mockk<MountSessionController>(relaxed = true)
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        every { purchases.setSteerByLook(any(), bike, any(), any()) } answers {
            profile = profile.copy(steerByLook = thirdArg())
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        val controller = mountGuiController({ config }, { catalog }, ownership, mockk(relaxed = true), purchases, sessions)
        val player = server.addPlayer("TestPilot")
        controller.start()
        try {
            player.addAttachment(plugin, "arc.mounts.use", true)
            controller.openList(player)
            val locked = player.openInventory.topInventory
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            player.openInventory.topInventory shouldBe locked
            val admin = player.addAttachment(plugin, "arc.mounts.admin", true)
            controller.openList(player)
            val icon = checkNotNull(player.openInventory.topInventory.getItem(0))
            checkNotNull(icon.itemMeta.lore()).flatMap(::controlKeys) shouldBe listOf("arc.ui.control.rmb")
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            val trial = player.openInventory.topInventory
            trial.size shouldBe 27
            val toggle = trial.size - 3
            plainName(trial.getItem(toggle)) shouldBe "Управление клавишами"
            (0 until trial.size).filter { trial.getItem(it) != null } shouldBe listOf(4, trial.size - 9, toggle)
            controller.onClick(clickEvent(player.openInventory, toggle, ClickType.SHIFT_LEFT))
            controller.onClick(clickEvent(player.openInventory, trial.size - 5))
            profile.steerByLook shouldBe false
            controller.onClick(clickEvent(player.openInventory, toggle))
            profile.steerByLook shouldBe true
            profile.unlocked shouldBe false
            plainName(player.openInventory.topInventory.getItem(toggle)) shouldBe "Управление по взгляду"
            verify(exactly = 1) { sessions.reconcileSteering(player.uniqueId, bike.id, true) }
            verify(exactly = 0) { sessions.reconcileSettings(any(), any(), any()) }
            controller.onClick(clickEvent(player.openInventory, trial.size - 9))
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe plainName(icon)
            controller.openDetail(player, bike.id)
            plainName(player.openInventory.topInventory.getItem(toggle)) shouldBe "Управление по взгляду"
            player.removeAttachment(admin)
            controller.onClick(clickEvent(player.openInventory, toggle))
            verify(exactly = 1) { purchases.setSteerByLook(any(), bike, any(), any()) }
            verify(exactly = 0) { sessions.spawn(any(), any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `personal vehicles cannot open certificate confirmation by command or through the trade list`() {
        val config = MountModuleConfig.load(dataPath)
        val catalog = config.catalog()
        val sessions = mockk<MountSessionController>(relaxed = true)
        val previewed = mutableListOf<String>()
        val transfer = MountTransferController(
            plugin, mockk {
                every { enabled } returns true
                every { text(any(), any()) } answers { secondArg() }
                every { lines(any(), any()) } answers { secondArg() }
            },
            catalog, mockk(relaxed = true), mockk(), sessions, { false }, { _, _ -> },
            profile = { _, mount -> previewed += mount.id; MountProfile(2, false, false) },
            scheduler = BukkitTaskScheduler(plugin),
            backgroundStyle = { null },
            dataPath = dataPath,
        )
        var ownsPig = false
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } answers {
                val mount = secondArg<MountDefinition>()
                val owned = mount.vehicle != null || (ownsPig && mount.id == "pig")
                MountProfile(if (owned) 2 else 0, false, false)
            }
            every { favoriteMountId(any()) } returns null
        }
        val controller = mountGuiController(
            configProvider = { config }, catalogProvider = { catalog }, ownership = ownership,
            wallet = mockk(relaxed = true), purchases = mockk(relaxed = true), sessions = sessions, transfers = { transfer },
        )
        val player = server.addPlayer("RoadOwner")
        player.addAttachment(plugin, "arc.mounts.use", true)
        controller.start()
        try {
            for (vehicle in MountVehicle.entries) {
                transfer.confirm(player, vehicle.id)
                PlainTextComponentSerializer.plainText().serialize(checkNotNull(player.nextComponentMessage())) shouldBe
                    "Транспорт с личным багажником нельзя передать."
            }
            previewed.isEmpty() shouldBe true
            controller.openTrade(player)
            plainName(player.openInventory.topInventory.getItem(4)) shouldBe "Нет маунтов для передачи"
            plainName(player.openInventory.topInventory.getItem(11)) shouldBe "Все · 0"
            ownsPig = true
            controller.openTrade(player)
            plainName(player.openInventory.topInventory.getItem(11)) shouldBe "Все · 1"
            controller.onClick(clickEvent(player.openInventory, 0))
            previewed shouldBe listOf("pig")
            plainName(player.openInventory.topInventory.getItem(15)) shouldBe "Упаковать маунта"
        } finally {
            controller.shutdown()
            transfer.close()
        }
    }

    @Test
    fun `owned service lists fit their cards and keep controls on their bottom row`() {
        var mounts = listOf(testMount())
        var ownedCount = 0
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } answers { MountProfile(if (ownedCount > 0) 1 else 0, false, false) }
            every { favoriteMountId(any()) } returns null
        }
        val transfer = mockk<MountTransferController>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(mounts) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = mockk(relaxed = true),
            transfers = { transfer },
        )
        val player = server.addPlayer("CompactRider")
        controller.start()
        try {
            listOf(controller::openUpgrades, controller::openTrade).forEach { open ->
                listOf(0 to 18, 1 to 18, 9 to 18, 10 to 27, 18 to 27, 19 to 36, 45 to 54, 46 to 54).forEach { (count, size) ->
                    ownedCount = count
                    mounts = (0 until count.coerceAtLeast(1)).map { index -> testMount().copy(id = "compact-$index", displayName = "Маунт $index") }
                    open(player)
                    val inventory = player.openInventory.topInventory
                    inventory.size shouldBe size
                    plainName(inventory.getItem(size - 7)) shouldBe "Все · $count"
                    inventory.getItem(size - 2) shouldBe null
                    (size - 9 until size).filter { inventory.getItem(it) != null } shouldBe
                        listOf(0, 2, 3, 4, 5, 8).map { size - 9 + it }
                    if (count == 0) plainName(inventory.getItem(4)) shouldBe "Коллекция пока пуста"
                    if (count == 1) (1..8).forEach { inventory.getItem(it) shouldBe null }
                    if (count == 46) {
                        controller.onClick(clickEvent(player.openInventory, 53))
                        player.openInventory.topInventory.size shouldBe 18
                        plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 45"
                        plainName(player.openInventory.topInventory.getItem(9)) shouldBe "Предыдущая страница"
                        controller.onClick(clickEvent(player.openInventory, 9))
                        player.openInventory.topInventory.size shouldBe 54
                        plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 0"
                    }
                }
            }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `upgrades open the same detail card and restore the filtered list without charging`() {
        val mount = testMount().copy(displayName = "Улучшенный", movement = MountMovement.FLYING)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = purchases,
            sessions = mockk(relaxed = true),
            merchantAllowed = { true },
        )
        val player = server.addPlayer("UpgradeDestinations")
        controller.start()
        try {
            controller.openUpgrades(player)
            val footer = checkNotNull(player.openInventory.topInventory.getItem(0)?.itemMeta?.lore())
            footer.flatMap(::controlKeys) shouldBe listOf("arc.ui.control.lmb")
            PlainTextComponentSerializer.plainText().serialize(footer.last()).endsWith("открыть карточку") shouldBe true
            controller.onClick(clickEvent(player.openInventory, 12))
            player.openInventory.topInventory.getItem(12)?.type shouldBe Material.FEATHER
            controller.onClick(clickEvent(player.openInventory, 0))
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 1 → 2"
            controller.onClick(clickEvent(player.openInventory, 27))
            player.openInventory.topInventory.size shouldBe 18
            player.openInventory.topInventory.getItem(12)?.itemMeta?.enchantmentGlintOverride shouldBe true
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(27)) shouldBe "Назад"
            plainName(player.openInventory.topInventory.getItem(22)) shouldBe "Ночное зрение"
            controller.onClick(clickEvent(player.openInventory, 27))
            player.openInventory.topInventory.size shouldBe 18
            player.openInventory.topInventory.getItem(12)?.itemMeta?.enchantmentGlintOverride shouldBe true
            verify(exactly = 0) { purchases.purchaseLevel(any(), any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `shop opens purchase progression for an unowned priced mount`() {
        val mount = testMount().copy(id = "priced", displayName = "Доступный")
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = mockk(relaxed = true),
            merchantAllowed = { true },
        )
        val player = server.addPlayer("ShopRider")
        controller.start()
        try {
            controller.openShop(player)
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Доступный"
            controller.onClick(clickEvent(player.openInventory, 0))
            plainName(player.openInventory.topInventory.getItem(11)).startsWith("Уровень 1") shouldBe true
            controller.onClick(clickEvent(player.openInventory, 11))
            player.openInventory.topInventory.size shouldBe 27
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `collection context never opens paid confirmation even beside merchant`() {
        val mount = testMount().copy(id = "collection-paid", displayName = "Коллекционный")
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = purchases,
            sessions = mockk(relaxed = true),
            merchantAllowed = { true },
        )
        val player = server.addPlayer("CollectionPaidRider")

        controller.start()
        try {
            controller.openDetail(player, mount.id)
            controller.onClick(clickEvent(player.openInventory, 29))
            player.openInventory.topInventory.size shouldBe 36
            verify(exactly = 0) { purchases.purchaseLevel(any(), mount, 2, any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `level click buys exactly the displayed tier once and refreshes the same card after payment`() {
        val mount = testMount()
        var level = 1
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } answers { MountProfile(level, false, false) }
            every { favoriteMountId(any()) } returns null
        }
        lateinit var complete: (MountPurchaseResult) -> Unit
        val purchases = mockk<MountPurchaseCoordinator> {
            every { purchaseLevel(any(), mount, any(), any()) } answers { complete = lastArg() }
        }
        val config = interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400)))
        val controller = mountGuiController(
            configProvider = { config }, catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership, wallet = mockk(relaxed = true), purchases = purchases,
            sessions = mockk(relaxed = true), merchantAllowed = { true },
        )
        val player = server.addPlayer("UpgradesPaidRider")
        fun clickUpgrade() = controller.onClick(clickEvent(player.openInventory, 29))
        controller.start()
        try {
            controller.openUpgrades(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            clickUpgrade()
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Покупка выполняется…"
            clickUpgrade()
            verify(exactly = 1) { purchases.purchaseLevel(any(), mount, 2, any()) }
            complete(MountPurchaseResult.InsufficientFunds)
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 1 → 2"
            clickUpgrade()
            verify(exactly = 2) { purchases.purchaseLevel(any(), mount, 2, any()) }
            level = 2
            complete(MountPurchaseResult.Success)
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 2 → 3"
            clickUpgrade()
            verify(exactly = 0) { purchases.purchaseLevel(any(), mount, 3, any()) }
            repeat(5) { server.scheduler.performOneTick() }
            clickUpgrade()
            verify(exactly = 1) { purchases.purchaseLevel(any(), mount, 3, any()) }
            level = 3
            complete(MountPurchaseResult.Success)
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 3 · максимум"
            clickUpgrade()
            verify(exactly = 3) { purchases.purchaseLevel(any(), any(), any(), any()) }
            controller.onClick(clickEvent(player.openInventory, 27))
            player.openInventory.topInventory.size shouldBe 18
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `stale price currency or level requires a fresh click and a late callback cannot replace another screen`() {
        val base = testMount()
        var mount = base
        var level = 1
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } answers { MountProfile(level, false, false) }
            every { favoriteMountId(any()) } returns null
        }
        lateinit var complete: (MountPurchaseResult) -> Unit
        val purchases = mockk<MountPurchaseCoordinator> {
            every { purchaseLevel(any(), any(), any(), any()) } answers { complete = lastArg() }
        }
        val config = interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400)))
        val controller = mountGuiController(
            configProvider = { config }, catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership, wallet = mockk(relaxed = true), purchases = purchases,
            sessions = mockk(relaxed = true), merchantAllowed = { true },
        )
        val player = server.addPlayer("UpgradeQuote")
        fun clickUpgrade() = controller.onClick(clickEvent(player.openInventory, 29))
        controller.start()
        try {
            controller.openShop(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            mount = base.copy(levels = base.levels.mapIndexed { i, def -> if (i == 1) def.copy(price = 123.0) else def })
            clickUpgrade()
            mount = mount.copy(currency = "tokens")
            clickUpgrade()
            level = 2
            clickUpgrade()
            verify(exactly = 0) { purchases.purchaseLevel(any(), any(), any(), any()) }
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 2 → 3"
            clickUpgrade()
            verify(exactly = 1) { purchases.purchaseLevel(any(), mount, 3, any()) }
            controller.openList(player)
            val newest = player.openInventory.topInventory
            level = 3
            complete(MountPurchaseResult.Success)
            (player.openInventory.topInventory === newest) shouldBe true
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `remote owned management never opens paid confirmation without the merchant`() {
        val mount = testMount()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = purchases,
            sessions = mockk(relaxed = true),
            merchantAllowed = { false },
        )
        val player = server.addPlayer("RemoteManagementRider")

        controller.start()
        try {
            controller.openDetail(player, mount.id)
            controller.onClick(clickEvent(player.openInventory, 29))
            player.openInventory.topInventory.size shouldBe 36
            controller.onClick(clickEvent(player.openInventory, 22))
            controller.onClick(clickEvent(player.openInventory, 7))
            player.openInventory.topInventory.size shouldBe 36
            controller.onClick(clickEvent(player.openInventory, 6))
            player.openInventory.topInventory.size shouldBe 54
            controller.onClick(clickEvent(player.openInventory, 1))
            player.openInventory.topInventory.size shouldBe 54
            controller.onClick(clickEvent(player.openInventory, 45))
            player.openInventory.topInventory.size shouldBe 36
            verify(exactly = 0) { purchases.purchaseLevel(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseAbility(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseSkin(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseGlow(any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseSize(any(), any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `walking away before the level click prevents a charge and removes the payment action`() {
        val mount = testMount()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        var atMerchant = true
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk {
                every { walletForCurrency("vault") } answers { self as MountWallet }
                every { available } returns true
                every { balanceMinor(any()) } returns 1_000_000L
            },
            purchases = purchases,
            sessions = mockk(relaxed = true),
            merchantAllowed = { atMerchant },
        )
        val player = server.addPlayer("StaleConfirmationRider")

        controller.start()
        try {
            controller.openShop(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            atMerchant = false
            controller.onClick(clickEvent(player.openInventory, 29))
            player.openInventory.topInventory.size shouldBe 36
            player.openInventory.topInventory.getItem(29)?.itemMeta?.lore().orEmpty().flatMap(::controlKeys) shouldBe emptyList()
            atMerchant = true
            controller.onClick(clickEvent(player.openInventory, 29))
            verify(exactly = 0) { purchases.purchaseLevel(any(), mount, 2, any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `reused shop collection rechecks merchant before opening a paid mount`() {
        val mount = testMount().copy(id = "priced", displayName = "Доступный")
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(0, false, false)
            every { favoriteMountId(any()) } returns null
        }
        var atMerchant = true
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk(relaxed = true),
            purchases = mockk(relaxed = true),
            sessions = mockk(relaxed = true),
            merchantAllowed = { atMerchant },
        )
        val player = server.addPlayer("StaleShopRider")

        controller.start()
        try {
            controller.openShop(player)
            atMerchant = false
            controller.onClick(clickEvent(player.openInventory, 0))
            player.openInventory.topInventory.size shouldBe 18
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Доступный"
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `category switch uses a distinct resource-pack icon for every mount type`() {
        val walking = testMount().copy(id = "walking", movement = MountMovement.WALKING)
        val flying = testMount().copy(id = "flying", movement = MountMovement.FLYING)
        val swimming = testMount().copy(id = "swimming", movement = MountMovement.SWIMMING)
        val tuning =
            MountTuningDefinition(
                speedPercentages = listOf(50, 65, 80, 90, 100),
                walkingStepHeightsHundredths = listOf(110, 150, 200, 300, 400),
                walkingMaxStepHeightByLevelHundredths = listOf(110, 200, 400),
            )
        val styles =
            mapOf(
                MountGuiItemRole.CATEGORY_ALL to MountGuiItemStyle(Material.COMPASS, 11023),
                MountGuiItemRole.CATEGORY_FLYING to MountGuiItemStyle(Material.FEATHER, 11024),
                MountGuiItemRole.CATEGORY_WALKING to MountGuiItemStyle(Material.SADDLE, 11025),
                MountGuiItemRole.CATEGORY_SWIMMING to MountGuiItemStyle(Material.HEART_OF_THE_SEA, 11026),
            )
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val config = mockk<MountModuleConfig> {
            every { listTitle } returns "Коллекция маунтов"
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } answers { styles[firstArg()] ?: MountGuiItemStyle() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(walking, flying, swimming)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 1_000_000L },
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("IconRider")

        controller.start()
        try {
            controller.openList(player)
            val original = player.openInventory.topInventory
            val controls = listOf(Material.COMPASS, Material.FEATHER, Material.SADDLE, Material.HEART_OF_THE_SEA)
            controls.forEachIndexed { index, material ->
                val icon = checkNotNull(player.openInventory.topInventory.getItem(11 + index))
                icon.type shouldBe material
                icon.customModelDataOrNull shouldBe 11023 + index
            }
            listOf(14 to "Вода", 12 to "Воздух", 13 to "Земля", 11 to "Все").forEach { (slot, title) ->
                server.pluginManager.callEvent(clickEvent(player.openInventory, slot))
                val inventory = player.openInventory.topInventory
                (inventory === original) shouldBe true
                val count = if (slot == 11) 3 else 1
                plainName(inventory.getItem(slot)) shouldBe "$title · $count"
                (0..8).count { inventory.getItem(it) != null } shouldBe count
                (11..14).filter { inventory.getItem(it)?.itemMeta?.enchantmentGlintOverride == true } shouldBe listOf(slot)
            }
            verify(exactly = 3) { ownership.profile(any(), any()) }
            verify(exactly = 1) { ownership.favoriteMountId(any()) }
            verify(exactly = 3) { config.guiLines("list.mount-owned-core", any()) }
            controller.openList(player)
            verify(exactly = 6) { ownership.profile(any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `detail edits tuning directly and levels return to the same card`() {
        val mount =
            testMount().copy(
                movement = MountMovement.WALKING,
                sizeOptions =
                    listOf(
                        MountSizeOptionDefinition("keychain", "Брелок ×0.1", 0.1, grantOnly = true),
                        MountSizeOptionDefinition("standard", "Обычный ×1", 1.0),
                        MountSizeOptionDefinition("huge", "Огромный ×2", 2.0, minimumLevel = 2),
                        MountSizeOptionDefinition("absurd", "Абсурдный ×3", 3.0, minimumLevel = 3),
                        MountSizeOptionDefinition("colossal", "Колоссальный ×10", 10.0, grantOnly = true),
                    ),
            )
        val tuning =
            MountTuningDefinition(
                speedPercentages = listOf(50, 65, 80, 90, 100),
                walkingStepHeightsHundredths = listOf(110, 150, 200, 300, 400),
                walkingMaxStepHeightByLevelHundredths = listOf(110, 200, 400),
            )
        var profile =
            MountProfile(
                level = 2,
                glowOwned = false,
                glowDisabled = false,
                ownedSizeIds = setOf("keychain"),
                selectedSpeedPercentage = 65,
                selectedStepHeightHundredths = 150,
                selectedSizeId = "keychain",
            )
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } answers { profile }
            every { favoriteMountId(any()) } returns null
        }
        val config = mockk<MountModuleConfig> {
            every { detailTitle } returns "Маунт: <mount>"
            every { progressionTitle } returns "Развитие: <mount>"
            every { sessionDuration } returns Duration.ofHours(12)
            every { idleTimeout } returns Duration.ofMinutes(5)
            every { purchasesEnabled } returns true
            every { quickSummonWhistle } returns true
            every { motionTiming } returns MountMotionTiming(Duration.ofMillis(250), Duration.ZERO, Duration.ofMillis(200))
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
            every { message(any(), any()) } answers { secondArg() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        every { purchases.setSpeedTuning(any(), mount, tuning, 90, any()) } answers {
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        every { purchases.setSizeTuning(any(), mount, "standard", any()) } answers {
            profile = profile.copy(selectedSizeId = "standard")
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        every { purchases.setSizeTuning(any(), mount, "keychain", any()) } answers {
            profile = profile.copy(selectedSizeId = "keychain")
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        every { purchases.setRiderViewAutoHide(any(), mount, true, any()) } answers {
            lastArg<(MountPurchaseResult) -> Unit>()(MountPurchaseResult.Success)
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 1_000_000L },
                purchases = purchases,
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("TuningRider")

        controller.start()
        try {
            controller.openDetail(player, mount.id)
            plainName(player.openInventory.topInventory.getItem(47)) shouldBe "Уровень 2 → 3"
            player.openInventory.topInventory.size shouldBe 54
            plainName(player.openInventory.topInventory.getItem(40)) shouldBe "Ночное зрение"

            plainName(player.openInventory.topInventory.getItem(12)) shouldBe "Скорость: 65%"
            player.openInventory.topInventory.getItem(12)?.itemMeta?.enchantmentGlintOverride shouldBe true
            checkNotNull(player.openInventory.topInventory.getItem(12)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .none { "▶" in it } shouldBe true
            plainName(player.openInventory.topInventory.getItem(21)) shouldBe "Подъём: 1.50 блока"
            player.openInventory.topInventory.getItem(21)?.itemMeta?.enchantmentGlintOverride shouldBe true
            plainName(player.openInventory.topInventory.getItem(24)) shouldBe "Подъём: 4.00 блока"
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Размер: брелок ×0.1"
            plainName(player.openInventory.topInventory.getItem(30)) shouldBe "Размер: обычный ×1"
            plainName(player.openInventory.topInventory.getItem(31)) shouldBe "Размер: огромный ×2"
            plainName(player.openInventory.topInventory.getItem(32)) shouldBe "Размер: абсурдный ×3"
            plainName(player.openInventory.topInventory.getItem(33)) shouldBe "Размер: колоссальный ×10"
            player.openInventory.topInventory.getItem(33)?.type shouldBe Material.RED_DYE
            checkNotNull(player.openInventory.topInventory.getItem(33)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
                .any { it == "Особый размер" } shouldBe true
            plainName(player.openInventory.topInventory.getItem(51)) shouldBe "Корпус: всегда виден"

            controller.onClick(clickEvent(player.openInventory, 30))
            verify(exactly = 1) { purchases.setSizeTuning(any(), mount, "standard", any()) }
            controller.onClick(clickEvent(player.openInventory, 32))
            controller.onClick(clickEvent(player.openInventory, 33))
            verify(exactly = 1) { purchases.setSizeTuning(any(), any(), any(), any()) }

            controller.onClick(clickEvent(player.openInventory, 29))
            verify(exactly = 1) { purchases.setSizeTuning(any(), mount, "keychain", any()) }

            controller.onClick(clickEvent(player.openInventory, 51))
            verify(exactly = 1) { purchases.setRiderViewAutoHide(any(), mount, true, any()) }

            controller.onClick(clickEvent(player.openInventory, 24))
            verify(exactly = 0) { purchases.setStepHeightTuning(any(), any(), any(), any(), any()) }

            controller.onClick(clickEvent(player.openInventory, 14))

            verify(exactly = 1) { purchases.setSpeedTuning(any(), mount, tuning, 90, any()) }
            player.openInventory.topInventory.size shouldBe 54
            verify(exactly = 0) { purchases.purchaseGlow(any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseAbility(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseSkin(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseSize(any(), any(), any(), any()) }

            player.openInventory.topInventory.getItem(45) shouldBe null
            controller.onClick(clickEvent(player.openInventory, 47))
            plainName(player.openInventory.topInventory.getItem(47)) shouldBe "Уровень 2 → 3"
            verify(exactly = 0) { purchases.purchaseLevel(any(), any(), any(), any()) }
            player.openInventory.topInventory.size shouldBe 54
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `ravager skins show only real deltas and localized visible trails`() {
        val trail =
            MountTrailDefinition(
                particle = "END_ROD",
                displayName = "Звёздный след",
                count = 3,
                backOffset = 0.28,
                heightRatio = 0.38,
            )
        val ravager =
            testMount().copy(
                id = "ravager",
                movement = MountMovement.WALKING,
                entityType = "RAVAGER",
                displayName = "Разоритель",
                appearance = MountAppearance(scale = 0.82),
                skins =
                    listOf(
                        MountSkinDefinition(
                            id = "starlight",
                            displayName = "Звёздный комплект",
                            iconMaterial = "AMETHYST_SHARD",
                            price = 2_500_000.0,
                            appearance = MountAppearance(scale = 0.82),
                            trail = trail,
                        ),
                    ),
            )
        val profile = MountProfile(level = 3, glowOwned = false, glowDisabled = false, ownedSkinIds = setOf("starlight"))
        val ownership = mockk<MountOwnership> {
            every { profile(any(), ravager) } returns profile
            every { favoriteMountId(any()) } returns null
        }
        val tuning = MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))
        val config = mockk<MountModuleConfig> {
            every { detailTitle } returns "Разоритель"
            every { skinsTitle } returns "Облики маунта"
            every { sessionDuration } returns Duration.ofHours(12)
            every { idleTimeout } returns Duration.ofMinutes(5)
            every { purchasesEnabled } returns true
            every { quickSummonWhistle } returns true
            every { motionTiming } returns MountMotionTiming(Duration.ofMillis(250), Duration.ZERO, Duration.ofMillis(200))
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
            every { message(any(), any()) } answers { secondArg() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(ravager)) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = mockk(relaxed = true),
            )
        val player = server.addPlayer("RavagerStylist")

        controller.start()
        try {
            controller.openDetail(player, ravager.id)
            controller.onClick(clickEvent(player.openInventory, 6))

            val classicLore = checkNotNull(player.openInventory.topInventory.getItem(0)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
            classicLore.any { "0.82" in it || "взрослый" in it } shouldBe false
            classicLore.first(String::isNotEmpty) shouldBe "Базовый облик без следа."

            val starlightLore = checkNotNull(player.openInventory.topInventory.getItem(1)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
            starlightLore.any { it == "След: Звёздный след" } shouldBe true
            starlightLore.any { "END_ROD" in it || "0.82" in it || "взрослый" in it } shouldBe false

            controller.onClick(clickEvent(player.openInventory, 45))
            player.openInventory.topInventory.size shouldBe 45
            plainName(player.openInventory.topInventory.getItem(4)) shouldBe "Разоритель"
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `purchase confirmation owns the balance decision and insufficient accept is a no-op`() {
        val mount = testMount()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val tuning = MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))
        val config = mockk<MountModuleConfig> {
            every { detailTitle } returns "Маунт"
            every { confirmTitle } returns "Покупка маунта"
            every { sessionDuration } returns Duration.ofHours(12)
            every { idleTimeout } returns Duration.ofMinutes(5)
            every { purchasesEnabled } returns true
            every { quickSummonWhistle } returns true
            every { motionTiming } returns MountMotionTiming(Duration.ofMillis(250), Duration.ZERO, Duration.ofMillis(200))
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
            every { message(any(), any()) } answers { secondArg() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 500_000L },
                purchases = purchases,
                sessions = mockk(relaxed = true),
                merchantAllowed = { true },
            )
        val player = server.addPlayer("CarefulBuyer")

        controller.start()
        try {
            controller.openShop(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            controller.onClick(clickEvent(player.openInventory, 7))

            plainName(player.openInventory.topInventory.getItem(15)) shouldBe "Недостаточно средств"
            player.openInventory.topInventory.contents.all { it != null } shouldBe true
            val info = checkNotNull(player.openInventory.topInventory.getItem(13)?.itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
            info.any { it.startsWith("Баланс: ") } shouldBe true
            info.any { it.startsWith("Не хватает: ") } shouldBe true

            controller.onClick(clickEvent(player.openInventory, 15))
            verify(exactly = 0) { purchases.purchaseGlow(any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `canceling an ability confirmation returns to the combined card without purchase`() {
        val mount = testMount()
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns MountProfile(1, false, false)
            every { favoriteMountId(any()) } returns null
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller = mountGuiController(
            configProvider = { interactionConfig(MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))) },
            catalogProvider = { MountCatalog(listOf(mount)) },
            ownership = ownership,
            wallet = mockk {
                every { walletForCurrency("vault") } answers { self as MountWallet }
                every { balanceMinor(any()) } returns 5_000_000L
            },
            purchases = purchases,
            sessions = mockk(relaxed = true),
            merchantAllowed = { true },
        )
        val player = server.addPlayer("CancelSettingsBuyer")
        controller.start()
        try {
            controller.openShop(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            controller.onClick(clickEvent(player.openInventory, 22))
            player.openInventory.topInventory.size shouldBe 27
            controller.onClick(clickEvent(player.openInventory, 11))
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(22)) shouldBe "Ночное зрение"
            plainName(player.openInventory.topInventory.getItem(27)) shouldBe "Назад"
            verify(exactly = 0) { purchases.purchaseAbility(any(), any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `detail progression skins and confirmation ignore every non-left click`() {
        val mount = testMount()
        val tuning = MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))
        val config = interactionConfig(tuning)
        val profile = MountProfile(level = 1, glowOwned = false, glowDisabled = false)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), mount) } returns profile
            every { favoriteMountId(any()) } returns null
            every { setFavoriteMount(any(), mount) } returns CompletableFuture.completedFuture(null)
        }
        val purchases = mockk<MountPurchaseCoordinator>(relaxed = true)
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(listOf(mount)) },
                ownership = ownership,
                wallet = mockk { every { walletForCurrency("vault") } answers { self as MountWallet }; every { balanceMinor(any()) } returns 1_000_000L },
                purchases = purchases,
                sessions = mockk(relaxed = true),
                merchantAllowed = { true },
            )
        val player = server.addPlayer("ExactLeftRider")
        val nonLeftClicks =
            listOf(
                ClickType.RIGHT,
                ClickType.SHIFT_LEFT,
                ClickType.SHIFT_RIGHT,
                ClickType.NUMBER_KEY,
                ClickType.MIDDLE,
                ClickType.DOUBLE_CLICK,
            )

        controller.start()
        try {
            controller.openShop(player)
            controller.onClick(clickEvent(player.openInventory, 0))
            nonLeftClicks.forEach { controller.onClick(clickEvent(player.openInventory, 1, it)) }
            verify(exactly = 0) { ownership.setFavoriteMount(any(), any()) }
            nonLeftClicks.forEach { controller.onClick(clickEvent(player.openInventory, 29, it)) }
            verify(exactly = 0) { purchases.purchaseLevel(any(), any(), any(), any()) }
            player.openInventory.topInventory.size shouldBe 36
            nonLeftClicks.forEach {
                controller.onClick(clickEvent(player.openInventory, 22, it))
                controller.onClick(clickEvent(player.openInventory, 6, it))
                controller.onClick(clickEvent(player.openInventory, 7, it))
                player.openInventory.topInventory.size shouldBe 36
            }

            controller.onClick(clickEvent(player.openInventory, 6))
            player.openInventory.topInventory.size shouldBe 54
            nonLeftClicks.forEach {
                controller.onClick(clickEvent(player.openInventory, 1, it))
                controller.onClick(clickEvent(player.openInventory, 45, it))
                player.openInventory.topInventory.size shouldBe 54
            }

            controller.onClick(clickEvent(player.openInventory, 45))
            player.openInventory.topInventory.size shouldBe 36
            controller.onClick(clickEvent(player.openInventory, 22))
            player.openInventory.topInventory.size shouldBe 27
            nonLeftClicks.forEach {
                controller.onClick(clickEvent(player.openInventory, 11, it))
                controller.onClick(clickEvent(player.openInventory, 15, it))
                player.openInventory.topInventory.size shouldBe 27
            }
            controller.onClick(clickEvent(player.openInventory, 11))
            player.openInventory.topInventory.size shouldBe 36
            verify(exactly = 0) { purchases.setSpeedTuning(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseAbility(any(), any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseGlow(any(), any(), any()) }
            verify(exactly = 0) { purchases.purchaseSkin(any(), any(), any(), any()) }
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `list controls accept only their advertised exact clicks`() {
        val mounts =
            (0 until 60).map { index ->
                testMount().copy(id = "bee-$index", displayName = "Маунт $index")
            }
        val tuning = MountTuningDefinition(listOf(50, 100), listOf(110, 200, 400), listOf(110, 200, 400))
        val config = interactionConfig(tuning)
        val ownership = mockk<MountOwnership> {
            every { profile(any(), any()) } returns MountProfile(level = 1, glowOwned = false, glowDisabled = false)
            every { favoriteMountId(any()) } returns null
        }
        val sessions = mockk<MountSessionController>(relaxed = true) {
            every { spawn(any(), any(), any(), any()) } returns MountSpawnResult.ALREADY_RIDING
        }
        val controller =
            mountGuiController(
                configProvider = { config },
                catalogProvider = { MountCatalog(mounts) },
                ownership = ownership,
                wallet = mockk(relaxed = true),
                purchases = mockk(relaxed = true),
                sessions = sessions,
            )
        val player = server.addPlayer("ListClickRider")
        val nonLeftClicks =
            listOf(
                ClickType.RIGHT,
                ClickType.SHIFT_LEFT,
                ClickType.SHIFT_RIGHT,
                ClickType.NUMBER_KEY,
                ClickType.MIDDLE,
                ClickType.DOUBLE_CLICK,
            )
        val unsupportedCardAndFilterClicks = nonLeftClicks - ClickType.RIGHT

        controller.start()
        try {
            nonLeftClicks.forEach {
                controller.openList(player)
                controller.onClick(clickEvent(player.openInventory, 53, it))
                plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 0"

                controller.onClick(clickEvent(player.openInventory, 45, it))
                player.openInventory.topInventory.size shouldBe 54
            }

            controller.openList(player)
            controller.onClick(clickEvent(player.openInventory, 53))
            plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 45"
            nonLeftClicks.forEach {
                controller.onClick(clickEvent(player.openInventory, 18, it))
                plainName(player.openInventory.topInventory.getItem(0)) shouldBe "Маунт 45"
            }

            unsupportedCardAndFilterClicks.forEach {
                controller.openList(player)
                controller.onClick(clickEvent(player.openInventory, 49, it))
                player.openInventory.topInventory.getItem(49)?.itemMeta?.enchantmentGlintOverride shouldBe false

                controller.onClick(clickEvent(player.openInventory, 0, it))
                player.openInventory.topInventory.size shouldBe 54
            }
            verify(exactly = 0) { sessions.spawn(any(), any(), any(), any()) }

            controller.openList(player)
            controller.onClick(clickEvent(player.openInventory, 49, ClickType.RIGHT))
            player.openInventory.topInventory.getItem(49)?.itemMeta?.enchantmentGlintOverride shouldBe false

            controller.openList(player)
            controller.onClick(clickEvent(player.openInventory, 49))
            plainName(player.openInventory.topInventory.getItem(4)) shouldBe "В этой категории пока пусто"
            controller.onClick(clickEvent(player.openInventory, 12))
            player.openInventory.topInventory.getItem(48)?.itemMeta?.enchantmentGlintOverride shouldBe true
            controller.onClick(clickEvent(player.openInventory, 0, ClickType.RIGHT))
            player.openInventory.topInventory.size shouldBe 36
            plainName(player.openInventory.topInventory.getItem(29)) shouldBe "Уровень 1 → 2"
        } finally {
            controller.shutdown()
        }
    }

    private fun clickEvent(
        view: org.bukkit.inventory.InventoryView,
        rawSlot: Int,
        clickType: ClickType = ClickType.LEFT,
    ): InventoryClickEvent {
        val action =
            when (clickType) {
                ClickType.RIGHT -> InventoryAction.PICKUP_HALF
                ClickType.SHIFT_LEFT,
                ClickType.SHIFT_RIGHT,
                -> InventoryAction.MOVE_TO_OTHER_INVENTORY
                ClickType.NUMBER_KEY -> InventoryAction.HOTBAR_SWAP
                ClickType.MIDDLE -> InventoryAction.CLONE_STACK
                ClickType.DOUBLE_CLICK -> InventoryAction.COLLECT_TO_CURSOR
                else -> InventoryAction.PICKUP_ALL
            }
        return InventoryClickEvent(
            view,
            InventoryType.SlotType.CONTAINER,
            rawSlot,
            clickType,
            action,
            if (clickType == ClickType.NUMBER_KEY) 0 else -1,
        )
    }

    private fun interactionConfig(tuning: MountTuningDefinition) =
        mockk<MountModuleConfig> {
            every { listTitle } returns "Коллекция маунтов"
            every { detailTitle } returns "Маунт: <mount>"
            every { progressionTitle } returns "Развитие: <mount>"
            every { skinsTitle } returns "Облики: <mount>"
            every { confirmTitle } returns "Подтверждение"
            every { sessionDuration } returns Duration.ofHours(12)
            every { idleTimeout } returns Duration.ofMinutes(5)
            every { purchasesEnabled } returns true
            every { quickSummonWhistle } returns true
            every { motionTiming } returns MountMotionTiming(Duration.ofMillis(250), Duration.ZERO, Duration.ofMillis(200))
            every { backCommand } returns ""
            every { this@mockk.tuning } returns tuning
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } answers {
                when (firstArg<MountGuiItemRole>()) {
                    MountGuiItemRole.PREVIOUS -> MountGuiItemStyle(Material.ARROW, 51810)
                    MountGuiItemRole.NEXT -> MountGuiItemStyle(Material.ARROW, 51811)
                    MountGuiItemRole.PREVIOUS_DISABLED -> MountGuiItemStyle(Material.ARROW, 51812)
                    MountGuiItemRole.NEXT_DISABLED -> MountGuiItemStyle(Material.ARROW, 51813)
                    else -> MountGuiItemStyle()
                }
            }
            every { message(any(), any()) } answers { secondArg() }
            every { guiText(any(), any()) } answers { secondArg() }
            every { guiLines(any(), any()) } answers { secondArg() }
        }

    private fun mountGuiController(
        configProvider: () -> MountModuleConfig,
        catalogProvider: () -> MountCatalog,
        ownership: MountOwnership,
        wallet: MountWallet,
        purchases: MountPurchaseCoordinator,
        sessions: MountSessionController,
        transfers: () -> MountTransferController? = { null },
        merchantAllowed: (Player) -> Boolean = { false },
    ): MountGuiController {
        val summons = MountSummonService(configProvider, catalogProvider, ownership, sessions)
        return MountGuiController(
            plugin = plugin,
            configProvider = configProvider,
            catalogProvider = catalogProvider,
            ownership = ownership,
            wallet = wallet,
            purchases = purchases,
            summons = summons,
            quickSummons = MountQuickSummonController(plugin, configProvider, summons),
            menuRuntime = menuRuntime,
            transfers = transfers,
            merchantAllowed = merchantAllowed,
        )
    }

    private fun controlKeys(component: Component): List<String> = buildList {
        if (component is TranslatableComponent && component.key().startsWith("arc.ui.control.")) add(component.key())
        component.children().forEach { addAll(controlKeys(it)) }
    }

    private fun plainName(stack: org.bukkit.inventory.ItemStack?): String =
        PlainTextComponentSerializer.plainText().serialize(checkNotNull(stack?.itemMeta?.displayName()))
}
