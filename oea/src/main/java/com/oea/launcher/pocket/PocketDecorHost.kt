package com.oea.launcher.pocket

import android.content.Context
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/** Hosts one Activity decor as a child rather than as a WindowManager root. */
internal open class PocketDecorHost(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // PhoneWindow normally owns the decor as a WindowManager root. A guest
        // changing window attributes can give that decor WindowManager params
        // again after Pocket has added it to this FrameLayout. FrameLayout's
        // onMeasure casts its direct children's params and would then crash.
        // Only repair our direct decor child, not arbitrary guest descendants
        // or the real SurfaceControlViewHost root/window attributes.
        if (childCount == 1) {
            val decor: View = getChildAt(0)
            if (decor.layoutParams is WindowManager.LayoutParams) {
                decor.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
