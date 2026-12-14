package com.dpadtv.client.data

import android.content.Context
import androidx.core.content.edit
import com.dpadtv.client.R
import org.json.JSONArray
import org.json.JSONObject

/** App 本地观看历史条目。完全本地，不与网页版/其它设备同步。 */
data class HistoryEntry(
    val title: String,
    val playUrl: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val cover: String = "",
    val seriesTitle: String = "",
    val itemUrls: List<String> = emptyList(),
    val itemTitles: List<String> = emptyList(),
    val episodeIndex: Int = 0,
)

private fun HistoryEntry.toJson(): JSONObject = JSONObject()
    .put("title", title)
    .put("playUrl", playUrl)
    .put("positionMs", positionMs)
    .put("durationMs", durationMs)
    .put("updatedAt", updatedAt)
    .put("cover", cover)
    .put("seriesTitle", seriesTitle)
    .put("itemUrls", JSONArray(itemUrls))
    .put("itemTitles", JSONArray(itemTitles))
    .put("episodeIndex", episodeIndex)

private fun historyEntryFromJson(o: JSONObject): HistoryEntry {
    fun stringList(key: String): List<String> {
        val arr = o.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it) }
    }
    return HistoryEntry(
        title = o.optString("title", ""),
        playUrl = o.optString("playUrl", ""),
        positionMs = o.optLong("positionMs", 0),
        durationMs = o.optLong("durationMs", 0),
        updatedAt = o.optLong("updatedAt", 0),
        cover = o.optString("cover", ""),
        seriesTitle = o.optString("seriesTitle", ""),
        itemUrls = stringList("itemUrls"),
        itemTitles = stringList("itemTitles"),
        episodeIndex = o.optInt("episodeIndex", 0),
    )
}

/** 本地配置：服务器、会话 Cookie、片源列表。全部存在应用私有 SharedPreferences。 */
class Prefs(ctx: Context) {

