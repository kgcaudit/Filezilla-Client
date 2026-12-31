package org.filezilla.android.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What was just deleted from the phone, and the way back.
 *
 * [trashPaths] name the files in the trash, not where they came from: two
 * deletes of one name leave two files there, and an undo has to bring back the
 * one this notice is about.
 */
data class LocalDeletion(val names: List<String>, val trashPaths: List<String>)

/** How long "Undo" stays. `duration.undo` in OLO-Design. */
const val UNDO_MILLIS = 5_000L

/** How often the clock looks up. Short enough that nobody sees the rounding. */
private const val UNDO_TICK_MILLIS = 100L

/**
 * A long file name cut in the middle, so its ending is still there to read --
 * the extension is what tells film.mkv from film.srt.
 */
fun shortName(name: String, max: Int = 32): String {
    if (name.length <= max) return name
    val tail = (max - 1) / 2
    return name.take(max - 1 - tail) + "\u2026" + name.takeLast(tail)
}

/** The undo notice's own words, which is also how its clock knows it is up. */
private class UndoVisuals(
    override val message: String,
    override val actionLabel: String,
) : SnackbarVisuals {
    override val withDismissAction = false

    // Not Short (four seconds) or Long (ten): the clock is [showUndo]'s.
    override val duration = SnackbarDuration.Indefinite
}

/**
 * Whether someone is on the notice: a finger down on it, a pointer over it, or
 * the keyboard on its button. The clock stands still meanwhile, or the button
 * would go away under the hand reaching for it.
 */
class NoticeHold {
    var held by mutableStateOf(false)
        private set
    private var touched = false
    private var hovered = false
    private var focused = false

    private fun settle() {
        held = touched || hovered || focused
    }

    /** A new notice starts unheld; the one before may have gone mid-touch. */
    fun release() {
        touched = false
        hovered = false
        focused = false
        settle()
    }

    fun watch(modifier: Modifier): Modifier = modifier
        .onFocusChanged {
            focused = it.hasFocus
            settle()
        }
        .pointerInput(this) {
            awaitPointerEventScope {
                while (true) {
                    // The first pass, and nothing consumed: this only looks.
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    touched = event.changes.any { it.pressed }
                    when (event.type) {
                        PointerEventType.Enter -> hovered = true
                        PointerEventType.Exit -> hovered = false
                    }
                    settle()
                }
            }
        }
}

/**
 * Shows [message] with an undo button for [millis], not counting the time
 * [held] says someone is on it, and says whether it was pressed.
 *
 * The time counts from when this notice is actually on screen. Snackbars wait
 * for one another, and a clock started on asking could run out behind the one
 * in front.
 */
suspend fun SnackbarHostState.showUndo(
    message: String,
    action: String,
    millis: Long,
    held: () -> Boolean,
): Boolean = coroutineScope {
    val visuals = UndoVisuals(message, action)
    val clock = launch {
        while (currentSnackbarData?.visuals !== visuals) delay(UNDO_TICK_MILLIS)
        var left = millis
        while (left > 0) {
            delay(UNDO_TICK_MILLIS)
            if (!held()) left -= UNDO_TICK_MILLIS
        }
        currentSnackbarData?.takeIf { it.visuals === visuals }?.dismiss()
    }
    val pressed = async { showSnackbar(visuals) }.await() == SnackbarResult.ActionPerformed
    clock.cancel()
    pressed
}
