package com.dpadtv.client.tv

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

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
 * 排序保证：
 *  - [Prefs.history] 本身按「最近观看在前」排列；
 *  - 预览频道显式写入递减的 `COLUMN_WEIGHT`（越新权重越大），且顺序变化时按最新在前重建行，
 *    同时兼容按 `weight DESC` 与按 SQLite `_id ASC` 展示的桌面；
 *  - Watch Next 写入严格递减的 `COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS`（不把旧片推到未来），
 *    且顺序变化时按最新在前重建行，避免仅靠原地 update 导致桌面仍按旧 `_id` 倒序展示。
 *
 * TvProvider 的读写会做磁盘 IO，[sync] 必须在工作线程调用；这里所有 provider
 * 操作都包了 try/catch —— 普通手机/模拟器没有 TvProvider，不能让首页因此崩掉。
 */
class TvHomeBridge(context: Context) {

    internal data class ProgramSnapshot(
        val contentId: String,
        val title: String,
        val description: String,
        val posterUri: String,
        val intentUri: String,
        val type: Int,
        val durationMs: Int,
        val positionMs: Int,
        val weight: Int? = null,
        val engagementTimeMs: Long? = null,
        val watchNextType: Int? = null,
    )

    internal data class ExistingProgram(
        val rowId: Long,
        val contentId: String,
        val browsable: Boolean = true,
        val snapshot: ProgramSnapshot? = null,
    )

    internal interface ProgramTable {
        /** 返回本应用拥有的行；返回 null 表示当前设备无 TvProvider 或无法访问，跳过同步。 */
        fun queryOwned(): List<ExistingProgram>?
        fun insert(snapshot: ProgramSnapshot)
        fun update(rowId: Long, snapshot: ProgramSnapshot)
        fun delete(rowId: Long)
    }

