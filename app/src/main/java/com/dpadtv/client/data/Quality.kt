package com.dpadtv.client.data

import kotlin.math.abs

/**
 * 画质探测的纯数据层。
 *
 * 画质不在 CMS 搜索接口里，只写在 m3u8 内部（#EXT-X-STREAM-INF 的 RESOLUTION），
 * 因此只能「探测」（服务端拉播放列表解析）或「实测」（播放器解码后读 videoHeight）。
 * 这里只负责结果的命名、缓存有效期与展示口径，不负责网络与 UI。
 */
data class QualityProbeItem(
    /** 源标识：原生端没有网页版的 source.key，用源地址稳定代替 */
    val sourceKey: String,
    val vodId: String,
    val sourceName: String = "",
    val sourceUrl: String,
    val sourceDetail: String = "",
)

data class QualityProbeResult(
    val sourceKey: String,
    val vodId: String,
    /** 缺失代表「测不出」（单码率 / 直链 / 防盗链），不是请求失败 */
    val height: Int? = null,
    val error: String? = null,
)

data class QualityEntry(
    val height: Int? = null,
    /** probe = 解析播放列表；play = 播放时实测 */
    val from: String = "probe",
    val error: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
)

object Quality {
    /** 成功结论缓存 30 天：源站很少给同一部剧换片源 */
    const val TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** 失败结论只缓存 10 分钟，偶发超时不该被永久当成结论 */
    const val FAIL_TTL_MS = 10L * 60 * 1000

    /** 缓存条目上限：每部剧 × 每个源一条，防止无限膨胀 */
    const val MAX_ENTRIES = 400

    fun key(sourceKey: String, vodId: String): String = "$sourceKey|$vodId"

    fun isFresh(entry: QualityEntry, now: Long = System.currentTimeMillis()): Boolean =
        now - entry.timestamp < if (entry.error != null) FAIL_TTL_MS else TTL_MS

    private val tiers = arrayOf(
        2160 to "4K", 1440 to "2K", 1080 to "1080P", 720 to "720P",
        540 to "540P", 480 to "480P", 360 to "360P",
    )

    /** 高度 → 档位标签：就近取档，偏差超过 15% 按原样显示（144 → 144P） */
    fun label(height: Int?): String? {
        if (height == null || height <= 0) return null
        var best: Pair<Int, String>? = null
        for (tier in tiers) {
            val delta = abs(tier.first - height)
            if (delta > tier.first * 0.15) continue
            if (best == null || delta < abs(best.first - height)) best = tier
        }
        return best?.second ?: "${height}P"
    }

    enum class Kind { LOADING, VALUE, UNKNOWN, FAILED }

    data class BadgeView(
        val kind: Kind,
        val label: String? = null,
        val title: String,
        val retryable: Boolean,
    )

    /**
     * 徽章四态。「未探到」（error）与「未知」（源站没给信息）数值上都没有 height，
     * 但含义相反：前者可重试、后者重试多少次都一样，必须分开展示。
     * 尚未探测返回 null —— 不渲染，避免与「未知」混淆。
     */
    fun badge(entry: QualityEntry?, loading: Boolean = false): BadgeView? {
        if (loading) return BadgeView(Kind.LOADING, title = "正在探测画质…", retryable = false)
        if (entry == null) return null
        val label = label(entry.height)
        if (label != null) {
            return BadgeView(
                Kind.VALUE,
                label = label,
                title = if (entry.from == "play") "播放实测的真实分辨率" else "解析播放列表得到的档位",
                retryable = false,
            )
        }
        if (entry.error != null) {
            return BadgeView(Kind.FAILED, title = "画质探测失败：${entry.error}，可点击重试", retryable = true)
        }
        return BadgeView(Kind.UNKNOWN, title = "单码率或直链，播放列表里没有画质信息", retryable = false)
    }

    data class Summary(
        val best: String? = null,
        val known: Int = 0,
        val failed: Int = 0,
        /** 已拿到结论的条数；undefined（未探测）不计入，进度分母不虚高 */
        val total: Int = 0,
    )

    /** 一组来源的画质汇总：收起态给「最高 1080P」，展开态用 known/total 表达进度 */
    fun summarize(entries: List<QualityEntry?>): Summary {
        var bestHeight: Int? = null
        var known = 0
        var failed = 0
        var total = 0
        for (entry in entries) {
            if (entry == null) continue
            total++
            val h = entry.height
            if (h != null && h > 0) {
                known++
                if (bestHeight == null || h > bestHeight) bestHeight = h
            } else if (entry.error != null) {
                failed++
            }
        }
        return Summary(label(bestHeight), known, failed, total)
    }

    /**
     * 按优先级合并缓存：实测压探测、实测取较大值、已知档位不被「测不出」抹掉。
     * 顺带淘汰过期条目与超出上限的最旧条目。
     */
    fun merge(
        current: Map<String, QualityEntry>,
        incoming: Map<String, QualityEntry>,
        now: Long = System.currentTimeMillis(),
    ): Map<String, QualityEntry> {
        val next = LinkedHashMap(current.filter { isFresh(it.value, now) })
        for ((key, value) in incoming) {
            val prev = next[key]
            if (prev?.from == "play") {
                if (value.from != "play") continue
                val best = maxOf(prev.height ?: 0, value.height ?: 0)
                next[key] = value.copy(height = best.takeIf { it > 0 }, timestamp = now)
                continue
            }
            if (prev?.from == "probe" && value.from == "probe" &&
                prev.height != null && value.height == null
            ) continue
            next[key] = if (value.timestamp == 0L) value.copy(timestamp = now) else value
        }
        if (next.size > MAX_ENTRIES) {
            val oldest = next.entries.sortedBy { it.value.timestamp }
                .take(next.size - MAX_ENTRIES).map { it.key }
            oldest.forEach { next.remove(it) }
        }
        return next
    }
}

/** 搜索结果条目 → 画质探测目标。源配置里带 detail 时能走详情页降级，优先用配置里的信息。 */
fun SearchItem.toQualityItem(prefs: Prefs): QualityProbeItem {
    val config = prefs.sources().firstOrNull { it.url == sourceUrl }
    return QualityProbeItem(
        sourceKey = sourceUrl,
        vodId = vodId,
        sourceName = config?.name?.ifEmpty { sourceName } ?: sourceName,
        sourceUrl = sourceUrl,
        sourceDetail = config?.detail.orEmpty(),
    )
}

fun List<SearchItem>.toQualityItems(prefs: Prefs): List<QualityProbeItem> {
    val configs = prefs.sources().associateBy { it.url }
    return map { item ->
        val config = configs[item.sourceUrl]
        QualityProbeItem(
            sourceKey = item.sourceUrl,
            vodId = item.vodId,
            sourceName = config?.name?.ifEmpty { item.sourceName } ?: item.sourceName,
            sourceUrl = item.sourceUrl,
            sourceDetail = config?.detail.orEmpty(),
        )
    }
}
