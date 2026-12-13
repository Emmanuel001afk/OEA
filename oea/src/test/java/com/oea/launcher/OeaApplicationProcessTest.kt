package com.oea.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OeaApplicationProcessTest {
    @Test
    fun onlyTheDedicatedCloneBuilderSkipsHomeApplicationServices() {
        assertTrue(OeaApplication.isCloneBuildProcess("com.oea.launcher:clone"))
        assertFalse(OeaApplication.isCloneBuildProcess("com.oea.launcher"))
        assertFalse(OeaApplication.isCloneBuildProcess("com.oea.launcher:remote"))
        assertFalse(OeaApplication.isCloneBuildProcess("com.oea.launcher:clone_helper"))
        assertFalse(OeaApplication.isCloneBuildProcess(null))
    }
}
