package com.dpadtv.client.ui

import android.content.Context
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat

/** 从 colors.xml 解析颜色；取代原 Ui.kt 里散落的 0xFFxxxxxx 常量。 */
fun Context.color(@ColorRes res: Int): Int = ContextCompat.getColor(this, res)
