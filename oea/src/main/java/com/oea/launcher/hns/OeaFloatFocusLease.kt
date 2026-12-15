package com.oea.launcher.hns

/**
 * Home-side state for borrowing overlay focus without stranding the phone.
 *
 * Opening, dragging, resizing and bubble restore leave the window in PHONE.
 * Only a content touch creates a PROBING generation. A reply is accepted only
 * for that exact generation; expiry, scrolling, outside/task-focus loss and
 * close invalidate it before focus is returned to the phone. TYPING is
 * revalidated periodically so a guest that blurs an editor or stops answering
 * cannot retain overlay focus indefinitely.
 */
internal fun shouldGrantEmbeddedWindowFocus(
    overlayInputMode: Boolean,
    hostResumed: Boolean,
    leaseRequested: Boolean
): Boolean = hostResumed && (!overlayInputMode || leaseRequested)

internal class OeaFloatFocusLease {
    enum class State(val borrowsFocus: Boolean) {
        PHONE(false),
        PROBING(true),
        TYPING(true)
    }

    var state: State = State.PHONE
        private set
    var generation: Long = 0L
        private set

    fun onContentTouch(): Long {
        generation = nextGeneration(generation)
        state = State.PROBING
        return generation
    }

    /** Starts a bounded liveness/editor check for an already-held lease. */
    fun beginRevalidation(): Long? {
        if (state != State.TYPING) return null
        generation = nextGeneration(generation)
        state = State.PROBING
        return generation
    }

    /** Returns the new state, or null when the reply belongs to an obsolete gesture. */
    fun complete(token: Long, editorActive: Boolean): State? {
        if (token != generation || state != State.PROBING) return null
        state = if (editorActive) State.TYPING else State.PHONE
        return state
    }

    /** A missing/late guest answer always fails back to the phone, never to a stuck overlay. */
    fun expire(token: Long): State? {
        if (token != generation || state != State.PROBING) return null
        state = State.PHONE
        return state
    }

    /** Returns true only when this transition actually gave up borrowed focus. */
    fun release(): Boolean {
        val borrowed = state.borrowsFocus
        generation = nextGeneration(generation)
        state = State.PHONE
        return borrowed
    }

    fun isCurrent(token: Long): Boolean = token == generation && state == State.PROBING

    private fun nextGeneration(value: Long): Long = if (value == Long.MAX_VALUE) 1L else value + 1L
}
