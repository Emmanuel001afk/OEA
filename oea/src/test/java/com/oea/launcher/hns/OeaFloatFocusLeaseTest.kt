package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaFloatFocusLeaseTest {
    @Test
    fun openingAndBubbleRestoreLeaveFocusWithPhone() {
        val lease = OeaFloatFocusLease()
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.state)
        assertFalse(lease.state.borrowsFocus)
        // Minimise and restore both use release(), never an implicit focus grant.
        val tap = lease.onContentTouch()
        assertEquals(OeaFloatFocusLease.State.TYPING, lease.complete(tap, true))
        assertTrue(lease.release())
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.state)
        assertFalse(lease.release())
    }

    @Test
    fun isolatedFirstFrameCannotBypassPr284WithEmbeddedFocus() {
        assertFalse(shouldGrantEmbeddedWindowFocus(overlayInputMode = true, hostResumed = true, leaseRequested = false))
        assertTrue(shouldGrantEmbeddedWindowFocus(overlayInputMode = true, hostResumed = true, leaseRequested = true))
        assertFalse(shouldGrantEmbeddedWindowFocus(overlayInputMode = true, hostResumed = false, leaseRequested = true))
        // Split and full-screen Activities retain their existing focus behavior.
        assertTrue(shouldGrantEmbeddedWindowFocus(overlayInputMode = false, hostResumed = true, leaseRequested = false))
    }

    @Test
    fun onlyAnActiveEditorTurnsAContentTapIntoTyping() {
        val editor = OeaFloatFocusLease()
        val editorTap = editor.onContentTouch()
        assertTrue(editor.isCurrent(editorTap))
        assertEquals(OeaFloatFocusLease.State.TYPING, editor.complete(editorTap, true))

        val page = OeaFloatFocusLease()
        val pageTap = page.onContentTouch()
        assertEquals(OeaFloatFocusLease.State.PHONE, page.complete(pageTap, false))
        assertFalse(page.state.borrowsFocus)
    }

    @Test
    fun lateReplyFromPreviousTapCannotStealFocusBack() {
        val lease = OeaFloatFocusLease()
        val first = lease.onContentTouch()
        val second = lease.onContentTouch()
        assertNotEquals(first, second)
        assertNull(lease.complete(first, true))
        assertTrue(lease.isCurrent(second))
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.complete(second, false))
    }

    @Test
    fun outsideTouchScrollDragAndTaskFocusLossInvalidateReply() {
        repeat(4) {
            val lease = OeaFloatFocusLease()
            val pending = lease.onContentTouch()
            assertTrue(lease.release())
            assertNull(lease.complete(pending, true))
            assertNull(lease.expire(pending))
            assertEquals(OeaFloatFocusLease.State.PHONE, lease.state)
        }
    }

    @Test
    fun deadlineExpiresOnlyItsOwnGeneration() {
        val lease = OeaFloatFocusLease()
        val old = lease.onContentTouch()
        val current = lease.onContentTouch()
        assertNull(lease.expire(old))
        assertTrue(lease.isCurrent(current))
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.expire(current))
        assertNull(lease.complete(current, true))
    }

    @Test
    fun heldEditorIsRevalidatedAndWedgedGuestLosesFocus() {
        val lease = OeaFloatFocusLease()
        val tap = lease.onContentTouch()
        lease.complete(tap, true)
        val check = lease.beginRevalidation()!!
        assertNull(lease.beginRevalidation())
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.expire(check))
        assertFalse(lease.state.borrowsFocus)
    }

    @Test
    fun blurredEditorAndStaleRevalidationBothFailClosed() {
        val lease = OeaFloatFocusLease()
        lease.complete(lease.onContentTouch(), true)
        val check = lease.beginRevalidation()!!
        val newTap = lease.onContentTouch()
        assertNull(lease.complete(check, true))
        assertTrue(lease.isCurrent(newTap))
        lease.complete(newTap, true)
        val blurred = lease.beginRevalidation()!!
        assertEquals(OeaFloatFocusLease.State.PHONE, lease.complete(blurred, false))
    }

    @Test
    fun releasedGenerationsNeverReuseTheUnusedZeroToken() {
        val lease = OeaFloatFocusLease()
        repeat(100) {
            val token = lease.onContentTouch()
            assertNotEquals(0L, token)
            lease.release()
        }
    }
}
