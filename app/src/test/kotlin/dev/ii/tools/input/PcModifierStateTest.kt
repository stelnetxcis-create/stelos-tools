package dev.ii.tools.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcModifierStateTest {
    @Test
    fun tapArmsModifierForSingleKeyThenClears() {
        val state = PcModifierState()
        state.onModifierDown("ctrl")
        state.onModifierUp("ctrl")
        state.onModifierDown("shift")
        state.onModifierUp("shift")

        assertEquals(setOf("ctrl", "shift"), state.armed)
        assertEquals(setOf("ctrl", "shift"), state.effective)

        val mods1 = state.consumeForKey()
        assertEquals(setOf("ctrl", "shift"), mods1.toSet())
        assertTrue(state.armed.isEmpty())
        assertTrue(state.effective.isEmpty())

        // Next key has no modifiers.
        assertTrue(state.consumeForKey().isEmpty())
    }

    @Test
    fun secondTapUnarmsModifier() {
        val state = PcModifierState()
        state.onModifierDown("super")
        state.onModifierUp("super")
        assertEquals(setOf("super"), state.armed)

        state.onModifierDown("super")
        state.onModifierUp("super")
        assertTrue(state.armed.isEmpty())
    }

    @Test
    fun holdAllowsRepeatedCombosAndLeavesInactiveOnRelease() {
        val state = PcModifierState()
        state.onModifierDown("alt")
        assertEquals(setOf("alt"), state.held)

        assertEquals(listOf("alt"), state.consumeForKey())
        assertEquals(listOf("alt"), state.consumeForKey())
        assertEquals(setOf("alt"), state.held)

        // Lifting after use must NOT leave Alt armed.
        state.onModifierUp("alt")
        assertTrue(state.held.isEmpty())
        assertTrue(state.armed.isEmpty())
        assertTrue(state.effective.isEmpty())
    }

    @Test
    fun clearAllDropsBothArmedAndHeldModifiers() {
        val state = PcModifierState()
        state.onModifierDown("ctrl")
        state.onModifierUp("ctrl")
        state.onModifierDown("shift")
        assertEquals(setOf("ctrl", "shift"), state.effective)

        state.clearAll()
        assertTrue(state.armed.isEmpty())
        assertTrue(state.held.isEmpty())
        assertTrue(state.effective.isEmpty())
    }

    @Test
    fun shortcutFormattingOrdersModifiersConsistently() {
        assertEquals("Ctrl+Shift+T", PcShortcut.formatCombo("t", listOf("shift", "ctrl")))
        assertEquals("Super+1", PcShortcut.formatCombo("1", listOf("super")))
        assertEquals("Alt+Tab", PcShortcut.formatCombo("Tab", listOf("alt")))
    }
}
