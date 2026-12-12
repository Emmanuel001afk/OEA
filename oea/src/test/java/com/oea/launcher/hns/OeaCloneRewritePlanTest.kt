package com.oea.launcher.hns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OeaCloneRewritePlanTest {
    private val plan = OeaCloneRewritePlan(
        oldPackage = "com.whatsapp",
        newPackage = "com.oea.hns.c_test_whatsapp",
        literals = mapOf(
            "com.whatsapp" to "com.oea.hns.c_test_whatsapp",
            "com.whatsapp.fileprovider" to "com.oea.hns.c_test_whatsapp.fileprovider",
            "com.whatsapp.permission.PUSH" to "com.oea.hns.c_test_whatsapp.com.whatsapp.permission.PUSH"
        )
    )

    @Test
    fun exactPackageAuthoritiesUrisAndFileContextsAreRewritten() {
        assertEquals(plan.newPackage, plan.rewriteLiteral("com.whatsapp"))
        assertEquals(plan.newPackage + ".fileprovider", plan.rewriteLiteral("com.whatsapp.fileprovider"))
        assertEquals(
            "content://" + plan.newPackage + ".fileprovider/media/1",
            plan.rewriteLiteral("content://com.whatsapp.fileprovider/media/1")
        )
        assertEquals("/data/user/0/" + plan.newPackage + "/files", plan.rewriteLiteral("/data/user/0/com.whatsapp/files"))
        assertEquals("package:" + plan.newPackage, plan.rewriteLiteral("package:com.whatsapp"))
        assertEquals(
            "https://play.google.com/store/apps/details?id=" + plan.newPackage + "&referrer=com.whatsapp.Main",
            plan.rewriteLiteral("https://play.google.com/store/apps/details?id=com.whatsapp&referrer=com.whatsapp.Main")
        )
        assertNull(plan.rewriteLiteral("/data/user/0/com.whatsapp2/files"))
    }

    @Test
    fun arbitraryPrefixedClassNamesAndDexDescriptorsAreNeverBlindlyRenamed() {
        assertNull(plan.rewriteLiteral("com.whatsapp.MainActivity"))
        assertNull(plan.rewriteLiteral("Lcom/whatsapp/MainActivity;"))
        assertNull(plan.rewriteLiteral("com.whatsapp", protectedClassNames = setOf("com.whatsapp")))
    }

    @Test
    fun descriptorConversionProtectsNormalInnerAndArrayClassNames() {
        assertEquals("com.whatsapp.Main", OeaCloneBinaryRewriter.descriptorClassName("Lcom/whatsapp/Main;"))
        assertEquals("com.whatsapp.Main\$Inner", OeaCloneBinaryRewriter.descriptorClassName("[Lcom/whatsapp/Main\$Inner;"))
        assertNull(OeaCloneBinaryRewriter.descriptorClassName("I"))
        assertNull(OeaCloneBinaryRewriter.descriptorClassName("com/whatsapp/Main"))
    }
}
