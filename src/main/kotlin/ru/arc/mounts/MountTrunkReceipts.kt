package ru.arc.mounts

import com.google.gson.JsonParser
import net.william278.husksync.HuskSync
import net.william278.husksync.api.BukkitHuskSyncAPI
import net.william278.husksync.data.Data
import net.william278.husksync.data.DataSnapshot
import net.william278.husksync.data.Identifier
import net.william278.husksync.data.Serializer
import net.william278.husksync.data.UserDataHolder
import net.william278.husksync.event.BukkitDataSaveEvent
import net.william278.husksync.event.BukkitPreSyncEvent
import net.william278.husksync.user.User
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.LifecycleTaskScope
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Paper thread. A random revision travels in the same profile as the player's inventory, never the cargo. */
internal interface MountTrunkReceipts : AutoCloseable {
    fun read(player: Player, type: MountVehicle): UUID?
    fun stamp(player: Player, type: MountVehicle, revision: UUID)
    override fun close() {}
}

/** Only for standalone servers with native playerdata. Network profiles never use a local PDC fallback. */
internal class MountTrunkLocalReceipts(plugin: Plugin) : MountTrunkReceipts {
    private val keys = MountVehicle.entries.associateWith { NamespacedKey(plugin, "local_trunk_${it.id}") }
    override fun read(player: Player, type: MountVehicle): UUID? =
        player.persistentDataContainer.get(keys.getValue(type), PersistentDataType.STRING)?.let(UUID::fromString)
    override fun stamp(player: Player, type: MountVehicle, revision: UUID) {
        player.persistentDataContainer.set(keys.getValue(type), PersistentDataType.STRING, revision.toString())
    }
}

/** All backends register the same type. Updating one local trunk preserves every other node's revisions. */
internal class MountTrunkStamps(private val values: Map<String, UUID>) : Data {
    fun get(server: String, type: MountVehicle) = values["$server/${type.id}"]
    fun with(server: String, type: MountVehicle, revision: UUID) =
        MountTrunkStamps(values + ("$server/${type.id}" to revision))

    override fun apply(holder: UserDataHolder, plugin: HuskSync) {
        holder.customDataStore[ID] = this
    }

    override fun toString() = PREFIX + values.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }

    // HuskSync keeps the serializer and live Data objects through a plugin hotload. Keep no owner
    // references and accept the same wire format from the retired classloader, without casting it.
    companion object : Serializer<Data> {
        val ID: Identifier = Identifier.from("arc", "mount_trunks")
        private const val PREFIX = "arc-trunks-v1:"
        override fun serialize(value: Data): String = value.toString().also { require(it.startsWith(PREFIX)) }
        override fun deserialize(value: String): MountTrunkStamps {
            require(value.startsWith(PREFIX))
            val values = mutableMapOf<String, UUID>()
            for (entry in value.removePrefix(PREFIX).split(',')) {
                val key = entry.substringBefore('=')
                require(key.matches(Regex("[a-zA-Z0-9._-]+/[a-z0-9_-]+")))
                check(values.put(key, UUID.fromString(entry.substringAfter('='))) == null)
            }
            return MountTrunkStamps(values)
        }

        fun from(data: Data?): MountTrunkStamps = when (data) {
            null -> MountTrunkStamps(emptyMap())
            is MountTrunkStamps -> data
            else -> deserialize(serialize(data))
        }
    }
}

/** Isolated from class loading on servers without HuskSync. */
internal class MountTrunkHuskReceipts(
    private val plugin: Plugin,
    private val root: Path,
    private val io: BoundedAsyncExecutor,
    private val tasks: LifecycleTaskScope,
) : MountTrunkReceipts, Listener {
    private val api: BukkitHuskSyncAPI = BukkitHuskSyncAPI.getInstance()
    private val node: String = api.plugin.serverName
    private val touched = ConcurrentHashMap.newKeySet<UUID>()

    init {
        require(node.matches(Regex("[a-zA-Z0-9._-]+")))
        api.registerDataSerializer(MountTrunkStamps.ID, MountTrunkStamps)
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    override fun read(player: Player, type: MountVehicle): UUID? {
        val user = api.getUser(player)
        check(!user.isLocked) { "Player profile is synchronizing" }
        return MountTrunkStamps.from(user.customDataStore[MountTrunkStamps.ID]).get(node, type)
    }

    override fun stamp(player: Player, type: MountVehicle, revision: UUID) {
        val user = api.getUser(player)
        check(!user.isLocked) { "Player profile is synchronizing" }
        val store = user.customDataStore
        store[MountTrunkStamps.ID] = MountTrunkStamps.from(store[MountTrunkStamps.ID]).with(node, type, revision)
        touched += player.uniqueId
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun beforeSync(event: BukkitPreSyncEvent) {
        // HuskSync stores custom data by UUID and only overwrites keys present in the incoming snapshot.
        event.user.customDataStore.remove(MountTrunkStamps.ID)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSaving(event: BukkitDataSaveEvent) {
        if (event.saveCause != DataSnapshot.SaveCause.DISCONNECT || !touched.remove(event.user.uuid)) return
        val owner = User(event.user.uuid, event.user.name)
        val captured = event.data
        val provider = api.plugin
        // This is a pre-save event. Only an exact database readback can retire a receipt before
        // the player visits a backend without this serializer. Missing/late saves keep the fence.
        tasks.runLater(5L) {
            io.submit {
                val saved = provider.database.getSnapshot(owner, captured.id).orElse(null) ?: return@submit
                if (saved.id != captured.id) return@submit
                fun payload(snapshot: DataSnapshot.Packed) =
                    JsonParser.parseString(snapshot.asJson(provider)).asJsonObject.getAsJsonObject("data")
                val actual = payload(saved)
                if (actual != payload(captured) || !actual.has(Identifier.INVENTORY.toString())) return@submit
                val raw = actual.get(MountTrunkStamps.ID.toString())?.asString ?: return@submit
                val stamps = MountTrunkStamps.deserialize(raw)
                for (type in MountVehicle.entries) {
                    val revision = stamps.get(node, type) ?: continue
                    MountTrunkStore(root, MountTrunkKey(owner.uuid, type)).confirm(revision)
                }
            }.whenComplete { _, failure ->
                if (failure != null) plugin.logger.warning("Trunk disconnect confirmation failed for ${owner.uuid}")
            }
        }
    }

    override fun close() {
        HandlerList.unregisterAll(this)
        touched.clear()
    }
}