    companion object {
        const val DEEP_LINK_SCHEME = "dpadtv"
        const val DEEP_LINK_HOST = "watchnext"
        const val DEEP_LINK_HOME_HOST = "home"
        const val DEEP_LINK_PARAM_URL = "url"

        private const val CHANNEL_PROVIDER_ID = "dpadtv_continue_watching"

        private val syncLock = Any()
        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val pendingSync = AtomicBoolean(false)
        private val syncRunning = AtomicBoolean(false)

        /**
         * 异步触发主屏幕同步（进程级 IO 协程 + 合并去重）：
         *  - 使用 applicationContext，避免 Activity 泄漏；
         *  - 退出 PlayerActivity 时不会因 onDestroy 取消协程而丢掉最后一次续播同步；
         *  - 与 MainActivity.onResume / TvHomeReceiver 并发触发时严格串行，防止重复插入。
         */
        fun syncAsync(context: Context) {
            val appCtx = context.applicationContext
            pendingSync.set(true)
            if (syncRunning.compareAndSet(false, true)) {
                syncScope.launch {
                    try {
                        while (pendingSync.getAndSet(false)) {
                            runCatching { TvHomeBridge(appCtx).sync() }
                        }
                    } finally {
                        syncRunning.set(false)
                        if (pendingSync.get()) syncAsync(appCtx)
                    }
                }
            }
        }

        /** 历史条目的播放地址就是它的唯一标识，和 Prefs 的 pos:<hash> 键一致。 */
        internal fun contentId(entry: HistoryEntry): String = entry.playUrl.hashCode().toString()

        /**
         * 预览频道权重：Android TV 约定 `COLUMN_WEIGHT` 越大越靠前。
         * [index] = 0（正在看 / 最新）获得最大正整数权重，最老条目获得 1。
         */
        internal fun previewWeight(index: Int, total: Int): Int = (total - index).coerceAtLeast(1)

        /**
         * 为 Watch Next 计算严格递减的 `last_engagement_time_utc_millis`：
         *  - 正常情况下原样保留真实 UTC 毫秒时间戳，不影响与其它 App 在系统「继续观看」里的混排；
         *  - 若因时钟回跳、同毫秒写入或老数据缺时间戳（updatedAt == 0）导致逆序/相等，
         *    只向下钳制较旧条目，绝不把旧片推到未来。
         */
        internal fun engagementTimes(
            entries: List<HistoryEntry>,
            nowMs: Long = System.currentTimeMillis(),
        ): List<Long> {
            if (entries.isEmpty()) return emptyList()
            val out = LongArray(entries.size)
            var prev = Long.MAX_VALUE
            for (i in entries.indices) {
                val raw = entries[i].updatedAt
                val candidate = when {
                    raw > 0L -> raw
                    i == 0 -> nowMs.coerceAtLeast(entries.size.toLong())
                    else -> (entries.size - i).toLong()
                }
                val ts = if (i == 0) candidate else minOf(candidate, prev - 1L).coerceAtLeast(0L)
                out[i] = ts
                prev = ts
            }
            return out.toList()
        }

        /**
         * 过滤可发布的历史条目（保持「最新在前」顺序并按 contentId 去重）。
         */
        internal fun filterPublishable(
            history: List<HistoryEntry>,
            removedIds: Set<String>,
        ): List<HistoryEntry> = history
            .asSequence()
            .filter { contentId(it) !in removedIds }
            .distinctBy(::contentId)
            .toList()

        /**
         * 核心表同步逻辑（预览频道与 Watch Next 共用）：
         *  1. 先清理用户在桌面隐藏（browsable == 0）的行并记入 removedIds，避免重建时复活；
         *  2. 若现有行按 `_id` 升序已与期望列表完全一致（且预览频道权重也已写入），
         *     仅原地更新字段有变化的行（倒序更新，让最新条目最后触发通知），避免无谓闪烁；
         *  3. 若顺序变化（新看片 / 续播旧片 / 换集）、存在重复行、或旧版本未写权重，
         *     清掉旧行后按「最新在前」顺序重新插入，使 `weight DESC` / `last_engagement DESC`
         *     与 SQLite 默认 `_id ASC` 顺序完全一致。
         */
        internal fun syncTable(
            table: ProgramTable,
            onDismissed: (String) -> Unit,
            buildDesired: () -> List<ProgramSnapshot>,
        ) {
            val owned = table.queryOwned()?.sortedBy { it.rowId } ?: return
            val (active, dismissed) = owned.partition { it.browsable }
            dismissed.forEach { row ->
                if (row.contentId.isNotEmpty()) onDismissed(row.contentId)
                table.delete(row.rowId)
            }

            val desired = buildDesired()
            if (desired.isEmpty()) {
                active.forEach { table.delete(it.rowId) }
                return
            }

            val orderMatches = active.size == desired.size &&
                active.indices.all { i -> active[i].contentId == desired[i].contentId }
            val weightsReady = orderMatches && active.indices.all { i ->
                val wantWeight = desired[i].weight ?: return@all true
                val existing = active[i].snapshot ?: return@all true
                existing.weight == wantWeight
            }

            if (orderMatches && weightsReady) {
                for (i in desired.indices.reversed()) {
                    val row = active[i]
                    val want = desired[i]
                    if (row.snapshot != want) {
                        table.update(row.rowId, want)
                    }
                }
                return
            }

            active.forEach { table.delete(it.rowId) }
            desired.forEach { table.insert(it) }
        }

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

    private val appContext: Context = context.applicationContext
    private val resolver: ContentResolver get() = appContext.contentResolver
    private val prefs: Prefs by lazy { Prefs(appContext) }
    private val packageName: String get() = appContext.packageName

    /** 全量同步：频道节目 + 继续观看。删除、更新、排序、新增都按 contentId 对齐。 */
    fun sync() = synchronized(syncLock) {
        // Watch Next 由系统维护，不依赖自建频道是否发布成功
        val channelId = ensureChannel()
        if (channelId != null) syncChannelPrograms(channelId)
        syncWatchNext()
    }

    private fun ensureChannel(): Long? {
        var id = prefs.tvChannelId
        if (id > 0L && !channelExists(id)) {
            id = 0L
        }
        if (id == 0L) {
            id = findExistingChannelId() ?: 0L
            if (id > 0L) prefs.tvChannelId = id
        }
        if (id == 0L) {
            val channel = Channel.Builder()
                .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                .setDisplayName(appContext.getString(R.string.tv_channel_name))
                .setDescription(appContext.getString(R.string.tv_channel_desc))
                .setAppLinkText(appContext.getString(R.string.tv_channel_open))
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
                    appContext, id,
                    Uri.Builder()
                        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                        .authority(packageName)
                        .appendPath("mipmap")
                        .appendPath("ic_launcher")
                        .build(),
                )
            }
            // 频道默认不自动出现在主屏幕，这里请求一次展示（用户仍可在 TV 设置里关掉）
            runCatching { TvContractCompat.requestChannelBrowsable(appContext, id) }
        }
        return id
    }

    private fun channelExists(channelId: Long): Boolean = try {
        resolver.query(
            TvContractCompat.buildChannelUri(channelId),
            arrayOf(BaseColumns._ID), null, null, null,
        )?.use { it.moveToFirst() } == true
    } catch (_: Exception) {
        false
    }

    /** 复用已存在但尚未记入 Prefs 的同 providerId 频道，并清理历史并发产生的多余重复频道。 */
    private fun findExistingChannelId(): Long? {
        val matches = ArrayList<Long>()
        try {
            resolver.query(
                TvContractCompat.Channels.CONTENT_URI,
                arrayOf(
                    BaseColumns._ID,
                    TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID,
                    TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME,
                ),
                null, null, null,
            )?.use { c ->
                val idIdx = c.getColumnIndex(BaseColumns._ID)
                val pidIdx = c.getColumnIndex(TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID)
                val pkgIdx = c.getColumnIndex(TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME)
                if (idIdx >= 0 && pidIdx >= 0) {
                    while (c.moveToNext()) {
                        if (pkgIdx >= 0 && c.getString(pkgIdx) != packageName) continue
                        if (c.getString(pidIdx) == CHANNEL_PROVIDER_ID) {
                            matches.add(c.getLong(idIdx))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        if (matches.isEmpty()) return null
        matches.sort()
        for (i in 1 until matches.size) {
            delete(TvContractCompat.buildChannelUri(matches[i]))
        }
        return matches.first()
    }

    /** 用户在主屏幕移除过的卡片不再写回（系统要求）。 */
    private fun publishableEntries(): List<HistoryEntry> =
        filterPublishable(prefs.history(), prefs.tvRemovedIds())

    private fun syncChannelPrograms(channelId: Long) {
        val table = ContentResolverTable(
            queryUri = TvContractCompat.buildPreviewProgramsUriForChannel(channelId),
            insertUri = TvContractCompat.PreviewPrograms.CONTENT_URI,
            isWatchNext = false,
            uriFor = TvContractCompat::buildPreviewProgramUri,
            extraValues = { snapshot ->
                ContentValues().apply {
                    put(TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID, channelId)
                    snapshot.weight?.let { put(TvContractCompat.PreviewPrograms.COLUMN_WEIGHT, it) }
                }
            },
        )
        syncTable(
            table = table,
            onDismissed = { cid -> prefs.addTvRemovedId(cid) },
            buildDesired = {
                val entries = publishableEntries()
                entries.mapIndexed { index, entry ->
                    snapshotOf(entry).copy(weight = previewWeight(index, entries.size))
                }
            },
        )
    }

    private fun syncWatchNext() {
        val table = ContentResolverTable(
            queryUri = TvContractCompat.WatchNextPrograms.CONTENT_URI,
            insertUri = TvContractCompat.WatchNextPrograms.CONTENT_URI,
            isWatchNext = true,
            uriFor = TvContractCompat::buildWatchNextProgramUri,
            extraValues = { snapshot ->
                ContentValues().apply {
                    snapshot.engagementTimeMs?.let {
                        put(TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, it)
                    }
                    // 关键：类型必须是 CONTINUE，否则系统不会放进「继续观看」那一排
                    snapshot.watchNextType?.let {
                        put(TvContractCompat.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, it)
                    }
                }
            },
        )
        syncTable(
            table = table,
            onDismissed = { cid -> prefs.addTvRemovedId(cid) },
            buildDesired = {
                val entries = publishableEntries()
                val times = engagementTimes(entries)
                entries.mapIndexed { index, entry ->
                    snapshotOf(entry).copy(
                        engagementTimeMs = times[index],
                        watchNextType = TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
                    )
                }
            },
        )
    }

    private fun snapshotOf(entry: HistoryEntry): ProgramSnapshot = ProgramSnapshot(
        contentId = contentId(entry),
        title = titleOf(entry),
        description = appContext.getString(R.string.tv_channel_desc),
        posterUri = posterUri(appContext, entry.cover).toString(),
        intentUri = deepLink(entry).toString(),
        type = if (entry.seriesTitle.isNotEmpty()) {
            TvContractCompat.PreviewProgramColumns.TYPE_TV_SERIES
        } else {
            TvContractCompat.PreviewProgramColumns.TYPE_MOVIE
        },
        durationMs = asIntMs(entry.durationMs),
        positionMs = asIntMs(entry.positionMs),
    )

    /** 频道节目与 Watch Next 共用的公开列（对应 Builder 的各个 setter）。 */
    private fun programValues(snapshot: ProgramSnapshot): ContentValues {
        return ContentValues().apply {
            // 这三个公用列在 androidx 里被标成 LIBRARY_GROUP_PREFIX；
            // 直接用平台 TvContract（minSdk 26 起就有）的同名公开常量，避免 RestrictedApi。
            put(TvContract.Programs.COLUMN_TITLE, snapshot.title)
            put(TvContract.Programs.COLUMN_SHORT_DESCRIPTION, snapshot.description)
            put(TvContract.Programs.COLUMN_POSTER_ART_URI, snapshot.posterUri)
            put(
                TvContractCompat.PreviewProgramColumns.COLUMN_POSTER_ART_ASPECT_RATIO,
                TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_MOVIE_POSTER,
            )
            put(TvContractCompat.PreviewProgramColumns.COLUMN_INTENT_URI, snapshot.intentUri)
            put(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID, snapshot.contentId)
            put(TvContractCompat.PreviewProgramColumns.COLUMN_INTERNAL_PROVIDER_ID, snapshot.contentId)
            put(TvContractCompat.PreviewProgramColumns.COLUMN_TYPE, snapshot.type)
            put(TvContractCompat.PreviewProgramColumns.COLUMN_DURATION_MILLIS, snapshot.durationMs)
            put(TvContractCompat.PreviewProgramColumns.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, snapshot.positionMs)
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

    private inner class ContentResolverTable(
        private val queryUri: Uri,
        private val insertUri: Uri,
        private val isWatchNext: Boolean,
        private val uriFor: (Long) -> Uri,
        private val extraValues: (ProgramSnapshot) -> ContentValues,
    ) : ProgramTable {

        override fun queryOwned(): List<ExistingProgram>? =
            queryOwnedRows(queryUri, isWatchNext)

        override fun insert(snapshot: ProgramSnapshot) {
            val values = programValues(snapshot).apply { putAll(extraValues(snapshot)) }
            try {
                resolver.insert(insertUri, values)
            } catch (_: Exception) {
                // 非 TV 设备 / 用户关掉了频道权限：同步失败不影响 App 正常使用
            }
        }

        override fun update(rowId: Long, snapshot: ProgramSnapshot) {
            val values = programValues(snapshot).apply { putAll(extraValues(snapshot)) }
            try {
                resolver.update(uriFor(rowId), values, null, null)
            } catch (_: Exception) {
            }
        }

        override fun delete(rowId: Long) {
            delete(uriFor(rowId))
        }
    }

    /**
     * 取本应用写的行，别碰别家 App 的节目。
     * 注意：TvProvider 不允许 WHERE 子句（会抛 SecurityException），只能查出来在内存里筛。
     * 先尝试带元数据列的完整投影（用于检测变更与旧版缺失权重）；若个别 ROM 缺列则退回最小投影。
     */
    private fun queryOwnedRows(uri: Uri, isWatchNext: Boolean): List<ExistingProgram>? {
        val fullProjection = buildList {
            add(BaseColumns._ID)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID)
            add(TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_BROWSABLE)
            add(TvContract.Programs.COLUMN_TITLE)
            add(TvContract.Programs.COLUMN_SHORT_DESCRIPTION)
            add(TvContract.Programs.COLUMN_POSTER_ART_URI)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_INTENT_URI)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_TYPE)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_DURATION_MILLIS)
            add(TvContractCompat.PreviewProgramColumns.COLUMN_LAST_PLAYBACK_POSITION_MILLIS)
            if (isWatchNext) {
                add(TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS)
                add(TvContractCompat.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE)
            } else {
                add(TvContractCompat.PreviewPrograms.COLUMN_WEIGHT)
            }
        }.toTypedArray()

        try {
            val cursor = resolver.query(uri, fullProjection, null, null, null) ?: return null
            cursor.use { c -> return parseOwnedCursor(c, isWatchNext, readSnapshot = true) }
        } catch (_: Exception) {
            // 个别魔改 ROM 可能缺某列，退回最小 3 列投影重试
        }

        val minimalProjection = arrayOf(
            BaseColumns._ID,
            TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID,
            TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME,
        )
        return try {
            val cursor = resolver.query(uri, minimalProjection, null, null, null) ?: return null
            cursor.use { c -> parseOwnedCursor(c, isWatchNext, readSnapshot = false) }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseOwnedCursor(
        c: Cursor,
        isWatchNext: Boolean,
        readSnapshot: Boolean,
    ): List<ExistingProgram> {
        val out = ArrayList<ExistingProgram>()
        val idIdx = c.getColumnIndex(BaseColumns._ID)
        if (idIdx < 0) return out
        val cidIdx = c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID)
        val pkgIdx = c.getColumnIndex(TvContractCompat.BaseTvColumns.COLUMN_PACKAGE_NAME)
        val browsableIdx = c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_BROWSABLE)

        val titleIdx = if (readSnapshot) c.getColumnIndex(TvContract.Programs.COLUMN_TITLE) else -1
        val descIdx = if (readSnapshot) c.getColumnIndex(TvContract.Programs.COLUMN_SHORT_DESCRIPTION) else -1
        val posterIdx = if (readSnapshot) c.getColumnIndex(TvContract.Programs.COLUMN_POSTER_ART_URI) else -1
        val intentIdx = if (readSnapshot) c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_INTENT_URI) else -1
        val typeIdx = if (readSnapshot) c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_TYPE) else -1
        val durIdx = if (readSnapshot) c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_DURATION_MILLIS) else -1
        val posIdx = if (readSnapshot) c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_LAST_PLAYBACK_POSITION_MILLIS) else -1
        val weightIdx = if (readSnapshot && !isWatchNext) {
            c.getColumnIndex(TvContractCompat.PreviewPrograms.COLUMN_WEIGHT)
        } else {
            -1
        }
        val engageIdx = if (readSnapshot && isWatchNext) {
            c.getColumnIndex(TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS)
        } else {
            -1
        }
        val wnTypeIdx = if (readSnapshot && isWatchNext) {
            c.getColumnIndex(TvContractCompat.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE)
        } else {
            -1
        }

        val hasFullSnapshot = readSnapshot &&
            titleIdx >= 0 && descIdx >= 0 && posterIdx >= 0 && intentIdx >= 0 &&
            typeIdx >= 0 && durIdx >= 0 && posIdx >= 0 &&
            (if (isWatchNext) engageIdx >= 0 && wnTypeIdx >= 0 else weightIdx >= 0)

        while (c.moveToNext()) {
            // provider 本身只返回调用方自己的数据；有些 ROM 不返回该列，
            // 这时不能把行全丢掉，否则每次同步都会重复 insert。
            if (pkgIdx >= 0 && c.getString(pkgIdx) != packageName) continue
            val rowId = c.getLong(idIdx)
            val cid = if (cidIdx >= 0) c.getString(cidIdx).orEmpty() else ""
            val browsable = if (browsableIdx >= 0 && !c.isNull(browsableIdx)) {
                c.getInt(browsableIdx) != 0
            } else {
                true
            }
            val snapshot = if (hasFullSnapshot) {
                ProgramSnapshot(
                    contentId = cid,
                    title = c.getString(titleIdx).orEmpty(),
                    description = c.getString(descIdx).orEmpty(),
                    posterUri = c.getString(posterIdx).orEmpty(),
                    intentUri = c.getString(intentIdx).orEmpty(),
                    type = if (c.isNull(typeIdx)) -1 else c.getInt(typeIdx),
                    durationMs = if (c.isNull(durIdx)) -1 else c.getInt(durIdx),
                    positionMs = if (c.isNull(posIdx)) -1 else c.getInt(posIdx),
                    weight = if (!isWatchNext && !c.isNull(weightIdx)) c.getInt(weightIdx) else null,
                    engagementTimeMs = if (isWatchNext && !c.isNull(engageIdx)) c.getLong(engageIdx) else null,
                    watchNextType = if (isWatchNext && !c.isNull(wnTypeIdx)) c.getInt(wnTypeIdx) else null,
                )
            } else {
                null
            }
            out.add(ExistingProgram(rowId, cid, browsable, snapshot))
        }
        return out
    }

    private fun delete(uri: Uri) {
        try {
            resolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }
}
