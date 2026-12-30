package ru.arc.mounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import net.william278.husksync.HuskSync
import net.william278.husksync.data.Data
import net.william278.husksync.data.UserDataHolder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class MountTrunkStoreTest {
    @TempDir
    lateinit var root: Path

    private val key = MountTrunkKey(UUID.randomUUID(), RoadVehicle.DUCATI)
    private val directory get() = root.resolve("data/mount-trunks/${key.owner}")
    private val data get() = directory.resolve("ducati.bin")
    private val marker get() = directory.resolve("ducati.open")

    @Test
    fun `a player rollback cannot reopen a closed deposit and a late ACK cannot unlock its replacement`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        MountTrunkStore(root, key).checkout().finish(frame(1), first)
        Files.exists(marker) shouldBe false
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout() }
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout(second) }
        val reopened = MountTrunkStore(root, key).checkout(first)
        reopened.initialContents().contentEquals(frame(1)) shouldBe true
        reopened.finish(frame(2), second)
        MountTrunkStore(root, key).confirm(first) shouldBe false
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout(first) }
        MountTrunkStore(root, key).confirm(second) shouldBe true
        // A server without the plugin drops custom data. Exact durable readback is sufficient.
        val afterTransfer = MountTrunkStore(root, key).checkout()
        afterTransfer.initialContents().contentEquals(frame(2)) shouldBe true
        afterTransfer.finish(null)
    }

    @Test
    fun `one HuskSync serializer preserves both nodes and accepts a previous plugin generation`() {
        val ducati = RoadVehicle.DUCATI
        val vesta = RoadVehicle.VESTA
        val receipts = List(3) { UUID.randomUUID() }
        val spawn = MountTrunkStamps.from(null).with("spawn", ducati, receipts[0]).with("spawn", vesta, receipts[1])
        val oldData = object : Data {
            override fun apply(holder: UserDataHolder, plugin: HuskSync) = Unit
            override fun toString() = spawn.toString()
        }
        val survival = MountTrunkStamps.from(oldData).with("survival", ducati, receipts[2])
        val restored = MountTrunkStamps.deserialize(MountTrunkStamps.serialize(survival))
        restored.get("spawn", ducati) shouldBe receipts[0]
        restored.get("spawn", vesta) shouldBe receipts[1]
        restored.get("survival", ducati) shouldBe receipts[2]
        restored.get("survival", vesta) shouldBe null
    }

    @Test
    fun `exclusive checkout never expires or crosses player vehicle or node`() {
        val first = MountTrunkStore(root, key).checkout()
        val initial = frame(1)
        first.checkpoint(initial)
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout() }
        listOf(
            MountTrunkStore(root, key.copy(owner = UUID.randomUUID())),
            MountTrunkStore(root, key.copy(type = RoadVehicle.VESTA)),
            MountTrunkStore(root.resolve("another-node"), key),
        ).forEach { store ->
            store.checkout().initialContents() shouldBe null
            store.finish(null)
        }
        val last = frame(2)
        first.finish(last)
        val next = MountTrunkStore(root, key).checkout()
        next.initialContents().contentEquals(last) shouldBe true
        first.finish(initial)
        shouldThrow<IllegalStateException> { first.checkpoint(initial) }
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout() }
        next.finish(null)
        Files.exists(marker) shouldBe false
    }

    @Test
    fun `invalid data cannot open as empty or be rewritten on failed checkout`() {
        val store = MountTrunkStore(root, key).checkout()
        store.finish(frame(1))
        val bad = Files.readAllBytes(data).apply { this[lastIndex] = 99 }
        Files.write(data, bad)
        shouldThrow<IllegalArgumentException> { MountTrunkStore(root, key).checkout() }
        Files.readAllBytes(data).contentEquals(bad) shouldBe true
        Files.exists(marker) shouldBe false
    }

    @Test
    fun `failed final save quarantines the old copy and retains the new contents for repair`() {
        val store = MountTrunkStore(root, key).checkout()
        store.checkpoint(frame(1))
        val checkpoint = Files.readAllBytes(data)
        val corrupted = checkpoint.copyOf().apply { this[0] = (this[0] + 1).toByte() }
        Files.write(data, corrupted)
        val last = frame(2)
        shouldThrow<IllegalArgumentException> { store.finish(last) }
        Files.readAllBytes(data).contentEquals(corrupted) shouldBe true
        Files.exists(marker) shouldBe true
        shouldThrow<IllegalStateException> { MountTrunkStore(root, key).checkout() }
        val backup = Files.list(root.resolve("data/mount-trunk-recovery")).use { it.toList().single() }
        Files.readAllBytes(backup).drop(4) shouldBe last.toList()
        Files.write(data, checkpoint)
        store.finish(last)
        val next = MountTrunkStore(root, key).checkout()
        next.initialContents().contentEquals(last) shouldBe true
        next.finish(null)
    }

    @Test
    fun `frame validation rejects invalid counts and lengths before Paper can allocate`() {
        val ok = frame(1)
        validateTrunkFrame(ok, 9)
        shouldThrow<IllegalArgumentException> { validateTrunkFrame(ok, 9) { false } }
        shouldThrow<IllegalArgumentException> { validateTrunkFrame(ok, 27) }
        shouldThrow<IllegalArgumentException> { validateTrunkFrame(ok + 1.toByte(), 9) }
        shouldThrow<IllegalArgumentException> { validateTrunkFrame(ok.copyOf(8), 9) }
        for (invalid in listOf(Int.MAX_VALUE, -1)) {
            val forged = ok.copyOf()
            ByteBuffer.wrap(forged).putInt(5, invalid)
            shouldThrow<IllegalArgumentException> { validateTrunkFrame(forged, 9) }
        }
    }

    // Only the frame is interpreted in storage. MockBukkit tests exercise the real native body.
    private fun frame(value: Int): ByteArray =
        ByteBuffer.allocate(5 + 9 * 4 + 1).put(1).putInt(9).putInt(1).put(value.toByte()).array()
}
