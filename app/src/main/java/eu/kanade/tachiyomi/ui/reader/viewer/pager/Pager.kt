package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Parcelable
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.viewpager.widget.DirectionalViewPager
import eu.kanade.tachiyomi.ui.reader.viewer.GestureDetectorWithLongTap

/**
 * Pager implementation that listens for tap and long tap and allows temporarily disabling touch
 * events in order to work with child views that need to disable touch events on this parent. The
 * pager can also be declared to be vertical by creating it with [isHorizontal] to false.
 */
open class Pager(
    context: Context,
    isHorizontal: Boolean = true,
) : DirectionalViewPager(context, isHorizontal) {

    /**
     * Tap listener function to execute when a tap is detected.
     */
    var tapListener: ((MotionEvent) -> Unit)? = null

    /**
     * Long tap listener function to execute when a long tap is detected.
     */
    var longTapListener: ((MotionEvent) -> Boolean)? = null

    // SY -->
    var isRestoring = false

    override fun onRestoreInstanceState(state: Parcelable?) {
        isRestoring = true
        val currentItem = currentItem
        super.onRestoreInstanceState(state)
        setCurrentItem(currentItem, false)
        isRestoring = false
    }
    // SY <--

    // KMK -->
    private val isHorizontalPager = isHorizontal

    /**
     * Whether page turns are drawn as a page curl instead of a slide. Only applies to horizontal
     * pagers.
     */
    var isPageCurlEnabled = false
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Whether the book is read right to left, so the spine is on the right side of the screen.
     */
    var isPageCurlMirrored = false

    private val pageCurlRenderer = PageCurlRenderer()
    private var curlScrollOffset = 0f
    private var curlFromBottom = true
    private var curlTouchDownY = 0f
    private var curlDragDy = 0f
    private var isCurlTouching = false
    private var curlDrawingTime = 0L

    private val curlPageDrawer = PageCurlRenderer.PageDrawer { canvas, page ->
        canvas.translate(-page.left.toFloat(), -page.top.toFloat())
        drawChild(canvas, page, curlDrawingTime)
    }

    override fun onPageScrolled(position: Int, offset: Float, offsetPixels: Int) {
        super.onPageScrolled(position, offset, offsetPixels)
        curlScrollOffset = offset
        if (offset == 0f && !isCurlTouching) {
            curlDragDy = 0f
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!drawPageCurl(canvas)) {
            super.dispatchDraw(canvas)
        }
    }

    /**
     * Draws the two pages currently visible during a page turn as a page curl.
     *
     * @return false if the curl wasn't drawn and the default slide should be drawn instead.
     */
    private fun drawPageCurl(canvas: Canvas): Boolean {
        if (!isPageCurlEnabled || !isHorizontalPager) return false
        val offset = curlScrollOffset
        if (offset <= 0f || offset >= 1f) return false

        // Find the page covering the left edge of the screen and the one coming in on the right
        val viewLeft = scrollX
        val viewRight = scrollX + width
        var leftPage: View? = null
        var rightPage: View? = null
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (child.left <= viewLeft && child.right > viewLeft) {
                leftPage = child
            } else if (child.left > viewLeft && child.left < viewRight) {
                rightPage = child
            }
        }
        if (leftPage == null || rightPage == null) return false

        // Left to right: the left page is turned over to reveal the right one.
        // Right to left: the right page is turned over (towards the right) to reveal the left one.
        val progress = if (isPageCurlMirrored) 1f - offset else offset
        val topPage = if (isPageCurlMirrored) rightPage else leftPage
        val underPage = if (isPageCurlMirrored) leftPage else rightPage

        curlDrawingTime = drawingTime
        val saveCount = canvas.save()
        // dispatchDraw's canvas is in scrolled content coordinates; switch to screen coordinates
        canvas.translate(scrollX.toFloat(), scrollY.toFloat())
        val drawn = pageCurlRenderer.draw(
            canvas = canvas,
            width = width.toFloat(),
            height = height.toFloat(),
            progress = progress,
            fromBottom = curlFromBottom,
            dragDy = curlDragDy,
            mirrored = isPageCurlMirrored,
            paperColor = resolvePaperColor(),
            density = resources.displayMetrics.density,
            topPage = topPage,
            underPage = underPage,
            drawer = curlPageDrawer,
        )
        canvas.restoreToCount(saveCount)
        return drawn
    }

    /**
     * The reader background color, used as the paper color of the turning sheet.
     */
    private fun resolvePaperColor(): Int {
        var view: View? = this
        while (view != null) {
            val color = (view.background as? ColorDrawable)?.color
            if (color != null && Color.alpha(color) == 0xFF) return color
            view = view.parent as? View
        }
        return Color.WHITE
    }

    private fun trackCurlTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isCurlTouching = true
                curlFromBottom = ev.y >= height / 2f
                curlTouchDownY = ev.y
                curlDragDy = 0f
            }
            MotionEvent.ACTION_MOVE -> curlDragDy = ev.y - curlTouchDownY
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isCurlTouching = false
        }
    }
    // KMK <--

    /**
     * Gesture listener that implements tap and long tap events.
     */
    private val gestureListener = object : GestureDetectorWithLongTap.Listener() {
        override fun onSingleTapConfirmed(ev: MotionEvent): Boolean {
            tapListener?.invoke(ev)
            return true
        }

        override fun onLongTapConfirmed(ev: MotionEvent) {
            val listener = longTapListener
            if (listener != null && listener.invoke(ev)) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    /**
     * Gesture detector which handles motion events.
     */
    private val gestureDetector = GestureDetectorWithLongTap(context, gestureListener)

    /**
     * Whether the gesture detector is currently enabled.
     */
    private var isGestureDetectorEnabled = true

    /**
     * Dispatches a touch event.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // KMK -->
        trackCurlTouch(ev)
        // KMK <--
        val handled = super.dispatchTouchEvent(ev)
        if (isGestureDetectorEnabled) {
            gestureDetector.onTouchEvent(ev)
        }
        return handled
    }

    /**
     * Whether the given [ev] should be intercepted. Only used to prevent crashes when child
     * views manipulate [requestDisallowInterceptTouchEvent].
     */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return try {
            super.onInterceptTouchEvent(ev)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /**
     * Handles a touch event. Only used to prevent crashes when child views manipulate
     * [requestDisallowInterceptTouchEvent].
     */
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        return try {
            super.onTouchEvent(ev)
        } catch (e: NullPointerException) {
            false
        } catch (e: IndexOutOfBoundsException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /**
     * Executes the given key event when this pager has focus. Just do nothing because the reader
     * already dispatches key events to the viewer and has more control than this method.
     */
    override fun executeKeyEvent(event: KeyEvent): Boolean {
        // Disable viewpager's default key event handling
        return false
    }

    /**
     * Enables or disables the gesture detector.
     */
    fun setGestureDetectorEnabled(enabled: Boolean) {
        isGestureDetectorEnabled = enabled
    }
}
