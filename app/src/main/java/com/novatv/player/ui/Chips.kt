package com.novatv.player.ui

import android.content.Context
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.novatv.player.R

/** Petit bouton texte focusable, utilisé pour les sélecteurs de jours et de saisons. */
fun Context.tvButton(text: String): TextView = TextView(this).apply {
    this.text = text
    setTextColor(ContextCompat.getColor(this@tvButton, R.color.text))
    background = ContextCompat.getDrawable(this@tvButton, R.drawable.bg_button_selector)
    gravity = android.view.Gravity.CENTER
    isFocusable = true
    isFocusableInTouchMode = true
    isClickable = true
    textSize = 13f
    val pad = (16 * resources.displayMetrics.density).toInt()
    val gap = (6 * resources.displayMetrics.density).toInt()
    setPadding(pad, 0, pad, 0)
    val height = (44 * resources.displayMetrics.density).toInt()
    layoutParams = ViewGroup.MarginLayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        height
    ).apply { rightMargin = gap }
    minWidth = (74 * resources.displayMetrics.density).toInt()
}

fun TextView.setChipSelected(selected: Boolean) {
    alpha = if (selected) 1f else 0.55f
    setTextColor(
        ContextCompat.getColor(
            context,
            if (selected) R.color.accent else R.color.text
        )
    )
}
