package ru.arc.mounts

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.arc.TestBase
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.arc.menu.MenuId
import ru.arc.menu.MenuSlot
import ru.arc.menu.MenuValidationCode
import ru.arc.menu.MenuValidationException
import java.nio.file.Files
import java.util.concurrent.Executors

class MountMenuConfigurationTest : TestBase() {
    @Test
    fun `each combination removes whole unavailable rows and anchors the footer below the controls`() {
        val catalog = MountMenuConfiguration.load(dataPath).catalog
        for (step in listOf(false, true)) for (size in listOf(false, true)) for (ability in listOf(false, true)) {
            val groups = listOfNotNull("speed", "step".takeIf { step }, "size".takeIf { size }, "ability".takeIf { ability })
            val id = MountMenuConfiguration.cardId(step, size, ability)
            val layout = catalog.require(id)
            layout.rows shouldBe groups.size + 2
            MountMenuConfiguration.cardRows(id) shouldBe layout.rows
            groups.forEachIndexed { index, group ->
                val first = (index + 1) * 9 + 2
                MountMenuConfiguration.optionIds(group).map { layout.slot(it).index } shouldBe (first..first + 4).toList()
            }
            val slots = layout.elements.values.flatMap { it.slots }.map(MenuSlot::index)
            slots.size shouldBe 9 + groups.size * 5
            slots.distinct().size shouldBe slots.size
            val footer = (layout.rows - 1) * 9
            listOf("back", "upgrade", "summon", "rider-view").map { layout.slot(it).index - footer } shouldBe listOf(0, 2, 4, 6)
        }
    }

    @Test
    fun `worker projects the illustrated layouts even when the host only ships its own catalog`() {
        val root = Files.createDirectories(dataPath.resolve("host-collision"))
        val seed = Config(root, MountMenuConfiguration.RESOURCE)
        seed.keys("menus.layouts") shouldBe setOf("host-only")
        seed.setInt("menus.layouts.mount-skins.elements.previous.slot", 45)
        seed.setInt("menus.layouts.mount-skins.elements.back.slot", 49)
        seed.setInt("menus.layouts.mount-skins.elements.next.slot", 53)
        seed.saveStrict()
        val host = root.resolve(MountMenuConfiguration.RESOURCE)
        val before = Files.readString(host)

        val prepared = Executors.newSingleThreadExecutor().use { executor ->
            executor.submit<Config> {
                val loader = object : ClassLoader(null) {}
                Thread.currentThread().contextClassLoader = loader
                MountMenuConfiguration.prepare(root).also {
                    assertSame(loader, Thread.currentThread().contextClassLoader)
                }
            }.get()
        }
        val catalog = MountMenuConfiguration.parse(prepared).catalog
        catalog.layouts.keys.any { it.value == "host-only" || it.value == "mount-tuning" } shouldBe false
        val skins = catalog.require(MenuId.of("mount-skins"))
        listOf("back", "previous", "next").map { skins.slot(it).index } shouldBe listOf(45, 48, 50)
        for (rows in 2..6) {
            for (empty in listOf(false, true)) {
                val layout = catalog.require(MountMenuConfiguration.listLayoutId(rows, empty))
                layout.rows shouldBe rows
                val footer = (rows - 1) * 9
                val controls = listOf("previous", "filter-all", "filter-flying", "filter-walking", "filter-swimming", "collection", "next")
                controls.map { layout.slot(it).index - footer } shouldBe listOf(0, 2, 3, 4, 5, 7, 8)
                if (empty) {
                    layout.slot("info").index shouldBe (rows - 2) / 2 * 9 + 4
                } else {
                    layout.region("mounts").map(MenuSlot::index) shouldBe (0 until footer).toList()
                }
            }
        }
        Files.readString(host) shouldBe before
        Files.exists(root.resolve("guis/mounts-defaults.yml")) shouldBe false
    }

