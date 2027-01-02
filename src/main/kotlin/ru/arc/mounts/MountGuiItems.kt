package ru.arc.mounts

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemFlag
import org.bukkit.inventory.ItemStack
import ru.arc.menu.MenuId
import ru.arc.util.TextUtils
import java.time.Duration
import kotlin.math.roundToInt

internal class MountGuiItems(
    private val configProvider: () -> MountModuleConfig,
    private val quickSummons: MountQuickSummonController,
) {
    fun menuTitle(menuId: MenuId, title: String): Component {
        val plain = mountText(title)
        val panel = MountMenuConfiguration.cardRows(menuId)?.let { '\uE137' + (6 - it) } ?: when (menuId.value) {
            "mount-list" -> '\uE136'
            else -> {
                if (!menuId.value.startsWith("mount-list-")) return plain
                val rows = menuId.value.substringAfterLast('-').toIntOrNull() ?: return plain
                if (rows !in 2..6) return plain
                '\uE130' + rows
            }
        }
        // Move from x=8 to x=0, draw the 176px panel, then return to the title origin.
        val cover = Component.text("\uE130$panel\uE131", NamedTextColor.WHITE)
            .font(Key.key("arc:mounts")).shadowColor(ShadowColor.none())
        val themed = Component.empty().append(cover).append(plain)
        return Component.translatable("arc.ui.mounts.panel", "%s", plain, themed)
    }

    fun collectionSwitchItem(ownedOnly: Boolean, ownedCount: Int, total: Int): ItemStack {
        val label = if (ownedOnly) copy("list.show-catalog", "<#ffcf70>Каталог маунтов")
            else copy("list.show-owned", "<#ffcf70>Мои маунты")
        val count = copy("list.owned-count", "<#b8b8b8>Получено <#e6fff3><owned> из <total>",
            "owned" to ownedCount.toString(), "total" to total.toString())
        return styledItem(
            if (ownedOnly) MountGuiItemRole.CATALOG else MountGuiItemRole.OWNED,
            if (ownedOnly) Material.BOOK else Material.SADDLE,
            label,
            actionLore(listOf(count), "открыть"),
        )
    }

    fun categoryItem(role: MountGuiItemRole, material: Material, title: String, count: Int, selected: Boolean): ItemStack {
        val color = if (selected) "<#ffcf70>" else "<#92bed8>"
        val name = "$color$title <#b8b8b8>· $count"
        val lore = if (selected) listOf(copy("common.selected", "<#2bba43>Выбрано")) else listOf(actionFooter("выбрать"))
        return styledItem(role, material, name, lore, glint = selected)
    }

    fun pageItem(previous: Boolean, page: Int, pages: Int): ItemStack {
        val active = if (previous) page > 1 else page < pages
        val label = if (previous) copy("list.previous-name", "<#92bed8>Предыдущая страница")
            else copy("list.next-name", "<#92bed8>Следующая страница")
        val count = copy("list.page", "<#8c8c8c>Страница: <#e6fff3><page>/<pages>",
            "page" to page.toString(), "pages" to pages.toString())
        if (!active) {
            val role = if (previous) MountGuiItemRole.PREVIOUS_DISABLED else MountGuiItemRole.NEXT_DISABLED
            return styledItem(role, Material.ARROW, count, emptyList())
        }
        val role = if (previous) MountGuiItemRole.PREVIOUS else MountGuiItemRole.NEXT
        val action = if (previous) copy("list.previous-footer", "<lmb><#e6fff3> — назад")
            else copy("list.next-footer", "<lmb><#e6fff3> — далее")
        return styledItem(role, Material.ARROW, label, listOf(count, "", action))
    }

    fun mountIcon(
        mount: MountDefinition,
        profile: MountProfile,
        detailed: Boolean = false,
        favorite: Boolean = false,
        purpose: MountListPurpose = MountListPurpose.COLLECTION,
        trialSteering: Boolean = false,
    ): ItemStack {
        val rarity = rarity(mount.rarity)
        val vehicle = mount.vehicle
        val typeValue = if (vehicle is RoadVehicle) copy("list.type-road", "<#92bed8>Наземный")
            else "${movementColor(mount.movement)}${movementName(mount.movement)}"
        val skin = escape(skinName(mount, profile.activeSkinId))
        val commonValues =
            arrayOf(
                "mount" to escape(mount.displayName),
                "rarity" to rarity,
                "type-value" to typeValue,
                "level" to profile.level.toString(),
                "max-level" to mount.maxLevel.toString(),
                "skin" to skin,
                "acquisition" to escape(mount.acquisition),
            )
        val lore =
            if (!detailed) {
                buildList {
                    if (profile.unlocked) {
                        addAll(copyLines("list.mount-owned-core",
                            listOf("<type-value> <#8c8c8c>· <#e6fff3>Уровень <level>/<max-level>"), *commonValues))
                        mountFeature(mount)?.let { add(it) }
                        add("")
                        when (purpose) {
                            MountListPurpose.COLLECTION -> {
                                add(actionFooter("призвать"))
                                add(copy("list.configure-footer", "<rmb><#e6fff3> — настроить"))
                            }
                            MountListPurpose.SHOP -> add(actionFooter("открыть"))
                            MountListPurpose.UPGRADES ->
                                add(copy("list.mount-upgrades-level-footer", "<lmb><#e6fff3> — открыть карточку"))
                            MountListPurpose.TRADE -> {
                                if (mount.transferable) add(copy("list.trade-footer", "<lmb><#e6fff3> — передать"))
                                add(copy("list.configure-footer", "<rmb><#e6fff3> — настроить"))
                            }
                        }
                    } else {
                        addAll(copyLines("list.mount-locked-core",
                            listOf("<type-value> <#8c8c8c>· <rarity>", "<#e6fff3><acquisition>"), *commonValues))
                        if (trialSteering) {
                            add("")
                            add(copy("list.trial-steering-footer", "<rmb><#e6fff3> — настроить управление"))
                        }
                        mount.price(1)?.let { basePrice ->
                            add(priceLine("Цена первого уровня", basePrice.toExactMinor(), mount.currency))
                            if (purpose == MountListPurpose.SHOP) {
                                add("")
                                add(copy("list.view-levels-footer", "<lmb><#e6fff3> — посмотреть уровни"))
                            }
                        }
                    }
                }
            } else {
                buildList {
                    val state =
                        copyLines(
                            "detail.mount-state-lore",
                            listOf("<#ffacd5>★ Любимый маунт", "<#2bba43>✔ Получен", "<rarity>", ""),
                            *commonValues,
                        )
                    if (favorite) add(state.getOrElse(0) { "<#ffacd5>★ Любимый маунт" })
                    add(
                        if (profile.unlocked) {
                            state.getOrElse(1) { "<#2bba43>✔ Получен" }
                        } else if (trialSteering) {
                            copy("detail.trial-ride", "<#92bed8>Пробная поездка")
                        } else {
                            copy("detail.mount-locked-state", "<#c42323>✘ Не получен")
                        },
                    )
                    add(rarity)
                    if (mount.description.isNotEmpty()) {
                        add("")
                        mount.description.forEach {
                            add(
                                copy(
                                    "detail.description-line",
                                    "<#e6fff3><mount-description>",
                                    "mount-description" to escape(it),
                                ),
                            )
                        }
                    }
                    if (profile.unlocked) {
                        val tuning = configProvider().tuning.forMount(mount)
                        val stats =
                            copyLines(
                                "detail.mount-stats-core-lore",
                                listOf(
                                    "",
                                    "<#92bed8>Характеристики",
                                    "<#8c8c8c>Тип: <type-value>",
                                    "<#8c8c8c>Уровень: <#e6fff3><level>/<max-level>",
                                    "<#8c8c8c>Скорость: <#e6fff3><speed>",
                                    "<#8c8c8c>Подъём: <#e6fff3><step> блока",
                                    "<#8c8c8c>Облик: <#e6fff3><skin>",
                                ),
                                *commonValues,
                                "speed" to formatSpeed(tuning.speed(mount.speed(profile.level), profile.selectedSpeedPercentage)),
                                "step" to formatHeight(tuning.stepHeight(profile.level, profile.selectedStepHeightHundredths)),
                            )
                        addAll(stats.take(5))
                        if (mount.movement == MountMovement.WALKING) add(stats.getOrElse(5) { "" })
                        when (vehicle) {
                            null -> add(stats.getOrElse(6) { "<#8c8c8c>Облик: <#e6fff3>$skin" })
                            is Craft -> addAll(craftLore(vehicle))
                            is RoadVehicle -> addAll(
                                copyLines(
                                    "detail.road-lore",
                                    listOf(
                                        "",
                                        "<rmb><#e6fff3> — сесть за руль",
                                        "<#e6fff3>2×<shift> — выйти и припарковать на <#ffcf70>2 мин",
                                        "",
                                        "<#92bed8>Личный багажник <#e6fff3>· <slots> мест",
                                        "<#b8b8b8>На каждом сервере свой.",
                                        "<rmb><#e6fff3> сзади или <shift>+<rmb> — открыть",
                                    ),
                                    "slots" to vehicle.trunkSize.toString(),
                                ),
                            )
                        }
                        mount.abilities.highJump?.let { ability ->
                            add(
                                copy(
                                    "detail.innate-ability-line",
                                    "<#8c8c8c>Особенность: <#ffacd5><ability>",
                                    "ability" to escape(ability.displayName),
                                ),
                            )
                            highJumpDescription(ability).forEach { description ->
                                add(
                                    copy(
                                        "detail.innate-description",
                                        "<#8c8c8c><ability-description>",
                                        "ability-description" to escape(description),
                                    ),
                                )
                            }
                        }
                        mount.abilities.passives.forEach { ability ->
                            add(
                                copy(
                                    "detail.innate-ability-line",
                                    "<#8c8c8c>Особенность: <#ffacd5><ability>",
                                    "ability" to escape(ability.displayName),
                                ),
                            )
                            passiveDescription(ability).forEach { description ->
                                add(
                                    copy(
                                        "detail.innate-description",
                                        "<#8c8c8c><ability-description>",
                                        "ability-description" to escape(description),
                                    ),
                                )
                            }
                        }
                        mount.abilities.upgrades.forEach { ability ->
                            add(
                                copy(
                                    if (profile.ownsAbility(ability.id)) "detail.effect-owned-line" else "detail.upgrade-available-line",
                                    if (profile.ownsAbility(ability.id)) {
                                        "<#8c8c8c>Эффект: <#ffacd5><ability>"
                                    } else {
                                        "<#8c8c8c>Улучшение: <#92bed8><ability> <#969696>(не куплено)"
                                    },
                                    "ability" to escape(ability.displayName),
                                ),
                            )
                        }
                        mount.behaviors.forEach { behavior ->
                            add(
                                copy(
                                    "detail.behavior-line",
                                    "<#8c8c8c>Особенность: <#ffacd5><feature>",
                                    "feature" to escape(behavior.displayName),
                                ),
                            )
                            behavior.description.forEach { description ->
                                add(
                                    copy(
                                        "detail.behavior-description",
                                        "<#8c8c8c><behavior-description>",
                                        "behavior-description" to escape(description),
                                    ),
                                )
                            }
                        }
                        if (mount.passengerSeats > 0) {
                            add(
                                copy(
                                    "detail.passenger-feature-line",
                                    "<#8c8c8c>Особенность: <#ffacd5>Пассажирские места: <passengers>",
                                    "passengers" to mount.passengerSeats.toString(),
                                ),
                            )
                            add(
                                copy(
                                    "detail.passenger-feature-action",
                                    "<rmb><#e6fff3> по маунту — сесть пассажиром",
                                ),
                            )
                        }
                    } else {
                        add("")
                        add(copy("detail.locked-acquisition", "<#8c8c8c>Получение: <#e6fff3><acquisition>", *commonValues))
                        mount.price(1)?.let { basePrice ->
                            add(priceLine("Цена первого уровня", basePrice.toExactMinor(), mount.currency))
                        }
                    }
                }
            }
        val name = if (profile.unlocked) copy("list.mount-owned-name", "<#ffacd5><mount>", "mount" to escape(mount.displayName))
            else copy("list.mount-locked-name", "<#ff9d87><mount>", "mount" to escape(mount.displayName))
        if (!profile.unlocked && vehicle == null) {
            val locked = when (mount.movement) {
                MountMovement.WALKING -> MountGuiItemRole.LOCKED_WALKING
                MountMovement.FLYING -> MountGuiItemRole.LOCKED_FLYING
                MountMovement.SWIMMING -> MountGuiItemRole.LOCKED_SWIMMING
            }
            return styledItem(locked, Material.RED_DYE, name, lore)
        }
        return item(
            Material.matchMaterial(mount.iconMaterial) ?: Material.PAPER,
            if (favorite && !detailed) "<#ffcf70>★ $name" else name,
            lore,
            glint = favorite && !detailed,
            customModelData = mount.iconModelData,
            itemModel = vehicle?.let { NamespacedKey("arc", "mounts/${it.id}") },
        )
    }

    fun favoriteItem(profile: MountProfile, selected: Boolean): ItemStack =
        when {
            !profile.unlocked ->
                styledItem(
                    MountGuiItemRole.FAVORITE,
                    Material.GRAY_DYE,
                    copy("detail.favorite-locked-name", "<#969696>Любимый маунт недоступен"),
                    copyLines("detail.favorite-locked-lore", listOf("<#8c8c8c>Сначала получите этого маунта.")),
                )
            selected ->
                styledItem(
                    MountGuiItemRole.FAVORITE,
                    Material.NETHER_STAR,
                    copy("detail.favorite-selected-name", "<#ffacd5>Любимый маунт"),
                    copyLines(
                        "detail.favorite-selected-lore",
                        listOf(
                            "<#2bba43>Выбран для быстрого призыва.",
                            "",
                            "<#b8b8b8>Свисток призовёт этого маунта.",
                        ),
                    ),
                    glint = true,
                )
            else ->
                styledItem(
                    MountGuiItemRole.FAVORITE,
                    Material.NETHER_STAR,
                    copy("detail.favorite-available-name", "<#ffacd5>Выбрать любимым"),
                    actionLore(
                        copyLines(
                            "detail.favorite-available-lore",
                            listOf("<#b8b8b8>Будет первым в коллекции.",
                                "<#b8b8b8>Его можно призвать свистком."),
                        ),
                        "выбрать",
                    ),
                )
        }

    fun whistleMenuItem(player: Player, favoriteMountId: String?): ItemStack {
        val owned = player.inventory.contents.any(quickSummons::isWhistle)
        return when {
            !configProvider().quickSummonWhistle ->
                styledItem(
                    MountGuiItemRole.WHISTLE,
                    Material.GRAY_DYE,
                    copy("detail.whistle-disabled-name", "<#969696>Свисток недоступен"),
                    copyLines("detail.whistle-disabled-lore", listOf("<#8c8c8c>Он отключён на этом сервере.")),
                )
            favoriteMountId == null ->
                styledItem(
                    MountGuiItemRole.WHISTLE,
                    Material.GRAY_DYE,
                    copy("detail.whistle-favorite-required-name", "<#969696>Свисток недоступен"),
                    copyLines(
                        "detail.whistle-favorite-required-lore",
                        listOf("<#8c8c8c>Сначала выберите любимого маунта."),
                    ),
                )
            owned ->
                styledItem(
                    MountGuiItemRole.WHISTLE,
                    Material.GOAT_HORN,
                    copy("detail.whistle-owned-name", "<#2bba43>Свисток уже получен"),
                    copyLines("detail.whistle-owned-lore", listOf("<#8c8c8c>Он лежит у вас в инвентаре.")),
                    glint = true,
                )
            player.inventory.firstEmpty() < 0 ->
                styledItem(
                    MountGuiItemRole.WHISTLE,
                    Material.GRAY_DYE,
                    copy("detail.whistle-full-name", "<#969696>Нет места для свистка"),
                    copyLines("detail.whistle-full-lore", listOf("<#8c8c8c>Освободите слот в инвентаре.")),
                )
            else ->
                styledItem(
                    MountGuiItemRole.WHISTLE,
                    Material.GOAT_HORN,
                    copy("detail.whistle-available-name", "<#ffacd5>Получить свисток"),
                    actionLore(
                        copyLines(
                            "detail.whistle-available-lore",
                            listOf("<#b8b8b8>Призывает любимого маунта."),
                        ),
                        "получить",
                    ),
                )
        }
    }

    fun levelsItem(mount: MountDefinition, profile: MountProfile, purchaseAvailable: Boolean): ItemStack {
        fun button(name: String, lore: List<String>) =
            styledItem(MountGuiItemRole.LEVELS, Material.EXPERIENCE_BOTTLE, name, listOf("") + lore)

        val level = profile.level.coerceAtMost(mount.maxLevel)
        val next = level + 1
        val price = mount.price(next)
        if (!profile.unlocked || (level < mount.maxLevel && price == null)) {
            val reason = if (!profile.unlocked) copy("progression.mount-required", "<#c42323>Сначала получите маунта")
                else copy("progression.level-card-special", "<#ff9f0f><acquisition>", "acquisition" to escape(mount.acquisition))
            return button(copy("settings.level-locked-name", "<#969696>Повышение недоступно"), listOf(reason))
        }

        val tuning = configProvider().tuning.forMount(mount)
        fun speed(at: Int) = formatSpeed(tuning.speed(mount.speed(at), profile.selectedSpeedPercentage))
        fun step(at: Int) = formatHeight(tuning.maximumStepHeightHundredths(at) / 100.0)
        if (level == mount.maxLevel) {
            return button(
                copy("settings.level-max-name", "<#2bba43>Уровень <level> · максимум", "level" to level.toString()),
                buildList {
                    add(copy("progression.level-speed-initial", "<#8c8c8c>Скорость: <#e6fff3><speed>", "speed" to speed(level)))
                    if (mount.movement == MountMovement.WALKING) {
                        add(copy("progression.level-step-initial", "<#8c8c8c>Макс. подъём: <#e6fff3><step> блока", "step" to step(level)))
                    }
                },
            )
        }

        return button(
            copy("settings.level-up-name", "<#92bed8>Уровень <level> <#8c8c8c>→ <#2bba43><next-level>",
                "level" to level.toString(), "next-level" to next.toString()),
            buildList {
                add(copy("progression.level-speed-upgrade", "<#8c8c8c>Скорость: <#e6fff3><speed-before> <#8c8c8c>→ <#2bba43><speed-after>",
                    "speed-before" to speed(level), "speed-after" to speed(next)))
                if (mount.movement == MountMovement.WALKING) {
                    val before = step(level)
                    val after = step(next)
                    if (before != after) {
                        add(copy("progression.level-step-upgrade", "<#8c8c8c>Макс. подъём: <#e6fff3><step-before> <#8c8c8c>→ <#2bba43><step-after> блока",
                            "step-before" to before, "step-after" to after))
                    }
                }
                add(priceLine("Цена", checkNotNull(price).toExactMinor(), mount.currency))
                add("")
                add(
                    if (purchaseAvailable && configProvider().purchasesEnabled) {
                        copy("settings.level-up-footer", "<lmb><#e6fff3> — повысить уровень")
                    } else {
                        copy("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне.")
                    },
                )
            },
        )
    }

    fun levelCardItem(mount: MountDefinition, profile: MountProfile, levelNumber: Int, merchantAvailable: Boolean = true): ItemStack {
        val level = mount.level(levelNumber)
        val owned = profile.level >= levelNumber
        val available = !owned && profile.level + 1 == levelNumber && mount.price(levelNumber) != null
        val statePath = when {
            owned -> "progression.level-card-owned-name"
            available -> "progression.level-card-available-name"
            else -> "progression.level-card-locked-name"
        }
        val stateFallback = when {
            owned -> "<#2bba43>Уровень <level> · открыт"
            available -> "<#92bed8>Уровень <level> · доступен"
            else -> "<#969696>Уровень <level> · закрыт"
        }
        val lore = buildList {
            add(copy("progression.level-speed", "<#8c8c8c>Скорость: <#e6fff3><speed>", "speed" to formatSpeed(level.speed)))
            if (mount.control == MountControl.VEHICLE) {
                val timing = mount.motion.resolve(configProvider().motionTiming)
                val nativeSteering = mount.movement == MountMovement.WALKING && mount.entityType in NATIVE_STEERING
                if (!timing.accelerationTime.isZero || !timing.decelerationTime.isZero || (!nativeSteering && !timing.turnTime.isZero)) {
                    add(copy("progression.level-handling", "<#8c8c8c>Управляемость: <#e6fff3>×<handling>",
                        "handling" to formatMultiplier(level.handlingMultiplier)))
                }
            }
            if (level.sprintMultiplier > 1.0) {
                add(copy("progression.level-sprint", "<#8c8c8c>Форсаж: <#e6fff3>×<sprint>", "sprint" to formatMultiplier(level.sprintMultiplier)))
            }
            if (mount.movement == MountMovement.WALKING) {
                val tuning = configProvider().tuning.forMount(mount)
                add(
                    copy(
                        "progression.level-step",
                        "<#8c8c8c>Подъём: <#e6fff3><step> блока",
                        "step" to formatHeight(tuning.maximumStepHeightHundredths(levelNumber) / 100.0),
                    ),
                )
            }
            when {
                owned -> add(copy("progression.level-card-owned", "<#2bba43>Уже открыто"))
                available -> {
                    add(priceLine("Цена", checkNotNull(level.price).toExactMinor(), mount.currency))
                    add(
                        if (configProvider().purchasesEnabled && merchantAvailable) actionFooter("купить")
                        else configProvider().guiText("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне."),
                    )
                }
                level.price == null -> add(copy("progression.level-card-special", "<#ff9f0f><acquisition>", "acquisition" to escape(mount.acquisition)))
                else -> add(copy("progression.level-card-locked", "<#969696>Сначала откройте предыдущий уровень"))
            }
        }
        return item(
            when {
                owned -> Material.LIME_DYE
                else -> Material.RED_DYE
            },
            copy(statePath, stateFallback, "level" to levelNumber.toString()),
            lore,
            glint = available,
        )
    }

    fun progressionLevelsInfoItem(mount: MountDefinition, profile: MountProfile): ItemStack =
        item(
            Material.EXPERIENCE_BOTTLE,
            copy("progression.levels-info-name", "<#92bed8>Уровни маунта"),
            copyLines(
                "progression.levels-info-lore",
                listOf(
                    "<#8c8c8c>Текущий уровень: <#e6fff3><level>/<max-level>",
                    "",
                    "<#8c8c8c>Выберите карточку доступного уровня,",
                    "<#8c8c8c>чтобы посмотреть цену и открыть покупку.",
                ),
                "level" to profile.level.toString(),
                "max-level" to mount.maxLevel.toString(),
            ),
        )

    private fun tuningItem(
        key: String,
        available: Boolean,
        selected: Boolean,
        fallback: Material,
        display: String,
        lore: List<String>,
    ): ItemStack {
        val state = when {
            selected -> "selected"
            !available -> "locked"
            else -> "normal"
        }
        val model = configProvider().tuningModel(key, state)
        // The model includes its own check mark. Glint would obscure small digits.
        return if (model != null) item(Material.PAPER, display, lore, customModelData = model)
        else item(fallback, display, lore, glint = selected)
    }

    fun speedTuningItem(
        mount: MountDefinition,
        profile: MountProfile,
        tuning: MountTuningDefinition,
        percentage: Int,
    ): ItemStack {
        val selected = profile.unlocked && tuning.speedPercentage(profile.selectedSpeedPercentage) == percentage
        val material =
            if (!profile.unlocked) Material.GRAY_DYE
            else SPEED_TUNING_MATERIALS[tuning.speedPercentages.indexOf(percentage).coerceAtLeast(0)]
        return tuningItem(
            "speed-$percentage", profile.unlocked, selected,
            material,
            copy(
                if (selected) "progression.speed-selected-name" else "progression.speed-name",
                if (selected) "<#2bba43>Скорость: <percentage>%" else "<#92bed8>Скорость: <percentage>%",
                "percentage" to percentage.toString(),
            ),
            buildList {
                if (profile.unlocked) {
                    addAll(
                        copyLines(
                            "progression.speed-lore",
                            listOf(
                                "<#8c8c8c>Фактически: <#e6fff3><actual-speed>",
                                "<#8c8c8c>От максимума уровня: <#e6fff3><percentage>%",
                            ),
                            "actual-speed" to formatSpeed(mount.speed(profile.level) * percentage / 100.0),
                            "percentage" to percentage.toString(),
                        ),
                    )
                    if (selected) add(configProvider().guiText("common.selected", "<#2bba43>Выбрано"))
                    else {
                        add("")
                        add(actionFooter("выбрать"))
                    }
                } else {
                    add(copy("progression.mount-required", "<#c42323>Сначала получите маунта"))
                }
            },
        )
    }

    fun stepHeightTuningItem(
        profile: MountProfile,
        tuning: MountTuningDefinition,
        hundredths: Int,
    ): ItemStack {
        val available = profile.unlocked && hundredths <= tuning.maximumStepHeightHundredths(profile.level)
        val selected = available && tuning.stepHeightHundredths(profile.level, profile.selectedStepHeightHundredths) == hundredths
        val requiredLevel =
            tuning.walkingMaxStepHeightByLevelHundredths.indexOfFirst { it >= hundredths }
                .takeIf { it >= 0 }
                ?.plus(1)
        val material =
            if (!available) Material.RED_DYE
            else STEP_TUNING_MATERIALS[tuning.walkingStepHeightsHundredths.indexOf(hundredths).coerceAtLeast(0)]
        return tuningItem(
            "step-$hundredths", available, selected,
            material,
            copy(
                when {
                    selected -> "progression.step-selected-name"
                    !available -> "progression.step-locked-name"
                    else -> "progression.step-name"
                },
                when {
                    selected -> "<#2bba43>Подъём: <step> блока"
                    !available -> "<#c42323>Подъём: <step> блока"
                    else -> "<#92bed8>Подъём: <step> блока"
                },
                "step" to formatHeight(hundredths / 100.0),
            ),
            buildList {
                addAll(
                    copyLines(
                        "progression.step-lore",
                        listOf(
                            "<#8c8c8c>Маунт автоматически заходит",
                            "<#8c8c8c>на препятствия этой высоты.",
                        ),
                    ),
                )
                if (hundredths >= 300) {
                    add(copy("progression.step-high-warning", "<#ff9f0f>Высокий подъём неудобен под низким потолком."))
                }
                when {
                    !profile.unlocked -> add(copy("progression.mount-required", "<#c42323>Сначала получите маунта"))
                    !available ->
                        add(
                            copy(
                                "progression.unlocks-at-level",
                                "<#ff9f0f>Откроется на уровне <level>",
                                "level" to (requiredLevel?.toString() ?: copy("progression.higher-level", "выше")),
                            ),
                        )
                    selected -> add(configProvider().guiText("common.selected", "<#2bba43>Выбрано"))
                    else -> {
                        add("")
                        add(actionFooter("выбрать"))
                    }
                }
            },
        )
    }

    fun sizeTuningItem(
        mount: MountDefinition,
        profile: MountProfile,
        option: MountSizeOptionDefinition,
        column: Int = 3,
        merchantAvailable: Boolean = true,
    ): ItemStack {
        val entitled = profile.ownsSize(option)
        val available = profile.unlocked && option.minimumLevel <= profile.level && entitled
        val selected = available && mount.effectiveSizeOption(profile.selectedSizeId, profile.level, profile.ownedSizeIds)?.id == option.id
        val material =
            when (option.id) {
                "compact", "keychain" -> Material.RABBIT_HIDE
                "giant", "massive", "huge" -> Material.HEAVY_CORE
                "absurd", "colossal" -> Material.DRAGON_EGG
                else -> Material.ARMOR_STAND
            }
        return tuningItem(
            "size-$column", available, selected,
            if (available) material else Material.RED_DYE,
            copy(
                when {
                    selected -> "progression.size-selected-name"
                    !available -> "progression.size-locked-name"
                    else -> "progression.size-name"
                },
                when {
                    selected -> "<#2bba43>Размер: <size>"
                    !available -> "<#c42323>Размер: <size>"
                    else -> "<#92bed8>Размер: <size>"
                },
                "size" to escape(option.displayName.lowercase()),
            ),
            buildList {
                add(
                    configProvider().guiText("progression.size-scale", "<#8c8c8c>Масштаб: <#e6fff3>×<scale>")
                        .replace("<scale>", formatMultiplier(option.multiplier)),
                )
                when {
                    !profile.unlocked -> add(copy("progression.mount-required", "<#c42323>Сначала получите маунта"))
                    option.minimumLevel > profile.level ->
                        add(
                            copy(
                                "progression.unlocks-at-level",
                                "<#ff9f0f>Откроется на уровне <level>",
                                "level" to option.minimumLevel.toString(),
                            ),
                        )
                    option.grantOnly && !entitled -> {
                        if (option.price == null) {
                            add(copy("progression.size-special", "<#ff9f0f>Особый размер"))
                            add(copy("progression.size-special-source", "<#8c8c8c>Награда событий и особых активностей."))
                        } else {
                            add(priceLine("Цена", option.price.toExactMinor(), option.currency))
                            if (configProvider().purchasesEnabled && merchantAvailable) {
                                add("")
                                add(actionFooter("открыть покупку"))
                            } else {
                                add(configProvider().guiText("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне."))
                            }
                        }
                    }
                    !available ->
                        add(
                            copy(
                                "progression.unlocks-at-level",
                                "<#ff9f0f>Откроется на уровне <level>",
                                "level" to option.minimumLevel.toString(),
                            ),
                        )
                    selected -> add(configProvider().guiText("common.selected", "<#2bba43>Выбрано"))
                    else -> {
                        add("")
                        add(actionFooter("выбрать"))
                    }
                }
            },
        )
    }

    fun steeringItem(byLook: Boolean): ItemStack {
        val mode = if (byLook) "look" else "keys"
        return styledItem(
            // The resource pack uses an open eye for VIEW and a crossed eye for VIEW_AUTO.
            if (byLook) MountGuiItemRole.VIEW else MountGuiItemRole.VIEW_AUTO,
            if (byLook) Material.ENDER_EYE else Material.COMPASS,
            copy("progression.steering-$mode-name",
                if (byLook) "<#2bba43>Управление по взгляду" else "<#92bed8>Управление клавишами"),
            copyLines("progression.steering-$mode-lore", if (byLook) listOf(
                "<white>W<#b8b8b8> — вперёд по взгляду.",
                "<white>A/D<#b8b8b8> — ручной поворот.",
                "",
                "<lmb><#e6fff3> — рулить клавишами",
            ) else listOf(
                "<white>A/D<#b8b8b8> — поворот влево и вправо.",
                "<#b8b8b8>Камерой можно осматриваться.",
                "",
                "<lmb><#e6fff3> — рулить по взгляду",
            )),
        )
    }

    fun riderViewTuningItem(mount: MountDefinition, profile: MountProfile): ItemStack {
        val enabled = mount.effectiveRiderViewAutoHide(profile)
        return styledItem(
            if (enabled) MountGuiItemRole.VIEW_AUTO else MountGuiItemRole.VIEW,
            if (!profile.unlocked) Material.GRAY_DYE else if (enabled) Material.ENDER_EYE else Material.GLASS,
            copy(
                if (enabled) "progression.rider-view-auto-name" else "progression.rider-view-visible-name",
                if (enabled) "<#2bba43>Корпус: скрывается" else "<#92bed8>Корпус: всегда виден",
            ),
            buildList {
                addAll(
                    copyLines(
                        "progression.rider-view-lore",
                        listOf(
                            "<#8c8c8c>Скрывает маунта только для всадника,",
                            "<#8c8c8c>когда корпус перекрывает обзор.",
                            "<#8c8c8c>У гигантов срабатывает раньше.",
                        ),
                    ),
                )
                if (!profile.unlocked) {
                    add(copy("progression.mount-required", "<#c42323>Сначала получите маунта"))
                } else {
                    add("")
                    add(actionFooter(if (enabled) "оставлять видимым" else "скрывать автоматически"))
                }
            },
        )
    }

    fun summonItem(profile: MountProfile, duration: Duration): ItemStack =
        if (profile.unlocked) {
            styledItem(
                MountGuiItemRole.SUMMON,
                Material.SADDLE,
                copy("detail.summon-name", "<#92bed8>Призвать маунта"),
                actionLore(
                    copyLines(
                        "detail.summon-lore",
                        listOf(
                            "<#8c8c8c>Сессия: <#e6fff3><session>",
                            "<#8c8c8c>Исчезнет без движения через <#e6fff3><idle>",
                        ),
                        "session" to formatDuration(duration),
                        "idle" to formatDuration(configProvider().idleTimeout),
                    ),
                    "призвать",
                ),
            )
        } else {
            item(
                Material.BARRIER,
                copy("detail.summon-locked-name", "<#c42323>Маунт недоступен"),
                copyLines("detail.summon-locked-lore", listOf("<#8c8c8c>Сначала получите первый уровень.")),
            )
        }

    fun glowItem(mount: MountDefinition, profile: MountProfile, merchantAvailable: Boolean = true): ItemStack =
        when {
            !profile.unlocked ->
                item(
                    Material.RED_DYE,
                    copy("detail.glow-locked-name", "<#c42323>Свечение недоступно"),
                    copyLines("detail.glow-locked-lore", listOf("<#8c8c8c>Сначала получите маунта.")),
                )
            profile.glowOwned ->
                styledItem(
                    if (profile.glowEnabled) MountGuiItemRole.GLOW else MountGuiItemRole.GLOW_OFF,
                    if (profile.glowEnabled) Material.GLOW_INK_SAC else Material.INK_SAC,
                    if (profile.glowEnabled) {
                        copy("detail.glow-enabled-name", "<#2bba43>Свечение: включено")
                    } else {
                        copy("detail.glow-disabled-name", "<#969696>Свечение: выключено")
                    },
                    actionLore(
                        if (mount.vehicle != null) emptyList()
                        else copyLines("detail.glow-enabled-lore", listOf("<#8c8c8c>Свечение куплено навсегда.")),
                        if (profile.glowEnabled) "выключить" else "включить",
                    ),
                    glint = profile.glowEnabled,
                )
            mount.glowPrice != null ->
                styledItem(
                    MountGuiItemRole.GLOW_OFF,
                    Material.RED_DYE,
                    copy("detail.glow-buy-name", "<#c42323>Купить свечение"),
                    buildList {
                        add(priceLine("Цена", mount.glowPrice.toExactMinor(), mount.glowCurrency))
                        if (configProvider().purchasesEnabled && merchantAvailable) {
                            add("")
                            add(actionFooter("открыть покупку"))
                        } else {
                            add(configProvider().guiText("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне."))
                        }
                    },
                )
            else ->
                item(
                    Material.BARRIER,
                    copy("detail.glow-unavailable-name", "<#969696>Свечение недоступно"),
                    copyLines("detail.glow-unavailable-lore", listOf("<#8c8c8c>Это украшение не продаётся.")),
                )
        }

    fun skinsItem(mount: MountDefinition, profile: MountProfile): ItemStack =
        if (!profile.unlocked) {
            item(
                Material.GRAY_DYE,
                copy("detail.skins-locked-name", "<#969696>Облики недоступны"),
                copyLines("detail.skins-locked-lore", listOf("<#8c8c8c>Сначала получите маунта.")),
            )
        } else {
            styledItem(
                MountGuiItemRole.SKINS,
                Material.LEATHER_HORSE_ARMOR,
                copy("detail.skins-name", "<#ffacd5>Облики и украшения"),
                actionLore(
                    copyLines(
                        "detail.skins-lore",
                        listOf(
                            "<#8c8c8c>Выбран: <#e6fff3><skin>",
                            "<#8c8c8c>Получено: <#e6fff3><owned>/<available>",
                        ),
                        "skin" to escape(skinName(mount, profile.activeSkinId)),
                        "owned" to (profile.ownedSkinIds.size + 1).toString(),
                        "available" to (mount.skins.size + 1).toString(),
                    ),
                    "открыть",
                ),
                glint = profile.activeSkinId != MountDefinition.DEFAULT_SKIN_ID,
            )
        }

    fun abilityItem(
        profile: MountProfile,
        ability: MountAbilityUpgradeDefinition,
        merchantAvailable: Boolean = true,
    ): ItemStack {
        val owned = profile.ownsAbility(ability.id)
        return tuningItem(
            "ability-${ability.id}", owned, owned,
            if (owned) Material.matchMaterial(ability.iconMaterial) ?: Material.PAPER else Material.RED_DYE,
            copy(
                if (owned) "detail.ability-owned-name" else "detail.ability-available-name",
                if (owned) "<#2bba43><ability>" else "<#c42323><ability>",
                "ability" to escape(ability.displayName),
            ),
            buildList {
                ability.description.forEach {
                    add(
                        copy(
                            "detail.ability-description",
                            "<#8c8c8c><ability-description>",
                            "ability-description" to escape(it),
                        ),
                    )
                }
                if (ability.speedMultiplier > 1.0) {
                    add(
                        copy(
                            "detail.ability-speed",
                            "<#8c8c8c>Скорость маунта: <#2bba43>+<increase>%",
                            "increase" to ((ability.speedMultiplier - 1.0) * 100.0).roundToInt().toString(),
                        ),
                    )
                }
                when {
                    !profile.unlocked -> add(copy("progression.mount-required", "<#c42323>Сначала получите маунта"))
                    owned -> add(copy("detail.ability-owned", "<#2bba43>Куплено навсегда"))
                    else -> {
                        add(priceLine("Цена", ability.price.toExactMinor(), ability.currency))
                        if (configProvider().purchasesEnabled && merchantAvailable) {
                            add("")
                            add(actionFooter("открыть покупку"))
                        } else {
                            add(configProvider().guiText("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне."))
                        }
                    }
                }
            },
        )
    }

    fun skinItem(mount: MountDefinition, profile: MountProfile, skinId: String, merchantAvailable: Boolean = true): ItemStack {
        if (skinId == MountDefinition.DEFAULT_SKIN_ID) {
            val selected = profile.activeSkinId == skinId
            return item(
                mount.appearance.equipment.values.firstOrNull()?.let(Material::matchMaterial) ?: Material.SADDLE,
                if (selected) {
                    copy("skins.classic-selected-name", "<#2bba43>Классический")
                } else {
                    copy("skins.classic-available-name", "<#e6fff3>Классический")
                },
                buildList {
                    add(configProvider().guiText("skins.classic-description", "<#8c8c8c>Базовый облик без следа."))
                    if (selected) add(configProvider().guiText("common.selected", "<#2bba43>Выбрано"))
                    else {
                        add("")
                        add(actionFooter("выбрать"))
                    }
                },
                glint = selected,
            )
        }
        val skin = checkNotNull(mount.skin(skinId))
        val owned = profile.ownsSkin(skinId)
        val selected = profile.activeSkinId == skinId
        return item(
            if (owned || selected) Material.matchMaterial(skin.iconMaterial) ?: Material.LEATHER_HORSE_ARMOR else Material.RED_DYE,
            when {
                selected -> copy("skins.skin-selected-name", "<#2bba43><skin>", "skin" to escape(skin.displayName))
                owned -> copy("skins.skin-owned-name", "<#ffacd5><skin>", "skin" to escape(skin.displayName))
                else -> copy("skins.skin-buy-name", "<#c42323><skin>", "skin" to escape(skin.displayName))
            },
            listOf("") + appearanceDeltaLore(mount, skin) + buildList {
                when {
                    selected -> add(configProvider().guiText("common.selected", "<#2bba43>Выбрано"))
                    owned -> {
                        add("")
                        add(actionFooter("выбрать"))
                    }
                    skin.price != null -> {
                        add(priceLine("Цена", skin.price.toExactMinor(), skin.currency))
                        if (configProvider().purchasesEnabled && merchantAvailable) {
                            add("")
                            add(actionFooter("открыть покупку"))
                        } else {
                            add(configProvider().guiText("common.purchases-at-spawn", "<#ff9f0f>Покупка: Гектор или Эмма во дворе маунтов на спавне."))
                        }
                    }
                    else -> add(copy("skins.special-reward", "<#ff9f0f>Особая награда"))
                }
            },
            glint = selected,
        )
    }

    fun appearanceDeltaLore(mount: MountDefinition, skin: MountSkinDefinition): List<String> =
        buildList {
            val base = mount.appearance
            val appearance = skin.appearance
            val entityType = runCatching { org.bukkit.entity.EntityType.valueOf(mount.entityType) }.getOrNull()
            if (entityType != null && MountAppearanceApplicator.supportsAge(entityType) && appearance.baby != base.baby) {
                add(
                    copy(
                        "skins.age",
                        "<#8c8c8c>Возраст: <#e6fff3><age>",
                        "age" to copy(if (appearance.baby) "skins.age-baby" else "skins.age-adult", if (appearance.baby) "малыш" else "взрослый"),
                    ),
                )
            }
            if (appearance.scale != base.scale) {
                add(
                    copy(
                        "skins.size",
                        "<#8c8c8c>Размер: <#e6fff3>×<scale>",
                        "scale" to formatMultiplier(appearance.scale / base.scale),
                    ),
                )
            }
            if (appearance.variant != base.variant) {
                appearance.variant?.let {
                    add(copy("skins.variant", "<#8c8c8c>Вариант: <#e6fff3><variant>", "variant" to escape(localizedVariant(it))))
                }
            }
            if (appearance.secondaryVariant != base.secondaryVariant) {
                appearance.secondaryVariant?.let {
                    add(copy("skins.pattern", "<#8c8c8c>Узор: <#e6fff3><pattern>", "pattern" to escape(localizedVariant(it))))
                }
            }
            if (appearance.equipment != base.equipment) {
                add(
                    copy(
                        "skins.equipment",
                        "<#8c8c8c>Экипировка: <#e6fff3><equipment>",
                        "equipment" to equipmentSummary(appearance.equipment),
                    ),
                )
            }
            skin.trail?.let {
                add(
                    configProvider().guiText("skins.trail", "<#8c8c8c>След: <#e6fff3><trail>")
                        .replace("<trail>", escape(it.displayName)),
                )
            }
            if (isEmpty()) add(copy("skins.base-variant", "<#8c8c8c>Вариант базового облика без следа."))
        }


    fun styledItem(
        role: MountGuiItemRole,
        fallbackMaterial: Material,
        display: String,
        lore: List<String>,
        glint: Boolean = false,
        hideTooltip: Boolean = false,
    ): ItemStack {
        val style = configProvider().guiStyle(role)
        return item(style.material ?: fallbackMaterial, display, lore, glint, style.customModelData, hideTooltip)
    }

    fun item(
        material: Material,
        display: String,
        lore: List<String>,
        glint: Boolean = false,
        customModelData: Int? = null,
        hideTooltip: Boolean = false,
        itemModel: NamespacedKey? = null,
    ): ItemStack =
        ItemStack(material).also { stack ->
            stack.editMeta { meta ->
                meta.displayName(component(display))
                val lines = lore.map(::component)
                meta.lore(if (lore.firstOrNull().isNullOrEmpty()) lines else listOf(component("")) + lines)
                if (itemModel != null) meta.itemModel = itemModel
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS, ItemFlag.HIDE_ADDITIONAL_TOOLTIP)
                meta.setEnchantmentGlintOverride(glint)
                meta.setHideTooltip(hideTooltip)
                @Suppress("DEPRECATION")
                customModelData?.let(meta::setCustomModelData)
            }
        }
    private fun component(text: String): Component = mountText(text)
    private fun escape(value: String): String = value.replace("<", "\\<").replace(">", "\\>")
    private fun copy(path: String, fallback: String, vararg values: Pair<String, String>): String =
        fill(configProvider().guiText(path, fallback), *values)

    private fun copyLines(path: String, fallback: List<String>, vararg values: Pair<String, String>): List<String> =
        configProvider().guiLines(path, fallback).map { fill(it, *values) }

    private fun fill(template: String, vararg values: Pair<String, String>): String =
        values.fold(template) { current, (key, value) -> current.replace("<$key>", value) }

    private fun movementColor(movement: MountMovement): String =
        when (movement) {
            MountMovement.WALKING -> copy("list.type-walking-color", "<gray>")
            MountMovement.FLYING -> copy("list.type-flying-color", "<green>")
            MountMovement.SWIMMING -> copy("list.type-swimming-color", "<aqua>")
        }

    private fun movementName(movement: MountMovement): String =
        copy("list.type-${movement.name.lowercase()}-name", movement.displayName)

    private fun rarity(rarity: MountRarity): String =
        copy("list.rarity-${rarity.name.lowercase()}", "${rarity.color}${rarity.displayName}")

    private fun skinName(mount: MountDefinition, skinId: String): String =
        if (skinId == MountDefinition.DEFAULT_SKIN_ID) {
            copy("skins.classic-name", "Классический")
        } else {
            mount.skin(skinId)?.displayName ?: copy("skins.classic-name", "Классический")
        }
    fun actionFooter(action: String, accent: String = "<#92bed8>"): String {
        val composedPath =
            when (action) {
                "вернуться" -> "common.footer-back"
                "открыть" -> "common.footer-open"
                "открыть покупку" -> "common.footer-open-purchase"
                "выбрать" -> "common.footer-select"
                "призвать" -> "common.footer-summon"
                "включить" -> "common.footer-enable"
                "выключить" -> "common.footer-disable"
                "получить" -> "common.footer-get"
                "купить" -> "common.footer-buy"
                "отменить" -> "common.footer-cancel"
                else -> null
            }
        composedPath?.let { path ->
            configProvider().guiText(path, "").takeIf(String::isNotEmpty)?.let { return it }
        }
        val path = if (accent == "<#ff9f0f>") "common.action-footer-warning" else "common.action-footer"
        val fallback = "<lmb><#e6fff3> — <action>"
        return configProvider().guiText(path, fallback).replace("<action>", action)
    }

    fun actionLore(
        content: List<String>,
        action: String,
        accent: String = "<#92bed8>",
    ): List<String> = content.dropLastWhile(String::isEmpty) + "" + actionFooter(action, accent)

    private fun priceLine(label: String, amountMinor: Long, currency: String): String {
        val amount = TextUtils.formatAmount(amountMinor.minorToDouble())
        return configProvider().guiText("common.price-$currency", "<#8c8c8c>Цена: <#ffacd5><price> <currency>")
            .replace("<price>", amount).replace("<currency>", currencyLabel(configProvider(), currency))
    }

    private fun localizedVariant(value: String): String {
        val normalized = value.uppercase(java.util.Locale.ROOT)
        val fallback =
            when (normalized) {
                "COLD" -> "холодный"
                "TEMPERATE" -> "умеренный"
                "WARM" -> "тропический"
                "RED" -> "рыжий"
                "SNOW" -> "снежный"
                "BROWN" -> "коричневый"
                "WHITE" -> "белый"
                "BLACK" -> "чёрный"
                "CREAMY" -> "кремовый"
                "CHESTNUT" -> "каштановый"
                "GRAY" -> "серый"
                "DARK_BROWN" -> "тёмно-коричневый"
                else -> value.lowercase(java.util.Locale.ROOT).replace('_', ' ')
            }
        return copy("skins.variants.${normalized.lowercase(java.util.Locale.ROOT).replace('_', '-')}", fallback)
    }

    private fun equipmentSummary(equipment: Map<MountEquipmentSlot, String>): String {
        val key =
            when {
                equipment.isEmpty() -> "none"
                equipment.values.any { it.startsWith("NETHERITE_") } -> "netherite"
                equipment.values.any { it.startsWith("DIAMOND_") } -> "diamond"
                equipment.values.any { it.startsWith("IRON_") } -> "iron"
                equipment.values.any { it.startsWith("GOLDEN_") } -> "golden"
                else -> "special"
            }
        val fallback =
            when (key) {
                "none" -> "без экипировки"
                "netherite" -> "незеритовый комплект"
                "diamond" -> "алмазный комплект"
                "iron" -> "железный комплект"
                "golden" -> "золотой комплект"
                else -> "особый комплект"
            }
        return copy("skins.equipment-$key", fallback)
    }

    private fun formatSpeed(value: Double): String = "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')

    private fun craftLore(craft: Craft): List<String> {
        val jet = craft == Craft.JET
        return copyLines(
            "detail.craft-lore",
            listOf(
                "",
                "<white>W<#e6fff3> газ · <white>S<#e6fff3> тормоз · <white>A/D<#e6fff3> руль",
                "<space><#e6fff3> <lift> · <ctrl><#e6fff3> форсаж",
                "<#b8b8b8>На ходу смотрите вверх/вниз.",
                "<#e6fff3>2×<shift> — выйти",
                "<#b8b8b8>Стоянка <parking> · <#ffcf70>2 мин",
                "",
                "<#92bed8>Личный багажник <#e6fff3>· <slots> мест",
                "<#b8b8b8>На каждом сервере свой.",
                "<#e6fff3>Открыть <rmb><#e6fff3> сзади / <shift>+<rmb>",
            ),
            "lift" to copy("detail.${craft.id}-lift", if (jet) "взлёт" else "всплытие"),
            "parking" to copy("detail.${craft.id}-parking", if (jet) "на земле" else "в воде"),
            "slots" to craft.trunkSize.toString(),
        )
    }

    private fun mountFeature(mount: MountDefinition): String? {
        mount.vehicle?.let {
            return copy("list.road-feature", "<#ffacd5>Багажник на <slots> мест", "slots" to it.trunkSize.toString())
        }
        val name = if (mount.passengerSeats > 0) {
            copy("list.passenger-feature-name", "Пассажирские места: <passengers>", "passengers" to mount.passengerSeats.toString())
        } else {
            mount.abilities.highJump?.displayName ?: mount.abilities.passives.firstOrNull()?.displayName
                ?: mount.behaviors.firstOrNull()?.displayName ?: return null
        }
        return copy("list.feature-name", "<#ffacd5><feature>", "feature" to escape(name))
    }

    private fun highJumpDescription(ability: MountHighJumpAbility): List<String> =
        ability.description.ifEmpty { listOf("Прыжок усилен в ×${formatMultiplier(ability.multiplier)}.") }

    private fun passiveDescription(ability: MountPassiveAbilityDefinition): List<String> =
        ability.description.ifEmpty {
            listOf(
                when (ability.effect) {
                    MountAbilityEffect.WATER_BREATHING -> "Позволяет всаднику дышать под водой."
                    MountAbilityEffect.NIGHT_VISION -> "Темнота больше не мешает обзору."
                    MountAbilityEffect.FIRE_RESISTANCE -> "Защищает всадника от огня и лавы."
                    MountAbilityEffect.DOLPHINS_GRACE -> "Ускоряет всадника в воде."
                    MountAbilityEffect.RESISTANCE -> "Снижает входящий урон всаднику."
                    MountAbilityEffect.REGENERATION -> "Постепенно восстанавливает здоровье."
                    MountAbilityEffect.SPEED -> "Ускоряет всадника после спешивания."
                    MountAbilityEffect.SLOW_FALLING -> "Смягчает падение всадника."
                    MountAbilityEffect.STRENGTH -> "Усиливает атаки всадника."
                    MountAbilityEffect.HASTE -> "Ускоряет добычу блоков всадником."
                    MountAbilityEffect.LUCK -> "Даёт всаднику эффект удачи."
                },
            )
        }

    private fun formatHeight(value: Double): String = "%.2f".format(java.util.Locale.ROOT, value)
    private fun formatMultiplier(value: Double): String = "%.2f".format(java.util.Locale.ROOT, value).trimEnd('0').trimEnd('.')
    private fun formatDuration(duration: Duration): String {
        val seconds = duration.seconds.coerceAtLeast(1L)
        return when {
            seconds % 3_600L == 0L ->
                copy("common.duration-hours", "<value> ч", "value" to (seconds / 3_600L).toString())
            seconds % 60L == 0L ->
                copy("common.duration-minutes", "<value> мин", "value" to (seconds / 60L).toString())
            else -> copy("common.duration-seconds", "<value> сек", "value" to seconds.toString())
        }
    }

    private companion object {
        val NATIVE_STEERING = setOf("HORSE", "CAMEL", "CAMEL_HUSK")
        val SPEED_TUNING_MATERIALS =
            listOf(
                Material.LEATHER_BOOTS,
                Material.CHAINMAIL_BOOTS,
                Material.IRON_BOOTS,
                Material.GOLDEN_BOOTS,
                Material.DIAMOND_BOOTS,
            )
        val STEP_TUNING_MATERIALS =
            listOf(
                Material.OAK_SLAB,
                Material.OAK_STAIRS,
                Material.GRASS_BLOCK,
                Material.PISTON,
                Material.GOAT_HORN,
            )
    }
}

internal fun currencyLabel(config: MountModuleConfig, currency: String): String =
    config.guiText("currencies.$currency", if (currency == "tokens") "<#ffacd5>жетонов" else "<white>монет")
