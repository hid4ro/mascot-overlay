package mascot.overlay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

/** A single download queue shared by the service and settings for the life of the process. */
internal class MotionPackDownloader private constructor(context: Context) {
    val pack = MotionPack.load(context)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var registered = false
    private var running = false
    private var retryMs = INITIAL_RETRY_MS
    private var retryPending = false
    private val retry = Runnable {
        retryPending = false
        startIfEligible()
    }

    @Volatile private var allowMetered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            startIfEligible()
        }

        override fun onLost(network: Network) {
            startIfEligible()
        }
    }

    // Called on the main thread by the activity and service.
    fun start(ignoreMetered: Boolean = false) {
        if (pack.downloadManifest()?.files.isNullOrEmpty()) return
        if (ignoreMetered) {
            allowMetered = true
            handler.removeCallbacks(retry)
            retryPending = false
            retryMs = INITIAL_RETRY_MS
        }
        if (!registered) {
            try {
                val manager = connectivity ?: return
                manager.registerDefaultNetworkCallback(callback, handler)
                registered = true
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not register network callback: ${e.javaClass.simpleName}")
            }
        }
        startIfEligible()
    }

    private fun eligibleNetwork(): Network? {
        val manager = connectivity ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return null
        if (!allowMetered && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            return null
        }
        return network
    }

    private fun startIfEligible() {
        if (running || retryPending) return
        val network = eligibleNetwork() ?: return
        val manifest = pack.downloadManifest() ?: return
        // Cheap gate only: hashing unverified files happens on the executor
        // below (isAvailable), never on the main thread for the whole pack.
        if (manifest.files.all { pack.isVerified(it.name) }) {
            allowMetered = false
            return
        }
        running = true
        executor.execute {
            var failed = false
            try {
                for (entry in manifest.files) {
                    checkNetwork(network)
                    if (pack.isAvailable(entry.name)) continue
                    download(network, manifest, entry)
                    Log.i(TAG, "Installed ${entry.name}")
                }
            } catch (_: Paused) {
                Log.d(TAG, "Paused for network change")
            } catch (e: Exception) {
                failed = eligibleNetwork() == network
                Log.w(TAG, "Motion download interrupted: ${e.javaClass.simpleName}")
            } finally {
                handler.post {
                    running = false
                    if (failed) {
                        retryPending = true
                        handler.postDelayed(retry, retryMs)
                        retryMs = (retryMs * 2).coerceAtMost(MAX_RETRY_MS)
                    } else {
                        retryMs = INITIAL_RETRY_MS
                        startIfEligible()
                    }
                }
            }
        }
    }

    private class Paused : IOException()

    private fun checkNetwork(network: Network) {
        if (eligibleNetwork() != network) throw Paused()
    }

    private fun download(network: Network, manifest: MotionPack.Manifest, entry: MotionPack.Entry) {
        val destination = checkNotNull(pack.fileFor(entry.name))
        val directory = checkNotNull(destination.parentFile)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create motions directory")
        // Entries reach this path when the installed file is missing, the wrong
        // size, or the same size with different bytes (sha256 mismatch).
        Files.deleteIfExists(destination.toPath())
        val part = partFor(destination)
        val length = preparePartial(part, entry.size)
        if (length < entry.size) {
            val first = entry.offset + length
            val last = entry.offset + entry.size - 1
            val connection = openRange(network, manifest.url, first, last)
            try {
                val expectedRange = "bytes $first-$last/${manifest.zipSize}"
                val contentRange = connection.getHeaderField("Content-Range")
                val encoding = connection.getHeaderField("Content-Encoding")
                if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL ||
                    contentRange != expectedRange || (encoding != null && !encoding.equals("identity", true))
                ) {
                    throw IOException("Invalid range response")
                }
                appendRange(network, connection, part, entry.size - length)
            } finally {
                connection.disconnect()
            }
        }
        if (!verifyMotion(part, entry)) {
            Files.deleteIfExists(part.toPath())
            throw IOException("Motion failed verification")
        }
        Files.move(part.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        pack.markVerified(entry.name)
    }

    private fun openRange(network: Network, initialUrl: URL, first: Long, last: Long): HttpURLConnection {
        var url = initialUrl
        repeat(6) {
            checkNetwork(network)
            val connection = network.openConnection(url) as HttpURLConnection
            var keep = false
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("Range", "bytes=$first-$last")
                when (connection.responseCode) {
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException("Missing redirect")
                        url = URL(url, location)
                        if (url.protocol != "https") throw IOException("Invalid redirect scheme")
                    }
                    else -> {
                        keep = true
                        return connection
                    }
                }
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    private fun appendRange(network: Network, connection: HttpURLConnection, part: File, bytes: Long) {
        connection.inputStream.use { input ->
            FileOutputStream(part, true).use { output ->
                copyMotionRange(input, output, bytes) { checkNetwork(network) }
            }
        }
    }

    companion object {
        private const val TAG = "MotionPack"
        private const val INITIAL_RETRY_MS = 5_000L
        private const val MAX_RETRY_MS = 300_000L
        private var instance: MotionPackDownloader? = null

        @Synchronized fun get(context: Context): MotionPackDownloader =
            instance ?: MotionPackDownloader(context.applicationContext).also { instance = it }
    }
}
