package com.dpadtv.client.tv

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.net.Uri
import android.provider.BaseColumns
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.TvContractCompat
import com.dpadtv.client.R
import com.dpadtv.client.data.HistoryEntry
import com.dpadtv.client.data.Prefs

/**
 * 把本机观看历史发布到 Android TV 主屏幕。
 *
 * 只依赖历史（本应用没有自己的节目库），所以两端都从 [Prefs.history] 取数据：
 *  - 一个预览频道，列出最近看过的片子；
 *  - Watch Next 表里的 `WATCH_NEXT_TYPE_CONTINUE` 条目，系统会把它们放进「继续观看」。
 *
 * 每个节目的 intent URI 指向本应用的 deeplink（见 [deepLink]），主屏幕点击后
 * [com.dpadtv.client.MainActivity] 解析出播放地址直接续播。
 *
 * TvProvider 的读写会做磁盘 IO，[sync] 必须在工作线程调用；这里所有 provider
 * 操作都包了 try/catch —— 普通手机/模拟器没有 TvProvider，不能让首页因此崩掉。
 */
class TvHomeBridge(private val context: Context) {

    companion object {
        const val DEEP_LINK_SCHEME = "dpadtv"
        const val DEEP_LINK_HOST = "watchnext"
        const val DEEP_LINK_HOME_HOST = "home"
        const val DEEP_LINK_PARAM_URL = "url"

        private const val CHANNEL_PROVIDER_ID = "dpadtv_continue_watching"

        /** 历史条目的播放地址就是它的唯一标识，和 Prefs 的 pos:<hash> 键一致。 */
        private fun contentId(entry: HistoryEntry): String = entry.playUrl.hashCode().toString()

        /** 主屏幕「继续观看」卡片对应的 deeplink。播放地址用 Uri 编码，避免 ? & # 截断。 */
        fun deepLink(entry: HistoryEntry): Uri = Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(DEEP_LINK_HOST)
            .appendQueryParameter(DEEP_LINK_PARAM_URL, entry.playUrl)
            .build()

        fun homeLink(): Uri = Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(DEEP_LINK_HOME_HOST)
            .build()

        /** 解析 deeplink；匹配不上（别的 host、过期记录）就返回 null，让 Activity 正常进首页。 */
        fun historyFromIntent(context: Context, intent: Intent?): HistoryEntry? {
            val uri = intent?.data ?: return null
            if (uri.scheme != DEEP_LINK_SCHEME || uri.host != DEEP_LINK_HOST) return null
            val url = uri.getQueryParameter(DEEP_LINK_PARAM_URL) ?: return null
            if (url.isEmpty()) return null
            return Prefs(context).history().firstOrNull { it.playUrl == url }
        }

        private fun posterUri(context: Context, cover: String): Uri {
            if (cover.isNotBlank()) return cover.toUri()
            // 刚播完的历史经常还没补到封面，用内置 banner 兜底：
            // 空 posterArtUri 会让卡片在主屏幕上变成一块空白。
            return Uri.Builder()
                .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(context.packageName)
                .appendPath("drawable")
                .appendPath("app_banner")
                .build()
        }

        private fun asIntMs(ms: Long): Int = ms.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private val resolver: ContentResolver get() = context.contentResolver
    private val prefs: Prefs by lazy { Prefs(context) }
    private val packageName: String get() = context.packageName

    /** 全量同步：频道节目 + 继续观看。删除、更新、新增都按 contentId 对齐。 */
    fun sync() {
        // Watch Next 由系统维护，不依赖自建频道是否发布成功
        val channelId = ensureChannel()
        if (channelId != null) syncChannelPrograms(channelId)
        syncWatchNext()
    }

    private fun ensureChannel(): Long? {
        var id = prefs.tvChannelId
        if (id > 0L) {
            val stillThere = try {
                resolver.query(
                    TvContractCompat.buildChannelUri(id),
                    arrayOf(BaseColumns._ID), null, null, null,
                )?.use { it.moveToFirst() } == true
            } catch (_: Exception) {
                false
            }
            if (!stillThere) id = 0L
        }
        if (id == 0L) {
            val channel = Channel.Builder()
                .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                .setDisplayName(context.getString(R.string.tv_channel_name))
                .setDescription(context.getString(R.string.tv_channel_desc))
                .setAppLinkText(context.getString(R.string.tv_channel_open))
                .setAppLinkIntentUri(homeLink())
                .setInternalProviderId(CHANNEL_PROVIDER_ID)
                .build()
            val uri = try {
                resolver.insert(TvContractCompat.Channels.CONTENT_URI, channel.toContentValues())
            } catch (_: Exception) {
                null
            } ?: return null
            id = ContentUris.parseId(uri)
            prefs.tvChannelId = id
            // 频道必须有 logo：直接用内置启动图标（android.resource://，本地无需联网）
            runCatching {
                ChannelLogoUtils.storeChannelLogo(
                    context, id,
                    Uri.Builder()
                        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                        .authority(packageName)
                        .appendPath("mipmap")
                        .appendPath("ic_launcher")
                        .build(),
                )
            }
            // 频道默认不自动出现在主屏幕，这里请求一次展示（用户仍可在 TV 设置里关掉）
            runCatching { TvContractCompat.requestChannelBrowsable(context, id) }
        }
        return id
    }

    /** 用户在主屏幕移除过的卡片不再写回（系统要求）。 */
    private fun publishableEntries(): List<HistoryEntry> {
        val removed = prefs.tvRemovedIds()
        return prefs.history().filter { contentId(it) !in removed }
    }

    private fun syncChannelPrograms(channelId: Long) {
        val entries = publishableEntries()
        val existing = queryOwned(
            TvContractCompat.buildPreviewProgramsUriForChannel(channelId),
        )
        val wanted = entries.map(::contentId).toSet()
        existing.forEach { (cid, rowId) ->
            if (cid !in wanted) delete(TvContractCompat.buildPreviewProgramUri(rowId))
        }
        entries.forEach { entry ->
            // 用公开的 TvContractCompat 列常量直接写 ContentValues。
            // PreviewProgram.Builder / WatchNextProgram.Builder 的方法继承自
            // @RestrictTo(LIBRARY) 的 BaseProgram.Builder，从 App 里调用会被 lint 判为 RestrictedApi。
            val values = programValues(entry).apply {
                put(TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID, channelId)
            }
            write(
                values, existing[contentId(entry)],
                TvContractCompat.PreviewPrograms.CONTENT_URI
            ) { id -> TvContractCompat.buildPreviewProgramUri(id) }
        }
    }

    private fun syncWatchNext() {
        val entries = publishableEntries()
        val existing = queryOwned(TvContractCompat.WatchNextPrograms.CONTENT_URI)
        val wanted = entries.map(::contentId).toSet()
        existing.forEach { (cid, rowId) ->
            if (cid !in wanted) delete(TvContractCompat.buildWatchNextProgramUri(rowId))
        }
        entries.forEach { entry ->
            val values = programValues(entry).apply {
                put(
                    TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
                    entry.updatedAt,
                )
                // 关键：类型必须是 CONTINUE，否则系统不会放进「继续观看」那一排
                put(
                    TvContractCompat.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE,
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
                )
            }
            write(
                values, existing[contentId(entry)],
                TvContractCompat.WatchNextPrograms.CONTENT_URI
            ) { id -> TvContractCompat.buildWatchNextProgramUri(id) }
        }
    }

    /** 频道节目与 Watch Next 共用的公开列（对应 Builder 的各个 setter）。 */
    private fun programValues(entry: HistoryEntry): ContentValues {
        return ContentValues().apply {
            // 这三个公用列在 androidx 里被标成 LIBRARY_GROUP_PREFIX；
            // 直接用平台 TvContract（minSdk 26 起就有）的同名公开常量，避免 RestrictedApi。
            put(TvContract.Programs.COLUMN_TITLE, titleOf(entry))
            put(TvContract.Programs.COLUMN_SHORT_DESCRIPTION, context.getString(R.string.tv_channel_desc))
            put(TvContract.Programs.COLUMN_POSTER_ART_URI, posterUri(context, entry.cover).toString())
            put(
                TvContractCompat.PreviewProgramColumns.COLUMN_POSTER_ART_ASPECT_RATIO,
                TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_MOVIE_POSTER,
            )
            put(TvContractCompat.PreviewProgramColumns.COLUMN_INTENT_URI, deepLink(entry).toString())
            put(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID, contentId(entry))
            put(
                TvContractCompat.PreviewProgramColumns.COLUMN_TYPE,
                if (entry.seriesTitle.isNotEmpty()) {
                    TvContractCompat.PreviewProgramColumns.TYPE_TV_SERIES
                } else {
                    TvContractCompat.PreviewProgramColumns.TYPE_MOVIE
                },
            )
            put(TvContractCompat.PreviewProgramColumns.COLUMN_DURATION_MILLIS, asIntMs(entry.durationMs))
            put(
                TvContractCompat.PreviewProgramColumns.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
                asIntMs(entry.positionMs),
            )
        }
    }

    /** 片名：剧集显示「剧名 · 第 N 集」，观众在主屏幕上一眼能认出接着看哪一集。 */
    private fun titleOf(entry: HistoryEntry): String {
        val base = entry.seriesTitle.ifEmpty { entry.title }
        if (entry.seriesTitle.isEmpty() || entry.itemUrls.size <= 1 ||
            entry.episodeIndex !in entry.itemUrls.indices
        ) return base
        val ep = entry.itemTitles.getOrNull(entry.episodeIndex).orEmpty()
        return if (ep.isEmpty()) "$base · ${entry.episodeIndex + 1}" else "$base · $ep"
    }

    /**
     * 取本应用写的行，别碰别家 App 的节目。
     * 注意：TvProvider 不允许 WHERE 子句（会抛 SecurityException），只能查出来在内存里筛。
     */
    private fun queryOwned(uri: Uri): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        try {
            resolver.query(
                uri,
                arrayOf(
                    BaseColumns._ID,
                    TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID,
                    TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME,
                ),
                null, null, null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(BaseColumns._ID)
                val cidIdx = c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID)
                val pkgIdx = c.getColumnIndex(TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME)
                if (idIdx >= 0) {
                    while (c.moveToNext()) {
                        // provider 本身只返回调用方自己的数据；有些 ROM 不返回该列，
                        // 这时不能把行全丢掉，否则每次同步都会重复 insert。
                        if (pkgIdx >= 0 && c.getString(pkgIdx) != packageName) continue
                        val cid = if (cidIdx >= 0) c.getString(cidIdx).orEmpty() else ""
                        out[cid] = c.getLong(idIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun write(
        values: ContentValues,
        existingId: Long?,
        insertUri: Uri,
        uriFor: (Long) -> Uri,
    ) {
        try {
            if (existingId != null) {
                resolver.update(uriFor(existingId), values, null, null)
            } else {
                resolver.insert(insertUri, values)
            }
        } catch (_: Exception) {
            // 非 TV 设备 / 用户关掉了频道权限：同步失败不影响 App 正常使用
        }
    }

    private fun delete(uri: Uri) {
        try {
            resolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }
}
