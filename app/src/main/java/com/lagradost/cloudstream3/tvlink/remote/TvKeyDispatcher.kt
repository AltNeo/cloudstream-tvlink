package com.lagradost.cloudstream3.tvlink.remote

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inspector.WindowInspector
import androidx.fragment.app.FragmentActivity
import androidx.navigation.fragment.NavHostFragment
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode

/** Pure mapping so the dispatch contract is unit-testable. */
internal object RemoteKeyMap {
    fun androidKeyCode(key: RemoteKeyCode): Int? = when (key) {
        RemoteKeyCode.up -> KeyEvent.KEYCODE_DPAD_UP
        RemoteKeyCode.down -> KeyEvent.KEYCODE_DPAD_DOWN
        RemoteKeyCode.left -> KeyEvent.KEYCODE_DPAD_LEFT
        RemoteKeyCode.right -> KeyEvent.KEYCODE_DPAD_RIGHT
        RemoteKeyCode.ok -> KeyEvent.KEYCODE_DPAD_CENTER
        RemoteKeyCode.back -> KeyEvent.KEYCODE_BACK
        RemoteKeyCode.playPause -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        RemoteKeyCode.home, RemoteKeyCode.volumeUp, RemoteKeyCode.volumeDown -> null // handled in-app
    }

    fun focusDirection(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
        else -> null
    }

    /** Event flags: first repeat carries the long-press flag, like the input system does. */
    fun flags(spec: RemoteKeySpec): Int =
        KeyEvent.FLAG_FROM_SYSTEM or if (spec.longPress) KeyEvent.FLAG_LONG_PRESS else 0
}

/**
 * Applies remote keys to the TV's own CloudStream windows, in-process: the event goes to the window
 * that has focus (dialogs and bottom sheets included, falling back to the resumed activity). Never
 * uses accessibility, shell or INJECT_EVENTS. Main thread only.
 */
internal class TvKeyDispatcher(
    private val context: Context,
    private val resumedActivity: () -> Activity?,
) {
    private var downTime = 0L
    private val handler = Handler(Looper.getMainLooper())

    /** False when CloudStream is not in front, so the key had no target. */
    fun ourFocusedWindow(): View? = resumedActivity()?.let { focusedWindowOf(it) }

    fun dispatch(spec: RemoteKeySpec): Boolean {
        val activity = resumedActivity() ?: return false
        // In front means resumed AND one of our windows has input focus; otherwise no target, no dispatch.
        val root = focusedWindowOf(activity) ?: return false
        when (spec.key) {
            RemoteKeyCode.home -> {
                if (spec.down && spec.repeatCount == 0) goHome(activity)
                return true
            }
            RemoteKeyCode.volumeUp, RemoteKeyCode.volumeDown -> {
                if (spec.down) adjustVolume(spec.key == RemoteKeyCode.volumeUp)
                return true
            }
            else -> Unit
        }
        val code = RemoteKeyMap.androidKeyCode(spec.key) ?: return true
        val now = SystemClock.uptimeMillis()
        if (spec.down && spec.repeatCount == 0) downTime = now
        val event = KeyEvent(
            downTime, now,
            if (spec.down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            code, spec.repeatCount, 0, KeyCharacterMapVirtual, 0,
            RemoteKeyMap.flags(spec),
            android.view.InputDevice.SOURCE_KEYBOARD or android.view.InputDevice.SOURCE_DPAD,
        )
        val handled = root.dispatchKeyEvent(event)
        if (!handled && spec.down) focusFallback(root, code)
        return true
    }

    /** What ViewRootImpl does after an unhandled directional key: move focus. */
    private fun focusFallback(root: View, keyCode: Int) {
        val direction = RemoteKeyMap.focusDirection(keyCode) ?: return
        val focused = root.findFocus()
        if (focused == null) {
            // restoreDefaultFocus is API 26; minSdk is 23. requestFocus picks the first focusable.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) root.restoreDefaultFocus()
            else root.requestFocus(View.FOCUS_DOWN)
            return
        }
        focused.focusSearch(direction)?.requestFocus(direction)
    }

    /** Close our dialogs/sheets first (Back to each), then go to the CloudStream home. */
    private fun goHome(activity: Activity) {
        if (!closeOverlays(activity)) return // a dialog refused to close: leave it, don't navigate beneath it
        if (activity !is MainActivity) {
            // e.g. the downloaded-file player: finish back to the main activity, then land on home.
            activity.finish()
            handler.postDelayed({ (resumedActivity() as? MainActivity)?.let { navigateHome(it) } }, 400L)
            return
        }
        navigateHome(activity)
    }

    private fun navigateHome(main: MainActivity) {
        val host = (main as FragmentActivity).supportFragmentManager
            .findFragmentById(R.id.nav_host_fragment) as? NavHostFragment ?: return
        val nav = host.navController
        if (nav.currentDestination?.id == R.id.navigation_home) return
        nav.popBackStack(R.id.navigation_home, false).let { popped ->
            if (!popped) nav.navigate(R.id.navigation_home)
        }
    }

    /** True when no overlay window of ours remains. API < 29 cannot see dialog windows (waived). */
    private fun closeOverlays(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        repeat(MAX_OVERLAYS) {
            val top = ourOverlayWindows(activity).lastOrNull() ?: return true
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                top.dispatchKeyEvent(KeyEvent(now, now, action, KeyEvent.KEYCODE_BACK, 0))
            }
            if (top.isAttachedToWindow && ourOverlayWindows(activity).lastOrNull() === top) return false
        }
        return ourOverlayWindows(activity).isEmpty()
    }

    private fun adjustVolume(raise: Boolean) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (audio.isVolumeFixed) return
        audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI,
        )
    }

    companion object {
        private const val KeyCharacterMapVirtual = -1 // KeyCharacterMap.VIRTUAL_KEYBOARD
        private const val MAX_OVERLAYS = 6

        /** True when [view] belongs to [activity] (its own window, or a dialog/popup made from it). */
        fun ownedBy(view: View, activity: Activity): Boolean {
            var c: Context? = view.context
            var hops = 0
            while (c != null && hops++ < 16) {
                if (c === activity) return true
                c = (c as? ContextWrapper)?.baseContext
            }
            return false
        }

        /** Our attached, visible windows other than the activity itself, bottom to top. API 29+ only. */
        fun ourOverlayWindows(activity: Activity): List<View> {
            if (Build.VERSION.SDK_INT < 29) return emptyList()
            return try {
                val decor = activity.window.decorView
                WindowInspector.getGlobalWindowViews().filter {
                    it !== decor && it.isAttachedToWindow && it.visibility == View.VISIBLE && ownedBy(it, activity)
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }

        /** The one of our windows (activity, dialog, sheet, popup) that has input focus, else null. */
        fun focusedWindowOf(activity: Activity): View? {
            val decor = activity.window.decorView
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    val focused = WindowInspector.getGlobalWindowViews().lastOrNull {
                        it.isAttachedToWindow && it.visibility == View.VISIBLE && it.hasWindowFocus() &&
                            (it === decor || ownedBy(it, activity))
                    }
                    return focused
                } catch (_: Throwable) {
                }
            }
            return if (decor.isAttachedToWindow && decor.hasWindowFocus()) decor else null
        }
    }
}
