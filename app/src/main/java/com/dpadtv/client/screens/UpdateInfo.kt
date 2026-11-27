package com.dpadtv.client.screens

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.databinding.DialogUpdateDetailBinding
import com.dpadtv.client.databinding.DialogUpdateDownloadBinding
import com.dpadtv.client.databinding.ItemCapsuleButtonBinding
import com.dpadtv.client.databinding.ItemFooterBinding
import com.dpadtv.client.ui.dp
import com.dpadtv.client.util.UpdateChecker
import com.dpadtv.client.util.UpdateDownloader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

class UpdateInfo(private val host: MainActivity) {
    /** 首页右上角更新胶囊的容器：检测是异步的，结果回来时要能就地把胶囊插进去 */
    internal var capsuleHost: LinearLayout? = null

    /** 设置页页脚（版本号 + 有没有新版本），检测结果回来时同样要就地刷新 */
    internal var footerView: TextView? = null

    private var downloadTask: UpdateDownloader.Task? = null

    /** 用户去系统设置里放行「安装未知应用」后，回来继续装这个包 */
    private var pendingInstall: File? = null

    private val unknownSourcesLauncher: ActivityResultLauncher<Intent> =
        host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val file = pendingInstall ?: return@registerForActivityResult
            if (host.packageManager.canRequestPackageInstalls()) {
                pendingInstall = null
                installApk(file)
            }
        }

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
        // 安装成功后系统立刻杀掉本 App，来不及删安装包；下次启动时（更新检查入口）清掉旧 APK。
        clearStaleDownloads()
        val now = System.currentTimeMillis()
        // 拿到结果后 30 分钟内不再请求；请求失败（断网/被墙/限流）只等 10 分钟，
        // 免得一次网络抖动就把更新提示压掉半天。
        val gap = if (prefs.updateCheckFailed) 10 * 60_000L else 30 * 60_000L
        val missingDownloadLink = UpdateChecker.isNewer(prefs.latestTag, BuildConfig.VERSION_NAME) &&
                prefs.latestApkUrl.isEmpty() && prefs.latestUrl.isEmpty()
        if (!missingDownloadLink && now - prefs.lastUpdateCheck < gap) return
        UpdateChecker.check { info ->
            prefs.lastUpdateCheck = now
            prefs.updateCheckFailed = info == null
            if (info == null) return@check
            if (UpdateChecker.isNewer(info.tag, BuildConfig.VERSION_NAME)) {
                val firstSeen = prefs.latestTag != info.tag
                prefs.latestTag = info.tag
                prefs.latestNotes = info.notes
                prefs.latestUrl = info.url
                prefs.latestApkUrl = info.apkUrl.orEmpty()
                if (firstSeen) toast(host.getString(R.string.new_version_found, info.tag))
            } else {
                prefs.latestTag = ""
                prefs.latestNotes = ""
                prefs.latestUrl = ""
                prefs.latestApkUrl = ""
            }
            // 检查是异步的：首页早就画好了，光把 latestTag 写进 prefs 不会自己长出胶囊。
            // 以前只有进一次设置再回来（首页被重建）才看得到提示，现在就地补一次。
            refreshUpdateHints()
        }
    }

    /** 清掉上次更新留下的安装包：安装后进程会被杀，没法在装完的当场删。 */
    private fun clearStaleDownloads() {
        File(host.filesDir, "update").listFiles()
            ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            ?.forEach { it.delete() }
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
        val tag = prefs.latestTag
        val notes = prefs.latestNotes.ifEmpty { host.getString(R.string.no_release_notes) }
        val pageUrl = prefs.latestUrl
        val apkUrl = prefs.latestApkUrl

        val binding = DialogUpdateDetailBinding.inflate(layoutInflater)
        binding.updateNotes.text = notes
        if (pageUrl.isEmpty()) {
            binding.updateQrCard.visibility = View.GONE
            binding.updateScanHint.visibility = View.GONE
            binding.updateUrl.visibility = View.GONE
        } else {
            binding.updateScanHint.text = host.getString(R.string.scan_to_download)
            binding.updateUrl.text = pageUrl
            qrBitmap(pageUrl, dp(168))?.let { bmp -> binding.updateQr.setImageBitmap(bmp) }
        }

        val builder = AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.new_version_prefix) + tag + host.getString(R.string.current_version_prefix) + BuildConfig.VERSION_NAME + "）")
            .setView(binding.root)
        if (apkUrl.isNotEmpty()) {
            builder.setPositiveButton(R.string.update_install) { _, _ -> startDownload(apkUrl, tag) }
            builder.setNeutralButton(R.string.update_browser) { _, _ ->
                openInBrowser(pageUrl.ifEmpty { apkUrl })
            }
            builder.setNegativeButton(R.string.got_it) { _, _ -> showRecommend() }
        } else if (pageUrl.isNotEmpty()) {
            builder.setPositiveButton(R.string.update_browser) { _, _ -> openInBrowser(pageUrl) }
            builder.setNeutralButton(R.string.got_it) { _, _ -> showRecommend() }
        } else {
            builder.setPositiveButton(R.string.got_it) { _, _ -> showRecommend() }
        }
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let { button ->
            button.isFocusableInTouchMode = true
            button.postDelayed({ button.requestFocus() }, 120)
        }
    }

    /* --------------------------------------------------------- 应用内更新 */

    private fun openInBrowser(url: String) = host.run {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.update_open_failed))
        }
    }

    private fun startDownload(url: String, tag: String) {
        if (downloadTask != null) return
        val task = UpdateDownloader.Task()
        downloadTask = task

        val binding = DialogUpdateDownloadBinding.inflate(host.layoutInflater)
        binding.updateDownloadTitle.text = host.getString(R.string.update_download_title, tag)
        val dialog = AlertDialog.Builder(host)
            .setView(binding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> task.cancel() }
            .show()

        fun showProgress(done: Long, total: Long) {
            val percent = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
            binding.updateDownloadBar.progress = percent
            binding.updateDownloadPercent.text = if (total > 0) {
                host.getString(
                    R.string.update_download_progress,
                    percent,
                    Formatter.formatFileSize(host, done),
                    Formatter.formatFileSize(host, total),
                )
            } else {
                Formatter.formatFileSize(host, done)
            }
        }
        showProgress(0, 0)

        val safeTag = tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(File(host.filesDir, "update"), "update-$safeTag.apk")
        host.scope.launch(Dispatchers.IO) {
            try {
                UpdateDownloader.download(url, dest, task) { done, total ->
                    host.runOnUiThread { showProgress(done, total) }
                }
                // 404/登录页也可能以 200 返回，先看 ZIP 魔数再交给系统安装器
                if (!UpdateDownloader.looksLikeApk(dest)) {
                    throw IOException(host.getString(R.string.update_verify_failed))
                }
                withContext(Dispatchers.Main) {
                    dialog.dismissSafely()
                    host.toast(host.getString(R.string.update_download_done))
                    installApk(dest)
                }
            } catch (_: CancellationException) {
                dest.delete()
                withContext(Dispatchers.Main) {
                    dialog.dismissSafely()
                    host.toast(host.getString(R.string.update_download_cancelled))
                }
            } catch (e: Exception) {
                dest.delete()
                withContext(Dispatchers.Main) {
                    dialog.dismissSafely()
                    host.toast(host.getString(R.string.update_download_failed, e.message ?: ""))
                }
            } finally {
                downloadTask = null
            }
        }
    }

    private fun AlertDialog.dismissSafely() {
        if (!host.isFinishing && !host.isDestroyed) dismiss()
    }

    private fun installApk(file: File) = host.run {
        // Android 8+ 需要用户为本应用开启「安装未知应用」；去设置页放行后自动继续。
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstall = file
            toast(getString(R.string.update_unknown_sources_hint))
            try {
                unknownSourcesLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:$packageName".toUri())
                )
            } catch (_: ActivityNotFoundException) {
                pendingInstall = null
                toast(getString(R.string.update_install_failed))
            }
            return@run
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.update_install_failed))
        }
    }
}
