package com.oea.launcher.pocket

import android.content.Context
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Hosts Activity decor as an embedded view, rather than a top-level window.
 * Guest window-attribute updates can assign WindowManager.LayoutParams back to
 * the decor after it was added; FrameLayout requires FrameLayout.LayoutParams.
 * Normalize only direct children carrying window params, not the app's own
 * descendant layout hierarchy or its actual Window attributes.
 */
internal open class PocketDecorFrameLayout(context: Context) : FrameLayout(context) {
    private var reported = false

    private fun normalize(child: View) {
        if (child.layoutParams is WindowManager.LayoutParams) {
            child.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            if (!reported) {
                reported = true
                Log.i("PocketDecor", "Normalized embedded decor window layout parameters")
            }
        }
    }

    private fun normalizeChildren() {
        for (index in 0 until childCount) normalize(getChildAt(index))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        normalizeChildren()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun measureChildWithMargins(
        child: View,
        parentWidthMeasureSpec: Int,
        widthUsed: Int,
        parentHeightMeasureSpec: Int,
        heightUsed: Int
    ) {
        normalize(child)
        super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed)
        // A guest may change its window attributes during its own onMeasure;
        // FrameLayout casts the child's params immediately after this returns.
        normalize(child)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        normalizeChildren()
        super.onLayout(changed, left, top, right, bottom)
    }
}
