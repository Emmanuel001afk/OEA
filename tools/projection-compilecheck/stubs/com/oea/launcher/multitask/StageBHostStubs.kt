// Compile-check stubs. NOT part of the app build.
package com.oea.launcher.multitask

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent

class OeaFloatingWindowService {
    companion object {
        fun instance(): AccessibilityService? = null
    }
}

object OeaMultitaskIntents {
    fun resolve(context: Context, packageName: String, className: String?): Intent? = null
    fun record(context: Context, packageName: String, className: String?) = Unit
}
