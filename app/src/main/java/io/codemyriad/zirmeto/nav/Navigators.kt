package io.codemyriad.zirmeto.nav

import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import io.codemyriad.zirmeto.library.LibraryNavigator
import io.codemyriad.zirmeto.note.NoteNavigator
import io.codemyriad.zirmeto.recording.RecordingNavigator
import io.codemyriad.zirmeto.ui.components.NoteBounds

// The navigators that [ZirmetoApp] gives each route: what a screen's "open", "close" and "replace" do to the back
// stack.

/**
 * The Library's navigation: what it opens goes right above it, and the one Recording entry (pop to it when it is in
 * the stack). On a phone only the Library is in the stack while it shows; beside a meeting on a wide window
 * ([ListDetailSceneStrategy]), the new screen takes the right pane's place, as on iPad, instead of stacking on it.
 */
internal fun libraryNavigator(
    backStack: NavBackStack<NavKey>,
    activeRecordingNoteId: () -> String? = { null },
) = object : LibraryNavigator {
    override fun open(key: NavKey) {
        if (backStack.lastOrNull() != key) backStack.replaceWith(backStack.take(1) + key)
    }

    override fun openRecording(returnOnly: Boolean) {
        val activeId = if (returnOnly) activeRecordingNoteId() else null
        if (activeId != null) {
            open(NoteKey(activeId))
        } else {
            backStack.replaceWith(DeepLinks.recording(backStack, returnOnly = returnOnly))
        }
    }
}

/** The Note screen's navigation: back pops it; after Move to trash only the Library stays. */
internal fun noteNavigator(
    backStack: NavBackStack<NavKey>,
    noteBounds: NoteBounds? = null,
    noteId: String? = null,
) = object : NoteNavigator {
    override fun close() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    override fun closeToLibrary() {
        if (noteId != null) noteBounds?.dispose(noteId)
        backStack.replaceWith(listOf(LibraryKey))
    }

    override fun open(key: NavKey) {
        if (backStack.lastOrNull() != key) backStack.add(key)
    }
}

/** The Recording screen's navigation: minimise pops it; Finish puts the note (and Model download) in its place. */
internal fun recordingNavigator(backStack: NavBackStack<NavKey>) = object : RecordingNavigator {
    override fun close() {
        val index = backStack.indexOfLast { it is RecordingKey }
        if (index > 0) backStack.removeAt(index)
    }

    override fun replaceWith(keys: List<NavKey>) {
        val index = backStack.indexOfLast { it is RecordingKey }
        val below = if (index >= 0) backStack.take(index) else backStack.toList()
        backStack.replaceWith(DeepLinks.rooted(below) + keys)
    }
}

/** The navigation of Model download, Settings, Saved voices, Trash and Licenses: push, and back pops [own]. */
internal fun screenNavigator(backStack: NavBackStack<NavKey>, own: NavKey) = object : ScreenNavigator {
    override fun open(key: NavKey) {
        if (backStack.lastOrNull() != key) backStack.add(key)
    }

    override fun close() {
        val index = backStack.lastIndexOf(own)
        if (index > 0) backStack.removeAt(index)
    }
}
