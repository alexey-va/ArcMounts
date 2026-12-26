package ru.arc.mounts

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.TaskScheduler
import ru.arc.logging.ArcLogging.error
import ru.arc.util.TextUtils
import ru.arc.menu.MenuId
import ru.arc.menu.MenuRegionId
import ru.arc.paper.menu.PaperMenuFrame
import ru.arc.paper.menu.PaperMenuRuntime

private enum class MountScreen { LIST, DETAIL, PROGRESSION, SKINS, CONFIRM }

/** MockBukkit can return null here after a close even though Paper's API is annotated non-null. */
internal fun currentTopInventoryTypeOrNull(inventory: Inventory?): InventoryType? = inventory?.type

internal enum class MountListPurpose { COLLECTION, SHOP, UPGRADES, TRADE }

private enum class MountFilter(
    val title: String,
    val icon: Material,
    val styleRole: MountGuiItemRole,
) {
    ALL("Все", Material.COMPASS, MountGuiItemRole.CATEGORY_ALL),
    FLYING("Воздух", Material.FEATHER, MountGuiItemRole.CATEGORY_FLYING),
    WALKING("Земля", Material.SADDLE, MountGuiItemRole.CATEGORY_WALKING),
    SWIMMING("Вода", Material.HEART_OF_THE_SEA, MountGuiItemRole.CATEGORY_SWIMMING),
    ;

    fun matches(mount: MountDefinition): Boolean =
        this == ALL ||
            this == FLYING && mount.movement == MountMovement.FLYING ||
            this == WALKING && mount.movement == MountMovement.WALKING ||
            this == SWIMMING && mount.movement == MountMovement.SWIMMING

    val element: String = "filter-${name.lowercase()}"
}

private sealed interface ConfirmAction {
    data class Level(val level: Int) : ConfirmAction
    data object Glow : ConfirmAction
    data class Skin(val skinId: String) : ConfirmAction
    data class Ability(val abilityId: String) : ConfirmAction
    data class Size(val sizeId: String) : ConfirmAction
}

private class MountMenuHolder(
    val screen: MountScreen,
    val menuId: MenuId,
    val mountId: String? = null,
    val page: Int = 0,
    val pageCount: Int = 1,
    val skinPage: Int = 0,
    val skinPageCount: Int = 1,
    val filter: MountFilter = MountFilter.ALL,
    val ownedOnly: Boolean = false,
    val purpose: MountListPurpose = MountListPurpose.COLLECTION,
    val mountsBySlot: Map<Int, String> = emptyMap(),
    val skinsBySlot: Map<Int, String> = emptyMap(),
    val abilitiesBySlot: Map<Int, String> = emptyMap(),
    val levelCardsBySlot: Map<Int, Int> = emptyMap(),
    val speedPercentagesBySlot: Map<Int, Int> = emptyMap(),
    val stepHeightsBySlot: Map<Int, Int> = emptyMap(),
    val sizeOptionsBySlot: Map<Int, String> = emptyMap(),
    val confirmAction: ConfirmAction? = null,
    var confirmEnabled: Boolean = false,
    val parent: MountMenuHolder? = null,
) : InventoryHolder {
    lateinit var backingInventory: Inventory
    lateinit var title: Component
    lateinit var frame: PaperMenuFrame
    var backgroundItem: ItemStack? = null

    override fun getInventory(): Inventory = backingInventory
}

