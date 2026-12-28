package com.dpadtv.client.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.dpadtv.client.MainActivity

/** dp 转像素。所有布局与 Kotlin 代码共用同一份换算。 */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/**
 * 禁用 DecorView 自动给内容加系统栏留白，须在 setContentView 之前调用。
 *
 * API 30–34 上不走 WindowCompat.setDecorFitsSystemWindows，因为 AndroidX 的兼容层会
 * 顺手设置旧的 SYSTEM_UI_FLAG_LAYOUT_STABLE，在自由窗口下会干扰 DecorView 的 insets 计算。
 */
fun Activity.prepareFullscreenWindow() {
    if (Build.VERSION.SDK_INT in Build.VERSION_CODES.R..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        @Suppress("DEPRECATION")
        window.setDecorFitsSystemWindows(false)
    } else {
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }
}

/**
 * 绑定全屏/自由窗口 insets 监听并同步系统栏显隐。
 *
 * 仅消费自由窗口标题栏（captionBar）的留白：全屏电视/手机上 captionBar 为 0，不占任何像素；
 * 桌面/Waydroid 自由窗口下顶栏自动避开系统标题栏，底部直达窗口边缘。
 */
fun Activity.attachFullscreenInsets(rootView: View) {
    ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
        val caption = insets.getInsets(WindowInsetsCompat.Type.captionBar())
        view.setPadding(caption.left, caption.top, caption.right, caption.bottom)
        insets
    }
    syncSystemBars()
}

/**
 * 全屏模式下隐藏状态栏与导航栏；自由窗口/多窗口模式下不隐藏系统栏。
 *
 * Android 11–13 自由窗口里对 DecorCaptionView 隐藏状态栏会触发框架 Bug：DecorView
 * 把标题栏高度写进 mContentRoot.topMargin，而 DecorCaptionView 仍从 y=0 布局，
 * 导致顶部被标题栏遮挡、底部多出等高的空白裁剪区。
 */
fun Activity.syncSystemBars() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val controller = window.insetsController ?: return
        val bars = WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
        if (isInMultiWindowMode) {
            controller.show(bars)
        } else {
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
        }
    } else {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        if (isInMultiWindowMode) {
            controller.show(bars)
        } else {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
        }
    }
}

/** 进界面时若没有任何元素获得焦点，主动聚焦第一个可聚焦控件。 */
fun MainActivity.focusFirstAvailable(container: View) {
    container.post {
        if (root.findFocus() != null) return@post
        firstFocusable(container)?.requestFocus()
    }
}

fun Context.firstFocusable(v: View): View? {
    if (v.visibility != View.VISIBLE) return null
    if (v.isFocusable && v !is ViewGroup) return v
    if (v is ViewGroup) {
        for (i in 0 until v.childCount) {
            firstFocusable(v.getChildAt(i))?.let { return it }
        }
    }
    return null
}
