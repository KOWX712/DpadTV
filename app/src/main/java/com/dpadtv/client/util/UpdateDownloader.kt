package com.dpadtv.client.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException

/**
 * 把新版本 APK 下到应用私有目录。进度回调在调用线程上发出（调用方负责切回 UI 线程）。
 */
object UpdateDownloader {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_REDIRECTS = 10

    class Task {
        @Volatile
        private var cancelled = false

        fun cancel() {
            cancelled = true
        }

        internal fun checkCancelled() {
            if (cancelled) throw CancellationException()
        }
    }

    /** 返回实际写入的字节数；取消时抛 CancellationException，其它失败抛 IOException。 */
    fun download(url: String, dest: File, task: Task, onProgress: (Long, Long) -> Unit): Long {
        var current = url
        var downloaded = 0L
        var redirects = 0
        while (redirects++ <= MAX_REDIRECTS) {
            task.checkCancelled()
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false // 自建镜像可能 http -> https，Java 默认不跨协议跳转
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "DpadTV-Android")
            try {
                when (val code = conn.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val total = conn.contentLengthLong
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out ->
                            conn.inputStream.use { input ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (true) {
                                    task.checkCancelled()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    downloaded += n
                                    onProgress(downloaded, total)
                                }
                            }
                        }
                        return downloaded
                    }

                    HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER, 307, 308 -> {
                        val location = conn.getHeaderField("Location")
                            ?: throw IOException("重定向地址为空")
                        current = resolveLocation(current, location)
                            ?: throw IOException("不支持的重定向地址：$location")
                    }

                    else -> throw IOException("HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("重定向次数过多")
    }

    /** 解析 Location：允许相对地址，只允许 http/https，避免跳到 file: 之类的本地地址。 */
    fun resolveLocation(current: String, location: String): String? = try {
        val resolved = URL(URL(current), location)
        if (resolved.protocol.startsWith("http", true)) {
            resolved.toExternalForm()
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    /** APK 本质是 ZIP，先看魔数，避免把 404 的 HTML 当成安装包交给系统。 */
    fun looksLikeApk(file: File): Boolean {
        return !(!file.exists() || file.length() < 4) && try {
            FileInputStream(file).use { it.read() == 0x50 && it.read() == 0x4B }
        } catch (_: Exception) {
            false
        }
    }
}
