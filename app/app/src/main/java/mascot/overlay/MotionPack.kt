package mascot.overlay

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest

internal class MotionPack private constructor(
    private val directory: File,
    private val manifest: Manifest?
) {
    data class Entry(val name: String, val file: String, val size: Long, val sha256: String, val offset: Long)
    data class Manifest(val url: URL, val zipSize: Long, val zipSha256: String, val files: List<Entry>)
    data class Progress(val total: Int, val available: Int, val remainingBytes: Long)

    /** A file whose bytes were hash-verified against the manifest at [mtime]. */
    private data class Verified(val sha256: String, val size: Long, val mtime: Long)

    private val entries = manifest?.files.orEmpty().associateBy { it.name }
    private val lock = Any()

    // Verified records persist next to the motions so availability checks do not
    // re-hash the whole pack (dozens of files, hundreds of MB) on every call.
    // A record only counts while size and mtime still match the file on disk;
    // any replacement (including a same-size one) changes the mtime and forces
    // a fresh hash check against the manifest sha256.
    private var verified: MutableMap<String, Verified>? = null

    // Same-size files that already failed the hash check in this process,
    // keyed by name to the mtime that failed, so rotation checks do not
    // re-hash a known-stale file on every call.
    private val failedChecks = mutableMapOf<String, Long>()

    fun isPackName(name: String): Boolean = entries.containsKey(name)

    fun fileFor(name: String): File? = entries[name]?.let { File(directory, it.file) }

    /**
     * Strict availability: the installed file must match the manifest sha256,
     * not just its size, so a same-size replacement is detected and the
     * downloader re-fetches it. Hashing happens at most once per file version;
     * later calls hit the persisted verified record.
     */
    fun isAvailable(name: String): Boolean {
        val entry = entries[name] ?: return false
        val file = File(directory, entry.file)
        if (!file.isFile || file.length() != entry.size) return false
        synchronized(lock) {
            val mtime = file.lastModified()
            if (verifiedRecords()[name] == Verified(entry.sha256, entry.size, mtime)) return true
            if (failedChecks[name] == mtime) return false
            return if (verifyMotion(file, entry)) {
                failedChecks.remove(name)
                recordVerified(name, Verified(entry.sha256, entry.size, mtime))
                true
            } else {
                failedChecks[name] = mtime
                if (verifiedRecords().remove(name) != null) saveVerifiedRecords()
                false
            }
        }
    }

    /** Cheap check (size + verified record only, never hashes) for gates and progress. */
    fun isVerified(name: String): Boolean {
        val entry = entries[name] ?: return false
        val file = File(directory, entry.file)
        if (!file.isFile || file.length() != entry.size) return false
        synchronized(lock) {
            return verifiedRecords()[name] == Verified(entry.sha256, entry.size, file.lastModified())
        }
    }

    /** Records a file the downloader just installed after its own hash verification. */
    fun markVerified(name: String) {
        val entry = entries[name] ?: return
        val file = File(directory, entry.file)
        if (!file.isFile || file.length() != entry.size) return
        synchronized(lock) {
            failedChecks.remove(name)
            recordVerified(name, Verified(entry.sha256, entry.size, file.lastModified()))
        }
    }

    fun progress(): Progress {
        // Cheap on purpose: settings refresh must not hash the whole pack.
        // A same-size file that has not been hash-checked yet counts as
        // available here; once a check fails it drops out until re-downloaded.
        val missing = entries.values.filterNot { entry ->
            val file = File(directory, entry.file)
            file.isFile && file.length() == entry.size &&
                synchronized(lock) { failedChecks[entry.name] != file.lastModified() }
        }
        return Progress(entries.size, entries.size - missing.size, missing.sumOf { entry ->
            entry.size - partialLength(partFor(File(directory, entry.file)), entry.size)
        })
    }

    fun downloadManifest(): Manifest? = manifest

    private fun verifiedFile(): File = File(directory, VERIFIED_FILE)

    private fun verifiedRecords(): MutableMap<String, Verified> {
        verified?.let { return it }
        val records = mutableMapOf<String, Verified>()
        try {
            val root = JSONObject(verifiedFile().readText())
            for (name in root.keys()) {
                if (name !in entries) continue
                val item = root.getJSONObject(name)
                records[name] = Verified(
                    item.getString("sha256"), item.getLong("size"), item.getLong("mtime")
                )
            }
        } catch (_: Exception) {
            // Missing or corrupt record file: everything is simply unverified.
        }
        verified = records
        return records
    }

    private fun recordVerified(name: String, record: Verified) {
        val records = verifiedRecords()
        if (records[name] == record) return
        records[name] = record
        saveVerifiedRecords()
    }

    private fun saveVerifiedRecords() {
        try {
            if (!directory.isDirectory && !directory.mkdirs()) return
            val root = JSONObject()
            for ((name, record) in verifiedRecords()) {
                if (name !in entries) continue
                root.put(name, JSONObject()
                    .put("sha256", record.sha256)
                    .put("size", record.size)
                    .put("mtime", record.mtime))
            }
            val temp = File(directory, "$VERIFIED_FILE.tmp")
            temp.writeText(root.toString())
            if (!temp.renameTo(verifiedFile())) {
                temp.delete()
            }
        } catch (e: Exception) {
            // Losing the record only costs a re-hash next time.
            Log.w("MotionPack", "Could not save verified records: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val VERIFIED_FILE = ".verified.json"
        private val resourceName = Regex("[a-z][a-z0-9_]*")
        private val sha256 = Regex("[0-9a-f]{64}")

        fun load(context: Context): MotionPack {
            val manifest = try {
                context.assets.open("motion_pack.json").bufferedReader().use { parse(it.readText()) }
            } catch (_: IOException) {
                // Full-size manual builds omit the manifest.
                null
            } catch (e: Exception) {
                Log.e("MotionPack", "Invalid packaged motion pack manifest", e)
                null
            }
            return MotionPack(File(context.filesDir, "motions"), manifest)
        }

        fun fromJson(directory: File, json: String): MotionPack = MotionPack(directory, parse(json))

        private fun parse(json: String): Manifest {
            val root = JSONObject(json)
            val url = URL(root.getString("url"))
            val zipSize = root.getLong("zipSize")
            val zipSha = root.getString("zipSha256")
            require(url.protocol == "https" && zipSize > 0 && sha256.matches(zipSha))
            val files = root.getJSONArray("files")
            val names = mutableSetOf<String>()
            val entries = List(files.length()) { index ->
                val item = files.getJSONObject(index)
                val name = item.getString("name")
                val file = item.getString("file")
                val size = item.getLong("size")
                val hash = item.getString("sha256")
                val offset = item.getLong("offset")
                require(resourceName.matches(name) && file == "$name.webp" && names.add(name))
                require(sha256.matches(hash) && size in 1..zipSize && offset in 0..(zipSize - size))
                Entry(name, file, size, hash, offset)
            }
            return Manifest(url, zipSize, zipSha, entries)
        }
    }
}

internal fun <T> availableMotions(candidates: List<T>, fallback: T, available: (T) -> Boolean): List<T> =
    candidates.filter(available).ifEmpty { listOf(fallback) }

internal fun partFor(destination: File): File = File(destination.parentFile, destination.name + ".part")

internal fun partialLength(part: File, size: Long): Long =
    if (part.isFile) part.length().takeIf { it <= size } ?: 0L else 0L

internal fun preparePartial(part: File, size: Long): Long {
    val length = partialLength(part, size)
    if (length == 0L && part.exists() && !part.delete()) throw IOException("Cannot reset partial")
    return length
}

internal fun verifyMotion(file: File, entry: MotionPack.Entry): Boolean {
    if (!file.isFile || file.length() != entry.size) return false
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) } == entry.sha256
}

/** Writes a range while preserving resumable bytes when the transfer is interrupted. */
internal fun copyMotionRange(input: InputStream, output: OutputStream, bytes: Long, checkNetwork: () -> Unit) {
    var remaining = bytes
    val buffer = ByteArray(64 * 1024)
    while (remaining > 0) {
        checkNetwork()
        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        if (count < 0) throw IOException("Truncated range")
        // Keep the final block out of the partial until the response length is confirmed.
        if (count.toLong() == remaining && input.read() != -1) {
            throw IOException("Overlong range")
        }
        checkNetwork()
        output.write(buffer, 0, count)
        remaining -= count
    }
}
