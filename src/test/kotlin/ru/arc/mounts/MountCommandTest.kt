package ru.arc.mounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Server
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.BlockCommandSender
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.mounts.api.ArcMountConfiguration
import java.nio.file.Files
import org.bukkit.entity.Player
import ru.arc.core.TestTaskScheduler
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MountCommandTest : StringSpec({
    val mount = testMount()
    val catalog = MountCatalog(listOf(mount))

    "only the local console can request debug, even before the mount module is ready" {
        val fixture = commandFixture(catalog, admin = true)
        val command = fixture.bukkitCommand
        val player = fixture.player
        every { player.isOp } returns true
        every { fixture.sessions.activeSessionCount() } returns 3
        val user = commandFixture(catalog).player
        val offline = commandFixture(catalog, admin = true).player
        every { offline.isOnline } returns false
        val remote = mockk<RemoteConsoleCommandSender>(relaxed = true)
        val block = mockk<BlockCommandSender>(relaxed = true)
        for (sender in listOf(remote, block)) every { sender.hasPermission(any<String>()) } returns true
        val console = fixture.console
        val worker = BoundedAsyncExecutor("mount-command-test", 1, 8)
        val root = Files.createTempDirectory("mount-command-test")
        try {
            val plugin = mockk<JavaPlugin> { every { pluginMeta.version } returns "test" }
            val host = mockk<ArcMountConfiguration> { every { dataPath() } returns root }
            val module = MountModule(plugin, host, fixture.scheduler, { null }, MountTechnicalMetrics(null),
                mockk(), mockk(), worker)
            val inactive = UnavailableMountCommand(module)
            for (sender in listOf(player, user, offline, remote, block, console)) {
                val messages = mutableListOf<String>()
                every { sender.sendMessage(any<Component>()) } answers {
                    messages += PlainTextComponentSerializer.plainText().serialize(firstArg())
                }
                every { sender.sendMessage(any<String>()) } answers { messages += firstArg<String>() }
                for (handler in listOf(fixture.command, inactive)) {
                    fun execute(vararg args: String) = handler.onCommand(sender, command, "mount", args)
                    fun complete(vararg args: String) = handler.onTabComplete(sender, command, "mount", args)
                    val admin = sender === player || sender === console
                    messages.clear()
                    complete("").orEmpty().contains("admin") shouldBe admin
                    complete("DE") shouldBe if (sender === console) listOf("debug") else emptyList()
                    complete("admin", "de") shouldBe emptyList()
                    complete("debug", "") shouldBe emptyList()
                    execute("debug", "grant-all") shouldBe true
                    execute("admin", "DeBuG") shouldBe true
                    execute("help", "debug") shouldBe true
                    execute("DeBuG") shouldBe true
                    if (sender === console) {
                        val debug = messages.single()
                        debug.contains("ARCMOUNTS_DEBUG version=test") shouldBe true
                        if (handler === inactive) {
                            debug.contains("ready=false stage=starting") shouldBe true
                            debug.contains("rides=unavailable") shouldBe true
                            debug.contains("purchase_pending=unavailable") shouldBe true
                        } else debug.contains("rides=3") shouldBe true
                    } else messages shouldBe emptyList()
                    messages.clear()
                    execute("admin") shouldBe true
                    if (!admin) {
                        messages.none { "В каталоге" in it || "загружаются" in it || "admin" in it } shouldBe true
                    } else if (handler === inactive) {
                        messages.single() shouldBe "Маунты ещё загружаются."
                    } else {
                        messages.first() shouldBe "Маунты · В каталоге — 1. Поездок — 3."
                        messages.any { "/mount admin summon" in it } shouldBe (sender === player)
                        messages.any { "/mount admin help" in it } shouldBe true
                        complete("admin", "he") shouldBe listOf("help")
                        messages.clear()
                        execute("admin", "help") shouldBe true
                        messages.none { "debug" in it } shouldBe true
                        messages.any { "/mount admin summon" in it } shouldBe (sender === player)
                        val target = if (sender === player) "[ник]" else "ник"
                        messages.any { "/mount admin revoke-all $target" in it } shouldBe true
                    }
                    messages.clear()
                    execute("help") shouldBe true
                    messages.none { "debug" in it } shouldBe true
                }
            }
            verify(exactly = 1) { fixture.debugSnapshot() }
            verify(exactly = 2) { fixture.sessions.activeSessionCount() }
            verify(exactly = 0) { fixture.ownership.resolveUniqueId(any()) }
            verify(exactly = 0) { fixture.sessions.spawn(any(), any(), any(), any()) }
        } finally {
            worker.close()
            Files.delete(root)
        }
    }

    "plain mount command opens the player collection" {
        val fixture = commandFixture(catalog)

        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", emptyArray()) shouldBe true

        verify(exactly = 1) { fixture.openMenu(fixture.player) }
        verify(exactly = 0) { fixture.sessions.spawn(any(), any(), any(), any()) }
    }

    "exit is a self-only dismount and a repeat does not remove a parked vehicle" {
        val f = commandFixture(catalog)
        every { f.sessions.isRiding(f.playerId) } returnsMany listOf(true, false)
        f.command.onCommand(f.player, f.bukkitCommand, "mount", arrayOf("exit", "Other")) shouldBe true
        f.command.onCommand(f.console, f.bukkitCommand, "mount", arrayOf("exit")) shouldBe true
        verify(exactly = 0) { f.sessions.remove(any(), any()) }
        f.command.onCommand(f.player, f.bukkitCommand, "mount", arrayOf("EXIT")) shouldBe true
        verify(exactly = 1) { f.sessions.remove(f.playerId, MountRemovalReason.DISMOUNTED) }
        f.command.onCommand(f.player, f.bukkitCommand, "mount", arrayOf("exit")) shouldBe true
        verify(exactly = 1) { f.sessions.remove(any(), any()) }
        verify(exactly = 0) { f.ownership.resolveUniqueId(any()) }
        f.command.onTabComplete(f.console, f.bukkitCommand, "mount", arrayOf("ex")) shouldBe emptyList()
    }

    "service subcommands route to distinct menus" {
        val fixture = commandFixture(catalog)
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", arrayOf("shop"))
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", arrayOf("upgrades"))
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", arrayOf("trade"))

        verify(exactly = 1) { fixture.openShop(fixture.player) }
        verify(exactly = 1) { fixture.openUpgrades(fixture.player) }
        verify(exactly = 1) { fixture.openTrade(fixture.player) }
        verify(exactly = 0) { fixture.openMenu(fixture.player) }
    }

    "admin summon uses a configured level instead of arbitrary raw speed" {
        val fixture = commandFixture(catalog, admin = true)
        every {
            fixture.sessions.spawn(
                player = fixture.player,
                definition = mount,
                settings =
                    MountRuntimeSettings(
                        speed = mount.level(3).speed,
                        walkingStepHeight = 1.1,
                        handlingMultiplier = mount.level(3).handlingMultiplier,
                        sprintMultiplier = mount.level(3).sprintMultiplier,
                        scaleMultiplier = mount.level(3).scaleMultiplier,
                        skin = mount.skin("baby"),
                        glow = false,
                        abilityUpgrades = mount.abilities.upgrades,
                    ),
                durationMillis = 10_000L,
            )
        } returns MountSpawnResult.SUCCESS

        fixture.command.onCommand(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "summon", "bee", "3", "baby"),
        ) shouldBe true

        verify(exactly = 1) {
            fixture.sessions.spawn(
                player = fixture.player,
                definition = mount,
                settings =
                    MountRuntimeSettings(
                        speed = 0.9,
                        walkingStepHeight = 1.1,
                        handlingMultiplier = 1.28,
                        sprintMultiplier = 1.12,
                        scaleMultiplier = 1.0,
                        skin = mount.skin("baby"),
                        glow = false,
                        abilityUpgrades = mount.abilities.upgrades,
                    ),
                durationMillis = 10_000L,
            )
        }
    }

    "admin trial and reboarding use only the vehicle steering preference, without unlocking or retuning it" {
        val bike = checkNotNull(bundledMountCatalog()["ducati"])
        val fixture = commandFixture(MountCatalog(listOf(bike)), admin = true)
        val profile = MountProfile(0, true, false, selectedSpeedPercentage = 50, steerByLook = true)
        every { fixture.ownership.profile(match { it.uniqueId == fixture.playerId }, bike) } returns profile
        val level = bike.level(2)
        val trial = MountRuntimeSettings(
            level.speed, 2.0, level.handlingMultiplier, level.sprintMultiplier, level.scaleMultiplier,
            null, false, emptyList(), steerByLook = true,
        )
        every { fixture.sessions.spawn(fixture.player, bike, trial, 43_200_000L) } returns MountSpawnResult.SUCCESS
        val args = arrayOf("admin", "summon", bike.id, "2")
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", args)
        verify(exactly = 1) { fixture.sessions.spawn(fixture.player, bike, trial, 43_200_000L) }
        verify(exactly = 0) { fixture.ownership.grantLevel(any(), any(), any()) }

        every { fixture.ownership.profile(any(), bike) } returns
            profile.copy(level = 3, steerByLook = false, selectedStepHeightHundredths = 400)
        trial.withVehicleSteering(fixture.player, bike, fixture.ownership) shouldBe trial.copy(steerByLook = false)
        every { fixture.player.hasPermission("arc.mounts.use") } returns false
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", args)
        verify(exactly = 1) { fixture.sessions.spawn(any(), any(), any(), any()) }
    }

    "non-admin cannot use administrative subcommands or see them in completion" {
        val fixture = commandFixture(catalog, admin = false)

        fixture.command.onCommand(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "summon", "bee"),
        ) shouldBe true

        verify(exactly = 0) { fixture.sessions.spawn(any(), any(), any(), any()) }
        fixture.command.onCommand(fixture.player, fixture.bukkitCommand, "mount", arrayOf("admin", "grant-all", "Rider"))
        verify(exactly = 0) { fixture.ownership.grantAll(any(), any()) }
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf(""))
            .shouldContainExactly("exit", "help", "menu", "owned", "pack", "shop", "trade", "upgrades", "view")
    }

    "admin can grant and revoke levels, skins, glow and abilities" {
        val fixture = commandFixture(catalog, admin = true)

        listOf(
            arrayOf("admin", "grant", "level", "Rider", "bee", "3"),
            arrayOf("admin", "grant", "skin", "Rider", "bee", "baby"),
            arrayOf("admin", "grant", "glow", "Rider", "bee"),
            arrayOf("admin", "grant", "ability", "Rider", "bee", "night-vision"),
            arrayOf("admin", "revoke", "level", "Rider", "bee", "3"),
            arrayOf("admin", "revoke", "skin", "Rider", "bee", "baby"),
            arrayOf("admin", "revoke", "glow", "Rider", "bee"),
            arrayOf("admin", "revoke", "ability", "Rider", "bee", "night-vision"),
        ).forEach { args ->
            fixture.command.onCommand(fixture.console, fixture.bukkitCommand, "mount", args) shouldBe true
        }
        fixture.scheduler.executeImmediate()

        verify(exactly = 1) { fixture.ownership.grantLevel(fixture.playerId, mount, 3) }
        verify(exactly = 1) { fixture.ownership.grantSkin(fixture.playerId, mount, mount.skin("baby")!!) }
        verify(exactly = 1) { fixture.ownership.grantGlow(fixture.playerId, mount) }
        verify(exactly = 1) { fixture.ownership.revokeLevel(fixture.playerId, mount, 3) }
        verify(exactly = 1) { fixture.ownership.revokeSkin(fixture.playerId, mount, mount.skin("baby")!!) }
        verify(exactly = 1) { fixture.ownership.revokeGlow(fixture.playerId, mount) }
        verify(exactly = 1) { fixture.ownership.grantAbility(fixture.playerId, mount, mount.ability("night-vision")!!) }
        verify(exactly = 1) { fixture.ownership.revokeAbility(fixture.playerId, mount, mount.ability("night-vision")!!) }
        verify(exactly = 8) { fixture.console.sendMessage(any<Component>()) }
    }

    "admin completion follows the unified command tree" {
        val specialMount =
            mount.copy(
                sizeOptions =
                    listOf(
                        MountSizeOptionDefinition("standard", "Обычный", 1.0),
                        MountSizeOptionDefinition("colossal", "Колоссальный", 10.0, grantOnly = true),
                    ),
            )
        val fixture = commandFixture(MountCatalog(listOf(specialMount)), admin = true)

        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf(""))
            .shouldContainExactly("admin", "exit", "help", "menu", "owned", "pack", "shop", "trade", "upgrades", "view")
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf("admin", ""))
            .shouldContainExactly("grant", "grant-all", "help", "revoke", "revoke-all", "summon")
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf("admin", "grant", ""))
            .shouldContainExactly("ability", "glow", "level", "size", "skin")
        fixture.command.onTabComplete(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant", "skin", "Rider", "bee", ""),
        ).shouldContainExactly("baby")
        fixture.command.onTabComplete(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant", "ability", "Rider", "bee", ""),
        ).shouldContainExactly("night-vision")
        fixture.command.onTabComplete(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant", "size", "Rider", "bee", ""),
        ).shouldContainExactly("colossal")
    }

    "admin can grant and revoke command-only sizes" {
        val special = MountSizeOptionDefinition("colossal", "Колоссальный", 10.0, grantOnly = true)
        val specialMount =
            mount.copy(
                sizeOptions = listOf(MountSizeOptionDefinition("standard", "Обычный", 1.0), special),
            )
        val fixture = commandFixture(MountCatalog(listOf(specialMount)), admin = true)

        fixture.command.onCommand(
            fixture.console,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant", "size", "Rider", "bee", "colossal"),
        ) shouldBe true
        fixture.command.onCommand(
            fixture.console,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "revoke", "size", "Rider", "bee", "colossal"),
        ) shouldBe true
        fixture.scheduler.executeImmediate()

        verify(exactly = 1) { fixture.ownership.grantSize(fixture.playerId, specialMount, special) }
        verify(exactly = 1) { fixture.ownership.revokeSize(fixture.playerId, specialMount, special) }
    }

    "completion rejects unknown branches extra arguments and missing use permission" {
        val fixture = commandFixture(catalog, admin = true)
        listOf(
            arrayOf("admin", "grant", "unknown", ""),
            arrayOf("admin", "grant", "level", "Rider", "missing", ""),
            arrayOf("admin", "summon", "missing", ""),
            arrayOf("admin", "summon", "missing", "1", ""),
            arrayOf("admin", "grant", "glow", "Rider", "bee", ""),
            arrayOf("admin", "grant-all", "Rider", ""),
            arrayOf("shop", ""),
            arrayOf("unknown", ""),
        ).forEach { fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", it) shouldBe emptyList() }
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf("ADMIN", "grant", "LeVeL", "ri")) shouldBe listOf("Rider")
        fixture.command.onTabComplete(fixture.console, fixture.bukkitCommand, "mount", arrayOf("admin", "su")) shouldBe emptyList()
        every { fixture.player.hasPermission("arc.mounts.use") } returns false
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf("")) shouldBe emptyList()
        fixture.command.onTabComplete(fixture.player, fixture.bukkitCommand, "mount", arrayOf("admin", "grant-all", "")) shouldBe emptyList()
    }

    "admin grant-all persists the complete catalog before reporting success" {
        val secondMount = testMount().copy(id = "bat", displayName = "Летучая мышь")
        val mounts = MountCatalog(listOf(mount, secondMount))
        val fixture = commandFixture(mounts, admin = true)
        val saved = CompletableFuture<Void>()
        every { fixture.ownership.grantAll(fixture.playerId, mounts.all) } returns saved

        fixture.command.onCommand(
            fixture.console,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant-all", "Rider"),
        ) shouldBe true
        fixture.scheduler.executeImmediate()
        verify(exactly = 0) { fixture.console.sendMessage(any<Component>()) }
        saved.complete(null)
        fixture.scheduler.executeImmediate()

        verify(exactly = 1) { fixture.ownership.grantAll(fixture.playerId, mounts.all) }
        verify(exactly = 0) { fixture.ownership.grantLevel(any(), any(), any()) }
        verify(exactly = 1) {
            fixture.console.sendMessage(match<Component> {
                PlainTextComponentSerializer.plainText().serialize(it).contains("Все маунты и улучшения выданы")
            })
        }
    }

    "admin grant-all reports a failed asynchronous save without confirming unlocks" {
        val fixture = commandFixture(catalog, admin = true)
        val saved = CompletableFuture<Void>()
        every { fixture.ownership.grantAll(fixture.playerId, catalog.all) } returns saved

        fixture.command.onCommand(fixture.console, fixture.bukkitCommand, "mount", arrayOf("admin", "grant-all", "Rider"))
        fixture.scheduler.executeImmediate()
        verify(exactly = 0) { fixture.console.sendMessage(any<Component>()) }
        saved.completeExceptionally(IllegalStateException("save failed"))
        fixture.scheduler.executeImmediate()

        verify(exactly = 1) {
            fixture.console.sendMessage(match<Component> {
                PlainTextComponentSerializer.plainText().serialize(it).contains("Не удалось выдать")
            })
        }
    }

    "admin revoke-all without a target revokes the executing player's mounts" {
        val fixture = commandFixture(catalog, admin = true)
        every { fixture.ownership.revokeAll(fixture.playerId, catalog.all) } returns CompletableFuture.completedFuture(4)

        fixture.command.onCommand(
            fixture.player,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "revoke-all"),
        ) shouldBe true
        fixture.scheduler.executeImmediate()

        verify(exactly = 1) { fixture.ownership.revokeAll(fixture.playerId, catalog.all) }
        verify(exactly = 1) { fixture.sessions.remove(fixture.playerId, MountRemovalReason.INVALID) }
    }

    "admin mutations reject trailing arguments instead of applying a partial parse" {
        val fixture = commandFixture(catalog, admin = true)

        fixture.command.onCommand(
            fixture.console,
            fixture.bukkitCommand,
            "mount",
            arrayOf("admin", "grant", "level", "Rider", "bee", "3", "unexpected"),
        ) shouldBe true

        verify(exactly = 0) { fixture.ownership.grantLevel(any(), any(), any()) }
    }

    "plugin descriptor exposes only the unified mount command" {
        val descriptor = checkNotNull(MountCommandTest::class.java.getResource("/plugin.yml")).readText()

        Regex("(?m)^  mount:").containsMatchIn(descriptor) shouldBe true
        Regex("(?m)^  mounts:").containsMatchIn(descriptor) shouldBe false
        Regex("(?m)^  ride-mob:").containsMatchIn(descriptor) shouldBe false
        Regex("(?m)^  unlock-mount:").containsMatchIn(descriptor) shouldBe false
        descriptor.contains("arc.mounts.ride") shouldBe false
    }
})

