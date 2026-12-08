package net.msrandom.stubs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import com.dynatrace.hash4j.file.FileHashing
import com.dynatrace.hash4j.hashing.Hashing
import org.apache.commons.compress.archivers.zip.ZipFile
import java.util.Locale

/** Stores complete transformation results. Each operation must version its inputs. */
internal class ClassResultCache(private val directory: Path) {
    private var hits = 0L
    private var total = 0L

    fun summary(): String = String.format(Locale.ROOT, "%d/%d (%.1f%%)", hits, total, if (total == 0L) 0.0 else 100.0 * hits / total)

    fun getOrCompute(context: ByteArray, input: ByteArray, compute: () -> ByteArray): ByteArray {
        val key = Hashing.xxh3_128().hashStream().putByteArray(context).putBytes(input).get().toString().removePrefix("0x")
        total++
        val bucket = directory.resolve(key.take(2))
        val file = bucket.resolve(key.drop(2))
        if (Files.isRegularFile(file)) {
            val result = Files.readAllBytes(file)
            hits++
            return result
        }

        val bytes = compute()
        Files.createDirectories(bucket)
        val temporary = Files.createTempFile(bucket, "entry-", ".tmp")
        try {
            Files.write(temporary, bytes)
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE)
            } catch (error: java.nio.file.FileSystemException) {
                // A concurrent worker may have published the same complete entry.
                if (!Files.isRegularFile(file)) throw error
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
        return bytes
    }
}

internal class RawJarHashes(path: Path) : AutoCloseable {
    private val zip = ZipFile.builder().setPath(path).get()

    fun fingerprint(name: String): ByteArray {
        val entry = requireNotNull(zip.getEntry(name)) { "Missing ZIP entry $name" }
        val digest = zip.getRawInputStream(entry).use { fullFileHasher.get().hashInputStreamTo128Bits(it, entry.compressedSize) }
        return Hashing.xxh3_128().hashStream().putInt(entry.method).putLong(entry.size).putLong(entry.crc)
            .putBytes(digest.toByteArray()).get().toByteArray()
    }

    override fun close() = zip.close()

    private companion object {
        val fullFileHasher = ThreadLocal.withInitial { FileHashing.imohash1_0_2(0, Long.MAX_VALUE) }
    }
}
