package ru.arc.mounts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.junit.jupiter.api.Test
import ru.arc.config.TestConfig
import ru.arc.TestBase
import ru.arc.menu.MenuId
import java.nio.file.Files

class MountGuiItemsCurrencyTest : TestBase() {
    @Test
    fun `token price lore renders runtime premium glyph through currency placeholder`() {
        val bundled = bundledMountConfigForCurrency()
        val mount = checkNotNull(bundled.catalog().all.first { it.currency == "tokens" && it.price(1) != null })
        val glyph = "\uE516"
        val runtimeConfig = mockk<MountModuleConfig> {
            every { guiText(any(), any()) } answers {
                when (firstArg<String>()) {
                    "common.price-tokens" -> "<#8c8c8c>Цена: <#ffacd5><price> <currency>"
                    "currencies.tokens" -> "<white><bold:false>$glyph</bold></white>"
                    else -> secondArg()
                }
            }
            every { guiLines(any(), any()) } answers { secondArg() }
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
        }

        val item = MountGuiItems({ runtimeConfig }, mockk(relaxed = true))
            .mountIcon(mount, MountProfile(level = 0, glowOwned = false, glowDisabled = false))
        val lore = checkNotNull(item.itemMeta?.lore())
            .map(PlainTextComponentSerializer.plainText()::serialize)

        lore.any { it.startsWith("Цена:") && glyph in it } shouldBe true
        lore.none { "жетонов" in it } shouldBe true
    }

    @Test
    fun `bundled currency remains portable fallback and exposes separate upgrade footer rows`() {
        val config = bundledMountConfigForCurrency()

        config.guiText("common.price-tokens", "") shouldBe
            "<color:#8c8c8c>Цена: <color:#ffacd5><price> <currency>"
        config.guiText("currencies.tokens", "<missing>") shouldBe "<color:#ffacd5>жетонов"
        config.guiText("list.mount-upgrades-level-footer", "") shouldBe
            "<lmb><color:#e6fff3> — повысить уровень"
        config.guiText("list.configure-footer", "") shouldBe
            "<rmb><color:#e6fff3> — настроить"
    }

    @Test
    fun `passenger capacity appears once and boarding belongs only on the detail card`() {
        val config = bundledMountConfigForCurrency()
        val mount = checkNotNull(config.catalog()["happy_ghast"])
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val profile = MountProfile(level = 1, glowOwned = false, glowDisabled = false)

        val listLore =
            checkNotNull(items.mountIcon(mount, profile).itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)
        val detailLore =
            checkNotNull(items.mountIcon(mount, profile, detailed = true).itemMeta?.lore())
                .map(PlainTextComponentSerializer.plainText()::serialize)

        listLore.count { "Пассажирские места: 2" in it } shouldBe 1
        listLore.none { "сесть пассажиром" in it } shouldBe true
        detailLore.any { "Особенность: Пассажирские места: 2" in it } shouldBe true
        detailLore.any { "ПКМ по маунту — сесть пассажиром" in it } shouldBe true
    }

    @Test
    fun `collection actions carry white glyphs in the pack and readable text without the pack`() {
        val config = bundledMountConfigForCurrency()
        val mount = checkNotNull(config.catalog()["fox"])
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val profile = MountProfile(2, false, false)
        val icon = items.mountIcon(mount, profile, favorite = true)
        val lore = checkNotNull(icon.itemMeta.lore())
        val plain = PlainTextComponentSerializer.plainText()
        plain.serialize(checkNotNull(icon.itemMeta.displayName())).startsWith("★ ") shouldBe true
        lore.takeLast(2).map(plain::serialize) shouldBe listOf("ЛКМ — призвать", "ПКМ — настроить")
        val actions = lore.flatMap { it.controls() }
        actions.map { it.key() } shouldBe listOf("arc.ui.control.lmb", "arc.ui.control.rmb")
        actions.map { control ->
            val glyph = control.arguments().single().asComponent() as TextComponent
            glyph.font() shouldBe Style.DEFAULT_FONT
            glyph.color() shouldBe NamedTextColor.WHITE
            glyph.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            glyph.decoration(TextDecoration.BOLD) shouldBe TextDecoration.State.FALSE
            glyph.content()
        } shouldBe listOf("\uE53B", "\uE53C")
        mountText("<space> / <shift>").controls().map { it.key() } shouldBe listOf("arc.ui.control.space", "arc.ui.control.shift")
        mountText("Shift /mount admin summon Space").controls() shouldBe emptyList()
        val locked = items.mountIcon(mount, profile.copy(level = 0))
        checkNotNull(locked.itemMeta.lore()).flatMap { it.controls() } shouldBe emptyList()
    }

    private fun Component.controls(): List<TranslatableComponent> =
        listOfNotNull(this as? TranslatableComponent) + children().flatMap { it.controls() }

