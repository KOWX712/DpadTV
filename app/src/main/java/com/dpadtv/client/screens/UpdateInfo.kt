package com.dpadtv.client.screens

import android.app.AlertDialog
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.LinearLayout
import android.widget.TextView
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.databinding.DialogUpdateDetailBinding
import com.dpadtv.client.databinding.ItemCapsuleButtonBinding
import com.dpadtv.client.databinding.ItemFooterBinding
import com.dpadtv.client.ui.dp
import com.dpadtv.client.util.UpdateChecker

class UpdateInfo(private val host: MainActivity) {
    /** 首页右上角更新胶囊的容器：检测是异步的，结果回来时要能就地把胶囊插进去 */
    internal var capsuleHost: LinearLayout? = null

    /** 设置页页脚（版本号 + 有没有新版本），检测结果回来时同样要就地刷新 */
    internal var footerView: TextView? = null

    /** 设置页底部的项目主页：开源后方便别人找到仓库，不抢眼但有存在感 */
    internal fun githubFooter(): TextView = host.run {
        val binding = ItemFooterBinding.inflate(layoutInflater)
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
        binding.footerText.text = span
        binding.root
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
        val binding = ItemCapsuleButtonBinding.inflate(layoutInflater)
        // 原 button() 用 LayoutParams(WRAP_CONTENT, 44dp) + rightMargin 8dp；
        // inflate(root=null) 不会保留 XML 根布局参数，这里显式补齐，保证和原来一致。
        binding.root.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)
        ).apply { rightMargin = dp(8) }
        binding.capsuleButton.text =
            if (unseen) host.getString(R.string.new_version_unseen, tag) else host.getString(R.string.new_version, tag)
        binding.capsuleButton.setOnClickListener {
            prefs.updateBannerSeen = tag
            showUpdateDetail()
        }
        if (!unseen) binding.capsuleButton.setTextColor(0xFF94A3B8.toInt())
        binding.root
    }

    internal fun showUpdateDetail(): Unit = host.run {
        val notes = prefs.latestNotes.ifEmpty { host.getString(R.string.no_release_notes) }
        val url = prefs.latestUrl.ifEmpty { "https://github.com/AresCNZJ/DpadTV/releases" }

        val binding = DialogUpdateDetailBinding.inflate(layoutInflater)
        binding.updateNotes.text = notes
        binding.updateScanHint.text = host.getString(R.string.scan_to_download)
        binding.updateUrl.text = url
        qrBitmap(url, dp(168))?.let { bmp -> binding.updateQr.setImageBitmap(bmp) }

        AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.new_version_prefix) + prefs.latestTag + host.getString(R.string.current_version_prefix) + BuildConfig.VERSION_NAME + "）")
            .setView(binding.root)
            .setPositiveButton(host.getString(R.string.got_it)) { _, _ -> showRecommend() }
            .show()
    }
}
