package com.dpadtv.client.screens

import android.app.AlertDialog
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.toColorInt
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.dp
import com.dpadtv.client.util.UpdateChecker

class UpdateInfo(private val host: MainActivity) {
    /** 首页右上角更新胶囊的容器：检测是异步的，结果回来时要能就地把胶囊插进去 */
    internal var capsuleHost: LinearLayout? = null

    /** 设置页页脚（版本号 + 有没有新版本），检测结果回来时同样要就地刷新 */
    internal var footerView: TextView? = null

    /** 设置页底部的项目主页：开源后方便别人找到仓库，不抢眼但有存在感 */
    internal fun githubFooter(): TextView = host.run {
        TextView(this).apply {
            val latest = prefs.latestTag
            val hasNew = UpdateChecker.isNewer(latest, BuildConfig.VERSION_NAME)
            val devTag = if (BuildConfig.TEST_BUILD) host.getString(R.string.test_build_tag) else ""
            val head = host.getString(R.string.app_name_version) + BuildConfig.VERSION_NAME + devTag + if (hasNew) host.getString(
                R.string.new_version_dot,
                latest
            ) else ""
            val tail = host.getString(R.string.footer_homepage) +
                    host.getString(R.string.disclaimer)
            val span = SpannableString(head + tail)
            if (hasNew) {
                // 版本号后面加红点 + 提示，用警示色强调
                val start = (host.getString(R.string.app_name_version) + BuildConfig.VERSION_NAME).length
                span.setSpan(
                    ForegroundColorSpan(0xFFEF4444.toInt()),
                    start,
                    head.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            text = span
            setTextColor(0xFF64748B.toInt())
            textSize = 13f
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(0, dp(18), 0, 0)
        }
    }

    /**
     * 更新检测：每次启动最多检查一次。
     * 请求只发一次（8 秒超时），失败也不影响使用；成功的话已知的新版本标记会保留，
     * 不因后面一次断网就把提示抹掉。
     */
    internal fun maybeCheckUpdate(): Unit = host.run {
        val now = System.currentTimeMillis()
        // 拿到结果后 30 分钟内不再请求；请求失败（断网/被墙/限流）只等 10 分钟，
        // 免得一次网络抖动就把更新提示压掉半天。
        val gap = if (prefs.updateCheckFailed) 10 * 60_000L else 30 * 60_000L
        if (now - prefs.lastUpdateCheck < gap) return
        UpdateChecker.check { info ->
            prefs.lastUpdateCheck = now
            prefs.updateCheckFailed = info == null
            if (info == null) return@check
            if (UpdateChecker.isNewer(info.tag, BuildConfig.VERSION_NAME)) {
                val firstSeen = prefs.latestTag != info.tag
                prefs.latestTag = info.tag
                prefs.latestNotes = info.notes
                prefs.latestUrl = info.url
                if (firstSeen) toast(host.getString(R.string.new_version_found, info.tag))
            } else {
                prefs.latestTag = ""
                prefs.latestNotes = ""
                prefs.latestUrl = ""
            }
            // 检查是异步的：首页早就画好了，光把 latestTag 写进 prefs 不会自己长出胶囊。
            // 以前只有进一次设置再回来（首页被重建）才看得到提示，现在就地补一次。
            refreshUpdateHints()
        }
    }

    /* --------------------------------------------------------- 更新提示 */

    /** 检测结果回来后，就地刷新首页胶囊与设置页页脚（不重建整页，免得焦点和滚动位置被重置） */
    internal fun refreshUpdateHints(): Unit = host.run {
        // 只处理还挂在窗口上的视图：用户可能已经切到别的页面，那些视图已经脱离视图树
        capsuleHost?.takeIf { it.isAttachedToWindow }?.let { v ->
            v.removeAllViews()
            updateCapsule()?.let { v.addView(it) }
        }
        // 设置页页脚是整块文本，直接原位换成一份新的
        footerView?.takeIf { it.isAttachedToWindow }?.let { old ->
            val parent = old.parent as? android.view.ViewGroup ?: return@let
            val index = parent.indexOfChild(old)
            parent.removeView(old)
            val fresh = githubFooter()
            parent.addView(fresh, index)
            footerView = fresh
        }
    }

    /** 首页右上角的更新胶囊：有新版本且开关打开时才出现 */
    internal fun updateCapsule(): TextView? = host.run {
        if (!prefs.updateBannerEnabled) return null
        val tag = prefs.latestTag
        if (!UpdateChecker.isNewer(tag, BuildConfig.VERSION_NAME)) return null
        val unseen = prefs.updateBannerSeen != tag
        return button(if (unseen) host.getString(R.string.new_version_unseen, tag) else host.getString(R.string.new_version, tag)) {
            prefs.updateBannerSeen = tag
            showUpdateDetail()
        }.apply {
            if (!unseen) setTextColor(0xFF94A3B8.toInt())
        }
    }

    internal fun showUpdateDetail(): Unit = host.run {
        val notes = prefs.latestNotes.ifEmpty { host.getString(R.string.no_release_notes) }
        val url = prefs.latestUrl.ifEmpty { "https://github.com/AresCNZJ/DpadTV/releases" }

        // 左栏：更新说明，内容长时可滚动
        val notesView = TextView(host).apply {
            text = notes
            setTextColor("#cbd5e1".toColorInt())
            textSize = 14f
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, 0, dp(20), 0)
        }
        val notesScroll = android.widget.ScrollView(host).apply {
            addView(notesView)
            layoutParams = LinearLayout.LayoutParams(0, dp(300), 1f)
        }

        // 右栏：白色圆角卡片包住二维码，下面跟一行提示
        val qrCard = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
            }
        }
        qrBitmap(url, dp(168))?.let { bmp ->
            qrCard.addView(ImageView(host).apply { setImageBitmap(bmp) })
        }
        val right = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(qrCard, LinearLayout.LayoutParams(dp(196), dp(196)))
            addView(TextView(host).apply {
                text = host.getString(R.string.scan_to_download)
                setTextColor("#94a3b8".toColorInt())
                textSize = 13f
                setPadding(0, dp(12), 0, 0)
            })
            addView(TextView(host).apply {
                text = url
                setTextColor(0xFF38BDF8.toInt())
                textSize = 11f
                setPadding(0, dp(6), 0, 0)
            })
        }

        val row = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(18), dp(24), dp(4))
            addView(notesScroll)
            addView(right)
        }

        AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.new_version_prefix) + prefs.latestTag + host.getString(R.string.current_version_prefix) + BuildConfig.VERSION_NAME + "）")
            .setView(row)
            .setPositiveButton(host.getString(R.string.got_it)) { _, _ -> showRecommend() }
            .show()
    }
}