    @Test
    fun `each panel selects the right bitmap and preserves the title without a pack`() {
        val items = MountGuiItems({ mockk() }, mockk(relaxed = true))
        val label = "<#20252b>Мои маунты"
        fun checkTitle(id: MenuId, point: Char) {
            val title = items.menuTitle(id, label) as TranslatableComponent
            title.key() shouldBe "arc.ui.mounts.panel"
            title.fallback() shouldBe "%s"
            title.arguments().first().asComponent() shouldBe mountText(label)
            val decorated = title.arguments().last().asComponent()
            val panel = decorated.children().first() as TextComponent
            panel.font().toString() shouldBe "arc:mounts"
            panel.content() shouldBe "\uE130$point\uE131"
            decorated.children().last() shouldBe mountText(label)
        }
        for (rows in 2..6) {
            checkTitle(MountMenuConfiguration.listLayoutId(rows, false), '\uE130' + rows)
            checkTitle(MountMenuConfiguration.listLayoutId(rows, true), '\uE130' + rows)
        }
        checkTitle(MenuId.of("mount-detail"), '\uE137')
        checkTitle(MountMenuConfiguration.cardId(true, true, false), '\uE138')
        checkTitle(MountMenuConfiguration.cardId(false, true, false), '\uE139')
        checkTitle(MountMenuConfiguration.cardId(false, false, false), '\uE13A')
        items.menuTitle(MenuId.of("mount-confirm"), label) shouldBe mountText(label)
    }

    @Test
    fun `numeric buttons follow the value and state while custom presets retain the native fallback`() {
        val config = MountModuleConfig(TestConfig(mapOf(
            "gui.tuning-icons.speed-50.normal" to 51851,
            "gui.tuning-icons.speed-100.selected" to 51870,
            "gui.tuning-icons.step-110.selected" to 51871,
            "gui.tuning-icons.step-400.locked" to 51889,
            "gui.tuning-icons.ability-night-vision.locked" to 51896,
            "gui.tuning-icons.ability-night-vision.selected" to 51882,
        )))
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val profile = MountProfile(1, false, false)
        val mount = testMount()
        val tuning = MountTuningDefinition(listOf(50, 75, 100), listOf(110, 400), listOf(110, 110, 400))
        val normal = items.speedTuningItem(mount, profile, tuning, 50)
        normal.type shouldBe Material.PAPER
        normal.customModelDataOrNull shouldBe 51851
        val selected = items.speedTuningItem(mount, profile, tuning, 100)
        selected.customModelDataOrNull shouldBe 51870
        selected.itemMeta.enchantmentGlintOverride shouldBe false
        items.speedTuningItem(mount, profile, tuning, 75).customModelDataOrNull shouldBe null
        items.stepHeightTuningItem(profile, tuning, 110).customModelDataOrNull shouldBe 51871
        items.stepHeightTuningItem(profile, tuning, 400).customModelDataOrNull shouldBe 51889
        val ability = mount.abilities.upgrades.single()
        items.abilityItem(profile, ability).customModelDataOrNull shouldBe 51896
        val trained = profile.copy(ownedAbilityIds = setOf(ability.id))
        items.abilityItem(trained, ability).customModelDataOrNull shouldBe 51882
    }

    @Test
    fun `upgrade lore keeps coin and token prices separate and locks paid sizes by level`() {
        val base = testMount()
        val skin = base.skins.first().copy(id = "premium", price = 150.0, currency = "tokens")
        val paidSize = MountSizeOptionDefinition(
            id = "keychain",
            displayName = "Крошечный",
            multiplier = 0.1,
            minimumLevel = 1,
            grantOnly = true,
            price = 40.0,
            currency = "tokens",
        )
        val lockedSize = paidSize.copy(id = "colossal", minimumLevel = 3, price = 100.0)
        val mount = base.copy(
            currency = "tokens",
            glowPrice = 5_000.0,
            glowCurrency = "vault",
            skins = listOf(skin),
            sizeOptions = listOf(MountSizeOptionDefinition("standard", "Обычный", 1.0), paidSize, lockedSize),
        )
        val runtimeConfig = mockk<MountModuleConfig> {
            every { purchasesEnabled } returns true
            every { guiText(any(), any()) } answers {
                when (firstArg<String>()) {
                    "common.price-vault" -> "COIN <price> <currency>"
                    "common.price-tokens" -> "TOKEN <price> <currency>"
                    "currencies.vault" -> "монет"
                    "currencies.tokens" -> "жетонов"
                    else -> secondArg()
                }
            }
            every { guiLines(any(), any()) } answers { secondArg() }
            every { tuningModel(any(), any()) } returns null
            every { guiStyle(any()) } returns MountGuiItemStyle()
        }
        val items = MountGuiItems({ runtimeConfig }, mockk(relaxed = true))
        val profile = MountProfile(level = 1, glowOwned = false, glowDisabled = false)
        fun lore(item: org.bukkit.inventory.ItemStack) =
            checkNotNull(item.itemMeta?.lore()).map(PlainTextComponentSerializer.plainText()::serialize)

        lore(items.glowItem(mount, profile)).any { "COIN" in it && "монет" in it } shouldBe true
        lore(items.skinItem(mount, profile, skin.id)).any { "TOKEN" in it && "жетонов" in it } shouldBe true
        lore(items.sizeTuningItem(mount, profile, paidSize)).any { "TOKEN" in it && "жетонов" in it } shouldBe true

        val lockedLore = lore(items.sizeTuningItem(mount, profile, lockedSize))
        lockedLore.any { "Откроется на уровне 3" in it } shouldBe true
        lockedLore.none { "TOKEN" in it || "открыть покупку" in it } shouldBe true
    }
}

private fun bundledMountConfigForCurrency(): MountModuleConfig {
    val dataPath = Files.createTempDirectory("arc-mounts-currency-")
    val moduleDir = Files.createDirectories(dataPath.resolve("modules"))
    val resource = checkNotNull(MountGuiItemsCurrencyTest::class.java.getResourceAsStream("/modules/mounts.yml"))
    resource.use { input -> Files.newOutputStream(moduleDir.resolve("mounts.yml")).use(input::copyTo) }
    return MountModuleConfig.load(dataPath)
}
