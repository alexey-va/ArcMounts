package ru.arc.mounts

import ru.arc.paper.playerstate.PaperPlayerStateCodec
import ru.arc.persistence.AtomicFileStore
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID
import java.util.zip.CRC32C

internal data class MountTrunkKey(val owner: UUID, val type: MountVehicle)

/**
 * One server-local checkout. Worker only, including construction. The exclusive marker is
 * durable before Paper sees any items. If the JVM dies with the window open, the latest
 * checkpoint stays quarantined until reconciled with playerdata, never handed out twice.
 */
internal class MountTrunkStore(private val root: Path, private val key: MountTrunkKey) {
    private val directory = Path.of("data/mount-trunks", key.owner.toString())
    private val nonce = UUID.randomUUID().toString()
    private val marker = AtomicFileStore(
        root, directory.resolve("${key.type.id}.open"), 36,
        encode = { value: String -> value.toByteArray(Charsets.US_ASCII) },
        decode = { it.toString(Charsets.US_ASCII) },
    )
    private val data = file(directory.resolve("${key.type.id}.bin"))
    private val pending = AtomicFileStore(
        root, directory.resolve("${key.type.id}.pending"), 36,
        encode = { value: UUID -> value.toString().toByteArray(Charsets.US_ASCII) },
        decode = { UUID.fromString(it.toString(Charsets.US_ASCII)) },
    )
    private var current: ByteArray? = null
    private var released = false

    fun checkout(receipt: UUID? = null): MountTrunkStore {
        // loadOrNull validates the parent chain. CREATE_NEW also excludes a racing checkout.
        check(marker.loadOrNull() == null) { "Trunk already checked out" }
        Files.createDirectories(marker.path.parent)
        Files.createFile(marker.path)
        try {
            check(marker.write(nonce) == nonce)
            // Closing a chest is not a player save. An older player snapshot must not
            // combine its pre-deposit inventory with a newer version of this trunk.
            val expected = pending.loadOrNull()
            check(if (expected != null) expected == receipt else Files.notExists(pending.path, LinkOption.NOFOLLOW_LINKS)) {
                "Unconfirmed player inventory for trunk"
            }
            current = read()
            return this
        } catch (failure: Exception) {
            try { marker.deleteIfExists() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    /** Read this detached native frame only before admitting edits on Paper. */
    fun initialContents(): ByteArray? = current

    fun checkpoint(items: ByteArray) {
        check(!released && marker.loadOrNull() == nonce) { "Lost trunk checkout" }
        val disk = read()
        if (!disk.contentEquals(items)) {
            check(current.contentEquals(disk)) { "Trunk changed outside this checkout" }
            check(data.write(items).contentEquals(items)) { "Trunk readback mismatch" }
        }
        current = items
    }

    /** Null releases an abandoned open without rewriting its source, even on a native decode error. */
    fun finish(items: ByteArray?, receipt: UUID? = null) {
        if (released) return
        try {
            if (items == null) check(marker.loadOrNull() == nonce) else checkpoint(items)
            if (receipt != null) check(pending.write(receipt) == receipt)
            check(marker.deleteIfExists()) { "Missing trunk checkout" }
            released = true
        } catch (failure: Exception) {
            if (items != null) {
                // Preserve both a damaged source and the actual final view for manual reconciliation.
                try {
                    file(Path.of("data/mount-trunk-recovery", "${key.owner}-${key.type.id}-$nonce.bin")).write(items)
                } catch (backup: Exception) {
                    failure.addSuppressed(backup)
                }
            }
            throw failure
        }
    }

    /** Same single storage worker as checkout/finish. A delayed ACK must never clear a newer receipt. */
    fun confirm(receipt: UUID): Boolean =
        marker.loadOrNull() == null && pending.loadOrNull() == receipt && pending.deleteIfExists()

    private fun read(): ByteArray? = data.loadOrNull() ?: run {
        check(Files.notExists(data.path, LinkOption.NOFOLLOW_LINKS)) { "Trunk location is unreadable" }
        null
    }

    private fun file(path: Path) = AtomicFileStore(
        root, path,
        // One Paper item per physical slot, plus Paper's frame and the checksum.
        9L + key.type.trunkSize * (4L + PaperPlayerStateCodec.DEFAULT_MAX_ITEM_BLOB_BYTES),
        encode = { bytes: ByteArray -> ByteBuffer.allocate(4 + bytes.size).putInt(checksum(bytes)).put(bytes).array() },
        decode = { bytes ->
            require(bytes.size >= Int.SIZE_BYTES)
            val input = ByteBuffer.wrap(bytes)
            val expected = input.int
            ByteArray(input.remaining()).also {
                input.get(it)
                require(checksum(it) == expected) { "Trunk checksum mismatch" }
            }
        },
        validate = { validateTrunkFrame(it, key.type.trunkSize) },
    )

    private fun checksum(items: ByteArray): Int = CRC32C().apply {
        update("${key.owner}/${key.type.id}/1".toByteArray(Charsets.US_ASCII))
        update(items)
    }.value.toInt()
}

/** Paper allocates from each embedded length before reading the NBT. Validate the entire frame first. */
internal fun validateTrunkFrame(bytes: ByteArray, size: Int, occupied: ((Int) -> Boolean)? = null) {
    val frame = ByteBuffer.wrap(bytes)
    require(frame.remaining() >= 5 && frame.get().toInt() == 1 && frame.int == size)
    repeat(size) { slot ->
        require(frame.remaining() >= Int.SIZE_BYTES)
        val length = frame.int
        require(length in 0..frame.remaining())
        if (occupied != null) require((length != 0) == occupied(slot)) { "Paper could not restore a trunk item" }
        frame.position(frame.position() + length)
    }
    require(!frame.hasRemaining())
}