    @Test
    fun `legacy settings and transfer slots never overwrite the new controls or the host file on reload`() {
        val root = Files.createDirectories(dataPath.resolve("operator-menu-file"))
        val seed = Config(root, MountMenuConfiguration.RESOURCE)
        seed.setInt("menus.layouts.mount-list.elements.filter.slot", 49)
        seed.setInt("menus.layouts.mount-detail.rows", 5)
        seed.setInt("menus.layouts.mount-detail.elements.favorite.slot", 13)
        seed.setInt("menus.layouts.mount-detail.elements.glow.slot", 24)
        seed.setInt("menus.layouts.mount-detail.elements.skins.slot", 40)
        seed.setInt("menus.layouts.mount-detail.elements.transfer.slot", 38)
        seed.setInt("menus.layouts.mount-tuning.rows", 5)
        seed.setInt("menus.layouts.mount-tuning.elements.back.slot", 36)
        seed.setInt("menus.layouts.mount-progression.elements.tuning.slot", 22)
        seed.setInt("menus.layouts.mount-progression.elements.info.slot", 3)
        seed.setInt("menus.layouts.mount-confirm.elements.accept.slot", 16)
        seed.setInt("menus.layouts.mount-skins.elements.back.slot", 47)
        seed.setString("menus.templates.background.material", "BLACK_STAINED_GLASS_PANE")
        seed.setString("menus.layouts.contracts-detail.elements.deposit.template", "operator-contract-button")
        seed.setString("menus.templates.operator-contract-button.name", "Operator deposit button")
        seed.saveStrict()
        val host = root.resolve(MountMenuConfiguration.RESOURCE)
        val before = Files.readString(host)
        val cached = ConfigManager.of(root, MountMenuConfiguration.RESOURCE)
        repeat(2) {
            val catalog = MountMenuConfiguration.load(root).catalog
            catalog.layouts.keys.any { it.value == "contracts-detail" || it.value == "mount-tuning" } shouldBe false
            val detail = catalog.require(MenuId.of("mount-detail"))
            detail.rows shouldBe 6
            val controls = listOf("favorite", "whistle", "icon", "skins", "glow", "back", "upgrade", "summon", "rider-view")
            controls.map { detail.slot(it).index } shouldBe listOf(1, 2, 4, 6, 7, 45, 47, 49, 51)
            listOf("speed", "step", "size", "ability").forEachIndexed { index, group ->
                val first = 11 + index * 9
                MountMenuConfiguration.optionIds(group).map { detail.slot(it).index } shouldBe (first..first + 4).toList()
            }
            detail.elements.keys.any { it.value == "transfer" || it.value == "settings" } shouldBe false
            catalog.require(MenuId.of("mount-progression")).slot("info").index shouldBe 3
            catalog.require(MenuId.of("mount-skins")).slot("back").index shouldBe 47
            catalog.require(MenuId.of("mount-confirm")).slot("accept").index shouldBe 16
            cached.intOrNull("menus.layouts.mount-detail.elements.glow.slot") shouldBe 24
            cached.stringOrNull("menus.templates.operator-contract-button.name") shouldBe "Operator deposit button"
            cached.stringOrNull("menus.templates.background.material") shouldBe "BLACK_STAINED_GLASS_PANE"
            Files.readString(host) shouldBe before
            ConfigManager.reloadAll()
        }
    }

    @Test
    fun `an invalid inherited confirmation layout is rejected without changing operator data`() {
        val root = Files.createDirectories(dataPath.resolve("invalid-confirmation"))
        val seed = Config(root, MountMenuConfiguration.RESOURCE)
        seed.setInt("menus.layouts.mount-confirm.elements.accept.slot", 11)
        seed.saveStrict()
        val host = root.resolve(MountMenuConfiguration.RESOURCE)
        val before = Files.readString(host)
        val failure = assertThrows(MenuValidationException::class.java) { MountMenuConfiguration.load(root) }
        failure.issues.any { it.code == MenuValidationCode.SLOT_COLLISION && it.menu == "mount-confirm" } shouldBe true
        Files.readString(host) shouldBe before
    }
}
