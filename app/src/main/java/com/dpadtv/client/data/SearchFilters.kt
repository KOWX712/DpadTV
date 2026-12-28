package com.dpadtv.client.data

/**
 * 搜索结果的客户端筛选与排序（纯函数，同步自网页版 src/lib/search-filters.ts）。
 * 只操作同名聚合后的分组，不产生额外请求，搜索与画质探测都不受影响。
 *
 * 与网页版的差别：原生端分组没有自己的 year/typeName/remarks（只有片名 + 各源条目），
 * 这些维度都从组内条目推导；完结状态按网页版 inferGroupRemarks 的口径先推断整组结论
 * （总集数 > 完结 > 进度），避免同一张卡片同时出现在「已完结」和「连载中」里。
 * 来源以 sourceName 为键（搜索结果没有网页版的 source.key，与原有来源筛选一致）。
 */

enum class StatusFilter { ALL, COMPLETED, ONGOING }

enum class SortOrder { DEFAULT, YEAR, EPISODES }

data class SearchFilterState(
    /** 来源名，空串 = 全部来源 */
    val source: String = "",
    /** 年份，空串 = 全部年份 */
    val year: String = "",
    /** 类型名，空串 = 全部类型 */
    val typeName: String = "",
    val status: StatusFilter = StatusFilter.ALL,
    val sort: SortOrder = SortOrder.DEFAULT,
) {
    val isActive: Boolean
        get() = source.isNotEmpty() || year.isNotEmpty() || typeName.isNotEmpty() ||
            status != StatusFilter.ALL || sort != SortOrder.DEFAULT
}

data class FilterOption(
    val value: String,
    /** 匹配的影片数（按分组去重统计） */
    val count: Int,
)

data class FilterOptions(
    val sources: List<FilterOption>,
    val years: List<FilterOption>,
    val types: List<FilterOption>,
)

private const val MAX_OPTIONS = 30

// ---- remarks 归一（网页版 src/lib/remarks.ts 的 formatRemarks，只取状态/集数所需部分） ----

private val EPISODE_COUNT = Regex("""(\d+)\s*集""")
private val FINISHED_WORD = Regex("完结|大结局|全集|剧终")
private val FINISHED_PREFIX = Regex("""(?:全|共)\s*\d+\s*集""")
private val FINISHED_SUFFIX = Regex("""\d+\s*集\s*全""")
private val TOTAL_EPISODES = Regex("""^全(\d+)集$""")
private val PROGRESS_EPISODES = Regex("""^更新至(\d+)集$""")

/**
 * 归一备注：输出只有「全N集」「更新至N集」「已完结」三种形态，
 * 非集数备注（HD国语 / 正片）原样返回，空备注返回空串。
 */
private fun formatRemarks(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty()) return ""
    val finished = FINISHED_WORD.containsMatchIn(text) ||
        FINISHED_PREFIX.containsMatchIn(text) || FINISHED_SUFFIX.containsMatchIn(text)
    val count = EPISODE_COUNT.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    if (count > 0) return if (finished) "全${count}集" else "更新至${count}集"
    return if (finished) "已完结" else text
}

/** 整组统一备注：总集数 > 完结 > 进度，推不出来时取第一个非空备注 */
private fun inferGroupRemarks(items: List<SearchItem>): String {
    var total = 0
    var progress = 0
    var finished = false
    var fallback = ""
    for (item in items) {
        val text = formatRemarks(item.remarks)
        if (text.isEmpty()) continue
        if (fallback.isEmpty()) fallback = text
        val totalMatch = TOTAL_EPISODES.matchEntire(text)
        if (totalMatch != null) {
            total = maxOf(total, totalMatch.groupValues[1].toInt())
            continue
        }
        val progressMatch = PROGRESS_EPISODES.matchEntire(text)
        if (progressMatch != null) {
            progress = maxOf(progress, progressMatch.groupValues[1].toInt())
            continue
        }
        if (text == "已完结") finished = true
    }
    return when {
        total > 0 -> "全${total}集"
        finished -> "已完结"
        progress > 0 -> "更新至${progress}集"
        else -> fallback
    }
}

