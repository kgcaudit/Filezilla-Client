package org.filezilla.android.ui

import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The undo notice: how long it stays, what stops its clock, and what it says. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UndoNoticeTest {

    @Test
    fun `the notice goes by itself after its time and that is not an undo`() = runTest {
        val host = SnackbarHostState()
        val pressed = async { host.showUndo("Deleted", "Undo", UNDO_MILLIS) { false } }

        advanceTimeBy(UNDO_MILLIS - 500)
        assertNotNull("still there just before", host.currentSnackbarData)
        advanceTimeBy(1_000)
        runCurrent()

        assertNull(host.currentSnackbarData)
        assertFalse(pressed.await())
    }

    @Test
    fun `the clock stands still while someone is on the notice`() = runTest {
        val host = SnackbarHostState()
        var held = true
        val pressed = async { host.showUndo("Deleted", "Undo", UNDO_MILLIS) { held } }

        advanceTimeBy(UNDO_MILLIS * 4)
        assertNotNull("held, so still there", host.currentSnackbarData)
        held = false
        advanceTimeBy(UNDO_MILLIS + 500)
        runCurrent()

        assertNull(host.currentSnackbarData)
        assertFalse(pressed.await())
    }

    @Test
    fun `waiting behind another notice does not use up the time`() = runTest {
        val host = SnackbarHostState()
        val first = async { host.showSnackbar("Something else", duration = androidx.compose.material3.SnackbarDuration.Indefinite) }
        runCurrent()
        val pressed = async { host.showUndo("Deleted", "Undo", UNDO_MILLIS) { false } }

        advanceTimeBy(UNDO_MILLIS * 2)
        host.currentSnackbarData!!.dismiss()
        first.await()
        advanceTimeBy(UNDO_MILLIS - 500)
        assertEquals("Deleted", host.currentSnackbarData?.visuals?.message)

        host.currentSnackbarData!!.performAction()
        assertTrue(pressed.await())
    }

    @Test
    fun `a long name keeps its ending`() {
        assertEquals("short.txt", shortName("short.txt"))
        val cut = shortName("a very long film title that goes on and on 2026.srt")
        assertEquals(32, cut.length)
        assertTrue(cut.endsWith("2026.srt"))
    }
}
