package com.dpadtv.client.data

/**
 * 选集按钮的展示文案（同步自 LibreTV 的 episode-labels 逻辑）：
 * 优先用源站集名（/api/detail 的 episodeItems[].name，如综艺的「第20261217期上」），
 * 缺失时回退序号。若所有集名都非空但完全相同（例如清一色「HD中字」），
 * 名字没有区分度，整体回退序号；单集影片不触发同名回退。
 *
 * [names] 与集数对不齐（旧服务端没有 episodeItems）时全部回退序号。
 */
fun episodeLabels(names: List<String>, count: Int): List<String> {
    val trimmed = if (names.size == count) {
        names.map { it.trim() }
    } else {
        List(count) { "" }
    }
    val nonEmpty = trimmed.filter { it.isNotEmpty() }
    val uniform = count > 1 && nonEmpty.size == count && nonEmpty.all { it == nonEmpty[0] }
    if (uniform) return List(count) { (it + 1).toString() }
    return trimmed.mapIndexed { i, name -> name.ifEmpty { (i + 1).toString() } }
}

/**
 * 传给播放器的逐集标题：只有真正用集名展示的集才带名字，
 * 回退序号的集留空，播放器标题/历史据此走「第 N/M 集」的旧文案。
 */
fun episodeDisplayNames(names: List<String>, count: Int): List<String> =
    episodeLabels(names, count).mapIndexed { i, label ->
        if (label == (i + 1).toString()) "" else label
    }

/** 集名偏长（如综艺期数标题）时选集网格改用更宽的列，减少截断 */
fun hasLongEpisodeLabels(labels: List<String>): Boolean = labels.any { it.length > 6 }
