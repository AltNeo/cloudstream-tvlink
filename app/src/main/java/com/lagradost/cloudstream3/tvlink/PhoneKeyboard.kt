package com.lagradost.cloudstream3.tvlink

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.inputmethod.InputMethodManager

/** Unwraps the Activity from a Compose LocalContext (themed wrappers included). */
internal tailrec fun Context.findUnderlyingActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findUnderlyingActivity()
    else -> null
}

/**
 * Drop focus/IME from the Activity content behind a TV Link dialog so closing the dialog cannot
 * restore focus to a search box and reopen the keyboard.
 */
internal fun clearActivityFocusAndKeyboard(activity: Activity?) {
    if (activity == null) return
    try {
        val decor = activity.window?.decorView ?: return
        val focused: View? = decor.findFocus()
        focused?.clearFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = decor.windowToken
        if (imm != null && token != null) imm.hideSoftInputFromWindow(token, 0)
    } catch (_: Throwable) {
    }
}
