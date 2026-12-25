package com.dpadtv.client.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.exoplayer.util.ReleasableExecutor
import androidx.media3.extractor.text.SubtitleParser
import com.google.common.base.Supplier

/**
 * 从 PlaybackException 的异常链提取出的诊断信息。
 *
 * Media3 默认只把 errorCodeName 抛到上层（403 签名过期、404 死链、503 节点拥塞
 * 全是 ERROR_CODE_IO_BAD_HTTP_STATUS），把底层 HTTP 状态码、响应短语与出错地址
 * 抽出来后，日志和界面才能一眼区分根因。
 */
data class PlaybackErrorInfo(
    val errorCode: Int,
    val errorCodeName: String,
    val httpStatus: Int? = null,
    val httpMessage: String? = null,
    val failingUrl: String? = null,
    val rootCauseName: String? = null,
    val rootCauseMessage: String? = null,
    val isDecoderError: Boolean = false,
)

/** 遍历异常链（防循环引用），找到底层的 InvalidResponseCodeException。 */
@UnstableApi
fun findInvalidResponseCodeException(throwable: Throwable?): HttpDataSource.InvalidResponseCodeException? {
    var cur = throwable
    var depth = 0
    val seen = HashSet<Throwable>()
    while (cur != null && depth++ < 16 && seen.add(cur)) {
        if (cur is HttpDataSource.InvalidResponseCodeException) return cur
        cur = cur.cause
    }
    return null
}

