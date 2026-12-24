package dev.synanc.reader

import android.view.KeyEvent
import android.view.View

internal const val VOLUME_PAGING = "volumePaging"

internal fun View.handlePageKey(event: KeyEvent, volumePaging: Boolean, move: (Int) -> Unit): Boolean {
    if (!event.hasNoModifiers()) return false
    val direction = when (event.keyCode) {
        KeyEvent.KEYCODE_PAGE_UP -> -1
        KeyEvent.KEYCODE_PAGE_DOWN -> 1
        KeyEvent.KEYCODE_VOLUME_UP -> if (volumePaging) -1 else return false
        KeyEvent.KEYCODE_VOLUME_DOWN -> if (volumePaging) 1 else return false
        else -> return false
    }
    // One jump per press, with some overlap, even when the keyboard covers part of the screen.
    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
        val visible = height - paddingTop - paddingBottom
        if (visible > 0) move(direction * (visible - visible / 8))
    }
    return true
}
