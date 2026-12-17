package dev.ii.tools.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorGesturesTest {
    private val viewport = MirrorViewport(width = 1000f, height = 500f, zoom = 1f, panX = 0f, panY = 0f)

    private fun recognizer() = MirrorGestureRecognizer(
        touchSlopPx = 16f,
        threeFingerThresholdPx = 96f,
        gestureFormationMs = 50L,
        dominantAxisRatio = 1.5f,
    )

    @Test
    fun quickTapSendsDownThenUpInOrder() {
        val r = recognizer()
        assertTrue(r.onPointers(listOf(MirrorPointer(1, 500f, 250f)), 0L, viewport).isEmpty())
        val up = r.onPointers(emptyList(), 25L, viewport)
        assertEquals(2, up.size)
        val down = up[0] as MirrorGestureAction.RemoteTouches
        assertEquals(1, down.fingers.size)
        assertEquals(0.5f, down.fingers[0].second, 1e-4f)
        assertEquals(0.5f, down.fingers[0].third, 1e-4f)
        val release = up[1] as MirrorGestureAction.RemoteTouches
        assertTrue(release.fingers.isEmpty())
    }

    @Test
    fun singleFingerDragReleasesImmediatelyAndNeverReclassifies() {
        val r = recognizer()
        assertTrue(r.onPointers(listOf(MirrorPointer(1, 100f, 100f)), 0L, viewport).isEmpty())
        val drag = r.onPointers(listOf(MirrorPointer(1, 130f, 100f)), 10L, viewport)
        assertEquals(1, drag.size)
        assertTrue(drag[0] is MirrorGestureAction.RemoteTouches)

        // Second finger lands mid-drag: must stay remote drag, no zoom or 3-finger.
        val extra = r.onPointers(
            listOf(MirrorPointer(1, 160f, 100f), MirrorPointer(2, 400f, 200f)),
            20L,
            viewport,
        )
        assertEquals(1, extra.size)
        val remote = extra[0] as MirrorGestureAction.RemoteTouches
        assertEquals(0.16f, remote.fingers[0].second, 1e-4f)
    }

    @Test
    fun formationTimeoutCommitsRemoteTouch() {
        val r = recognizer()
        assertTrue(r.onPointers(listOf(MirrorPointer(1, 200f, 250f)), 100L, viewport).isEmpty())
        assertEquals(50L, r.formationRemainingMs(100L))
        assertTrue(r.onFormationTimeout(130L, viewport).isEmpty())
        val committed = r.onFormationTimeout(150L, viewport)
        assertEquals(1, committed.size)
        assertTrue(committed[0] is MirrorGestureAction.RemoteTouches)
        val up = r.onPointers(emptyList(), 180L, viewport)
        assertEquals(listOf(MirrorGestureAction.RemoteTouches(emptyList())), up)
    }

    @Test
    fun threeFingerSwipeLeftSwitchesToNextWorkspaceWithNoResidualClickOrZoom() {
        val r = recognizer()
        val all = mutableListOf<MirrorGestureAction>()
        // Sequential landing 1 -> 2 -> 3 within formation window.
        all += r.onPointers(listOf(MirrorPointer(1, 500f, 250f)), 0L, viewport)
        all += r.onPointers(listOf(MirrorPointer(1, 500f, 250f), MirrorPointer(2, 540f, 250f)), 15L, viewport)
        all += r.onPointers(
            listOf(MirrorPointer(1, 500f, 250f), MirrorPointer(2, 540f, 250f), MirrorPointer(3, 580f, 250f)),
            30L,
            viewport,
        )
        // Swipe left by 120 px (> 96 px threshold).
        all += r.onPointers(
            listOf(MirrorPointer(1, 380f, 250f), MirrorPointer(2, 420f, 250f), MirrorPointer(3, 460f, 250f)),
            80L,
            viewport,
        )
        // Sequential lift 3 -> 2 -> 1 -> 0.
        all += r.onPointers(listOf(MirrorPointer(1, 380f, 250f), MirrorPointer(2, 420f, 250f)), 90L, viewport)
        all += r.onPointers(listOf(MirrorPointer(1, 380f, 250f)), 95L, viewport)
        all += r.onPointers(emptyList(), 100L, viewport)

        assertTrue(all.none { it is MirrorGestureAction.RemoteTouches })
        assertTrue(all.none { it is MirrorGestureAction.Transform })
        assertEquals(
            listOf(
                MirrorGestureAction.HapticThreshold,
                MirrorGestureAction.TriggerThreeFinger(ThreeFingerGesture.WORKSPACE_NEXT),
            ),
            all,
        )
    }

    @Test
    fun threeFingerSwipeUpOpensLauncherAndRetreatCancelsIt() {
        val r = recognizer()
        r.onPointers(
            listOf(MirrorPointer(1, 400f, 300f), MirrorPointer(2, 450f, 300f), MirrorPointer(3, 500f, 300f)),
            0L,
            viewport,
        )
        // Cross threshold up.
        val armed = r.onPointers(
            listOf(MirrorPointer(1, 400f, 180f), MirrorPointer(2, 450f, 180f), MirrorPointer(3, 500f, 180f)),
            40L,
            viewport,
        )
        assertEquals(listOf(MirrorGestureAction.HapticThreshold), armed)
        // Retreat back toward origin -> releasing must NOT trigger.
        r.onPointers(
            listOf(MirrorPointer(1, 400f, 270f), MirrorPointer(2, 450f, 270f), MirrorPointer(3, 500f, 270f)),
            80L,
            viewport,
        )
        assertTrue(r.onPointers(emptyList(), 100L, viewport).isEmpty())

        // Now complete a full swipe up without retreating.
        r.onPointers(
            listOf(MirrorPointer(1, 400f, 300f), MirrorPointer(2, 450f, 300f), MirrorPointer(3, 500f, 300f)),
            200L,
            viewport,
        )
        val armed2 = r.onPointers(
            listOf(MirrorPointer(1, 400f, 170f), MirrorPointer(2, 450f, 170f), MirrorPointer(3, 500f, 170f)),
            240L,
            viewport,
        )
        assertEquals(listOf(MirrorGestureAction.HapticThreshold), armed2)
        val fired = r.onPointers(emptyList(), 260L, viewport)
        assertEquals(listOf(MirrorGestureAction.TriggerThreeFinger(ThreeFingerGesture.SWIPE_UP)), fired)

        // Swipe down triggers SWIPE_DOWN (close App Drawer or open Dashboard).
        r.onPointers(
            listOf(MirrorPointer(1, 400f, 150f), MirrorPointer(2, 450f, 150f), MirrorPointer(3, 500f, 150f)),
            300L,
            viewport,
        )
        val armedDown = r.onPointers(
            listOf(MirrorPointer(1, 400f, 280f), MirrorPointer(2, 450f, 280f), MirrorPointer(3, 500f, 280f)),
            340L,
            viewport,
        )
        assertEquals(listOf(MirrorGestureAction.HapticThreshold), armedDown)
        val firedDown = r.onPointers(emptyList(), 360L, viewport)
        assertEquals(listOf(MirrorGestureAction.TriggerThreeFinger(ThreeFingerGesture.SWIPE_DOWN)), firedDown)
    }

    @Test
    fun oneToTwoToThreeToFourSequenceDragsWindowWithNoClickNoZoomNoThreeFinger() {
        val r = recognizer()
        val all = mutableListOf<MirrorGestureAction>()
        all += r.onPointers(listOf(MirrorPointer(1, 300f, 250f)), 0L, viewport)
        all += r.onPointers(listOf(MirrorPointer(1, 300f, 250f), MirrorPointer(2, 400f, 250f)), 10L, viewport)
        all += r.onPointers(
            listOf(MirrorPointer(1, 300f, 250f), MirrorPointer(2, 400f, 250f), MirrorPointer(3, 500f, 250f)),
            20L,
            viewport,
        )
        all += r.onPointers(
            listOf(
                MirrorPointer(1, 300f, 250f),
                MirrorPointer(2, 400f, 250f),
                MirrorPointer(3, 500f, 250f),
                MirrorPointer(4, 600f, 250f),
            ),
            30L,
            viewport,
        )
        // Drag 4 fingers left by 200 px, then lift 4 -> 3 -> 2 -> 1 -> 0.
        all += r.onPointers(
            listOf(
                MirrorPointer(1, 100f, 250f),
                MirrorPointer(2, 200f, 250f),
                MirrorPointer(3, 300f, 250f),
                MirrorPointer(4, 400f, 250f),
            ),
            80L,
            viewport,
        )
        all += r.onPointers(
            listOf(MirrorPointer(1, 100f, 250f), MirrorPointer(2, 200f, 250f), MirrorPointer(3, 300f, 250f)),
            90L,
            viewport,
        )
        all += r.onPointers(listOf(MirrorPointer(1, 100f, 250f), MirrorPointer(2, 200f, 250f)), 100L, viewport)
        all += r.onPointers(listOf(MirrorPointer(1, 100f, 250f)), 110L, viewport)
        all += r.onPointers(emptyList(), 120L, viewport)

        assertTrue(all.none { it is MirrorGestureAction.RemoteTouches })
        assertTrue(all.none { it is MirrorGestureAction.Transform })
        assertTrue(all.none { it is MirrorGestureAction.TriggerThreeFinger })
        assertEquals(
            listOf(
                MirrorGestureAction.HapticThreshold,
                MirrorGestureAction.WindowDragStart,
                MirrorGestureAction.WindowDragMove(-0.2f, 0f),
                MirrorGestureAction.WindowDragEnd,
            ),
            all,
        )
    }

    @Test
    fun twoFingerPinchZoomsSmoothlyWithoutInitialJump() {
        val r = recognizer()
        var vp = viewport
        // Land 2 fingers at span 200 px.
        assertTrue(
            r.onPointers(listOf(MirrorPointer(1, 400f, 250f), MirrorPointer(2, 600f, 250f)), 0L, vp).isEmpty(),
        )
        // Spread past zoom slop (span 240 px): locks ZOOM_PAN without jumping.
        assertTrue(
            r.onPointers(listOf(MirrorPointer(1, 380f, 250f), MirrorPointer(2, 620f, 250f)), 20L, vp).isEmpty(),
        )
        // Double span from 240 -> 480 px: zoom should become ~2.0.
        val actions = r.onPointers(listOf(MirrorPointer(1, 260f, 250f), MirrorPointer(2, 740f, 250f)), 40L, vp)
        assertEquals(1, actions.size)
        val t = actions[0] as MirrorGestureAction.Transform
        assertEquals(2.0f, t.zoom, 0.01f)
        vp = vp.copy(zoom = t.zoom, panX = t.panX, panY = t.panY)

        // Lifting one finger mid-zoom must not jump pan/zoom.
        assertTrue(r.onPointers(listOf(MirrorPointer(1, 260f, 250f)), 60L, vp).isEmpty())
        assertTrue(r.onPointers(emptyList(), 80L, vp).isEmpty())
    }

    @Test
    fun cancelReleasesActiveRemoteTouchAndDropsArmedThreeFinger() {
        val r = recognizer()
        r.onPointers(listOf(MirrorPointer(1, 200f, 200f)), 0L, viewport)
        r.onFormationTimeout(60L, viewport)
        assertEquals(listOf(MirrorGestureAction.RemoteTouches(emptyList())), r.cancel())

        r.onPointers(
            listOf(MirrorPointer(1, 400f, 300f), MirrorPointer(2, 450f, 300f), MirrorPointer(3, 500f, 300f)),
            100L,
            viewport,
        )
        r.onPointers(
            listOf(MirrorPointer(1, 400f, 150f), MirrorPointer(2, 450f, 150f), MirrorPointer(3, 500f, 150f)),
            140L,
            viewport,
        )
        assertTrue(r.cancel().isEmpty())
        assertTrue(r.onPointers(emptyList(), 160L, viewport).isEmpty())
    }
}
