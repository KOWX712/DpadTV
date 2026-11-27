package com.dpadtv.client.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.dpadtv.client.MainActivity

/** dp 转像素。所有布局与 Kotlin 代码共用同一份换算。 */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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