class MountGuiController(
    private val plugin: JavaPlugin,
    private val configProvider: () -> MountModuleConfig,
    private val catalogProvider: () -> MountCatalog,
    private val ownership: MountOwnership,
    private val wallet: MountWallet,
    private val purchases: MountPurchaseCoordinator,
    private val summons: MountSummonService,
    private val quickSummons: MountQuickSummonController,
    private val menuRuntime: PaperMenuRuntime,
    private val transfers: () -> MountTransferController? = { null },
    private val merchantAllowed: (Player) -> Boolean = MountMerchantGate::isAtMerchant,
    private val scheduler: TaskScheduler = BukkitTaskScheduler(plugin),
) : Listener {
    @Volatile private var active = false
    private val holdersByInventory = java.util.IdentityHashMap<Inventory, MountMenuHolder>()
    private val items = MountGuiItems(configProvider, quickSummons)

    fun start() {
        active = true
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    fun shutdown() {
        active = false
        plugin.server.onlinePlayers
            .filter { player -> menuRuntime.session(player)?.inventory?.let(holdersByInventory::containsKey) == true }
            .forEach(Player::closeInventory)
        holdersByInventory.clear()
        org.bukkit.event.HandlerList.unregisterAll(this)
    }

    fun openList(player: Player) = openListPage(player, 0, MountFilter.ALL, null, MountListPurpose.COLLECTION)

    fun openShop(player: Player) {
        if (!configProvider().purchasesEnabled) {
            purchasesDisabled(player)
            return openOwned(player)
        }
        if (!merchantAllowed(player)) {
            send(player, "merchant-required", "<#ff9f0f>Покупки маунтов доступны у Гектора или Эммы во дворе маунтов на спавне.")
            return openOwned(player)
        }
        openListPage(player, 0, MountFilter.ALL, false, MountListPurpose.SHOP)
    }

    fun openUpgrades(player: Player) = openListPage(player, 0, MountFilter.ALL, true, MountListPurpose.UPGRADES)

    fun openTrade(player: Player) {
        val transfer = transfers() ?: run {
            player.sendMessage(component("<#ff9f0f>Упаковка маунтов доступна во дворе маунтов на спавне."))
            return
        }
        transfer.recoverDelivery(player)
        openListPage(player, 0, MountFilter.ALL, true, MountListPurpose.TRADE)
    }

    fun openOwned(player: Player) {
        transfers()?.recoverDelivery(player)
        openListPage(player, 0, MountFilter.ALL, true, MountListPurpose.COLLECTION)
    }

    private fun openListPage(
        player: Player,
        requestedPage: Int,
        filter: MountFilter,
        ownedOnly: Boolean?,
        purpose: MountListPurpose,
    ) {
        val config = configProvider()
        val catalog = catalogProvider()
        val favoriteMountId = summons.favoriteMountId(player.uniqueId)
        val subject = subject(player)
        val profiles = catalog.all.associateWith { mount -> ownership.profile(subject, mount) }
        val ownedCount = profiles.values.count(MountProfile::unlocked)
        // Only the ordinary entry point chooses a mode. An empty category must never
        // quietly switch the player's collection to the full catalog.
        val effectiveOwnedOnly = ownedOnly ?: (ownedCount > 0)
        val eligible = catalog.all.filter { mount ->
            (!effectiveOwnedOnly || profiles.getValue(mount).unlocked) &&
                (purpose != MountListPurpose.SHOP || mount.price(1) != null)
        }
        val visible = prioritizeUnlockedMounts(
            eligible.filter(filter::matches),
            favoriteMountId.takeIf { purpose == MountListPurpose.COLLECTION },
            profiles::getValue,
        )
        val baseContentSlots = layoutRegion(MOUNT_LIST, MOUNT_ENTRIES)
        val pageCount = (visible.size - 1).coerceAtLeast(0) / baseContentSlots.size + 1
        val page = requestedPage.coerceIn(0, pageCount - 1)
        val pageMounts = visible.drop(page * baseContentSlots.size).take(baseContentSlots.size)
        val slots = baseContentSlots.zip(pageMounts.map(MountDefinition::id)).toMap()
        val rows = (slots.keys.maxOrNull() ?: 0) / 9 + 2
        val menuId = MountMenuConfiguration.listLayoutId(rows, visible.isEmpty())
        val holder =
            MountMenuHolder(
                MountScreen.LIST,
                menuId,
                page = page,
                pageCount = pageCount,
                filter = filter,
                ownedOnly = effectiveOwnedOnly,
                purpose = purpose,
                mountsBySlot = slots,
            )
        val title = when (purpose) {
            MountListPurpose.COLLECTION -> if (effectiveOwnedOnly) {
                config.guiText("list.owned-title", "<#20252b><bold>Мои маунты</bold>")
            } else {
                config.guiText("list.catalog-title", "<#20252b><bold>Каталог маунтов</bold>")
            }
            MountListPurpose.SHOP -> config.guiText("shop-title", "<#20252b><bold>Магазин маунтов</bold>")
            MountListPurpose.UPGRADES -> config.guiText("upgrades-title", "<#20252b><bold>Улучшения маунтов</bold>")
            MountListPurpose.TRADE -> config.guiText("trade-title", "<#20252b><bold>Передача маунтов</bold>")
        }
        val inventory = frame(holder, title, full = false)
        if (visible.isEmpty()) {
            val filterEmpty = eligible.isNotEmpty()
            val emptyTitle = when {
                purpose == MountListPurpose.SHOP && !filterEmpty -> config.guiText("list.empty-shop-title", "<#ffcf70>Магазин пока пуст")
                filterEmpty -> config.guiText("list.empty-filter-title", "<#ffcf70>В этой категории пока пусто")
                else -> config.guiText("list.empty-title", "<#ffcf70>Коллекция пока пуста")
            }
            val lore = when {
                purpose == MountListPurpose.SHOP && !filterEmpty -> config.guiLines("list.empty-shop-lore", listOf("", "<#b8b8b8>Нет доступных маунтов."))
                filterEmpty -> config.guiLines("list.empty-filter-lore", listOf("", "<#b8b8b8>Смените категорию внизу меню."))
                else -> config.guiLines(
                    "list.empty-lore",
                    listOf("", "<#b8b8b8>Маунтов можно приобрести у Гектора", "<#b8b8b8>во дворе маунтов на спавне."),
                )
            }
            inventory.setItem(layoutSlot(menuId, "info"), items.styledItem(MountGuiItemRole.INFO, Material.PAPER, emptyTitle, lore))
        }
        slots.forEach { (slot, mountId) ->
            val mount = catalog[mountId] ?: return@forEach
            inventory.setItem(slot, items.mountIcon(mount, checkNotNull(profiles[mount]), favorite = mount.id == favoriteMountId, purpose = purpose))
        }
        inventory.setItem(layoutSlot(menuId, "previous"), items.pageItem(true, page + 1, pageCount))
        inventory.setItem(layoutSlot(menuId, "next"), items.pageItem(false, page + 1, pageCount))
        for (category in MountFilter.entries) {
            val label = config.guiText("list.category-${category.name.lowercase()}", category.title)
            inventory.setItem(
                layoutSlot(menuId, category.element),
                items.categoryItem(category.styleRole, category.icon, label, eligible.count(category::matches), category == filter),
            )
        }
        if (purpose == MountListPurpose.COLLECTION) {
            inventory.setItem(layoutSlot(menuId, "collection"), items.collectionSwitchItem(effectiveOwnedOnly, ownedCount, catalog.all.size))
        }
        show(player, holder)
        click(player)
    }

    /** Direct commands start a fresh, non-merchant navigation path. */
    fun openDetail(player: Player, mountId: String) = openDetail(player, mountId, null)

    private fun openDetail(player: Player, mountId: String, parent: MountMenuHolder?) {
        val config = configProvider()
        val mount = catalogProvider()[mountId] ?: return openList(player)
        val profile = ownership.profile(subject(player), mount)
        if (!profile.unlocked) return openList(player)
        val tuning = config.tuning
        val speedSlots = optionSlots("speed").zip(tuning.speedPercentages).toMap()
        val stepSlots = if (mount.movement == MountMovement.WALKING) {
            optionSlots("step").zip(tuning.walkingStepHeightsHundredths).toMap()
        } else emptyMap()
        val sizeSlots = mount.sizeOptions.takeIf { it.size > 1 }
            ?.let { centeredSlots(optionSlots("size"), it.size).zip(it.map(MountSizeOptionDefinition::id)).toMap() }
            .orEmpty()
        val abilitySlots = centeredSlots(optionSlots("ability"), mount.abilities.upgrades.size)
            .zip(mount.abilities.upgrades.map(MountAbilityUpgradeDefinition::id)).toMap()
        val holder = MountMenuHolder(
            MountScreen.DETAIL,
            MOUNT_DETAIL,
            mount.id,
            purpose = parent?.purpose ?: MountListPurpose.COLLECTION,
            abilitiesBySlot = abilitySlots,
            speedPercentagesBySlot = speedSlots,
            stepHeightsBySlot = stepSlots,
            sizeOptionsBySlot = sizeSlots,
            parent = parent,
        )
        val inventory = frame(holder, config.detailTitle.replace("<mount>", escape(mount.displayName)), full = false)
        val favoriteId = summons.favoriteMountId(player.uniqueId)
        val purchaseAllowed = purchaseContextAllowed(player, holder)
        inventory.setItem(DETAIL_ICON_SLOT, items.mountIcon(mount, profile, detailed = true, favorite = mount.id == favoriteId))
        inventory.setItem(DETAIL_FAVORITE_SLOT, items.favoriteItem(profile, mount.id == favoriteId))
        if (config.quickSummonWhistle) inventory.setItem(DETAIL_WHISTLE_SLOT, items.whistleMenuItem(player, favoriteId))
        inventory.setItem(DETAIL_UPGRADE_SLOT, items.levelsItem(mount, profile))
        inventory.setItem(DETAIL_SUMMON_SLOT, items.summonItem(profile, config.sessionDuration))
        if (profile.glowOwned || mount.glowPrice != null) {
            inventory.setItem(DETAIL_GLOW_SLOT, items.glowItem(mount, profile, merchantAvailable = purchaseAllowed))
        }
        if (mount.skins.isNotEmpty()) inventory.setItem(DETAIL_SKINS_SLOT, items.skinsItem(mount, profile))
        inventory.setItem(DETAIL_RIDER_VIEW_SLOT, items.riderViewTuningItem(mount, profile))
        abilitySlots.forEach { (slot, abilityId) ->
            mount.ability(abilityId)?.let { ability ->
                inventory.setItem(slot, items.abilityItem(profile, ability, merchantAvailable = purchaseAllowed))
            }
        }
        speedSlots.forEach { (slot, percentage) ->
            inventory.setItem(slot, items.speedTuningItem(mount, profile, tuning, percentage))
        }
        stepSlots.forEach { (slot, hundredths) ->
            inventory.setItem(slot, items.stepHeightTuningItem(profile, tuning, hundredths))
        }
        sizeSlots.forEach { (slot, sizeId) ->
            mount.sizeOptions.firstOrNull { it.id == sizeId }?.let { option ->
                inventory.setItem(slot, items.sizeTuningItem(mount, profile, option, merchantAvailable = purchaseAllowed))
            }
        }
        if (parent != null) inventory.setItem(DETAIL_BACK_SLOT, backItem())
        show(player, holder)
        click(player)
    }

    private fun openProgression(player: Player, mount: MountDefinition, parent: MountMenuHolder) {
        val config = configProvider()
        val profile = ownership.profile(subject(player), mount)
        val holder = MountMenuHolder(
            MountScreen.PROGRESSION,
            MOUNT_PROGRESSION,
            mount.id,
            purpose = parent.purpose,
            levelCardsBySlot = LEVEL_CARD_SLOTS.take(mount.maxLevel).mapIndexed { index, slot -> slot to index + 1 }.toMap(),
            parent = parent,
        )
        val inventory = frame(holder, config.progressionTitle.replace("<mount>", escape(mount.displayName)), full = true)
        inventory.setItem(PROGRESSION_INFO_SLOT, items.progressionLevelsInfoItem(mount, profile))
        val purchaseAllowed = purchaseContextAllowed(player, holder)
        holder.levelCardsBySlot.forEach { (slot, level) ->
            inventory.setItem(slot, items.levelCardItem(mount, profile, level, merchantAvailable = purchaseAllowed))
        }
        inventory.setItem(PROGRESSION_BACK_SLOT, backItem())
        show(player, holder)
        click(player)
    }

    private fun openSkins(
        player: Player,
        mount: MountDefinition,
        parent: MountMenuHolder,
        requestedPage: Int = 0,
    ) {
        val config = configProvider()
        val profile = ownership.profile(subject(player), mount)
        if (!profile.unlocked) return openList(player)
        val allSkinIds = listOf(MountDefinition.DEFAULT_SKIN_ID) + mount.skins.map(MountSkinDefinition::id)
        val pageCount = (allSkinIds.size - 1) / SKIN_CONTENT_SLOTS.size + 1
        val skinPage = requestedPage.coerceIn(0, pageCount - 1)
        val pageSkinIds = allSkinIds.drop(skinPage * SKIN_CONTENT_SLOTS.size).take(SKIN_CONTENT_SLOTS.size)
        val slots = SKIN_CONTENT_SLOTS.zip(pageSkinIds).toMap()
        val holder = MountMenuHolder(
            MountScreen.SKINS,
            MOUNT_SKINS,
            mount.id,
            skinPage = skinPage,
            skinPageCount = pageCount,
            purpose = parent.purpose,
            skinsBySlot = slots,
            parent = parent,
        )
        val inventory = frame(holder, config.skinsTitle.replace("<mount>", escape(mount.displayName)), full = false)
        val purchaseAllowed = purchaseContextAllowed(player, holder)
        slots.forEach { (slot, skinId) ->
            inventory.setItem(slot, items.skinItem(mount, profile, skinId, merchantAvailable = purchaseAllowed))
        }
        inventory.setItem(SKINS_PREVIOUS_SLOT, items.pageItem(true, skinPage + 1, pageCount))
        inventory.setItem(SKINS_BACK_SLOT, backItem())
        inventory.setItem(SKINS_NEXT_SLOT, items.pageItem(false, skinPage + 1, pageCount))
        show(player, holder)
        click(player)
    }

    private fun backItem() = items.styledItem(
        MountGuiItemRole.BACK,
        Material.BLUE_STAINED_GLASS_PANE,
        configProvider().guiText("common.back-name", "<#92bed8>Назад"),
        items.actionLore(emptyList(), "вернуться"),
    )

    private fun openConfirm(player: Player, mount: MountDefinition, action: ConfirmAction, parent: MountMenuHolder) {
        val config = configProvider()
        val holder = MountMenuHolder(
            MountScreen.CONFIRM,
            MOUNT_CONFIRM,
            mount.id,
            purpose = parent.purpose,
            confirmAction = action,
            parent = parent,
        )
        val inventory = frame(holder, config.confirmTitle, full = true, fallbackMaterial = Material.BLACK_STAINED_GLASS_PANE)
        val (name, price, description) = confirmationDetails(mount, action)
        val currency = when (action) {
            is ConfirmAction.Ability -> mount.ability(action.abilityId)?.currency ?: mount.currency
            is ConfirmAction.Skin -> mount.skin(action.skinId)?.currency ?: mount.currency
            is ConfirmAction.Size -> mount.sizeOptions.firstOrNull { it.id == action.sizeId }?.currency ?: mount.currency
            ConfirmAction.Glow -> mount.glowCurrency
            is ConfirmAction.Level -> mount.currency
        }
        val balance = wallet.walletForCurrency(currency)?.balanceMinor(player.uniqueId)
        val priceMinor = price.toExactMinor()
        holder.confirmEnabled = balance != null && balance >= priceMinor
        val economyLore =
            buildList {
                addAll(description)
                add("")
                add(moneyLine("common.price", "price", priceMinor, "Цена", currency = currency))
                if (balance == null) {
                    add(config.guiText("confirm.economy-unavailable-line", "<#c42323>Баланс сейчас недоступен"))
                } else {
                    add(moneyLine("common.balance", "balance", balance, "Баланс", currency = currency))
                    if (balance >= priceMinor) {
                        add(moneyLine("common.remaining", "remaining", balance - priceMinor, "Останется", currency = currency))
                    } else {
                        add(moneyLine("common.missing", "missing", priceMinor - balance, "Не хватает", "<#c42323>", currency = currency))
                    }
                }
            }
        inventory.setItem(CONFIRM_INFO_SLOT, items.item(Material.SUNFLOWER, name, economyLore))
        inventory.setItem(
            CONFIRM_CANCEL_SLOT,
            items.styledItem(
                MountGuiItemRole.CANCEL,
                Material.RED_CONCRETE,
                config.guiText("confirm.cancel-name", "<#c42323>Отменить"),
                items.actionLore(listOf(config.guiText("confirm.cancel-description", "<#8c8c8c>Вернуться без покупки.")), "отменить"),
            ),
        )
        inventory.setItem(
            CONFIRM_ACCEPT_SLOT,
            when {
                balance == null -> items.styledItem(MountGuiItemRole.CONFIRM, Material.GRAY_CONCRETE, config.guiText("confirm.unavailable-name", "<#c42323>Экономика недоступна"), emptyList())
                balance < priceMinor -> items.styledItem(MountGuiItemRole.CONFIRM, Material.GRAY_CONCRETE, config.guiText("confirm.insufficient-name", "<#c42323>Недостаточно средств"), emptyList())
                else ->
                    items.styledItem(
                        MountGuiItemRole.CONFIRM,
                        Material.ORANGE_CONCRETE,
                        config.guiText("confirm.accept-name", "<#ff9f0f>Подтвердить покупку"),
                        items.actionLore(listOf(moneyLine("common.debit", "price", priceMinor, "Будет списано", currency = currency)), "купить", "<#ff9f0f>"),
                    )
            },
        )
        show(player, holder)
        click(player)
    }

    private fun previousHolder(player: Player): MountMenuHolder? = holdersByInventory[player.openInventory.topInventory]

    private fun frame(
        holder: MountMenuHolder,
        title: String,
        full: Boolean,
        fallbackMaterial: Material = Material.GRAY_STAINED_GLASS_PANE,
    ): Inventory {
        val layout = menuRuntime.current().catalog.require(holder.menuId)
        val renderedTitle = items.menuTitle(holder.menuId, title)
        val inventory = Bukkit.createInventory(holder, layout.rows * 9, renderedTitle)
        holder.backingInventory = inventory
        holder.title = renderedTitle
        // Illustrated layouts need transparent cells: even the standard filler covers the artwork.
        if (full || holder.screen == MountScreen.SKINS) fill(inventory, fallbackMaterial, full)
        if (full) holder.backgroundItem = inventory.getItem(0)?.clone()
        return inventory
    }

    private fun paperFrame(holder: MountMenuHolder): PaperMenuFrame {
        val layout = menuRuntime.current().catalog.require(holder.menuId)
        val declaredSlots = buildSet {
            layout.elements.values.flatMapTo(this) { element -> element.slots.map { it.index } }
            layout.regions.values.flatMapTo(this) { region -> region.slots.map { it.index } }
        }
        return PaperMenuFrame.physical(layout, holder.title, holder.backgroundItem).also { frame ->
            declaredSlots.forEach { slot -> frame.setItem(slot, holder.backingInventory.getItem(slot)) }
        }
    }

    private fun show(player: Player, holder: MountMenuHolder) {
        menuRuntime.session(player)?.let { holdersByInventory.remove(it.inventory) }
        holder.frame = paperFrame(holder)
        val session = menuRuntime.open(player, holder.menuId) {
            holder.frame.content { _, context -> dispatchClick(context.event, holder) }
        }
        holdersByInventory[session.inventory] = holder
    }

    private fun refresh(player: Player, holder: MountMenuHolder) {
        holder.frame = paperFrame(holder)
        menuRuntime.session(player)?.refresh()
    }

    @EventHandler
    fun onClose(event: InventoryCloseEvent) {
        if (!active) return
        val holder = holdersByInventory.remove(event.inventory) ?: return
        if (event.reason != InventoryCloseEvent.Reason.PLAYER) return
        val player = event.player as? Player ?: return
        val parent = holder.parent ?: return
        scheduler.runLater(1) {
            if (!active || !player.isOnline) return@runLater
            val openType = currentTopInventoryTypeOrNull(player.openInventory.topInventory)
            if (openType != null && openType != InventoryType.CRAFTING) return@runLater
            reopenHolder(player, parent)
        }
    }

    fun onClick(event: InventoryClickEvent) {
        val holder = holdersByInventory[event.view.topInventory] ?: return
        dispatchClick(event, holder)
    }

    private fun dispatchClick(event: InventoryClickEvent, holder: MountMenuHolder) {
        event.isCancelled = true
        val player = event.whoClicked as? Player ?: return
        if (event.clickedInventory !== event.view.topInventory) return
        when (event.click) {
            ClickType.LEFT -> Unit
            ClickType.RIGHT -> if (holder.screen != MountScreen.LIST) return
            else -> return
        }
        when (holder.screen) {
            MountScreen.LIST -> handleListClick(player, holder, event)
            MountScreen.DETAIL -> handleDetailClick(player, holder, event.rawSlot)
            MountScreen.PROGRESSION -> handleProgressionClick(player, holder, event.rawSlot)
            MountScreen.SKINS -> handleSkinClick(player, holder, event.rawSlot)
            MountScreen.CONFIRM -> handleConfirmClick(player, holder, event.rawSlot)
        }
    }

    private fun handleListClick(player: Player, holder: MountMenuHolder, event: InventoryClickEvent) {
        val slot = event.rawSlot
        if (event.click == ClickType.LEFT) {
            when (slot) {
                layoutSlot(holder.menuId, "previous") -> {
                    if (holder.page > 0) openListPage(player, holder.page - 1, holder.filter, holder.ownedOnly, holder.purpose)
                    return
                }
                layoutSlot(holder.menuId, "next") -> {
                    if (holder.page + 1 < holder.pageCount) openListPage(player, holder.page + 1, holder.filter, holder.ownedOnly, holder.purpose)
                    return
                }
                layoutSlot(holder.menuId, "collection") -> {
                    if (holder.purpose == MountListPurpose.COLLECTION) openListPage(player, 0, holder.filter, !holder.ownedOnly, holder.purpose)
                    return
                }
            }
            MountFilter.entries.firstOrNull { layoutSlot(holder.menuId, it.element) == slot }?.let { filter ->
                if (filter != holder.filter) openListPage(player, 0, filter, holder.ownedOnly, holder.purpose)
                return
            }
        }
        val mount = holder.mountsBySlot[slot]?.let(catalogProvider()::get) ?: return
        val profile = ownership.profile(subject(player), mount)
        when {
            !profile.unlocked -> {
                if (holder.purpose == MountListPurpose.SHOP && event.click == ClickType.LEFT &&
                    mount.price(1) != null && requireMerchantForPurchase(player, holder)
                ) openProgression(player, mount, holder)
            }
            event.click == ClickType.RIGHT -> openDetail(player, mount.id, holder)
            holder.purpose == MountListPurpose.UPGRADES -> openProgression(player, mount, holder)
            holder.purpose == MountListPurpose.TRADE -> transfers()?.confirm(player, mount.id) { reopenHolder(player, holder) }
            holder.purpose == MountListPurpose.SHOP -> openDetail(player, mount.id, holder)
            else -> summon(player, mount)
        }
    }

    private fun handleProgressionClick(player: Player, holder: MountMenuHolder, slot: Int) {
        val mount = holder.mountId?.let(catalogProvider()::get) ?: return openList(player)
        val profile = ownership.profile(subject(player), mount)
        holder.levelCardsBySlot[slot]?.let { level ->
            if (
                level == profile.level + 1 &&
                mount.price(level) != null &&
                configProvider().purchasesEnabled &&
                requireMerchantForPurchase(player, holder)
            ) {
                openConfirm(player, mount, ConfirmAction.Level(level), holder)
            }
            return
        }
        when (slot) {
            PROGRESSION_BACK_SLOT -> reopenHolder(player, holder.parent)
        }
    }

    private fun handleDetailClick(player: Player, holder: MountMenuHolder, slot: Int) {
        if (slot == DETAIL_BACK_SLOT) {
            holder.parent?.let { reopenHolder(player, it) }
            return
        }
        val mount = holder.mountId?.let(catalogProvider()::get) ?: return openList(player)
        val profile = ownership.profile(subject(player), mount)
        if (!profile.unlocked) return reopenHolder(player, holder.parent)
        val tuning = configProvider().tuning
        when (slot) {
            DETAIL_FAVORITE_SLOT -> if (summons.favoriteMountId(player.uniqueId) != mount.id) selectFavorite(player, mount, holder)
            DETAIL_SUMMON_SLOT -> summon(player, mount)
            DETAIL_UPGRADE_SLOT -> openProgression(player, mount, holder)
            DETAIL_WHISTLE_SLOT -> {
                val hasFavorite = summons.favoriteMountId(player.uniqueId) != null
                val hasWhistle = player.inventory.contents.any(quickSummons::isWhistle)
                if (hasFavorite && !hasWhistle && configProvider().quickSummonWhistle && player.inventory.firstEmpty() >= 0) {
                    quickSummons.giveWhistle(player)
                    reopenHolder(player, holder)
                }
            }
            DETAIL_SKINS_SLOT -> if (mount.skins.isNotEmpty()) openSkins(player, mount, holder)
            DETAIL_GLOW_SLOT -> when {
                profile.glowOwned -> purchases.setGlowEnabled(subject(player), mount, !profile.glowEnabled) {
                    handlePurchaseResult(player, mount, it, holder)
                }
                mount.glowPrice != null && configProvider().purchasesEnabled && requireMerchantForPurchase(player, holder) ->
                    openConfirm(player, mount, ConfirmAction.Glow, holder)
            }
            DETAIL_RIDER_VIEW_SLOT -> purchases.setRiderViewAutoHide(subject(player), mount, !mount.effectiveRiderViewAutoHide(profile)) {
                handlePurchaseResult(player, mount, it, holder)
            }
            else -> {
                holder.abilitiesBySlot[slot]?.let { abilityId ->
                    if (!profile.ownsAbility(abilityId) && configProvider().purchasesEnabled && requireMerchantForPurchase(player, holder)) {
                        openConfirm(player, mount, ConfirmAction.Ability(abilityId), holder)
                    }
                    return
                }
                holder.speedPercentagesBySlot[slot]?.let { percentage ->
                    if (tuning.speedPercentage(profile.selectedSpeedPercentage) == percentage) return
                    purchases.setSpeedTuning(subject(player), mount, tuning, percentage) {
                        handlePurchaseResult(player, mount, it, holder)
                    }
                    return
                }
                holder.stepHeightsBySlot[slot]?.let { hundredths ->
                    if (hundredths !in tuning.availableStepHeightsHundredths(profile.level) ||
                        tuning.stepHeightHundredths(profile.level, profile.selectedStepHeightHundredths) == hundredths
                    ) return
                    purchases.setStepHeightTuning(subject(player), mount, tuning, hundredths) {
                        handlePurchaseResult(player, mount, it, holder)
                    }
                    return
                }
                holder.sizeOptionsBySlot[slot]?.let { sizeId ->
                    val option = mount.sizeOptions.firstOrNull { it.id == sizeId } ?: return
                    if (option.minimumLevel > profile.level) return
                    if (!profile.ownsSize(option)) {
                        if (option.grantOnly && option.price != null && configProvider().purchasesEnabled && requireMerchantForPurchase(player, holder)) {
                            openConfirm(player, mount, ConfirmAction.Size(sizeId), holder)
                        }
                        return
                    }
                    if (mount.effectiveSizeOption(profile.selectedSizeId, profile.level, profile.ownedSizeIds)?.id != sizeId) {
                        purchases.setSizeTuning(subject(player), mount, sizeId) {
                            handlePurchaseResult(player, mount, it, holder)
                        }
                    }
                }
            }
        }
    }

    private fun handleSkinClick(player: Player, holder: MountMenuHolder, slot: Int) {
        val mount = holder.mountId?.let(catalogProvider()::get) ?: return openList(player)
        when (slot) {
            SKINS_PREVIOUS_SLOT -> {
                if (holder.skinPage > 0) openSkins(player, mount, checkNotNull(holder.parent), holder.skinPage - 1)
                return
            }
            SKINS_NEXT_SLOT -> {
                if (holder.skinPage + 1 < holder.skinPageCount) openSkins(player, mount, checkNotNull(holder.parent), holder.skinPage + 1)
                return
            }
            SKINS_BACK_SLOT -> return reopenHolder(player, holder.parent)
        }
        val skinId = holder.skinsBySlot[slot] ?: return
        val profile = ownership.profile(subject(player), mount)
        if (!profile.unlocked) return openList(player)
        if (profile.ownsSkin(skinId)) {
            if (profile.activeSkinId == skinId) return
            purchases.setActiveSkin(subject(player), mount, skinId) {
                handlePurchaseResult(player, mount, it, holder)
            }
            return
        }
        val skin = mount.skin(skinId) ?: return
        if (skin.price == null || !configProvider().purchasesEnabled) return
        if (requireMerchantForPurchase(player, holder)) openConfirm(player, mount, ConfirmAction.Skin(skinId), holder)
    }

    private fun handleConfirmClick(player: Player, holder: MountMenuHolder, slot: Int) {
        val mount = holder.mountId?.let(catalogProvider()::get) ?: return openList(player)
        val action = holder.confirmAction ?: return reopenHolder(player, holder.parent)
        when (slot) {
            CONFIRM_CANCEL_SLOT -> reopenHolder(player, holder.parent)
            CONFIRM_ACCEPT_SLOT -> {
                if (!requireMerchantForPurchase(player, holder)) return reopenHolder(player, holder.parent)
                if (!holder.confirmEnabled) return
                holder.confirmEnabled = false
                holder.backingInventory.setItem(
                    CONFIRM_ACCEPT_SLOT,
                    items.styledItem(
                        MountGuiItemRole.CONFIRM,
                        Material.GRAY_CONCRETE,
                        configProvider().guiText("confirm.loading-name", "<#969696>Покупка выполняется…"),
                        emptyList(),
                    ),
                )
                refresh(player, holder)
                val callback: (MountPurchaseResult) -> Unit = { result -> handlePurchaseResult(player, mount, result, holder) }
                when (action) {
                    is ConfirmAction.Level -> purchases.purchaseLevel(subject(player), mount, action.level, callback)
                    ConfirmAction.Glow -> purchases.purchaseGlow(subject(player), mount, callback)
                    is ConfirmAction.Skin -> mount.skin(action.skinId)?.let { purchases.purchaseSkin(subject(player), mount, it, callback) }
                    is ConfirmAction.Ability -> mount.ability(action.abilityId)?.let { purchases.purchaseAbility(subject(player), mount, it, callback) }
                    is ConfirmAction.Size -> purchases.purchaseSize(subject(player), mount, action.sizeId, callback)
                }
            }
        }
    }

    private fun summon(player: Player, mount: MountDefinition) {
        val outcome = summons.summon(player, mount)
        if (outcome == MountSummonOutcome.SUCCESS) {
            player.closeInventory()
            return
        }
        summons.sendFeedback(player, outcome)
    }

    private fun selectFavorite(player: Player, mount: MountDefinition, holder: MountMenuHolder) {
        summons.selectFavorite(player, mount).whenComplete { outcome, failure ->
            scheduler.runSync(
                Runnable {
                    if (!active || !player.isOnline) return@Runnable
                    when {
                        failure != null || outcome == MountFavoriteSelectionOutcome.PERSISTENCE_FAILED -> {
                            error("Unable to save favorite mount for {}: {}", player.name, failure?.javaClass?.simpleName ?: "persistence_failed")
                            send(player, "setting-failed", "<red>Не удалось сохранить настройку.")
                            bass(player)
                        }
                        outcome == MountFavoriteSelectionOutcome.NOT_UNLOCKED -> {
                            send(player, "not-unlocked", "<red>Сначала разблокируйте маунта.")
                            bass(player)
                        }
                        else -> {
                            val configured = configProvider().message(
                                "favorite-saved",
                                "<green>Любимый маунт выбран: <white><mount><green>.",
                            )
                            player.sendMessage(component(configured.replace("<mount>", escape(mount.displayName))))
                            click(player)
                            if (previousHolder(player) === holder) reopenHolder(player, holder)
                        }
                    }
                },
            )
        }
    }

    private fun handlePurchaseResult(
        player: Player,
        mount: MountDefinition,
        result: MountPurchaseResult,
        holder: MountMenuHolder,
    ) {
        if (!active || !player.isOnline) return
        val purchase = holder.screen == MountScreen.CONFIRM
        fun restoreScreen() {
            if (previousHolder(player) === holder) reopenHolder(player, if (purchase) holder.parent else holder)
        }
        when (result) {
            MountPurchaseResult.Success -> {
                val update = summons.refreshActive(player, mount)
                val (path, fallback) =
                    if (purchase && update == MountSessionUpdateResult.UNSAFE_APPEARANCE) {
                        "purchase-success-next-summon" to
                            "<yellow>Покупка сохранена; новый облик применится при следующем безопасном призыве."
                    } else if (purchase) {
                        "purchase-success" to "<green>Покупка сохранена!"
                    } else if (update == MountSessionUpdateResult.UNSAFE_APPEARANCE) {
                        "setting-next-summon" to "<yellow>Настройка сохранена и применится при следующем призыве."
                    } else if (update == MountSessionUpdateResult.APPLIED) {
                        "setting-applied" to "<green>Настройка сохранена и применена к активному маунту."
                    } else {
                        "setting-saved" to "<green>Настройка сохранена."
                    }
                send(player, path, fallback)
                click(player)
                restoreScreen()
            }
            MountPurchaseResult.Busy -> send(player, "purchase-busy", "<yellow>Предыдущая операция ещё выполняется.")
            MountPurchaseResult.AlreadyOwned -> {
                send(player, "already-owned", "<yellow>Это уже выбрано или куплено.")
                restoreScreen()
            }
            MountPurchaseResult.InvalidLevel -> send(player, "invalid-level", "<red>Сначала купите предыдущий уровень.")
            MountPurchaseResult.NotUnlocked -> send(player, "not-unlocked", "<red>Сначала разблокируйте маунта или облик.")
            MountPurchaseResult.NotForSale -> send(player, "not-for-sale", "<red>Это улучшение нельзя купить.")
            MountPurchaseResult.MerchantRequired -> {
                send(player, "merchant-required", "<yellow>Покупки доступны только рядом с Гектором или Эммой на спавне.")
                restoreScreen()
            }
            MountPurchaseResult.PurchasesDisabled -> purchasesDisabled(player)
            MountPurchaseResult.EconomyUnavailable -> send(player, "economy-unavailable", "<red>Экономика временно недоступна.")
            MountPurchaseResult.InsufficientFunds -> send(player, "not-enough-money", "<red>Недостаточно денег.")
            MountPurchaseResult.PaymentFailed -> send(player, "payment-failed", "<red>Платёж не прошёл. Деньги не списаны.")
            MountPurchaseResult.JournalUnavailable -> send(player, "journal-unavailable", "<red>Покупки временно приостановлены. Деньги не списаны.")
            MountPurchaseResult.PersistenceFailed -> send(player, "setting-failed", "<red>Не удалось сохранить настройку.")
            MountPurchaseResult.PersistenceFailedRefunded -> send(player, "save-failed-refunded", "<red>Покупка не сохранилась. Деньги полностью возвращены.")
            MountPurchaseResult.PersistenceFailedRefundFailed,
            MountPurchaseResult.ManualReview,
            -> {
                error("Mount purchase requires manual review for {} / {}", player.name, mount.id)
                send(player, "purchase-manual-review", "<dark_red>Покупка приостановлена для безопасной проверки. Повторно не покупайте; обратитесь к администрации.")
            }
        }
        if (result != MountPurchaseResult.Success && result != MountPurchaseResult.AlreadyOwned) bass(player)
    }

    private fun confirmationDetails(mount: MountDefinition, action: ConfirmAction): Triple<String, Double, List<String>> =
        when (action) {
            is ConfirmAction.Level -> {
                val level = mount.level(action.level)
                Triple(
                    copy(
                        "confirm.level-name",
                        "<#92bed8>Уровень <level>",
                        "level" to action.level.toString(),
                    ),
                    checkNotNull(level.price),
                    buildList {
                        add(copy("confirm.mount-line", "<#8c8c8c>Маунт: <#e6fff3><mount>", "mount" to escape(mount.displayName)))
                        add(
                            copy(
                                "confirm.maximum-speed",
                                "<#8c8c8c>Максимальная скорость: <#e6fff3><speed>",
                                "speed" to formatSpeed(level.speed),
                            ),
                        )
                        if (mount.movement == MountMovement.WALKING) {
                            add(
                                copy(
                                    "confirm.maximum-step",
                                    "<#8c8c8c>Максимальный подъём: <#e6fff3><step> блока",
                                    "step" to formatHeight(configProvider().tuning.maximumStepHeightHundredths(action.level) / 100.0),
                                ),
                            )
                        }
                    },
                )
            }
            ConfirmAction.Glow ->
                Triple(
                    copy("confirm.glow-name", "<#92bed8>Свечение"),
                    checkNotNull(mount.glowPrice),
                    listOf(
                        copy("confirm.mount-line", "<#8c8c8c>Маунт: <#e6fff3><mount>", "mount" to escape(mount.displayName)),
                        copy("confirm.glow-permanent-line", "<#8c8c8c>Косметика покупается навсегда."),
                    ),
                )
            is ConfirmAction.Skin -> {
                val skin = checkNotNull(mount.skin(action.skinId))
                Triple(
                    copy("confirm.info-name", "<#ffacd5><skin>", "skin" to escape(skin.displayName)),
                    checkNotNull(skin.price),
                    listOf(
                        copy("confirm.mount-line", "<#8c8c8c>Маунт: <#e6fff3><mount>", "mount" to escape(mount.displayName)),
                        copy("confirm.permanent-line", "<#8c8c8c>Облик покупается навсегда."),
                    ),
                )
            }
            is ConfirmAction.Ability -> {
                val ability = checkNotNull(mount.ability(action.abilityId))
                Triple(
                    copy(
                        "confirm.ability-name",
                        "<#92bed8><ability>",
                        "ability" to escape(ability.displayName),
                    ),
                    ability.price,
                    listOf(copy("confirm.mount-line", "<#8c8c8c>Маунт: <#e6fff3><mount>", "mount" to escape(mount.displayName))) +
                        ability.description.map {
                            copy(
                                "confirm.ability-description",
                                "<#8c8c8c><ability-description>",
                                "ability-description" to escape(it),
                            )
                        },
                )
            }
            is ConfirmAction.Size -> {
                val size = checkNotNull(mount.sizeOptions.firstOrNull { it.id == action.sizeId && it.grantOnly })
                Triple(
                    copy("progression.size-name", "<#92bed8>Размер: <size>", "size" to escape(size.displayName)),
                    checkNotNull(size.price),
                    listOf(
                        copy("confirm.mount-line", "<#8c8c8c>Маунт: <#e6fff3><mount>", "mount" to escape(mount.displayName)),
                        copy("confirm.permanent-line", "<#8c8c8c>Особый размер приобретается навсегда."),
                    ),
                )
            }
        }

    private fun purchasesDisabled(player: Player) {
        send(player, "purchases-disabled", "<yellow>Покупки маунтов доступны у Гектора или Эммы во дворе маунтов на спавне.")
        bass(player)
    }

    private fun reopenHolder(player: Player, holder: MountMenuHolder?) {
        when (holder?.screen) {
            MountScreen.LIST -> openListPage(player, holder.page, holder.filter, holder.ownedOnly, holder.purpose)
            MountScreen.DETAIL -> openDetail(player, checkNotNull(holder.mountId), holder.parent)
            MountScreen.PROGRESSION, MountScreen.SKINS -> {
                val mount = holder.mountId?.let(catalogProvider()::get) ?: return openList(player)
                val parent = checkNotNull(holder.parent)
                if (holder.screen == MountScreen.PROGRESSION) openProgression(player, mount, parent)
                else openSkins(player, mount, parent, holder.skinPage)
            }
            MountScreen.CONFIRM, null -> openList(player)
        }
    }

    private fun purchaseContextAllowed(player: Player, holder: MountMenuHolder): Boolean =
        holder.purpose in setOf(MountListPurpose.SHOP, MountListPurpose.UPGRADES) && merchantAllowed(player)

    private fun requireMerchantForPurchase(player: Player, holder: MountMenuHolder): Boolean {
        if (holder.purpose !in setOf(MountListPurpose.SHOP, MountListPurpose.UPGRADES)) {
            send(player, "merchant-required", "<#ff9f0f>Покупки доступны только из магазина или улучшений у Гектора или Эммы во дворе маунтов на спавне.")
            bass(player)
            return false
        }
        if (merchantAllowed(player)) return true
        send(player, "merchant-required", "<#ff9f0f>Покупки маунтов доступны у Гектора или Эммы во дворе маунтов на спавне.")
        bass(player)
        return false
    }

    private fun layoutSlot(menu: MenuId, element: String): Int =
        menuRuntime.current().catalog.require(menu).slot(element).index

    private fun layoutRegion(menu: MenuId, region: MenuRegionId): List<Int> =
        menuRuntime.current().catalog.require(menu).region(region).map { it.index }

    private val DETAIL_ICON_SLOT get() = layoutSlot(MOUNT_DETAIL, "icon")
    private val DETAIL_FAVORITE_SLOT get() = layoutSlot(MOUNT_DETAIL, "favorite")
    private val DETAIL_UPGRADE_SLOT get() = layoutSlot(MOUNT_DETAIL, "upgrade")
    private val DETAIL_SUMMON_SLOT get() = layoutSlot(MOUNT_DETAIL, "summon")
    private val DETAIL_BACK_SLOT get() = layoutSlot(MOUNT_DETAIL, "back")
    private val DETAIL_WHISTLE_SLOT get() = layoutSlot(MOUNT_DETAIL, "whistle")
    private val LEVEL_CARD_SLOTS get() = layoutRegion(MOUNT_PROGRESSION, LEVELS_REGION)

    private val PROGRESSION_INFO_SLOT get() = layoutSlot(MOUNT_PROGRESSION, "info")
    private val PROGRESSION_BACK_SLOT get() = layoutSlot(MOUNT_PROGRESSION, "back")

    private val DETAIL_GLOW_SLOT get() = layoutSlot(MOUNT_DETAIL, "glow")
    private val DETAIL_SKINS_SLOT get() = layoutSlot(MOUNT_DETAIL, "skins")
    private val DETAIL_RIDER_VIEW_SLOT get() = layoutSlot(MOUNT_DETAIL, "rider-view")
    private fun optionSlots(name: String): List<Int> {
        val layout = menuRuntime.current().catalog.require(MOUNT_DETAIL)
        return MountMenuConfiguration.optionIds(name).map { layout.slot(it).index }
    }

    private val SKIN_CONTENT_SLOTS get() = layoutRegion(MOUNT_SKINS, SKINS_REGION)
    private val SKINS_PREVIOUS_SLOT get() = layoutSlot(MOUNT_SKINS, "previous")
    private val SKINS_NEXT_SLOT get() = layoutSlot(MOUNT_SKINS, "next")
    private val SKINS_BACK_SLOT get() = layoutSlot(MOUNT_SKINS, "back")

    private val CONFIRM_INFO_SLOT get() = layoutSlot(MOUNT_CONFIRM, "info")
    private val CONFIRM_ACCEPT_SLOT get() = layoutSlot(MOUNT_CONFIRM, "accept")
    private val CONFIRM_CANCEL_SLOT get() = layoutSlot(MOUNT_CONFIRM, "cancel")

    private fun fill(inventory: Inventory, fallbackMaterial: Material = Material.GRAY_STAINED_GLASS_PANE, full: Boolean = false) {
        val background = items.styledItem(MountGuiItemRole.BACKGROUND, fallbackMaterial, " ", emptyList(), hideTooltip = true)
        val firstSlot = if (full) 0 else (inventory.size - 9).coerceAtLeast(0)
        for (slot in firstSlot until inventory.size) inventory.setItem(slot, background)
    }

    private fun subject(player: Player) = MountPermissionSubject(player.uniqueId, player.name, player::hasPermission)

    private fun send(player: Player, path: String, fallback: String) = player.sendMessage(component(configProvider().message(path, fallback)))
    private fun click(player: Player) = player.playSound(player.location, Sound.UI_BUTTON_CLICK, 0.7f, 1.1f)
    private fun bass(player: Player) = player.playSound(player.location, Sound.BLOCK_NOTE_BLOCK_BASS, 0.8f, 0.8f)
    private fun component(text: String): Component = mountText(text)
    private fun escape(value: String): String = value.replace("<", "\\<").replace(">", "\\>")
    private fun copy(path: String, fallback: String, vararg values: Pair<String, String>): String =
        fillTemplate(configProvider().guiText(path, fallback), *values)

    private fun fillTemplate(template: String, vararg values: Pair<String, String>): String =
        values.fold(template) { current, (key, value) -> current.replace("<$key>", value) }

    private fun moneyLine(
        path: String,
        placeholder: String,
        amountMinor: Long,
        fallbackLabel: String,
        fallbackColor: String = "<#8c8c8c>",
        currency: String = "vault",
    ): String =
        copy(
            "$path-$currency",
            "$fallbackColor$fallbackLabel: <#ffacd5><$placeholder> ${currencyLabel(configProvider(), currency)}",
            placeholder to TextUtils.formatAmount(amountMinor.minorToDouble()),
            "currency" to currencyLabel(configProvider(), currency),
        )

    private fun formatSpeed(value: Double): String = "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')
    private fun formatHeight(value: Double): String = "%.2f".format(java.util.Locale.ROOT, value)

}

private val MOUNT_LIST = MenuId.of("mount-list")
private val MOUNT_DETAIL = MenuId.of("mount-detail")
private val MOUNT_PROGRESSION = MenuId.of("mount-progression")
private val MOUNT_SKINS = MenuId.of("mount-skins")
private val MOUNT_CONFIRM = MenuId.of("mount-confirm")
private val MOUNT_ENTRIES = MenuRegionId.of("mounts")
private val LEVELS_REGION = MenuRegionId.of("levels")
private val SKINS_REGION = MenuRegionId.of("skins")

private fun centeredSlots(available: List<Int>, count: Int): List<Int> {
    val requested = count.coerceIn(0, available.size)
    if (requested == 0) return emptyList()
    if (requested == available.size) return available
    if (available.size == 5) return when (requested) {
        1 -> listOf(available[2])
        2 -> listOf(available[1], available[3])
        3 -> listOf(available[0], available[2], available[4])
        4 -> listOf(available[0], available[1], available[3], available[4])
        else -> available
    }
    val pool = if (requested % 2 == 0 && available.size % 2 == 1) {
        available.filterIndexed { index, _ -> index != available.size / 2 }
    } else {
        available
    }
    return pool.drop((pool.size - requested) / 2).take(requested)
}

internal fun prioritizeUnlockedMounts(
    mounts: List<MountDefinition>,
    favoriteId: String? = null,
    profile: (MountDefinition) -> MountProfile,
): List<MountDefinition> {
    val (unlocked, locked) = mounts.partition { mount -> profile(mount).unlocked }
    val favorite = unlocked.firstOrNull { it.id == favoriteId } ?: return unlocked + locked
    return listOf(favorite) + (unlocked - favorite) + locked
}