private data class MountCommandFixture(
    val command: MountCommand,
    val player: Player,
    val console: CommandSender,
    val bukkitCommand: Command,
    val sessions: MountSessionController,
    val ownership: MountOwnership,
    val openMenu: (Player) -> Unit,
    val openShop: (Player) -> Unit,
    val openUpgrades: (Player) -> Unit,
    val openTrade: (Player) -> Unit,
    val scheduler: TestTaskScheduler,
    val playerId: UUID,
    val debugSnapshot: () -> String,
)

private fun commandFixture(catalog: MountCatalog, admin: Boolean = false): MountCommandFixture {
    val playerId = UUID.randomUUID()
    val server = mockk<Server>(relaxed = true)
    val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns playerId
        every { isOnline } returns true
        every { name } returns "Rider"
        every { hasPermission("arc.mounts.admin") } returns admin
        every { hasPermission("arc.mounts.use") } returns true
        every { this@mockk.server } returns server
    }
    val console = mockk<ConsoleCommandSender>(relaxed = true) {
        every { hasPermission("arc.mounts.admin") } returns true
        every { hasPermission("arc.mounts.use") } returns true
        every { this@mockk.server } returns server
    }
    every { server.getPlayerExact("Rider") } returns player
    every { server.onlinePlayers } returns mutableListOf(player)
    val ownership = mockk<MountOwnership> {
        every { resolveUniqueId(any()) } returns CompletableFuture.completedFuture(playerId)
        every { grantLevel(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { grantAll(any(), any()) } returns CompletableFuture.completedFuture(null)
        every { grantSkin(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { grantGlow(any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeLevel(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeSkin(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeGlow(any(), any()) } returns CompletableFuture.completedFuture(null)
        every { grantAbility(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeAbility(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { grantSize(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeSize(any(), any(), any()) } returns CompletableFuture.completedFuture(null)
        every { revokeAll(any(), any()) } returns CompletableFuture.completedFuture(0)
    }
    val config = mockk<MountModuleConfig> {
        every { adminSessionDuration } returns java.time.Duration.ofSeconds(10)
        every { sessionDuration } returns java.time.Duration.ofHours(12)
        every { tuning } returns MountTuningDefinition(listOf(50, 65, 80, 90, 100), listOf(110, 150, 200, 300, 400), listOf(110, 200, 400))
        every { message(any(), any()) } answers { secondArg() }
    }
    val sessions = mockk<MountSessionController>(relaxed = true)
    val openMenu = mockk<(Player) -> Unit>(relaxed = true)
    val openShop = mockk<(Player) -> Unit>(relaxed = true)
    val openUpgrades = mockk<(Player) -> Unit>(relaxed = true)
    val openTrade = mockk<(Player) -> Unit>(relaxed = true)
    val scheduler = TestTaskScheduler()
    val debugSnapshot = mockk<() -> String>()
    every { debugSnapshot() } returns "ARCMOUNTS_DEBUG version=test ready=true rides=3"
    val command =
        MountCommand(
            config = { config },
            catalog = { catalog },
            ownership = ownership,
            sessions = sessions,
            scheduler = scheduler,
            openMenu = openMenu,
            debugSnapshot = debugSnapshot,
            openShop = openShop,
            openUpgrades = openUpgrades,
            openTrade = openTrade,
        )
    return MountCommandFixture(command, player, console, mockk(relaxed = true), sessions, ownership, openMenu, openShop, openUpgrades, openTrade, scheduler, playerId, debugSnapshot)
}
