package dev.ii.tools.screen

import kotlin.math.abs
import kotlin.math.hypot

/** One active touch contact in video-surface pixels. */
data class MirrorPointer(val id: Long, val x: Float, val y: Float)

/** Current video surface size and local mirror zoom/pan state. */
data class MirrorViewport(
    val width: Float,
    val height: Float,
    val zoom: Float,
    val panX: Float,
    val panY: Float,
)

enum class ThreeFingerGesture {
    WORKSPACE_PREV,
    WORKSPACE_NEXT,
    SWIPE_UP,
    SWIPE_DOWN,
}

sealed interface MirrorGestureAction {
    /** Remote touchscreen frame; an empty list lifts all contacts. */
    data class RemoteTouches(val fingers: List<Triple<Int, Float, Float>>) : MirrorGestureAction

    /** Updated local mirror zoom and pan. */
    data class Transform(val zoom: Float, val panX: Float, val panY: Float) : MirrorGestureAction

    /** Haptic tick when a 3-finger gesture reaches its commit threshold or 4-finger drag engages. */
    data object HapticThreshold : MirrorGestureAction

    /** Committed 3-finger action, emitted once when all fingers lift. */
    data class TriggerThreeFinger(val gesture: ThreeFingerGesture) : MirrorGestureAction

    /** 4-finger floating-window drag lifecycle (accumulated normalized delta). */
    data object WindowDragStart : MirrorGestureAction
    data class WindowDragMove(val dxNorm: Float, val dyNorm: Float) : MirrorGestureAction
    data object WindowDragEnd : MirrorGestureAction
}

/**
 * Pure gesture recognizer for direct-touch Mirror mode.
 *
 * Holds the first contact for a short formation window ([gestureFormationMs]) so multi-finger
 * gestures (2-finger zoom/pan, 3-finger workspace/launcher swipes, 4-finger sequences) never
 * leak a stray click or jump zoom when fingers land one by one.
 */
