package music.listening.room

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ListView
import android.widget.ScrollView
import kotlin.math.abs

/** Keep stationary taps and horizontal gestures native. A vertical swipe turns one page. */
private class PageGesture(context: Context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startY = 0f
    private var startX = 0f
    private var turning = false

    fun dispatch(event: MotionEvent, normal: (MotionEvent) -> Boolean, page: (Int) -> Unit): Boolean {
        val dy = event.y - startY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX = event.x; startY = event.y; turning = false }
            MotionEvent.ACTION_MOVE -> if (!turning && abs(dy) > slop && abs(dy) > abs(event.x - startX)) {
                turning = true
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                normal(cancel)
                cancel.recycle()
            }
            MotionEvent.ACTION_UP -> if (turning) {
                turning = false
                page(if (dy < 0) 1 else -1)
                return true
            }
            MotionEvent.ACTION_CANCEL -> if (turning) { turning = false; return true }
        }
        return turning || normal(event)
    }
}

internal class InkList(context: Context) : ListView(context) {
    private val gesture = PageGesture(context)
    init { overScrollMode = View.OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false }
    private fun page(direction: Int) {
        if (childCount == 0) return
        val step = (lastVisiblePosition - firstVisiblePosition).coerceAtLeast(1)
        val next = (firstVisiblePosition + step * direction).coerceIn(0, count - 1)
        setSelectionFromTop(next, paddingTop)
    }
    override fun dispatchTouchEvent(event: MotionEvent) = gesture.dispatch(event, { super.dispatchTouchEvent(it) }, ::page)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_PAGE_DOWN -> { page(1); true }
        KeyEvent.KEYCODE_PAGE_UP -> { page(-1); true }
        else -> super.onKeyDown(keyCode, event)
    }
}

internal class InkScroll(context: Context) : ScrollView(context) {
    private val gesture = PageGesture(context)
    init { overScrollMode = View.OVER_SCROLL_NEVER; isSmoothScrollingEnabled = false }
    override fun dispatchTouchEvent(event: MotionEvent) = gesture.dispatch(event, { super.dispatchTouchEvent(it) }) { direction ->
        scrollBy(0, direction * (height - paddingTop - paddingBottom))
    }
}
