package ai.opencode.feature.transcript.list

import ai.opencode.core.motion.Motion
import ai.opencode.feature.transcript.selection.TranscriptReplySelection
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The scrolls the transcript list makes itself. Index 0 is the oldest row; lastIndex is the newest row. */
internal class TranscriptListScroller(
    val state: LazyListState,
    private val scope: CoroutineScope,
    val selection: TranscriptReplySelection,
) {
    var flingBehavior: FlingBehavior? = null

    var glidingToEnd by mutableStateOf(false)
        private set

    var reduceMotion = false

    var selectionHoldsEnd by mutableStateOf(false)
        private set

    var holdsEarlierHistory by mutableStateOf(false)
        private set

    private var glide: Job? = null

    val isAtEnd: Boolean get() = !state.canScrollForward

    val isFollowing: Boolean get() = isAtEnd && !selectionHoldsEnd

    val isCoasting: Boolean get() = state.isScrollInProgress || glidingToEnd || borrowed != null

    fun needsScrollToEnd(): Boolean {
        val info = state.layoutInfo
        val newest = info.visibleItemsInfo.lastOrNull()
        return shouldAutoScrollToEnd(
            totalItemsCount = info.totalItemsCount,
            canScrollForward = state.canScrollForward,
            lastVisibleIndex = newest?.index,
            lastVisibleBottom = newest?.let { it.offset + it.size } ?: 0,
            visibleHeight = visibleHeight(),
        )
    }

    fun snapToEnd() {
        val last = state.layoutInfo.totalItemsCount - 1
        if (last >= 0 && needsScrollToEnd()) state.requestScrollToItem(last, END_SCROLL_OFFSET)
    }

    fun scrollToEnd() {
        if (selection.isSelected) selection.clear()
        selectionHoldsEnd = false
        cancelBorrowedDrag()
        glide?.cancel()
        val last = state.layoutInfo.totalItemsCount - 1
        if (last < 0 || !needsScrollToEnd()) return
        glidingToEnd = true
        val job = scope.launch {
            if (reduceMotion) {
                state.scrollToItem(last, END_SCROLL_OFFSET)
                return@launch
            }
            val screen = visibleHeight()
            val cutTo = (screen * GLIDE_SCREENS).toInt()
            val measured = distanceToEnd()
            val far = if (measured != null) measured > screen * CUT_SCREENS else estimatedDistanceToEnd() > screen * ESTIMATE_CUT_SCREENS
            if (far) {
                state.scrollToItem(last, END_SCROLL_OFFSET)
                state.scrollBy(-cutTo.toFloat())
            }
            glideToEnd(if (far) cutTo else measured ?: estimatedDistanceToEnd(), exact = far || measured != null)
        }
        glide = job
        job.invokeOnCompletion { if (glide === job) glidingToEnd = false }
    }

    private fun visibleHeight(): Int {
        val info = state.layoutInfo
        return info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
    }

    fun distanceToEndOrNull(): Int? = distanceToEnd()

    private fun distanceToEnd(): Int? {
        val info = state.layoutInfo
        val lastIndex = info.totalItemsCount - 1
        if (lastIndex < 0) return 0
        val newest = info.visibleItemsInfo.firstOrNull { it.index == lastIndex } ?: return null
        val viewportBottom = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
        return maxOf(0, newest.offset + newest.size - viewportBottom)
    }

    private fun estimatedDistanceToEnd(): Int {
        val info = state.layoutInfo
        val rows = info.visibleItemsInfo
        val newestShown = rows.maxByOrNull { it.index } ?: return Int.MAX_VALUE
        val remaining = (info.totalItemsCount - 1 - newestShown.index).coerceAtLeast(0)
        val averageHeight = rows.sumOf { it.size } / rows.size
        val viewportBottom = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
        return maxOf(0, newestShown.offset + newestShown.size - viewportBottom) + remaining * averageHeight
    }

    private suspend fun glideToEnd(start: Int, exact: Boolean) {
        val screen = visibleHeight().coerceAtLeast(1)
        val share = (start.toFloat() / screen).coerceIn(0f, 1f)
        val seconds = JUMP_MIN_SECONDS + (JUMP_MAX_SECONDS - JUMP_MIN_SECONDS) * share
        val duration = Motion.millis(seconds) * 1_000_000L
        val limit = Motion.millis(JUMP_LIMIT_SECONDS) * 1_000_000L
        state.scroll {
            val begin = withFrameNanos { it }
            var travelled = 0f
            while (true) {
                val now = withFrameNanos { it }
                val target = distanceToEnd()?.let { travelled + it } ?: if (exact) start.toFloat() else travelled + estimatedDistanceToEnd()
                val fraction = ((now - begin).toFloat() / duration).coerceIn(0f, 1f)
                val position = target * JUMP_EASING.transform(fraction)
                travelled += scrollBy(position - travelled)
                if (fraction >= 1f || distanceToEnd() == 0 || now - begin > limit) break
            }
            distanceToEnd()?.let { if (it > 0) scrollBy(it.toFloat()) }
        }
    }

    private var resizeHold: Job? = null

    private class Toggle(val key: Any, val top: Int, val height: Int, val atEnd: Boolean) {
        var target = height
    }

    private var toggle: Toggle? = null

    fun rowToggled(key: Any) {
        val row = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        if (row == null || state.isScrollInProgress) {
            toggle = null
            return
        }
        val toggled = Toggle(key, row.offset, row.size, isAtEnd)
        toggle = toggled
        resizeHold?.cancel()
        if (!toggled.atEnd) hold { holdToggledRow(toggled) }
    }

    fun rowResizing(key: Any, target: Int, nearEndDistance: Float) {
        if (state.isScrollInProgress) return
        val toggled = toggle
        if (toggled != null && toggled.key == key) {
            toggled.target = target
            if (toggled.atEnd) {
                if (needsScrollToEnd()) snapToEnd()
                return
            }
            if (resizeHold?.isActive == true) return
        }
        val nearEnd = !state.canScrollForward || (distanceToEnd()?.let { it <= nearEndDistance } == true)
        if (nearEnd && !selectionHoldsEnd) {
            if (needsScrollToEnd()) snapToEnd()
            return
        }
        if (state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0) {
            hold { holdTopRow(keys()) }
        }
    }

    private fun hold(step: () -> Unit) {
        resizeHold?.cancel()
        step()
        resizeHold = scope.launch {
            val start = withFrameMillis { it }
            var sizes = visibleSizes()
            var still = 0
            while (!state.isScrollInProgress) {
                step()
                val now = withFrameMillis { it }
                val next = visibleSizes()
                still = if (next == sizes) still + 1 else 0
                sizes = next
                if (still >= SETTLED_FRAMES && now - start > RESIZE_START_MILLIS) break
                if (now - start > RESIZE_HOLD_LIMIT_MILLIS) break
            }
        }
    }

    private fun visibleSizes(): List<Int> = state.layoutInfo.visibleItemsInfo.map { it.size }

    private fun holdToggledRow(toggled: Toggle) {
        val index = keys().indexOf(toggled.key)
        if (index < 0) return
        if (toggled.atEnd) {
            snapToEnd()
            return
        }
        state.requestScrollToItem(index, -toggled.top)
    }

    var keys: () -> List<Any> = { emptyList() }

    fun scrollToTop(): Boolean {
        cancelBorrowedDrag()
        if (state.layoutInfo.totalItemsCount <= 0) return false
        scope.launch { state.animateScrollToItem(0) }
        return true
    }

    private fun holdRowTop(key: Any, keys: List<Any>) {
        val row = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val index = keys.indexOf(key)
        if (index < 0) return
        state.requestScrollToItem(index, -row.offset)
    }

    fun holdTopRow(keys: List<Any>) {
        val top = state.layoutInfo.visibleItemsInfo.firstOrNull() ?: return
        holdRowTop(top.key, keys)
    }

    fun showRowTop(index: Int): Job = scope.launch {
        holdsEarlierHistory = true
        snapshotFlow { state.layoutInfo }.drop(1).first()
        if (index !in 0 until state.layoutInfo.totalItemsCount) return@launch
        if (reduceMotion) state.scrollToItem(index) else state.animateScrollToItem(index)
    }

    fun selectionActiveChanged(active: Boolean, byReader: Boolean) {
        if (active) {
            if (isAtEnd) selectionHoldsEnd = true
            return
        }
        if (!byReader) selectionHoldsEnd = false
        if (selectionHoldsEnd) {
            selectionHoldsEnd = false
            scrollToEnd()
        }
    }

    fun selectionScrolled() {
        selectionHoldsEnd = false
    }

    fun scrollInProgressChanged(scrolling: Boolean) {
        if (!scrolling && selection.isSelected && !selection.isDragging && !selection.menuWanted) selection.presentMenu()
    }

    val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput) {
                selectionHoldsEnd = false
                holdsEarlierHistory = false
                glide?.cancel()
            }
            return Offset.Zero
        }
    }

    private sealed interface BorrowedStep {
        data class Move(val by: Float) : BorrowedStep
        data class Fling(val velocity: Float) : BorrowedStep
    }

    private class BorrowedDragRun {
        val steps = Channel<BorrowedStep>(Channel.UNLIMITED)
        var released = false
        var job: Job? = null
    }

    private var borrowed: BorrowedDragRun? = null

    private var borrowedHeld = false

    fun handleBorrowedDrag(event: TranscriptBorrowedDrag.Event) {
        when (event) {
            is TranscriptBorrowedDrag.Event.Moved -> {
                if (borrowedHeld) return
                var run = borrowed
                if (run == null) {
                    run = startBorrowedDrag()
                    if (run == null) return
                }
                // Non-reversed list: a finger moving down scrolls backward.
                run.steps.trySend(BorrowedStep.Move(-event.dy))
            }
            is TranscriptBorrowedDrag.Event.Ended -> {
                borrowedHeld = false
                val run = borrowed ?: return
                run.released = true
                run.steps.trySend(BorrowedStep.Fling(-event.velocity))
                run.steps.close()
            }
        }
    }

    private fun startBorrowedDrag(): BorrowedDragRun? {
        if (state.isScrollInProgress && borrowed == null && !glidingToEnd) {
            borrowedHeld = true
            return null
        }
        glide?.cancel()
        selectionHoldsEnd = false
        holdsEarlierHistory = false
        val run = BorrowedDragRun()
        borrowed = run
        run.job = scope.launch {
            var finished = false
            try {
                state.scroll(MutatePriority.UserInput) {
                    for (step in run.steps) {
                        when (step) {
                            is BorrowedStep.Move -> scrollBy(step.by)
                            is BorrowedStep.Fling -> {
                                val fling = flingBehavior
                                if (fling != null && step.velocity != 0f) {
                                    with(fling) { performFling(step.velocity) }
                                }
                            }
                        }
                    }
                }
                finished = true
            } finally {
                if (borrowed === run) borrowed = null
                if (!finished && !run.released) borrowedHeld = true
            }
        }
        return run
    }

    fun cancelBorrowedDrag() {
        val run = borrowed ?: return
        borrowed = null
        if (!run.released) borrowedHeld = true
        run.steps.close()
        run.job?.cancel()
    }

    internal companion object {
        const val GLIDE_SCREENS = 1f
        const val CUT_SCREENS = 1.25f

        const val ESTIMATE_CUT_SCREENS = 2f

        const val JUMP_MIN_SECONDS = 0.35
        const val JUMP_MAX_SECONDS = 0.55

        val JUMP_EASING = CubicBezierEasing(0.2f, 0f, 0f, 1f)

        const val JUMP_LIMIT_SECONDS = 1.5

        const val END_SCROLL_OFFSET = 1_000_000

        const val RESIZE_START_MILLIS = 100L
        const val SETTLED_FRAMES = 3
        const val RESIZE_HOLD_LIMIT_MILLIS = 5_000L

        fun shouldAutoScrollToEnd(
            totalItemsCount: Int,
            canScrollForward: Boolean,
            lastVisibleIndex: Int?,
            lastVisibleBottom: Int,
            visibleHeight: Int,
        ): Boolean {
            val lastIndex = totalItemsCount - 1
            if (lastIndex < 0 || visibleHeight <= 0) return false
            if (canScrollForward) return true
            if (lastVisibleIndex == null || lastVisibleIndex < lastIndex) return true
            return lastVisibleBottom > visibleHeight
        }
    }
}
