package com.dpadtv.client.util

import org.json.JSONObject

/**
 * 把 Release API 的 JSON 转成更新信息。纯 JVM 逻辑，不碰 Android / 网络，
 * 方便单元测试直接喂一段真实的 GitHub Releases 响应体。
 */
object UpdateReleaseParser {

    data class Release(
        val tag: String,
        val notes: String,
        val url: String,
        val apkUrl: String?,
    )

    fun fromJson(body: String): Release? {
        val o = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val tag = o.optString("tag_name", "").trim()
        if (tag.isEmpty()) return null

        val downloads = ArrayList<String>()
        o.optJSONArray("assets")?.let { assets ->
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val url = asset.optString("browser_download_url", "")
                if (url.isNotEmpty()) downloads.add(url)
            }
        }
        // 自建更新服务不一定有 assets 数组，允许把 APK 地址直接放在顶层。
        val topLevel = o.optString("browser_download_url", "")
        if (topLevel.isNotEmpty()) downloads.add(topLevel)

        return Release(
            tag = tag,
            notes = o.optString("body", ""),
            url = o.optString("html_url", ""),
            apkUrl = pickApkUrl(downloads),
        )
    }

    /** 从若干下载地址里挑出真正的 APK：只看路径结尾，忽略 ?query 与 #fragment。 */
    fun pickApkUrl(urls: Collection<String>): String? = urls.firstOrNull {
        it.substringBefore('?').substringBefore('#').endsWith(".apk", ignoreCase = true)
    }
}
