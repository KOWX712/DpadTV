package com.dpadtv.client.data

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Collections

/**
 * 全局画质探测控制器。
 *
 * 搜索页一屏可能有十几部片，若每张卡各发一次请求会瞬间打满服务端闸门；
 * 这里按「50ms 合并窗口 + 单批 8 条 + 最多 2 批在飞 + 按 key 去重」调度，
 * 结果统一写回本地缓存，详情页换源与搜索页卡片共用同一份结论。
 *
 * 四态由 [Quality.badge] 决定：探测中 / 有档位 / 未知 / 未探到（可重试）。
 * 失败走 10 分钟冷却，用户明确点「重试」才绕过冷却。
 */
class QualityProbe(
    private val api: Api,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
) {
    companion object {
        private const val BATCH_SIZE = 8
        private const val CONCURRENCY = 2
        private const val COALESCE_MS = 50L

        /** 单批看门狗：服务端挂起时释放槽位，否则全局队列会被占死 */
        private const val WATCHDOG_MS = 60_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val cache = LinkedHashMap<String, QualityEntry>()
    private val loading = HashSet<String>()

    /** 已入队、尚未发出的条目 */
    private val pending = LinkedHashMap<String, QualityProbeItem>()

    /** 本轮进度分母：收起态也能汇总「最高画质」 */
    private val targets = LinkedHashMap<String, QualityProbeItem>()

    /** 拿到终态的时间，用于失败冷却 */
    private val settled = HashMap<String, Long>()
    private val listeners = ArrayList<() -> Unit>()
    private val gates = Semaphore(CONCURRENCY)
    private var dispatchPosted = false

    init {
        // 过期条目在读路径也会过滤，这里顺手丢掉，避免缓存越攒越大
        prefs.qualities().filter { Quality.isFresh(it.value) }.forEach { cache[it.key] = it.value }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        listeners.toList().forEach { it() }
    }

    fun entry(key: String): QualityEntry? = cache[key]?.takeIf { Quality.isFresh(it) }

    fun isLoading(key: String): Boolean = key in loading

    /** 只登记进度分母并读缓存，不发起请求 */
    fun prime(items: List<QualityProbeItem>) {
        items.forEach { targets[Quality.key(it.sourceKey, it.vodId)] = it }
        notifyListeners()
    }

    /**
     * 入队探测。已缓存的终态（含「测不出」）不重探；失败的在冷却期内不重探；
     * 同一 key 已在队列或在飞时只共享结果，不重复发请求。
     */
    fun probe(items: List<QualityProbeItem>, force: Boolean = false) {
        val now = System.currentTimeMillis()
        for (item in items) {
            val key = Quality.key(item.sourceKey, item.vodId)
            targets[key] = item
            val known = cache[key]
            if (!force && known != null && Quality.isFresh(known, now) && known.error == null) continue
            if (key in loading || pending.containsKey(key)) continue
            if (!force) {
                val last = settled[key]
                if (last != null && now - last <= Quality.FAIL_TTL_MS) continue
            }
            pending[key] = item
        }
        if (pending.isNotEmpty()) scheduleDispatch() else notifyListeners()
    }

    /** 用户明确点「未探到」徽章：绕过失败冷却重探 */
    fun retry(items: List<QualityProbeItem>) {
        items.forEach { settled.remove(Quality.key(it.sourceKey, it.vodId)) }
        probe(items, force = true)
    }

    /** 放弃尚未发出的键；在飞的请求无法单独中止，其结果仍会按正常流程落地 */
    fun cancel(keys: List<String>) {
        val dropped = keys.mapNotNull { key -> pending.remove(key) }
        if (dropped.isEmpty()) return
        // 按「已取消」收尾，让徽章退出转圈；取消不该污染长期缓存
        applyResults(dropped, emptyMap(), "探测已取消")
        notifyListeners()
    }

    /** 当前这批目标的汇总（有档位、失败数、最高档） */
    fun summarize(items: List<QualityProbeItem>): Quality.Summary =
        Quality.summarize(items.map { entry(Quality.key(it.sourceKey, it.vodId)) })

    private fun scheduleDispatch() {
        if (dispatchPosted) return
        dispatchPosted = true
        // 同一轮渲染里多张卡入队合并成一个请求，省往返也省服务端闸门
        handler.postDelayed({
            dispatchPosted = false
            dispatch()
        }, COALESCE_MS)
    }

    private fun dispatch() {
        while (pending.isNotEmpty()) {
            val batch = pending.values.take(BATCH_SIZE)
            batch.forEach { pending.remove(Quality.key(it.sourceKey, it.vodId)) }

            scope.launch(Dispatchers.IO) {
                gates.acquire()
                // 「探测中」在批次真正发出时才点亮：排队期间显示转圈是在说谎
                withContext(Dispatchers.Main) {
                    batch.forEach { loading.add(Quality.key(it.sourceKey, it.vodId)) }
                    notifyListeners()
                }
                val results = Collections.synchronizedMap(HashMap<String, QualityProbeResult>())
                var error: String? = null
                try {
                    withTimeout(WATCHDOG_MS) {
                        api.qualityProbe(batch) { result ->
                            results[Quality.key(result.sourceKey, result.vodId)] = result
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    error = "探测超时"
                } catch (e: Exception) {
                    error = e.message?.ifEmpty { null } ?: "探测失败"
                } finally {
                    gates.release()
                }
                withContext(Dispatchers.Main) {
                    // 服务端提前关流 / 整批失败：未回结果的键必须有终态，否则徽章永远转圈
                    applyResults(batch, results, error ?: "探测已取消")
                }
            }
        }
    }

    /** 把一批结果落到缓存/持久化，并通知界面重绘徽章 */
    private fun applyResults(
        items: List<QualityProbeItem>,
        results: Map<String, QualityProbeResult>,
        fallbackError: String? = null,
    ) {
        val collected = LinkedHashMap<String, QualityEntry>()
        val now = System.currentTimeMillis()
        var touched = false
        for (item in items) {
            val key = Quality.key(item.sourceKey, item.vodId)
            val result = results[key] ?: if (fallbackError != null) {
                QualityProbeResult(item.sourceKey, item.vodId, error = fallbackError)
            } else continue
            if (loading.remove(key)) touched = true
            settled[key] = now
            val incoming = QualityEntry(
                height = result.height?.takeIf { it > 0 },
                error = result.error,
                timestamp = now,
            )
            // 已探到档位时不被一次偶发的「测不出 / 探测失败」抹掉
            val prev = cache[key]
            if (prev != null && prev.height != null && incoming.height == null) continue
            collected[key] = incoming
        }
        if (collected.isNotEmpty()) {
            val merged = Quality.merge(cache, collected, now)
            cache.clear()
            cache.putAll(merged)
            prefs.saveQualities(cache)
        }
        if (touched || collected.isNotEmpty()) notifyListeners()
    }
}
