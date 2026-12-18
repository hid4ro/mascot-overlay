package jp.hiromu.myuchan.mascot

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

    private val entries = manifest?.files.orEmpty().associateBy { it.name }

    fun isPackName(name: String): Boolean = entries.containsKey(name)

    fun fileFor(name: String): File? = entries[name]?.let { File(directory, it.file) }

    fun isAvailable(name: String): Boolean {
        val entry = entries[name] ?: return false
        val file = File(directory, entry.file)
        return file.isFile && file.length() == entry.size
    }

    fun progress(): Progress {
        val missing = entries.values.filterNot { isAvailable(it.name) }
        return Progress(entries.size, entries.size - missing.size, missing.sumOf { entry ->
            entry.size - partialLength(partFor(File(directory, entry.file)), entry.size)
        })
    }

    fun downloadManifest(): Manifest? = manifest

    companion object {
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
