package ru.arc.mounts

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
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
    fun `upgrades list opens the card and the shop still previews the first purchase`() {
        val config = bundledMountConfigForCurrency()
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val mount = checkNotNull(config.catalog()["pig"])
        val profile = MountProfile(1, false, false)

        for (level in listOf(1, mount.maxLevel)) {
            val entry = items.mountIcon(mount, profile.copy(level = level), purpose = MountListPurpose.UPGRADES)
            entry.plainLore().last() shouldBe "ЛКМ — открыть карточку"
            entry.controlKeys() shouldBe listOf("arc.ui.control.lmb")
        }
        val shop = items.mountIcon(mount, profile.copy(level = 0), purpose = MountListPurpose.SHOP)
        shop.plainLore().last() shouldBe "ЛКМ — посмотреть уровни"
        shop.controlKeys() shouldBe listOf("arc.ui.control.lmb")
    }

    @Test
    fun `the level button names one upgrade and shows its effect and exact currency before the click`() {
        val config = spyk(bundledMountConfigForCurrency())
        every { config.purchasesEnabled } returns true
        every { config.guiStyle(MountGuiItemRole.LEVELS) } returns MountGuiItemStyle(Material.PAPER, 51800)
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val catalog = config.catalog()
        val profile = MountProfile(1, false, false)
        val pig = items.levelsItem(checkNotNull(catalog["pig"]), profile, purchaseAvailable = true)
        pig.type shouldBe Material.PAPER
        pig.customModelDataOrNull shouldBe 51800
        pig.plainName() shouldBe "Уровень 1 → 2"
        pig.plainLore() shouldBe listOf(
            "", "Скорость: 1.65 → 2.7", "Макс. подъём: 1.10 → 2.00 блока",
            "Цена: 60K💰", "", "ЛКМ — повысить уровень",
        )
        val zombie = items.levelsItem(checkNotNull(catalog["zombie"]), profile.copy(level = 2), purchaseAvailable = true)
        zombie.plainName() shouldBe "Уровень 2 → 3"
        zombie.plainLore() shouldBe listOf(
            "", "Скорость: 2.25 → 4.8", "Макс. подъём: 2.00 → 4.00 блока",
            "Цена: 75\uE516", "", "ЛКМ — повысить уровень",
        )
        for ((item, glyph) in listOf(pig to "💰", zombie to "\uE516")) {
            item.controlKeys() shouldBe listOf("arc.ui.control.lmb")
            val meta = item.itemMeta
            val lore = checkNotNull(meta.lore())
            val currency = lore.flatMap { it.textParts() }.single { it.content() == glyph }
            currency.color() shouldBe NamedTextColor.WHITE
            currency.decoration(TextDecoration.BOLD) shouldBe TextDecoration.State.FALSE
            (listOf(checkNotNull(meta.displayName())) + lore).forEach {
                it.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
            }
        }
        val flying = items.levelsItem(testMount(), profile.copy(selectedSpeedPercentage = 50), purchaseAvailable = true)
        flying.plainLore() shouldBe listOf("", "Скорость: 0.2 → 0.3", "Цена: 100K💰", "", "ЛКМ — повысить уровень")
    }

    @Test
    fun `the level button never offers a payment when the level or merchant is unavailable`() {
        val config = spyk(bundledMountConfigForCurrency())
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val mount = checkNotNull(config.catalog()["pig"])
        val profile = MountProfile(1, false, false)
        every { config.purchasesEnabled } returns false
        val disabled = items.levelsItem(mount, profile, purchaseAvailable = true)
        every { config.purchasesEnabled } returns true
        val remote = items.levelsItem(mount, profile, purchaseAvailable = false)
        for (button in listOf(disabled, remote)) {
            button.controlKeys() shouldBe emptyList()
            button.plainLore().last().contains("Гектор") shouldBe true
        }

        val max = items.levelsItem(mount, profile.copy(level = mount.maxLevel), purchaseAvailable = true)
        max.plainName() shouldBe "Уровень 3 · максимум"
        max.plainLore() shouldBe listOf("", "Скорость: 5.6", "Макс. подъём: 4.00 блока")
        val locked = items.levelsItem(mount, profile.copy(level = 0), purchaseAvailable = true)
        locked.plainLore() shouldBe listOf("", "Сначала получите маунта")
        val special = testMount().let { base ->
            base.copy(levels = base.levels.mapIndexed { i, level -> if (i == 1) level.copy(price = null) else level })
        }
        val unpriced = items.levelsItem(special, profile, purchaseAvailable = true)
        unpriced.plainLore() shouldBe listOf("", special.acquisition)
        for (button in listOf(max, locked, unpriced)) {
            button.controlKeys() shouldBe emptyList()
            button.plainLore().none { "Цена" in it || "💰" in it || "\uE516" in it } shouldBe true
        }
    }

    private fun ItemStack.plainName() = PlainTextComponentSerializer.plainText().serialize(checkNotNull(itemMeta.displayName()))

    private fun ItemStack.plainLore() = checkNotNull(itemMeta.lore()).map(PlainTextComponentSerializer.plainText()::serialize)

    private fun ItemStack.controlKeys() = checkNotNull(itemMeta.lore()).flatMap { it.controls() }.map { it.key() }

    private fun Component.textParts(): List<TextComponent> =
        listOfNotNull(this as? TextComponent) + children().flatMap { it.textParts() }

    @Test
    fun `vehicle icons show the real models and only owners see parking and trunk controls`() {
        val config = bundledMountConfigForCurrency()
        val catalog = config.catalog()
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val owner = MountProfile(1, false, false)
        val locked = owner.copy(level = 0)
        val names = mapOf(
            "ducati" to "Ducati V4",
            "vesta" to "LADA Vesta NG",
            "jet" to "Истребитель «Сокол»",
            "submarine" to "Подлодка «Наутилус»",
        )
        for ((id, slots) in mapOf("ducati" to 9, "vesta" to 27, "jet" to 18, "submarine" to 27)) {
            val mount = checkNotNull(catalog[id])
            val preview = items.mountIcon(mount, locked)
            val entry = items.mountIcon(mount, owner)
            val detail = items.mountIcon(mount, owner, detailed = true)
            for (icon in listOf(preview, entry, detail)) {
                icon.itemMeta.itemModel?.toString() shouldBe "arc:mounts/$id"
                icon.customModelDataOrNull shouldBe null
                icon.plainName() shouldBe names.getValue(id)
                icon.plainLore().none { "Цена" in it || "💰" in it || "\uE516" in it || "пассажир" in it } shouldBe true
                val meta = icon.itemMeta
                (listOf(checkNotNull(meta.displayName())) + checkNotNull(meta.lore())).forEach {
                    it.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                }
            }
            preview.controlKeys() shouldBe emptyList()
            preview.plainLore().last() shouldBe mount.acquisition
            entry.plainLore().contains("Багажник на $slots мест") shouldBe true
            entry.plainLore().takeLast(2) shouldBe listOf("ЛКМ — призвать", "ПКМ — настроить")
            if (mount.vehicle is Craft) {
                val jet = id == "jet"
                val type = if (jet) "Летающий" else "Водный"
                val lift = if (jet) "взлёт" else "всплытие"
                val parking = if (jet) "на земле" else "в воде"
                preview.plainLore().first(String::isNotEmpty).startsWith("$type · ") shouldBe true
                entry.plainLore().first(String::isNotEmpty) shouldBe "$type · Уровень 1/3"
                detail.plainLore().takeLast(10) shouldBe listOf(
                    "", "W газ · S тормоз · A/D руль", "Пробел $lift · Ctrl форсаж",
                    "На ходу смотрите вверх/вниз.", "2×Shift — выйти", "Стоянка $parking · 2 мин",
                    "", "Личный багажник · $slots мест", "На каждом сервере свой.", "Открыть ПКМ сзади / Shift+ПКМ",
                )
                detail.controlKeys() shouldBe listOf("space", "ctrl", "shift", "rmb", "shift", "rmb").map { "arc.ui.control.$it" }
                val hint = mountText(config.message("$id-controls", ""))
                hint.controls().map { it.key() } shouldBe listOf("space", "ctrl", "shift").map { "arc.ui.control.$it" }
                val title = mountText(config.message("trunk.$id-title", ""))
                PlainTextComponentSerializer.plainText().serialize(title) shouldBe
                    if (jet) "Сокол · на этом сервере" else "Наутилус · на этом сервере"
            } else {
                entry.plainLore().first(String::isNotEmpty) shouldBe "Наземный · Уровень 1/3"
                detail.plainLore().takeLast(7) shouldBe listOf(
                    "", "ПКМ — сесть за руль", "2×Shift — выйти и припарковать на 2 мин",
                    "", "Личный багажник · $slots мест", "На каждом сервере свой.", "ПКМ сзади или Shift+ПКМ — открыть",
                )
                detail.controlKeys() shouldBe listOf("rmb", "shift", "rmb", "shift", "rmb").map { "arc.ui.control.$it" }
            }
            items.levelsItem(mount, owner, purchaseAvailable = true).plainLore() shouldBe listOf("", mount.acquisition)
            val glow = items.glowItem(mount, owner.copy(glowOwned = true))
            glow.plainLore() shouldBe listOf("", "ЛКМ — выключить")
        }
        items.mountIcon(checkNotNull(catalog["pig"]), owner).itemMeta.hasItemModel() shouldBe false
    }

    @Test
    fun `road cards show the effective step and level limit without changing other mounts`() {
        val config = bundledMountConfigForCurrency()
        val catalog = config.catalog()
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val owner = MountProfile(1, false, false)
        for (road in RoadVehicle.entries) {
            val mount = checkNotNull(catalog[road.id])
            for (saved in listOf(null, 110, 150)) {
                val profile = owner.copy(selectedStepHeightHundredths = saved)
                items.mountIcon(mount, profile, detailed = true).plainLore().filter { "Подъём" in it } shouldBe
                    listOf("Подъём: 2.00 блока")
            }
            val max = owner.copy(level = 3, selectedStepHeightHundredths = 300)
            items.mountIcon(mount, max, detailed = true).plainLore().contains("Подъём: 3.00 блока") shouldBe true
            items.levelsItem(mount, max, purchaseAvailable = false).plainLore().last() shouldBe "Макс. подъём: 4.00 блока"
            (1..3).map { level ->
                items.levelCardItem(mount, owner.copy(level = 0), level).plainLore().single { "Подъём" in it }
            } shouldBe listOf("Подъём: 2.00 блока", "Подъём: 2.00 блока", "Подъём: 4.00 блока")
        }
        val pig = checkNotNull(catalog["pig"])
        items.mountIcon(pig, owner, detailed = true).plainLore().contains("Подъём: 1.10 блока") shouldBe true
        for (craft in Craft.entries) {
            items.mountIcon(checkNotNull(catalog[craft.id]), owner, detailed = true).plainLore().none { "Подъём" in it } shouldBe true
        }
    }

    @Test
    fun `the open eye shows active look steering and the hint offers the opposite mode`() {
        val config = MountModuleConfig(TestConfig(mapOf(
            "gui.items.view.material" to "GLASS", "gui.items.view.customModelData" to 51843,
            "gui.items.view-auto.material" to "ENDER_EYE", "gui.items.view-auto.customModelData" to 51844,
        )))
        val items = MountGuiItems({ config }, mockk(relaxed = true))
        val keyboard = items.steeringItem(false)
        keyboard.customModelDataOrNull shouldBe 51844
        keyboard.plainLore().last() shouldBe "ЛКМ — рулить по взгляду"
        val camera = items.steeringItem(true)
        camera.customModelDataOrNull shouldBe 51843
        camera.plainLore().last() shouldBe "ЛКМ — рулить клавишами"
        camera.controlKeys() shouldBe listOf("arc.ui.control.lmb")
    }

    @Test
    fun `road hints use the pack controls with readable keyboard and mouse fallbacks`() {
        val config = bundledMountConfigForCurrency()
        val driving = mountText(config.message("road-controls", ""))
        driving.controls().map { it.key() } shouldBe listOf("arc.ui.control.ctrl", "arc.ui.control.shift")
        PlainTextComponentSerializer.plainText().serialize(driving) shouldBe
            "W газ · S назад · A/D руль · Ctrl ускорение · 2×Shift выход"
        for ((key, text) in mapOf(
            "road" to "W по взгляду · S назад · Ctrl ускорение · 2×Shift выход",
            "jet" to "W по взгляду · Пробел взлёт · Ctrl форсаж · 2×Shift выход",
            "submarine" to "W по взгляду · Пробел всплыть · Ctrl форсаж · 2×Shift выход",
        )) {
            val looking = mountText(config.message("$key-look-controls", ""))
            PlainTextComponentSerializer.plainText().serialize(looking) shouldBe text
        }
        val parked = mountText(config.message("road-parked", ""))
        parked.controls().map { it.key() } shouldBe listOf("rmb", "rmb", "shift", "rmb").map { "arc.ui.control.$it" }
        PlainTextComponentSerializer.plainText().serialize(parked) shouldBe
            "Стоянка 2 мин ПКМ сесть Багажник ПКМ сзади / Shift+ПКМ"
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
