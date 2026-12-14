package com.oea.launcher.pocket

import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import java.util.concurrent.ConcurrentHashMap

/**
 * Live, non-fault mount evidence included only when the user exports Stability.
 * Black pixels alone are not a crash (dark themes and video surfaces exist), so
 * this records verifiable attach/layout/surface facts instead of guessing.
 */
internal object PocketMountDiagnostics {
    data class Snapshot(
        val label: String,
        val state: String,
        val detail: String,
        val at: Long
    )

    private const val MAX_RECORDS = 16
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    fun note(recordId: String, label: String, state: String, detail: String = "") {
        snapshots[recordId] = Snapshot(
            label.take(80), state.take(80),
            detail.take(POCKET_MOUNT_DIAGNOSTIC_LIMIT), System.currentTimeMillis()
        )
        if (snapshots.size > MAX_RECORDS) {
            snapshots.entries.minByOrNull { it.value.at }?.key?.let(snapshots::remove)
        }
    }

    fun describe(
        root: View,
        activityName: String,
        component: String,
        drawn: Boolean? = null
    ): String {
        var views = 0
        var visibleLeaves = 0
        var surfaces = 0
        var textures = 0
        val interesting = ArrayList<String>()
        fun walk(view: View, depth: Int) {
            views++
            if (view is SurfaceView) {
                surfaces++
                if (interesting.size < 5) interesting += "${view.javaClass.simpleName}(surfaceValid=${view.holder.surface?.isValid == true})"
            }
            if (view is TextureView) {
                textures++
                if (interesting.size < 5) interesting += "${view.javaClass.simpleName}(available=${view.isAvailable})"
            }
            if (view is ViewGroup) {
                if (depth < 3 && interesting.size < 5) {
                    interesting += "${view.javaClass.simpleName}[${view.childCount}]"
                }
                for (index in 0 until view.childCount) walk(view.getChildAt(index), depth + 1)
            } else if (view.visibility == View.VISIBLE && view.alpha > 0f) {
                visibleLeaves++
            }
        }
        runCatching { walk(root, 0) }
        return buildString {
            append("activity=").append(activityName)
            append(" component=").append(component)
            if (drawn != null) append(" preDraw=").append(drawn)
            append(" attached=").append(root.isAttachedToWindow)
            append(" size=").append(root.width).append('x').append(root.height)
            append(" visibility=").append(root.visibility)
            append(" alpha=").append(root.alpha)
            append(" windowToken=").append(root.windowToken != null)
            append(" views=").append(views)
            append(" visibleLeaves=").append(visibleLeaves)
            append(" surfaces=").append(surfaces)
            append(" textures=").append(textures)
            if (interesting.isNotEmpty()) append(" tree=").append(interesting.joinToString("/"))
        }
    }

    fun snapshots(): List<Pair<String, Snapshot>> = snapshots.entries
        .sortedByDescending { it.value.at }.map { it.key to it.value }
}