/** 整组的完结 / 连载状态；备注里看不出来时为 null（两个状态筛选都不收） */
private fun groupStatus(items: List<SearchItem>): StatusFilter? {
    val text = inferGroupRemarks(items)
    return when {
        TOTAL_EPISODES.matches(text) || text == "已完结" -> StatusFilter.COMPLETED
        PROGRESS_EPISODES.matches(text) -> StatusFilter.ONGOING
        else -> null
    }
}

/** 整组集数（已完结取总集数，连载取当前集数）；无法识别时为 0 */
private fun groupEpisodeCount(items: List<SearchItem>): Int =
    items.maxOfOrNull { item ->
        val text = formatRemarks(item.remarks)
        (TOTAL_EPISODES.matchEntire(text) ?: PROGRESS_EPISODES.matchEntire(text))
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    } ?: 0

private fun groupYears(items: List<SearchItem>): List<String> =
    items.map { it.year.trim() }.filter { it.isNotEmpty() }.distinct()

private fun groupTypes(items: List<SearchItem>): List<String> =
    items.map { it.typeName.trim() }.filter { it.isNotEmpty() }.distinct()

/** 从本次结果动态生成各维度选项（按分组去重计数） */
fun buildFilterOptions(groups: List<Pair<String, List<SearchItem>>>): FilterOptions {
    val sourceCounts = mutableMapOf<String, Int>()
    val yearCounts = mutableMapOf<String, Int>()
    val typeCounts = mutableMapOf<String, Int>()
    for ((_, items) in groups) {
        for (name in items.map { it.sourceName }.filter { it.isNotEmpty() }.distinct()) {
            sourceCounts[name] = (sourceCounts[name] ?: 0) + 1
        }
        for (year in groupYears(items)) yearCounts[year] = (yearCounts[year] ?: 0) + 1
        for (type in groupTypes(items)) typeCounts[type] = (typeCounts[type] ?: 0) + 1
    }
    fun toOptions(counts: Map<String, Int>) = counts.entries
        .map { FilterOption(it.key, it.value) }
        .sortedWith(compareByDescending<FilterOption> { it.count }.thenBy { it.value })
        .take(MAX_OPTIONS)
    return FilterOptions(
        sources = toOptions(sourceCounts),
        years = yearCounts.entries
            .map { FilterOption(it.key, it.value) }
            .sortedWith(
                compareByDescending<FilterOption> { it.value.toIntOrNull() ?: 0 }
                    .thenBy { it.value }
            )
            .take(MAX_OPTIONS),
        types = toOptions(typeCounts),
    )
}

/**
 * 应用筛选与排序。选中具体来源时同时把分组条目收窄到该源，
 * 点开卡片就直接打开所选源，不会出现「按 A 源筛出来、点进去却是 B 源」。
 * 排序无信息的排最后且保持原相对顺序（稳定）。
 */
fun applySearchFilters(
    groups: List<Pair<String, List<SearchItem>>>,
    filters: SearchFilterState,
): List<Pair<String, List<SearchItem>>> {
    val candidates = mutableListOf<Pair<Int, Pair<String, List<SearchItem>>>>()
    for ((index, group) in groups.withIndex()) {
        val items = if (filters.source.isEmpty()) {
            group.second
        } else {
            group.second.filter { it.sourceName == filters.source }
        }
        if (items.isEmpty()) continue
        if (filters.year.isNotEmpty() && filters.year !in groupYears(items)) continue
        if (filters.typeName.isNotEmpty() && filters.typeName !in groupTypes(items)) continue
        if (filters.status != StatusFilter.ALL && groupStatus(items) != filters.status) continue
        candidates.add(index to (group.first to items))
    }
    when (filters.sort) {
        SortOrder.DEFAULT -> Unit
        SortOrder.YEAR -> candidates.sortWith(
            compareByDescending<Pair<Int, Pair<String, List<SearchItem>>>> { (_, group) ->
                groupYears(group.second).maxOfOrNull { it.toIntOrNull() ?: 0 } ?: 0
            }.thenBy { it.first }
        )
        SortOrder.EPISODES -> candidates.sortWith(
            compareByDescending<Pair<Int, Pair<String, List<SearchItem>>>> { (_, group) ->
                groupEpisodeCount(group.second)
            }.thenBy { it.first }
        )
    }
    return candidates.map { it.second }
}