class MirrorGestureRecognizer(
    private val touchSlopPx: Float,
    private val threeFingerThresholdPx: Float,
    private val gestureFormationMs: Long = 50L,
    private val dominantAxisRatio: Float = 1.5f,
    private val zoomSlopPx: Float = touchSlopPx,
) {
    private enum class Phase {
        IDLE,
        PENDING_SINGLE,
        SINGLE_REMOTE,
        MULTI_UNDECIDED,
        ZOOM_PAN,
        THREE_FINGER,
        FOUR_FINGER_DRAG,
        FIVE_PLUS_HOLD,
    }

    private var phase = Phase.IDLE

    // Single-finger tracking.
    private var primaryId = -1L
    private var primaryDownX = 0f
    private var primaryDownY = 0f
    private var primaryLastX = 0f
    private var primaryLastY = 0f
    private var primaryDownMs = 0L
    private var singleDragged = false

    // Multi-finger origin & incremental tracking.
    private var originCount = 0
    private var maxCount = 0
    private var originCentroidX = 0f
    private var originCentroidY = 0f
    private var originSpan = 0f
    private var prevCount = 0
    private var prevCentroidX = 0f
    private var prevCentroidY = 0f
    private var prevSpan = 0f
    private var armedThreeFinger: ThreeFingerGesture? = null

    /** Remaining ms until a pending single contact commits as a remote touch, or 0 if none. */
    fun formationRemainingMs(nowMs: Long): Long {
        if (phase != Phase.PENDING_SINGLE) return 0L
        return (primaryDownMs + gestureFormationMs - nowMs).coerceAtLeast(0L)
    }

    val isWaitingForFormation: Boolean
        get() = phase == Phase.PENDING_SINGLE

    fun onFormationTimeout(uptimeMs: Long, viewport: MirrorViewport): List<MirrorGestureAction> {
        if (phase != Phase.PENDING_SINGLE) return emptyList()
        if (uptimeMs - primaryDownMs < gestureFormationMs) return emptyList()
        phase = Phase.SINGLE_REMOTE
        singleDragged = false
        return listOf(remoteSingle(primaryLastX, primaryLastY, viewport))
    }

    fun onPointers(
        pointers: List<MirrorPointer>,
        uptimeMs: Long,
        viewport: MirrorViewport,
    ): List<MirrorGestureAction> {
        if (pointers.isEmpty()) return onAllUp(viewport)

        return when (phase) {
            Phase.IDLE -> {
                if (pointers.size == 1) {
                    val p = pointers[0]
                    phase = Phase.PENDING_SINGLE
                    primaryId = p.id
                    primaryDownX = p.x
                    primaryDownY = p.y
                    primaryLastX = p.x
                    primaryLastY = p.y
                    primaryDownMs = uptimeMs
                    singleDragged = false
                    emptyList()
                } else {
                    enterMulti(pointers)
                    emptyList()
                }
            }

            Phase.PENDING_SINGLE -> {
                if (pointers.size >= 2) {
                    // Multi-touch formed before remote down was ever sent: zero residual click.
                    enterMulti(pointers)
                    emptyList()
                } else {
                    val p = pointers[0]
                    if (p.id != primaryId) {
                        primaryId = p.id
                        primaryDownX = p.x
                        primaryDownY = p.y
                        primaryDownMs = uptimeMs
                    }
                    primaryLastX = p.x
                    primaryLastY = p.y
                    val moved = hypot(p.x - primaryDownX, p.y - primaryDownY)
                    if (moved > touchSlopPx) {
                        phase = Phase.SINGLE_REMOTE
                        singleDragged = true
                        listOf(remoteSingle(p.x, p.y, viewport))
                    } else if (uptimeMs - primaryDownMs >= gestureFormationMs) {
                        phase = Phase.SINGLE_REMOTE
                        singleDragged = false
                        listOf(remoteSingle(p.x, p.y, viewport))
                    } else {
                        emptyList()
                    }
                }
            }

            Phase.SINGLE_REMOTE -> {
                if (pointers.size >= 2 && !singleDragged) {
                    // Stationary press joined by a second finger: lift remote touch and enter multi.
                    enterMulti(pointers)
                    listOf(MirrorGestureAction.RemoteTouches(emptyList()))
                } else {
                    // Once a remote drag has started, never reclassify it on stray extra fingers.
                    val p = pointers.firstOrNull { it.id == primaryId } ?: pointers[0]
                    primaryId = p.id
                    primaryLastX = p.x
                    primaryLastY = p.y
                    if (!singleDragged && hypot(p.x - primaryDownX, p.y - primaryDownY) > touchSlopPx) {
                        singleDragged = true
                    }
                    listOf(remoteSingle(p.x, p.y, viewport))
                }
            }

            Phase.MULTI_UNDECIDED -> handleMultiUndecided(pointers, viewport)
            Phase.ZOOM_PAN -> handleZoomPan(pointers, viewport)
            Phase.THREE_FINGER -> handleThreeFinger(pointers)
            Phase.FOUR_FINGER_DRAG -> handleFourFingerDrag(pointers, viewport)
            Phase.FIVE_PLUS_HOLD -> emptyList()
        }
    }

    /** Cancels any active gesture (focus loss, output change, session end, PC lock). */
    fun cancel(): List<MirrorGestureAction> {
        val out = when (phase) {
            Phase.SINGLE_REMOTE -> listOf(MirrorGestureAction.RemoteTouches(emptyList()))
            Phase.FOUR_FINGER_DRAG -> listOf(MirrorGestureAction.WindowDragEnd)
            else -> emptyList()
        }
        reset()
        return out
    }

    private fun onAllUp(viewport: MirrorViewport): List<MirrorGestureAction> {
        val actions = when (phase) {
            Phase.PENDING_SINGLE -> {
                // Quick tap: send remote down and up in order.
                listOf(
                    remoteSingle(primaryLastX, primaryLastY, viewport),
                    MirrorGestureAction.RemoteTouches(emptyList()),
                )
            }
            Phase.SINGLE_REMOTE -> listOf(MirrorGestureAction.RemoteTouches(emptyList()))
            Phase.THREE_FINGER -> armedThreeFinger?.let { listOf(MirrorGestureAction.TriggerThreeFinger(it)) } ?: emptyList()
            Phase.FOUR_FINGER_DRAG -> listOf(MirrorGestureAction.WindowDragEnd)
            else -> emptyList()
        }
        reset()
        return actions
    }

    private fun enterMulti(pointers: List<MirrorPointer>) {
        phase = if (pointers.size >= 5) Phase.FIVE_PLUS_HOLD else Phase.MULTI_UNDECIDED
        maxCount = pointers.size
        resetOrigin(pointers)
        armedThreeFinger = null
    }

    private fun resetOrigin(pointers: List<MirrorPointer>) {
        val (cx, cy) = centroid(pointers)
        val sp = span(pointers, cx, cy)
        originCount = pointers.size
        originCentroidX = cx
        originCentroidY = cy
        originSpan = sp
        prevCount = pointers.size
        prevCentroidX = cx
        prevCentroidY = cy
        prevSpan = sp
    }

    private fun handleMultiUndecided(
        pointers: List<MirrorPointer>,
        viewport: MirrorViewport,
    ): List<MirrorGestureAction> {
        if (pointers.size > maxCount) maxCount = pointers.size
        if (pointers.size >= 5 || maxCount >= 5) {
            phase = Phase.FIVE_PLUS_HOLD
            return emptyList()
        }
        if (pointers.size != originCount) {
            // Finger count changed (e.g. 2 -> 3 -> 4 or 3 -> 2): recalculate origin to prevent jumps.
            resetOrigin(pointers)
            return emptyList()
        }

        val (cx, cy) = centroid(pointers)
        val dx = cx - originCentroidX
        val dy = cy - originCentroidY
        val moved = hypot(dx, dy)

        if (pointers.size == 2 && maxCount == 2) {
            val sp = span(pointers, cx, cy)
            val spanDelta = abs(sp - originSpan)
            if (spanDelta > zoomSlopPx * 0.5f || moved > touchSlopPx) {
                phase = Phase.ZOOM_PAN
                // Start incremental transform from current sample so locking causes zero jump.
                prevCount = 2
                prevCentroidX = cx
                prevCentroidY = cy
                prevSpan = sp
                return emptyList()
            }
        } else if (pointers.size == 3 && maxCount == 3) {
            if (moved > touchSlopPx) {
                phase = Phase.THREE_FINGER
                return evaluateThreeFinger(dx, dy)
            }
        } else if (pointers.size == 4 && maxCount == 4) {
            if (moved > touchSlopPx) {
                phase = Phase.FOUR_FINGER_DRAG
                val scaleX = (viewport.width * viewport.zoom).coerceAtLeast(1f)
                val scaleY = (viewport.height * viewport.zoom).coerceAtLeast(1f)
                return listOf(
                    MirrorGestureAction.HapticThreshold,
                    MirrorGestureAction.WindowDragStart,
                    MirrorGestureAction.WindowDragMove(dx / scaleX, dy / scaleY),
                )
            }
        }
        return emptyList()
    }

    private fun handleZoomPan(
        pointers: List<MirrorPointer>,
        viewport: MirrorViewport,
    ): List<MirrorGestureAction> {
        if (pointers.size != 2) {
            // Finger count changed mid-zoom (e.g. 2 -> 3 or 2 -> 1): pause transform without jumping.
            prevCount = pointers.size
            return emptyList()
        }
        val (cx, cy) = centroid(pointers)
        val sp = span(pointers, cx, cy)
        if (prevCount != 2) {
            prevCount = 2
            prevCentroidX = cx
            prevCentroidY = cy
            prevSpan = sp
            return emptyList()
        }

        val zoomChange = if (prevSpan > 1f && sp > 1f) sp / prevSpan else 1f
        val panChangeX = cx - prevCentroidX
        val panChangeY = cy - prevCentroidY
        prevCentroidX = cx
        prevCentroidY = cy
        prevSpan = sp

        if (zoomChange == 1f && panChangeX == 0f && panChangeY == 0f) return emptyList()

        val prevZoom = viewport.zoom.coerceAtLeast(1f)
        val nextZoom = (prevZoom * zoomChange).coerceIn(1f, 4f)
        val ratio = nextZoom / prevZoom
        val halfW = viewport.width / 2f
        val halfH = viewport.height / 2f

        val finalZoom = if (nextZoom <= 1.001f) 1f else nextZoom
        val rawPanX = if (finalZoom <= 1f) 0f else viewport.panX * ratio + panChangeX + (cx - halfW) * (1f - ratio)
        val rawPanY = if (finalZoom <= 1f) 0f else viewport.panY * ratio + panChangeY + (cy - halfH) * (1f - ratio)
        val (clampedX, clampedY) = clampPan(rawPanX, rawPanY, finalZoom, viewport.width, viewport.height)
        return listOf(MirrorGestureAction.Transform(finalZoom, clampedX, clampedY))
    }

    private fun handleThreeFinger(pointers: List<MirrorPointer>): List<MirrorGestureAction> {
        // Hold the latched armed gesture while fingers lift one by one (3 -> 2 -> 1 -> 0).
        if (pointers.size != 3) return emptyList()
        val (cx, cy) = centroid(pointers)
        return evaluateThreeFinger(cx - originCentroidX, cy - originCentroidY)
    }

    private fun handleFourFingerDrag(
        pointers: List<MirrorPointer>,
        viewport: MirrorViewport,
    ): List<MirrorGestureAction> {
        if (pointers.size != 4) return emptyList()
        val (cx, cy) = centroid(pointers)
        val scaleX = (viewport.width * viewport.zoom).coerceAtLeast(1f)
        val scaleY = (viewport.height * viewport.zoom).coerceAtLeast(1f)
        return listOf(
            MirrorGestureAction.WindowDragMove(
                (cx - originCentroidX) / scaleX,
                (cy - originCentroidY) / scaleY,
            ),
        )
    }

    private fun evaluateThreeFinger(dx: Float, dy: Float): List<MirrorGestureAction> {
        val absX = abs(dx)
        val absY = abs(dy)
        val next = when {
            absX >= threeFingerThresholdPx && absX >= absY * dominantAxisRatio -> {
                if (dx < 0f) ThreeFingerGesture.WORKSPACE_NEXT else ThreeFingerGesture.WORKSPACE_PREV
            }
            dy <= -threeFingerThresholdPx && absY >= absX * dominantAxisRatio -> {
                ThreeFingerGesture.SWIPE_UP
            }
            dy >= threeFingerThresholdPx && absY >= absX * dominantAxisRatio -> {
                ThreeFingerGesture.SWIPE_DOWN
            }
            else -> null
        }
        val prev = armedThreeFinger
        armedThreeFinger = next
        return if (next != null && next != prev) {
            listOf(MirrorGestureAction.HapticThreshold)
        } else {
            emptyList()
        }
    }

    private fun remoteSingle(x: Float, y: Float, viewport: MirrorViewport): MirrorGestureAction.RemoteTouches {
        val w = viewport.width.coerceAtLeast(1f)
        val h = viewport.height.coerceAtLeast(1f)
        val u = if (viewport.zoom > 1f) {
            (0.5f + (x - w / 2f - viewport.panX) / (w * viewport.zoom)).coerceIn(0f, 1f)
        } else {
            (x / w).coerceIn(0f, 1f)
        }
        val v = if (viewport.zoom > 1f) {
            (0.5f + (y - h / 2f - viewport.panY) / (h * viewport.zoom)).coerceIn(0f, 1f)
        } else {
            (y / h).coerceIn(0f, 1f)
        }
        return MirrorGestureAction.RemoteTouches(listOf(Triple(0, u, v)))
    }

    private fun reset() {
        phase = Phase.IDLE
        primaryId = -1L
        singleDragged = false
        originCount = 0
        maxCount = 0
        prevCount = 0
        armedThreeFinger = null
    }

    companion object {
        fun clampPan(panX: Float, panY: Float, zoom: Float, width: Float, height: Float): Pair<Float, Float> {
            if (zoom <= 1f || width <= 0f || height <= 0f) return 0f to 0f
            val maxX = width * (zoom - 1f) / 2f
            val maxY = height * (zoom - 1f) / 2f
            return panX.coerceIn(-maxX, maxX) to panY.coerceIn(-maxY, maxY)
        }

        private fun centroid(pointers: List<MirrorPointer>): Pair<Float, Float> {
            var sx = 0f
            var sy = 0f
            for (p in pointers) {
                sx += p.x
                sy += p.y
            }
            val n = pointers.size.toFloat()
            return (sx / n) to (sy / n)
        }

        private fun span(pointers: List<MirrorPointer>, cx: Float, cy: Float): Float {
            if (pointers.size < 2) return 0f
            var sum = 0f
            for (p in pointers) {
                sum += hypot(p.x - cx, p.y - cy)
            }
            return sum / pointers.size.toFloat() * 2f
        }
    }
}
