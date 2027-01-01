package com.tablostream.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors


/** Persistent, bounded channel-logo cache. All network and disk decoding work runs off the UI thread. */
internal class GuideImageCache(context: Context) {
    private val appContext = context.applicationContext
    private val directory = File(appContext.filesDir, "guide-images")
    private val io = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "guide-image-cache").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val memory = object : LruCache<String, Bitmap>(MEMORY_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    init { if (!directory.exists()) directory.mkdirs() }

    fun bitmap(url: String): Bitmap? = if (url.isBlank()) null else memory.get(cacheKey(url))

    fun prefetch(urls: Collection<String>, onChanged: () -> Unit) {
        val candidates = urls.asSequence().filter(String::isNotBlank).distinct().toList()
        DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_PREFETCH",
            "urlCount=${candidates.size} blankOrMissing=${urls.size - candidates.size}")
        candidates.forEach { request(it, onChanged) }
    }

    fun request(url: String, onChanged: () -> Unit = {}) {
        if (url.isBlank()) return
        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
            DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_URL_REJECTED",
                "reason=unsupported_scheme host=${runCatching { URL(url).host }.getOrDefault("unknown")} scheme=${runCatching { URL(url).protocol }.getOrDefault("unknown")}")
            return
        }
        val key = cacheKey(url)
        if (memory.get(key) != null || !pending.add(key)) return
        io.execute {
            try {
                val file = File(directory, "$key.img")
                val cachedBitmap = if (file.isFile && file.length() in 1L..MAX_IMAGE_BYTES)
                    BitmapFactory.decodeFile(file.absolutePath) else null
                if (file.isFile && cachedBitmap == null) {
                    DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_DISK_CACHE_INVALID",
                        "host=${URL(url).host} bytes=${file.length()}")
                    file.delete()
                }
                if (cachedBitmap == null && !hasValidatedInternet()) {
                    DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_DOWNLOAD_SKIPPED",
                        "host=${URL(url).host} reason=no_validated_internet diskCacheChecked=true")
                    return@execute
                }
                if (cachedBitmap == null) {
                    DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_DOWNLOAD_START",
                        "host=${URL(url).host} scheme=${URL(url).protocol} cacheFilePresent=${file.isFile}")
                }
                val bitmap = cachedBitmap ?: fetchAndStore(url, file)
                if (bitmap != null) {
                    memory.put(key, bitmap)
                    pruneCache()
                    DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_AVAILABLE",
                        "source=${if (cachedBitmap != null) "disk_cache" else "download"} host=${URL(url).host} " +
                            "width=${bitmap.width} height=${bitmap.height}")
                    main.post { onChanged() }
                }
            } catch (e: Exception) {
                DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_UNAVAILABLE", "source=remote_or_disk", e)
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun hasValidatedInternet(): Boolean {
        return try {
            val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val active = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(active) ?: return false
            capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchAndStore(url: String, destination: File): Bitmap? {
        val data = download(url) ?: return null
        if (data.isEmpty() || data.size.toLong() > MAX_IMAGE_BYTES) {
            DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_INVALID_SIZE",
                "host=${URL(url).host} bytes=${data.size}")
            return null
        }
        val decoded = BitmapFactory.decodeByteArray(data, 0, data.size)
        if (decoded == null) {
            DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_DECODE_FAILED",
                "host=${URL(url).host} bytes=${data.size} signature=${data.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }}")
            return null
        }
        val temporary = File(directory, "${destination.name}.${Thread.currentThread().id}.tmp")
        try {
            temporary.writeBytes(data)
            if (!temporary.renameTo(destination)) temporary.delete()
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
        return decoded
    }

    private fun download(source: String): ByteArray? {
        var current = URL(source)
        for (redirect in 0..MAX_REDIRECTS) {
            if (current.protocol.lowercase() !in setOf("http", "https") || current.userInfo != null) return null
            val connection = current.openConnection() as? HttpURLConnection ?: return null
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "image/*")
            connection.setRequestProperty("User-Agent", "TabloStreamPlayer-Alpha")
            try {
                val status = connection.responseCode
                if (status in 300..399) {
                    if (redirect == MAX_REDIRECTS) return null
                    val location = connection.getHeaderField("Location") ?: return null
                    val next = URL(current, location)
                    if (next.protocol.lowercase() !in setOf("http", "https") || next.userInfo != null) return null
                    val fromHost = current.host.lowercase()
                    val toHost = next.host.lowercase()
                    DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_REDIRECT",
                        "fromHost=$fromHost toHost=$toHost")
                    current = next
                    continue
                }
                if (status != HttpURLConnection.HTTP_OK) {
                    DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_HTTP_FAILED",
                        "host=${current.host} status=$status")
                    return null
                }
                val contentType = connection.contentType.orEmpty().substringBefore(';').trim()
                if (connection.contentLengthLong > MAX_IMAGE_BYTES) {
                    DiagnosticLogger.warn("OFFLINE_CACHE", "CHANNEL_LOGO_CONTENT_REJECTED",
                        "host=${current.host} contentType=$contentType contentLength=${connection.contentLengthLong}")
                    return null
                }
                DiagnosticLogger.log("OFFLINE_CACHE", "CHANNEL_LOGO_RESPONSE",
                    "host=${current.host} scheme=${current.protocol} contentType=$contentType contentLength=${connection.contentLengthLong}")
                val output = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_IMAGE_BYTES) return null
                        output.write(buffer, 0, count)
                    }
                }
                return output.toByteArray()
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    @Synchronized
    private fun pruneCache() {
        val files = directory.listFiles { item -> item.isFile && item.name.endsWith(".img") } ?: return
        var total = files.sumOf(File::length)
        if (total <= MAX_DISK_CACHE_BYTES) return
        files.sortedBy(File::lastModified).forEach { file ->
            if (total > MAX_DISK_CACHE_BYTES) {
                val size = file.length()
                if (file.delete()) total -= size
            }
        }
    }

    private fun cacheKey(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val MEMORY_CACHE_KB = 12 * 1024
        private const val MAX_IMAGE_BYTES = 2L * 1024L * 1024L
        private const val MAX_DISK_CACHE_BYTES = 64L * 1024L * 1024L
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val READ_TIMEOUT_MS = 10000
        private const val MAX_REDIRECTS = 3
    }
}
