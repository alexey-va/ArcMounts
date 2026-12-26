package ru.arc.mounts

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import ru.arc.config.Config
import ru.arc.menu.MenuCatalog
import ru.arc.menu.MenuContract
import ru.arc.menu.MenuElementId
import ru.arc.menu.MenuElementKind
import ru.arc.menu.MenuElementLayout
import ru.arc.menu.MenuId
import ru.arc.menu.MenuLayout
import ru.arc.menu.MenuRegionId
import ru.arc.menu.MenuRegionLayout
import ru.arc.menu.MenuSlot
import ru.arc.paper.menu.PaperMenuConfiguration
import ru.arc.paper.menu.PaperMenuConfigurationParser
import ru.arc.paper.menu.PaperMenuTextContract
import java.nio.file.Path

/** In-memory projection only. ARC owns the shared file, including its legacy mount layouts. */
internal object MountMenuConfiguration {
    const val RESOURCE = "guis/menus.yml"
    private const val BUNDLED_RESOURCE = "guis/mounts-defaults.yml"
    private const val LAYOUT_ROOT = "menus.layouts"
    private const val TEMPLATE_ROOT = "menus.templates"

    private val list = MenuId.of("mount-list")
    private val detail = MenuId.of("mount-detail")
    private val progression = MenuId.of("mount-progression")
    private val skins = MenuId.of("mount-skins")
    private val confirm = MenuId.of("mount-confirm")
    private val mountsRegion = MenuRegionId.of("mounts")
    private val levelsRegion = MenuRegionId.of("levels")
    private val skinsRegion = MenuRegionId.of("skins")

    private val contracts = linkedMapOf(
        list to MenuContract(
            requiredElements = elements("previous", "filter-all", "filter-flying", "filter-walking", "filter-swimming", "collection", "next"),
            requiredRegions = setOf(mountsRegion),
        ),
        detail to MenuContract(
            requiredElements = elements("icon", "favorite", "upgrade", "summon", "back", "whistle", "skins", "glow", "rider-view") +
                listOf("speed", "step", "size", "ability").flatMap(::optionIds),
        ),
        progression to MenuContract(requiredElements = elements("info", "back"), requiredRegions = setOf(levelsRegion)),
        skins to MenuContract(requiredElements = elements("previous", "next", "back"), requiredRegions = setOf(skinsRegion)),
        confirm to MenuContract(requiredElements = elements("cancel", "info", "accept")),
    )

    // Keep each control's semantic ID when a card omits one or more middle rows.
    private val cards = buildMap {
        for (step in listOf(false, true)) for (size in listOf(false, true)) for (ability in listOf(false, true)) {
            val rows = listOfNotNull(0, 1, 2.takeIf { step }, 3.takeIf { size }, 4.takeIf { ability }, 5)
            val id = if (rows.size == 6) detail else MenuId.of("mount-detail-" + rows.joinToString(""))
            put(Triple(step, size, ability), id to rows)
        }
    }

    fun cardId(step: Boolean, size: Boolean, ability: Boolean): MenuId = cards.getValue(Triple(step, size, ability)).first

    fun cardRows(menuId: MenuId): Int? = cards.values.firstOrNull { it.first == menuId }?.second?.size

    fun optionIds(name: String): List<MenuElementId> = (1..5).map { MenuElementId.of("$name-$it") }

    fun load(dataRoot: Path): PaperMenuConfiguration = parse(prepare(dataRoot))

