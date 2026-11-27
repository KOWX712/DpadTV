package com.dpadtv.client.util

import android.os.Handler
import android.os.Looper
import com.dpadtv.client.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查 Releases API 的最新版本（地址构建时注入，可用 local.properties 覆盖）。
 *
 * 只请求一次，拿 tag 名、更新说明、页面地址和 APK 下载地址；
 * 失败（断网、被墙、限流、仓库没发 Release）静默返回 null，不影响使用。
 */
object UpdateChecker {

    /** 完整 API 地址由构建时注入：local.properties 的 dpadtv.updateApiUrl 可覆盖。 */
    private const val API = BuildConfig.UPDATE_API_URL

    data class ReleaseInfo(
        val tag: String,
        val notes: String,
        val url: String,
        val apkUrl: String?,
    )

    fun check(onResult: (ReleaseInfo?) -> Unit) {
        Thread {
            val info = try {
                val conn = URL(API).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "DpadTV-Android")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    UpdateReleaseParser.fromJson(body)?.let { release ->
                        ReleaseInfo(
                            tag = release.tag,
                            notes = release.notes,
                            url = release.url,
                            apkUrl = release.apkUrl,
                        )
                    }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            Handler(Looper.getMainLooper()).post { onResult(info) }
        }.start()
    }

    /** 比较版本号：远端形如 v1.1.0，本地形如 1.0.0 */
    fun isNewer(tag: String?, current: String): Boolean {
        if (tag.isNullOrBlank()) return false
        val remote = parse(tag)
        val local = parse(current)
        for (i in 0 until maxOf(remote.size, local.size)) {
            val a = remote.getOrElse(i) { 0 }
            val b = local.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parse(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')          // 忽略 -beta / -rc 之类的预发布后缀
            .split('.')
            .mapNotNull { it.toIntOrNull() }
}
