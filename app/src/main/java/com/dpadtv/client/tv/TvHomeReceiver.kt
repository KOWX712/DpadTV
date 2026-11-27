package com.dpadtv.client.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.dpadtv.client.data.Prefs

/**
 * 主屏幕发来的两类事件：
 *  - 安装完成后的 INITIALIZE_PROGRAMS：提前把默认频道建好；
 *  - 用户在主屏幕上「不感兴趣 / 移除」卡片：记住并删掉，之后同步不再写回。
 */
class TvHomeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in HANDLED) return

        // provider 读写不能卡在主线程上；goAsync 让广播有机会在进程被回收前做完
        val pending = goAsync()
        Thread {
            try {
                if (action == TvContractCompat.ACTION_INITIALIZE_PROGRAMS) {
                    TvHomeBridge(context.applicationContext).sync()
                } else {
                    removeProgram(context, intent)
                }
            } catch (_: Exception) {
                // 非 TV 设备没有 TvProvider，忽略即可
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun removeProgram(context: Context, intent: Intent) {
        val watchNext = intent.action == TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED
        val extra = if (watchNext) {
            TvContractCompat.EXTRA_WATCH_NEXT_PROGRAM_ID
        } else {
            TvContractCompat.EXTRA_PREVIEW_PROGRAM_ID
        }
        val id = intent.getLongExtra(extra, -1L)
        if (id <= 0L) return

        val uri = if (watchNext) {
            TvContractCompat.buildWatchNextProgramUri(id)
        } else {
            TvContractCompat.buildPreviewProgramUri(id)
        }
        val resolver = context.contentResolver
        try {
            resolver.query(
                uri,
                arrayOf(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID),
                null, null, null,
            )?.use { c ->
                val idx = c.getColumnIndex(TvContractCompat.PreviewProgramColumns.COLUMN_CONTENT_ID)
                if (c.moveToFirst() && idx >= 0) {
                    Prefs(context).addTvRemovedId(c.getString(idx).orEmpty())
                }
            }
            resolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
    }

    private companion object {
        val HANDLED = setOf(
            TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
            TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED,
            TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED,
        )
    }
}