/** 遍历异常链提取 HTTP 状态码、出错 URL、根因与解码错误判定。 */
@UnstableApi
fun inspectPlaybackError(error: PlaybackException): PlaybackErrorInfo {
    var invalidHttp: HttpDataSource.InvalidResponseCodeException? = null
    var httpException: HttpDataSource.HttpDataSourceException? = null
    var root: Throwable? = error.cause
    var cur: Throwable? = error.cause
    var depth = 0
    val seen = HashSet<Throwable>()
    while (cur != null && depth++ < 16 && seen.add(cur)) {
        if (invalidHttp == null && cur is HttpDataSource.InvalidResponseCodeException) {
            invalidHttp = cur
        }
        if (httpException == null && cur is HttpDataSource.HttpDataSourceException) {
            httpException = cur
        }
        root = cur
        cur = cur.cause
    }
    val failingUrl = runCatching {
        (invalidHttp?.dataSpec ?: httpException?.dataSpec)?.uri?.toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    val isDecoder = error.errorCode in 4000..4999 || error.errorCodeName.contains("DECOD", ignoreCase = true)
    return PlaybackErrorInfo(
        errorCode = error.errorCode,
        errorCodeName = error.errorCodeName,
        httpStatus = invalidHttp?.responseCode,
        httpMessage = invalidHttp?.responseMessage?.takeIf { it.isNotBlank() },
        failingUrl = failingUrl,
        rootCauseName = root?.javaClass?.simpleName?.takeIf { it.isNotBlank() },
        rootCauseMessage = root?.message?.takeIf { it.isNotBlank() },
        isDecoderError = isDecoder,
    )
}

/** 面向用户的点播错误细节：有 HTTP 状态码时直接带上（如 HTTP 403（ERROR_CODE_IO_BAD_HTTP_STATUS））。 */
fun formatErrorDetail(
    info: PlaybackErrorInfo,
    httpFormat: (status: Int, codeName: String) -> String,
): String = if (info.httpStatus != null) {
    httpFormat(info.httpStatus, info.errorCodeName)
} else {
    info.errorCodeName
}

/** 面向 logcat 的单行结构化诊断日志（始终输出，release 包也能定位 403/404/503）。 */
fun formatPlaybackErrorLog(
    isLive: Boolean,
    index: Int,
    positionMs: Long,
    info: PlaybackErrorInfo,
    attemptLabel: String,
): String = buildString {
    append("playback error [")
    append(if (isLive) "live" else "vod")
    append("] index=").append(index)
    append(" pos=").append(positionMs).append("ms")
    append(" retry=").append(attemptLabel)
    append(" code=").append(info.errorCodeName).append('(').append(info.errorCode).append(')')
    if (info.httpStatus != null) {
        append(" http=").append(info.httpStatus)
        if (info.httpMessage != null) append(' ').append(info.httpMessage)
    }
    if (info.failingUrl != null) {
        append(" url=").append(truncateUrl(info.failingUrl))
    }
    if (info.httpStatus == null && info.rootCauseName != null) {
        append(" cause=").append(info.rootCauseName)
        if (info.rootCauseMessage != null) append(": ").append(info.rootCauseMessage)
    }
}

/** Media3 LoadError 单行日志（捕获被底层重试消化掉的偶发 403/429/5xx）。 */
@UnstableApi
fun formatLoadErrorLog(
    isLive: Boolean,
    dataType: Int,
    url: String?,
    error: Throwable,
    wasCanceled: Boolean,
): String = buildString {
    val http = findInvalidResponseCodeException(error)
    append("load error [")
    append(if (isLive) "live" else "vod")
    append("] type=").append(dataTypeName(dataType))
    append(" canceled=").append(wasCanceled)
    if (http != null) {
        append(" http=").append(http.responseCode)
        http.responseMessage?.takeIf { it.isNotBlank() }?.let { append(' ').append(it) }
    } else {
        append(" cause=").append(error.javaClass.simpleName)
        error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
    }
    if (!url.isNullOrBlank()) {
        append(" url=").append(truncateUrl(url))
    }
}

@UnstableApi
private fun dataTypeName(dataType: Int): String = when (dataType) {
    C.DATA_TYPE_MANIFEST -> "manifest"
    C.DATA_TYPE_MEDIA -> "media"
    C.DATA_TYPE_MEDIA_INITIALIZATION -> "media_init"
    C.DATA_TYPE_DRM -> "drm_key"
    C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE -> "progressive_live"
    else -> "type_$dataType"
}

private fun truncateUrl(url: String, maxLen: Int = 240): String =
    if (url.length <= maxLen) url else url.take(maxLen) + "…"

/**
 * 会话级自动重连策略（纯逻辑，便于单元测试）。
 *
 * 直播：沿用 8 次退避重连，切回直播边缘继续播。
 * 点播：对可恢复的 IO/HTTP/超时错误（如播到一半时签名分片 URL 403 过期、
 * CDN 临时 5xx、短暂断网）自动重连并重新拉取 m3u8 清单，从当前进度无感续播；
 * 若片源从一开始就 404/410（从未起播成功），仅快速重试 1 次后即报错，不让用户干等。
 */
object PlaybackRetryPolicy {
    const val LIVE_MAX_RETRIES = 8
    const val VOD_MAX_RETRIES = 5
    const val VOD_STARTUP_DEAD_MAX_RETRIES = 1

    /**
     * 点播重试计数清零所需的连续正常播放时长。
     *
     * 不能一进 STATE_READY 就立刻清零：如果当前分片命中磁盘缓存、下一个分片永久 404，
     * 每次 prepare() 都会先用缓存分片触发 STATE_READY，随即在下一片再次 404，
     * 立刻清零会导致无限重试死循环。必须稳定播放超过单轮底层重试窗口（30 秒）后才复位。
     */
    const val VOD_RETRY_RESET_MS = 30_000L

    data class Decision(
        val shouldRetry: Boolean,
        val nextAttempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val showToast: Boolean,
    )

    fun isVodRetriable(errorCode: Int, isDecoderError: Boolean): Boolean {
        return !isDecoderError && when (errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_TIMEOUT,
                -> true

            else -> false
        }
    }

    fun decide(
        isLive: Boolean,
        info: PlaybackErrorInfo,
        currentRetries: Int,
        hasReachedReady: Boolean,
    ): Decision {
        if (info.isDecoderError) {
            return Decision(
                shouldRetry = false,
                nextAttempt = currentRetries,
                maxAttempts = 0,
                delayMs = 0L,
                showToast = false,
            )
        }
        if (isLive) {
            if (currentRetries >= LIVE_MAX_RETRIES) {
                return Decision(false, currentRetries, LIVE_MAX_RETRIES, 0L, false)
            }
            val next = currentRetries + 1
            val delay = if (next == 1) 250L else (600L * next).coerceAtMost(4_000L)
            return Decision(
                shouldRetry = true,
                nextAttempt = next,
                maxAttempts = LIVE_MAX_RETRIES,
                delayMs = delay,
                showToast = next >= 3,
            )
        }
        if (!isVodRetriable(info.errorCode, info.isDecoderError)) {
            return Decision(false, currentRetries, 0, 0L, false)
        }
        val max = if (!hasReachedReady && (info.httpStatus == 404 || info.httpStatus == 410)) {
            VOD_STARTUP_DEAD_MAX_RETRIES
        } else {
            VOD_MAX_RETRIES
        }
        if (currentRetries >= max) {
            return Decision(false, currentRetries, max, 0L, false)
        }
        val next = currentRetries + 1
        val delay = when (next) {
            1 -> 300L
            2 -> 1_000L
            3 -> 2_000L
            4 -> 4_000L
            else -> 6_000L
        }
        return Decision(
            shouldRetry = true,
            nextAttempt = next,
            maxAttempts = max,
            delayMs = delay,
            showToast = next >= 3,
        )
    }
}

/**
 * 传输层（Loader）错误重试策略，配合会话级重连分层处理 HTTP 错误：
 *
 * - 直播：保持 Media3 默认策略（短窗口下不该久等坏分片，尽早交由会话层跳回直播边缘）。
 * - 点播：
 *   1) 401/403/404/410（大概率是签名分片过期或 CDN 路径轮换）：仅快速原地重试 1 次（500ms）
 *      防单次抖动，第 2 次立刻上抛给 onPlayerError，由会话层 re-prepare() 重新拉取 m3u8 换新签名；
 *   2) 408/429/5xx（临时限流或源站过载）：支持 Retry-After，原地退避重试最多 4 次（约 10s），
 *      在 20~60s 内存缓冲内无感消化，不触发画面中断；
 *   3) 416 / 非可重试异常：直接终止，不浪费时间。
 */
@UnstableApi
class PlaybackLoadErrorHandlingPolicy(
    private val isLive: Boolean,
) : DefaultLoadErrorHandlingPolicy() {

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        if (isLive) super.getMinimumLoadableRetryCount(dataType) else VOD_MIN_LOADABLE_RETRY_COUNT

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        if (isLive) return super.getRetryDelayMsFor(loadErrorInfo)
        val httpError = findInvalidResponseCodeException(loadErrorInfo.exception)
        if (httpError != null) {
            val retryAfterMs = parseRetryAfterMs(httpError.headerFields)
            return vodHttpRetryDelayMs(httpError.responseCode, loadErrorInfo.errorCount, retryAfterMs)
        }
        if (loadErrorInfo.errorCount > VOD_MIN_LOADABLE_RETRY_COUNT) {
            return C.TIME_UNSET
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }

    companion object {
        const val VOD_MIN_LOADABLE_RETRY_COUNT = 4
        private const val FAST_FAILOVER_DELAY_MS = 500L
        private const val MIN_RETRY_AFTER_MS = 500L
        private const val MAX_RETRY_AFTER_MS = 10_000L

        /** 纯函数：根据 HTTP 状态码与当前失败次数决定底层 Loader 是否继续原地重试。 */
        fun vodHttpRetryDelayMs(
            responseCode: Int,
            errorCount: Int,
            retryAfterMs: Long? = null,
        ): Long {
            if (errorCount <= 0) return C.TIME_UNSET
            return when (responseCode) {
                // Range 越界无法通过重试同请求修复
                416 -> C.TIME_UNSET

                // 临时限流 / 网关 / 源站波动：在 VOD 内存缓冲期内原地退避重试
                408, 429, in 500..599 -> {
                    if (errorCount > VOD_MIN_LOADABLE_RETRY_COUNT) {
                        C.TIME_UNSET
                    } else {
                        retryAfterMs ?: (errorCount * 1_000L).coerceAtMost(5_000L)
                    }
                }

                // 401/403/404/410 及其它 4xx：多半是签名分片过期或节点路径变更，
                // 只原地试 1 次防瞬时抖动，随即放行到 onPlayerError 重新拉取 m3u8 换新地址
                in 400..499 -> if (errorCount == 1) FAST_FAILOVER_DELAY_MS else C.TIME_UNSET

                else -> if (errorCount <= VOD_MIN_LOADABLE_RETRY_COUNT) {
                    (errorCount * 1_000L).coerceAtMost(5_000L)
                } else {
                    C.TIME_UNSET
                }
            }
        }

        /** 解析整数秒格式的 Retry-After 响应头（注意 HttpURLConnection.headerFields 可能含 null key）。 */
        fun parseRetryAfterMs(headerFields: Map<*, List<String>>?): Long? {
            if (headerFields.isNullOrEmpty()) return null
            val raw = headerFields.entries
                .firstOrNull { (k, _) -> (k as? String)?.equals("Retry-After", ignoreCase = true) == true }
                ?.value
                ?.firstOrNull()
                ?.trim()
                ?: return null
            val seconds = raw.toLongOrNull() ?: return null
            if (seconds < 0L) return null
            val ms = if (seconds > Long.MAX_VALUE / 1000L) MAX_RETRY_AFTER_MS else seconds * 1_000L
            return ms.coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
        }
    }
}

/**
 * 点播用 MediaSource.Factory：HLS 清单（m3u8）与密钥（#EXT-X-KEY）强制直连网络，
 * 仅媒体分片（.ts / .m4s）走磁盘缓存。
 *
 * 根因：DefaultMediaSourceFactory(cacheFactory) 会把 m3u8 清单及其 302 跳转地址一并写进
 * SimpleCache（2GB 持久化磁盘缓存）。一旦分片签名过期触发 re-prepare()、用户点「刷新」、
 * 或隔天续播，CacheDataSource 会直接命中磁盘上的旧 m3u8，永远拿不到新签名分片，
 * 导致重试仍反复 HTTP 403/404。通过 HlsDataSourceFactory 按 dataType 分流即可根治。
 */
@UnstableApi
class VodMediaSourceFactory(
    networkFactory: DataSource.Factory,
    cacheFactory: DataSource.Factory,
    loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
) : MediaSource.Factory {

    internal val hlsDataSourceFactory: HlsDataSourceFactory = HlsDataSourceFactory { dataType ->
        if (dataType == C.DATA_TYPE_MEDIA) {
            cacheFactory.createDataSource()
        } else {
            networkFactory.createDataSource()
        }
    }

    private val hlsFactory: HlsMediaSource.Factory =
        HlsMediaSource.Factory(hlsDataSourceFactory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)

    private val fallbackFactory: DefaultMediaSourceFactory =
        DefaultMediaSourceFactory(cacheFactory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)

    override fun setCmcdConfigurationFactory(
        cmcdConfigurationFactory: CmcdConfiguration.Factory,
    ): MediaSource.Factory {
        hlsFactory.setCmcdConfigurationFactory(cmcdConfigurationFactory)
        fallbackFactory.setCmcdConfigurationFactory(cmcdConfigurationFactory)
        return this
    }

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider,
    ): MediaSource.Factory {
        hlsFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        fallbackFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        hlsFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        fallbackFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        return this
    }

    override fun setSubtitleParserFactory(
        subtitleParserFactory: SubtitleParser.Factory,
    ): MediaSource.Factory {
        hlsFactory.setSubtitleParserFactory(subtitleParserFactory)
        fallbackFactory.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun setDownloadExecutor(
        downloadExecutor: Supplier<ReleasableExecutor>,
    ): MediaSource.Factory {
        hlsFactory.setDownloadExecutor(downloadExecutor)
        fallbackFactory.setDownloadExecutor(downloadExecutor)
        return this
    }

    override fun getSupportedTypes(): IntArray = fallbackFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val local = mediaItem.localConfiguration
        val isHls = local != null &&
                local.subtitleConfigurations.isEmpty() &&
                Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType) == C.CONTENT_TYPE_HLS
        return if (isHls) {
            hlsFactory.createMediaSource(mediaItem)
        } else {
            fallbackFactory.createMediaSource(mediaItem)
        }
    }
}
