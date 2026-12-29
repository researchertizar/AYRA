package com.aira.mobile.brain

import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedMbps: Float,
    val progress: Float
)

/**
 * Resumable HTTP/HTTPS downloader with explicit redirect following (up to 8 hops),
 * Range resume support on `.part` files, free-storage checks, and throttled speed updates.
 */
object ModelDownloader {
    private const val MAX_REDIRECTS = 8
    private const val MIN_FREE_BUFFER_BYTES = 150L * 1024L * 1024L // 150 MB safety buffer

    fun freeStorageBytes(dir: File): Long = try {
        StatFs(dir.absolutePath).availableBytes
    } catch (_: Exception) {
        0L
    }

    fun partialFileFor(destFile: File): File = File(destFile.parentFile, "${destFile.name}.part")

    suspend fun download(
        url: String,
        destFile: File,
        expectedSizeMb: Int,
        bearerToken: String? = null,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val parent = destFile.parentFile ?: throw IllegalStateException("Invalid destination folder")
        parent.mkdirs()

        val partFile = partialFileFor(destFile)
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val neededBytes = (expectedSizeMb.toLong() * 1024L * 1024L - existingBytes).coerceAtLeast(0L)
        val freeBytes = freeStorageBytes(parent)
        if (freeBytes > 0L && freeBytes < neededBytes + MIN_FREE_BUFFER_BYTES) {
            val needMb = (neededBytes + MIN_FREE_BUFFER_BYTES) / (1024L * 1024L)
            val haveMb = freeBytes / (1024L * 1024L)
            throw IllegalStateException("Not enough storage: need ~$needMb MB free, have $haveMb MB.")
        }

        val (conn, statusCode) = openWithRedirects(
            startUrl = url,
            rangeStart = existingBytes,
            bearerToken = bearerToken
        )
        try {
            if (statusCode == 416 && existingBytes > 0L) {
                // Partial file is already complete
                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    throw IllegalStateException("Failed to finalize downloaded model file.")
                }
                onProgress(DownloadProgress(existingBytes, existingBytes, 0f, 1f))
                return
            }
            if (statusCode !in listOf(200, 206)) {
                throw IllegalStateException("Server returned HTTP $statusCode")
            }

            val resuming = (statusCode == 206 && existingBytes > 0L)
            val bodyLength = conn.contentLengthLong
            val totalBytes = when {
                resuming && bodyLength > 0L -> existingBytes + bodyLength
                bodyLength > 0L -> bodyLength
                else -> expectedSizeMb.toLong() * 1024L * 1024L
            }
            var downloaded = if (resuming) existingBytes else 0L
            val startedAt = System.currentTimeMillis()
            val startDownloaded = downloaded
            var lastEmit = 0L

            conn.inputStream.use { inp ->
                FileOutputStream(partFile, resuming).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!currentCoroutineContext().isActive) {
                            throw CancellationException("Download paused")
                        }
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n

                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 250L || downloaded == totalBytes) {
                            lastEmit = now
                            val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000f
                            val deltaMb = (downloaded - startDownloaded) / (1024f * 1024f)
                            val speed = (deltaMb / elapsedSec).coerceAtLeast(0f)
                            val pct = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
                            onProgress(DownloadProgress(downloaded, totalBytes, speed, pct))
                        }
                    }
                }
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                throw IllegalStateException("Couldn't move downloaded model into place.")
            }
            onProgress(DownloadProgress(downloaded, totalBytes.coerceAtLeast(downloaded), 0f, 1f))
        } finally {
            conn.disconnect()
        }
    }

    private fun openWithRedirects(
        startUrl: String,
        rangeStart: Long,
        bearerToken: String?
    ): Pair<HttpURLConnection, Int> {
        var currentUrl = startUrl
        repeat(MAX_REDIRECTS) {
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Insecure model download URL rejected (${parsed.protocol}).")
            }
            val sameHostAsStart = parsed.host.equals(URL(startUrl).host, ignoreCase = true)
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 35_000
                setRequestProperty("User-Agent", "AIRA-Mobile/4.3 (Android)")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
                // Only forward bearer token to the original host, never to third-party CDN redirect targets
                if (!bearerToken.isNullOrBlank() && sameHostAsStart) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("Redirect missing Location header (HTTP $code)")
                }
                val next = URL(parsed, loc)
                if (!next.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Insecure redirect rejected (${next.protocol}).")
                }
                currentUrl = next.toString()
            } else {
                return conn to code
            }
        }
        throw IllegalStateException("Too many redirects while downloading model.")
    }
}