    /** No native material lookups or writes to the host's cached configuration on the IO worker. */
    fun prepare(dataRoot: Path): Config {
        // Only these three screens still have the same topology as the operator's shared menus.
        // List and detail must line up with the artwork, even on a host with pre-merge layouts.
        val config = Config(dataRoot, RESOURCE)
        val inherited = setOf(progression.value, skins.value, confirm.value)
        config.keys(LAYOUT_ROOT).filterNot(inherited::contains).forEach { config.removeKey("$LAYOUT_ROOT.$it") }
        config.removeKey("$LAYOUT_ROOT.mount-progression.elements.tuning")
        // Move only the stock skin footer. Custom navigation remains operator-owned.
        val skinSlots = listOf("previous", "back", "next").map { "$LAYOUT_ROOT.mount-skins.elements.$it.slot" }
        if (skinSlots.map(config::intOrNull) == listOf(45, 49, 53)) skinSlots.forEach(config::removeKey)

        val defaults = YamlConfiguration()
        requireNotNull(javaClass.getResourceAsStream("/$BUNDLED_RESOURCE")) { "Missing $BUNDLED_RESOURCE" }
            .bufferedReader(Charsets.UTF_8).use { defaults.load(it) }
        defaults.getValues(true).forEach { (key, value) ->
            if (value !is ConfigurationSection && !config.exists(key)) config.setStructured(key, value)
        }
        val referencedTemplates = config.keys(LAYOUT_ROOT).flatMapTo(linkedSetOf()) { rawMenu ->
            val path = "$LAYOUT_ROOT.$rawMenu"
            buildList {
                config.stringOrNull("$path.background.template")?.let(::add)
                config.keys("$path.elements").forEach { element ->
                    config.stringOrNull("$path.elements.$element.template")?.let(::add)
                }
            }
        }
        config.keys(TEMPLATE_ROOT).filterNot(referencedTemplates::contains)
            .forEach { config.removeKey("$TEMPLATE_ROOT.$it") }
        return config
    }

    /** Resolves the small native item-template catalogue on the server thread. */
    fun parse(prepared: Config): PaperMenuConfiguration =
        PaperMenuConfigurationParser.require(
            prepared,
            LAYOUT_ROOT,
            TEMPLATE_ROOT,
            contracts,
            textContracts = mapOf("background" to PaperMenuTextContract()),
        ).withMountRuntimeLayouts()

    fun listLayoutId(rows: Int, empty: Boolean): MenuId =
        MenuId.of(
            when {
                empty -> "mount-list-empty-$rows"
                rows == 6 -> "mount-list"
                else -> "mount-list-$rows"
            },
        )

    private fun PaperMenuConfiguration.withMountRuntimeLayouts(): PaperMenuConfiguration {
        val layouts = catalog.layouts.toMutableMap()
        val base = layouts.getValue(list)
        val content = base.region(mountsRegion)
        for (rows in 2..6) {
            val footer = (rows - 1) * 9
            val body = content.filter { it.index < footer }
            require(body.isNotEmpty()) { "Mount list has no content slots for a $rows-row layout" }
            val controls = base.elements.mapValues { (_, element) ->
                element.copy(slots = listOf(MenuSlot.of(footer + element.slots.single().index % 9)))
            }
            val id = listLayoutId(rows, empty = false)
            layouts[id] = base.copy(
                id = id,
                rows = rows,
                elements = controls,
                regions = mapOf(mountsRegion to MenuRegionLayout(mountsRegion, body)),
            )
            val empty = listLayoutId(rows, empty = true)
            val info = MenuElementId.of("info")
            val center = body.minBy { slot ->
                kotlin.math.abs(slot.row - (rows - 2) / 2) * 9 + kotlin.math.abs(slot.index % 9 - 4)
            }
            layouts[empty] = MenuLayout(
                id = empty,
                rows = rows,
                elements = controls + (info to MenuElementLayout.decoration(info, listOf(center))),
            )
        }

        val full = layouts.getValue(detail)
        for ((id, rows) in cards.values) {
            if (id == detail) continue
            val elements = full.elements.filterValues { it.slots.single().index / 9 in rows }.mapValues { (_, element) ->
                val original = element.slots.single().index
                val compact = rows.indexOf(original / 9) * 9 + original % 9
                element.copy(slots = listOf(MenuSlot.of(compact)))
            }
            layouts[id] = full.copy(id = id, rows = rows.size, elements = elements)
        }

        val baseSkins = layouts.getValue(skins)
        val skinControls = baseSkins.elements.values.flatMap { it.slots }.map(MenuSlot::index)
        val decorations = ((baseSkins.rows - 1) * 9 until baseSkins.rows * 9)
            .filterNot(skinControls::contains)
            .associate { slot ->
                val id = MenuElementId.of("footer-$slot")
                id to MenuElementLayout(id, listOf(MenuSlot.of(slot)), MenuElementKind.DECORATION)
            }
        layouts[skins] = baseSkins.copy(elements = baseSkins.elements + decorations)
        return copy(catalog = MenuCatalog(layouts = layouts))
    }

    private fun elements(vararg ids: String): Set<MenuElementId> = ids.mapTo(linkedSetOf(), MenuElementId::of)
}