    private val sp = ctx.applicationContext.getSharedPreferences("dpadtv_native", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = sp.getString("server_url", "") ?: ""
        set(v) = sp.edit { putString("server_url", v.trim().trimEnd('/')) }

    var password: String
        get() = sp.getString("password", "") ?: ""
        set(v) = sp.edit { putString("password", v) }

    var cookie: String
        get() = sp.getString("cookie", "") ?: ""
        set(v) = sp.edit { putString("cookie", v) }

    /** 开机后自动打开 App；默认关闭，由设置页显式开启。 */
    var launchOnBoot: Boolean
        get() = sp.getBoolean("launch_on_boot", false)
        set(v) = sp.edit { putBoolean("launch_on_boot", v) }

    fun sources(): MutableList<SourceConfig> {
        val text = sp.getString("sources", "[]") ?: "[]"
        val out = ArrayList<SourceConfig>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o -> SourceConfig.fromJson(o)?.let { out.add(it) } }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveSources(list: List<SourceConfig>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit { putString("sources", arr.toString()) }
    }

    /* ------------------------------------------------------------- 画质缓存 */

    /**
     * 画质探测结论：键为「源|影片」，值为高度 / 失败原因 / 时间戳。
     * 与网页版 localStorage 里的 qualityMap 对应；过期由 [Quality.isFresh] 在读路径过滤。
     */
    fun qualities(): Map<String, QualityEntry> {
        val text = sp.getString("quality_map", "{}") ?: "{}"
        return try {
            val root = JSONObject(text)
            val out = LinkedHashMap<String, QualityEntry>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val o = root.optJSONObject(key) ?: continue
                out[key] = QualityEntry(
                    height = if (o.isNull("height")) null else o.optInt("height"),
                    from = o.optString("from", "probe"),
                    error = o.optString("error").ifEmpty { null },
                    timestamp = o.optLong("timestamp", 0L),
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun saveQualities(entries: Map<String, QualityEntry>) {
        val root = JSONObject()
        for ((key, entry) in entries) {
            root.put(key, JSONObject().apply {
                if (entry.height != null) put("height", entry.height)
                put("from", entry.from)
                if (entry.error != null) put("error", entry.error)
                put("timestamp", entry.timestamp)
            })
        }
        sp.edit { putString("quality_map", root.toString()) }
    }

    fun addSources(newOnes: List<SourceConfig>): Int {
        val current = sources()
        val urlSet = current.map { it.url }.toHashSet()
        var added = 0
        for (s in newOnes) {
            if (urlSet.add(s.url)) {
                current.add(s)
                added++
            }
        }
        saveSources(current)
        return added
    }

    /** 续播进度：按 m3u8 地址记（换线路就是另一条记录，符合预期）。 */
    fun progressOf(playUrl: String): Long = sp.getLong("pos:" + playUrl.hashCode(), 0L)

    fun saveProgress(playUrl: String, positionMs: Long) {
        if (positionMs <= 5_000L) return // 开头几秒不值得记
        sp.edit { putLong("pos:" + playUrl.hashCode(), positionMs) }
    }

    fun clearProgress(playUrl: String) {
        sp.edit { remove("pos:" + playUrl.hashCode()) }
    }

    /* --------------------------------------------------------------- 直播源 */

    /**
     * 直播源：既存地址也存名字。订阅里每条 liveSources 都带 name（★4K专区、zbds IPTV4…），
     * 只存 url 的话界面上只能看到一长串链接，根本分不清哪个是哪个。
     * 存储沿用 live_urls 这个键，每行「名字\t地址」；老数据只有地址也照常能读。
     */
    fun liveSources(): MutableList<LiveSource> {
        val text = sp.getString("live_urls", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return text.split("\n").filter { it.isNotBlank() }.map { line ->
            val i = line.indexOf('\t')
            if (i > 0) LiveSource(line.substring(0, i), line.substring(i + 1)) else LiveSource("", line)
        }.toMutableList()
    }

    fun saveLiveSources(list: List<LiveSource>) {
        val text = list.joinToString("\n") { s ->
            if (s.name.isEmpty()) s.url else s.name + "\t" + s.url
        }
        sp.edit { putString("live_urls", text) }
    }

    fun liveUrls(): MutableList<String> = liveSources().map { it.url }.toMutableList()

    fun saveLiveUrls(list: List<String>) {
        saveLiveSources(list.map { LiveSource("", it) })
    }

    /** 收藏的频道（JSON 数组） */
    fun favorites(): MutableList<FavLive> {
        val text = sp.getString("live_favorites", "") ?: ""
        if (text.isBlank()) return ArrayList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { FavLive.fromJson(it) } }
                .toMutableList()
        } catch (_: Exception) {
            ArrayList()
        }
    }

    fun saveFavorites(list: List<FavLive>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit { putString("live_favorites", arr.toString()) }
    }

    fun isFavorite(url: String): Boolean = favorites().any { it.url == url }

    /** 收藏/取消收藏，返回操作后是否处于收藏状态 */
    fun toggleFavorite(ch: FavLive): Boolean {
        val list = favorites()
        val idx = list.indexOfFirst { it.url == ch.url }
        if (idx >= 0) {
            list.removeAt(idx)
            saveFavorites(list)
            return false
        }
        list.add(ch)
        saveFavorites(list)
        return true
    }

    var activeLiveUrl: String
        get() = sp.getString("active_live", "") ?: ""
        set(v) = sp.edit { putString("active_live", v) }

    /* ------------------------------------------------------------- 搜索历史 */

    fun searchHistory(): MutableList<String> {
        val text = sp.getString("search_history", "") ?: ""
        return if (text.isEmpty()) ArrayList() else text.split("\n").toMutableList()
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = searchHistory()
        list.remove(kw)
        list.add(0, kw)
        while (list.size > 12) list.removeAt(list.size - 1)
        sp.edit { putString("search_history", list.joinToString("\n")) }
    }

    fun clearSearchHistory() {
        sp.edit { remove("search_history") }
    }

    /* ------------------------------------------------------------- 观看历史 */

    fun history(): MutableList<HistoryEntry> {
        val text = sp.getString("history", "[]") ?: "[]"
        val out = ArrayList<HistoryEntry>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val entry = historyEntryFromJson(o)
                if (entry.playUrl.isEmpty()) continue
                out.add(entry)
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * 写入/更新一条历史：同一部剧/电影只留一条，内容为「当前看到的那一集」。
     * 每集自己的续播进度仍按地址单独存（progressOf），所以换集不会丢掉上一集的位置。
     * 最近观看排最前，最多 40 部。
     */
    fun upsertHistory(entry: HistoryEntry) {
        val current = history()
        // 先按「同一部片」找。老记录没有 seriesTitle，退回按地址找，
        // 这样从历史页续播老记录时不会凭空多出一条。
        val existing = current.firstOrNull {
            entry.seriesTitle.isNotEmpty() && it.seriesTitle == entry.seriesTitle
        } ?: current.firstOrNull { it.playUrl == entry.playUrl }
        // 从历史页进入播放时拿不到封面（传的是旧记录里的空值），
        // 这里保留已有封面，避免"点一次历史，海报就没了"。
        // 老记录没有整季信息；新记录写进来时若某字段为空，保留老值。
        val merged = if (existing != null) {
            entry.copy(
                cover = entry.cover.ifEmpty { existing.cover },
                title = entry.title.ifEmpty { existing.title },
                seriesTitle = entry.seriesTitle.ifEmpty { existing.seriesTitle },
                itemUrls = entry.itemUrls.ifEmpty { existing.itemUrls },
                itemTitles = entry.itemTitles.ifEmpty { existing.itemTitles },
                episodeIndex = if (entry.itemUrls.isEmpty() && existing.itemUrls.isNotEmpty()) {
                    existing.episodeIndex
                } else {
                    entry.episodeIndex
                },
            )
        } else {
            entry
        }
        // 清掉同一部片以前按集存下的旧条目（升级上来的历史里会有），只留这一条
        val seriesUrls = merged.itemUrls.toHashSet()
        val list = current.filterNot { old ->
            old.playUrl == merged.playUrl ||
                    (entry.seriesTitle.isNotEmpty() && old.seriesTitle == entry.seriesTitle) ||
                    (seriesUrls.isNotEmpty() && old.playUrl in seriesUrls)
        }.toMutableList()
        list.add(0, merged)
        while (list.size > 40) list.removeAt(list.size - 1)
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit { putString("history", arr.toString()) }
    }

    fun removeHistory(playUrl: String) {
        val arr = JSONArray()
        history().filterNot { it.playUrl == playUrl }.forEach { arr.put(it.toJson()) }
        sp.edit { putString("history", arr.toString()) }
    }

    fun clearHistory() {
        sp.edit { remove("history") }
    }

    /** Android TV 主屏幕频道 ID；发布一次后复用，避免每次启动都新建频道 */
    var tvChannelId: Long
        get() = sp.getLong("tv_channel_id", 0L)
        set(v) = sp.edit { putLong("tv_channel_id", v) }

    /**
     * 用户在主屏幕上主动移除过的节目 ID：系统要求不要再把它们写回去。
     * 与 TvHomeBridge.contentId 用同一套（playUrl 哈希）。
     */
    fun tvRemovedIds(): Set<String> {
        val text = sp.getString("tv_removed_ids", "") ?: ""
        return if (text.isEmpty()) emptySet() else text.split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun addTvRemovedId(id: String) {
        if (id.isEmpty()) return
        sp.edit { putString("tv_removed_ids", (tvRemovedIds() + id).joinToString(",")) }
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 快进/快退步长（秒） */
    var seekStepSeconds: Int
        get() = sp.getInt("seek_step", 10)
        set(v) = sp.edit { putInt("seek_step", v) }

    /** 一集放完是否自动播下一集 */
    var autoNext: Boolean
        get() = sp.getBoolean("auto_next", true)
        set(v) = sp.edit { putBoolean("auto_next", v) }

    /** 是否记住播放进度并在下次续播 */
    var resumeEnabled: Boolean
        get() = sp.getBoolean("resume_enabled", true)
        set(v) = sp.edit { putBoolean("resume_enabled", v) }

    /** 进度超过这个秒数才续播（避免片头就被"续"到几秒处） */
    var resumeThresholdSeconds: Int
        get() = sp.getInt("resume_threshold", 5)
        set(v) = sp.edit { putInt("resume_threshold", v) }

    /** 播放倍速（1.0 = 原速） */
    var playbackSpeed: Float
        get() = sp.getFloat("playback_speed", 1f)
        set(v) = sp.edit { putFloat("playback_speed", v) }

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解（下次打开播放器生效） */
    var decodeMode: Int
        get() = sp.getInt("decode_mode", 0)
        set(v) = sp.edit { putInt("decode_mode", v) }

    /** 播放磁盘缓存上限（MB），默认 2048 */
    var cacheLimitMb: Int
        get() = sp.getInt("cache_limit_mb", 2048)
        set(v) = sp.edit { putInt("cache_limit_mb", v) }

    /** 首页右上角更新提示开关（关闭后只在设置页页脚显示红点） */
    var updateBannerEnabled: Boolean
        get() = sp.getBoolean("update_banner", true)
        set(v) = sp.edit { putBoolean("update_banner", v) }

    /** 已经看过详情的版本 tag，用于把胶囊从"未读"变成普通状态 */
    var updateBannerSeen: String
        get() = sp.getString("update_banner_seen", "") ?: ""
        set(v) = sp.edit { putString("update_banner_seen", v) }

    /** 最新版本的更新说明与页面地址（首页胶囊点开时展示） */
    var latestNotes: String
        get() = sp.getString("latest_notes", "") ?: ""
        set(v) = sp.edit { putString("latest_notes", v) }

    var latestUrl: String
        get() = sp.getString("latest_url", "") ?: ""
        set(v) = sp.edit { putString("latest_url", v) }

    /** 最新版本的 APK 直链（Release assets 里的 browser_download_url），空表示只能走浏览器 */
    var latestApkUrl: String
        get() = sp.getString("latest_apk_url", "") ?: ""
        set(v) = sp.edit { putString("latest_apk_url", v) }

    /** 远端最新 tag（空表示已是最新或还没检查过） */
    var latestTag: String
        get() = sp.getString("latest_tag", "") ?: ""
        set(v) = sp.edit { putString("latest_tag", v) }

    /** 上次检查更新的时间戳，避免每次启动都请求 */
    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit { putLong("last_update_check", v) }

    /** 上一次更新检测是不是失败了（断网/被墙/限流），失败时下次只等 10 分钟就重试 */
    var updateCheckFailed: Boolean
        get() = sp.getBoolean("update_check_failed", false)
        set(v) = sp.edit { putBoolean("update_check_failed", v) }

    /** 播放进度存在 pos:<hash> 键里，这里统计并整体清掉 */
    fun progressCount(): Int = sp.all.keys.count { it.startsWith("pos:") }

    fun clearAllProgress() {
        sp.edit {
            sp.all.keys.filter { it.startsWith("pos:") }.forEach { remove(it) }
        }
    }

    /** 首页顶部按钮顺序（id 列表） */
    fun homeBarOrder(): MutableList<String> {
        val text = sp.getString("home_bar_order", "") ?: ""
        if (text.isEmpty()) return HomeBar.DEFAULT.toMutableList()
        return text.split(',').filter { it.isNotEmpty() }.toMutableList()
    }

    fun saveHomeBarOrder(list: List<String>) {
        sp.edit { putString("home_bar_order", list.joinToString(",")) }
    }

    /** 记录某个源最近一次连通性测试结果（列表直接展示，不用每次重测） */
    fun saveSourceTest(url: String, ok: Boolean, ms: Long) {
        val k = "st_ok:" + url.hashCode()
        sp.edit {
            putBoolean(k, ok)
                .putLong("st_ms:" + url.hashCode(), ms)
                .putLong("st_at:" + url.hashCode(), System.currentTimeMillis())
        }
    }

    /** 搜索时只用「测试可用且有结果条目」的源（片源管理 → 更多 里切换） */
    var searchOnlyAvailable: Boolean
        get() = sp.getBoolean("search_only_available", false)
        set(v) = sp.edit { putBoolean("search_only_available", v) }

    /** 最近一次测试结果：null 表示没测过 */
    fun sourceTest(url: String): Pair<Boolean, Long>? {
        val k = "st_ok:" + url.hashCode()
        if (!sp.contains(k)) return null
        return sp.getBoolean(k, false) to sp.getLong("st_ms:" + url.hashCode(), 0L)
    }

    /** 首页顶部被隐藏的按钮 id */
    fun homeBarHidden(): Set<String> {
        val text = sp.getString("home_bar_hidden", "") ?: ""
        return if (text.isEmpty()) emptySet() else text.split(',').filter { it.isNotEmpty() }.toSet()
    }

    fun saveHomeBarHidden(ids: Set<String>) {
        sp.edit { putString("home_bar_hidden", ids.joinToString(",")) }
    }

    /* ------------------------------------------------------- 自定义推荐栏目 */

    /**
     * 首页豆瓣推荐的自定义栏目（栏目名 + 电影/剧集 + 豆瓣标签）。
     * 空列表 = 使用内置分类；非空时首页顶部按此顺序展示栏目并覆盖内置分类。
     * 后端 /api/douban 的 tag 本就透传，所以栏目只需存在本机。
     */
    fun doubanCategories(): MutableList<DoubanCategory> {
        val text = sp.getString("douban_categories", "[]") ?: "[]"
        val raw = ArrayList<DoubanCategory>()
        try {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { o ->
                    raw.add(
                        DoubanCategory(
                            id = o.optString("id", ""),
                            name = o.optString("name", ""),
                            type = o.optString("type", "movie"),
                            tag = o.optString("tag", ""),
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return DoubanCategories.normalize(raw).toMutableList()
    }

    fun saveDoubanCategories(list: List<DoubanCategory>) {
        val arr = JSONArray()
        DoubanCategories.normalize(list).forEach { c ->
            arr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("type", c.type)
                    .put("tag", c.tag)
            )
        }
        sp.edit { putString("douban_categories", arr.toString()) }
    }

    /** 给某条历史补封面（历史页自动补图用） */
    fun updateHistoryCover(playUrl: String, cover: String) {
        val list = history()
        val idx = list.indexOfFirst { it.playUrl == playUrl }
        if (idx < 0) return
        list[idx] = list[idx].copy(cover = cover)
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit { putString("history", arr.toString()) }
    }
}

object HomeBar {
    val DEFAULT = listOf("movie", "tv", "anime", "show", "search", "live", "history", "sources", "setup")

    /**
     * 把存下来的顺序和默认顺序合并。
     *
     * 老版本存过的顺序里没有后来新增的页签（1.3.0 加的「动漫」就是这种情况），
     * 如果直接补到末尾，升级上来的用户会看到「动漫」跑到「设置」后面去。
     * 这里按默认顺序找它前面最近的一个仍在列表里的按钮，插到那个按钮后面。
     */
    fun merge(saved: List<String>): MutableList<String> {
        val out = saved.filter { DEFAULT.contains(it) }.toMutableList()
        DEFAULT.forEachIndexed { idx, id ->
            if (out.contains(id)) return@forEachIndexed
            val anchor = DEFAULT.take(idx).lastOrNull { out.contains(it) }
            out.add(if (anchor == null) 0 else out.indexOf(anchor) + 1, id)
        }
        return out
    }

    fun label(id: String, context: Context): String = when (id) {
        "movie" -> context.getString(R.string.movie)
        "tv" -> context.getString(R.string.tv)
        "anime" -> context.getString(R.string.anime)
        "show" -> context.getString(R.string.show)
        "search" -> context.getString(R.string.search)
        "live" -> context.getString(R.string.live)
        "history" -> context.getString(R.string.resume)
        "sources" -> context.getString(R.string.source)
        "setup" -> context.getString(R.string.settings)
        else -> id
    }
}

/** 首页豆瓣推荐的一个自定义栏目：展示名 + 类型（movie/tv）+ 豆瓣标签。 */
data class DoubanCategory(
    val id: String,
    val name: String,
    val type: String,
    val tag: String,
)

object DoubanCategories {
    /** 栏目过多会把设置页和首页顶部都撑爆，与后端 tag 上限一起做硬约束 */
    const val MAX_CATEGORIES = 20
    const val NAME_MAX_LENGTH = 12
    const val TAG_MAX_LENGTH = 20

    /**
     * 归一化持久化的栏目列表：剔除空名称/空标签、限长、类型只认 tv（其余按电影）、
     * id 去重（缺 id 时用 type:tag 兜底），最多保留 [MAX_CATEGORIES] 个。
     */
    fun normalize(input: List<DoubanCategory>): List<DoubanCategory> {
        val out = ArrayList<DoubanCategory>()
        val seen = HashSet<String>()
        for (item in input) {
            if (out.size >= MAX_CATEGORIES) break
            val name = item.name.trim().take(NAME_MAX_LENGTH)
            val tag = item.tag.trim().take(TAG_MAX_LENGTH)
            if (name.isEmpty() || tag.isEmpty()) continue
            val type = if (item.type == "tv") "tv" else "movie"
            val base = item.id.trim().take(40).ifEmpty { "$type:$tag" }
            var id = base
            var suffix = 2
            while (!seen.add(id)) id = "$base#${suffix++}"
            out.add(DoubanCategory(id, name, type, tag))
        }
        return out
    }
}

/** 一个直播源：显示名 + M3U 地址。name 可能为空（老数据或手动填写时没给）。 */
data class LiveSource(val name: String, val url: String) {
    val label: String get() = name.ifEmpty { url.substringAfter("//").substringBefore('/') }
}

/** 收藏的直播频道：跨直播源保存，只记名字/地址/分组，不依赖当前源是否还活着。 */
data class FavLive(val name: String, val url: String, val group: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name); put("url", url); put("group", group)
    }

    companion object {
        fun fromJson(o: JSONObject): FavLive? {
            val u = o.optString("url", "")
            if (u.isEmpty()) return null
            return FavLive(o.optString("name", ""), u, o.optString("group", ""))
        }
    }
}
