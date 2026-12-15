package com.oea.launcher.miniapps

import kotlin.math.roundToInt

internal data class OeaVipVideoSize(val width: Int, val height: Int)

/**
 * Pure, fail-closed video sizing evaluated with a fresh snapshot inside the UI
 * runnable. openEntry() may have reset videoWidth/videoHeight to zero after the
 * runnable was posted; rounding a scale computed from that torn state used to
 * throw "Cannot round NaN value" on Home's main thread.
 */
internal fun oeaVipVideoSize(
    frameWidth: Int,
    frameHeight: Int,
    videoWidth: Int,
    videoHeight: Int,
    aspect: OeaVipStore.Aspect
): OeaVipVideoSize? {
    if (frameWidth <= 0 || frameHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return null
    if (aspect == OeaVipStore.Aspect.STRETCH) return OeaVipVideoSize(frameWidth, frameHeight)

    fun dimension(value: Double): Int? {
        if (!value.isFinite() || value <= 0.0 || value > Int.MAX_VALUE.toDouble()) return null
        return value.roundToInt().takeIf { it > 0 }
    }

    val forcedAspect = when (aspect) {
        OeaVipStore.Aspect.SIXTEEN_NINE -> 16.0 / 9.0
        OeaVipStore.Aspect.FOUR_THREE -> 4.0 / 3.0
        else -> null
    }
    if (forcedAspect != null) {
        if (!forcedAspect.isFinite() || forcedAspect <= 0.0) return null
        val byHeight = frameWidth.toDouble() / forcedAspect
        return if (byHeight <= frameHeight.toDouble()) {
            dimension(byHeight)?.let { OeaVipVideoSize(frameWidth, it) }
        } else {
            dimension(frameHeight.toDouble() * forcedAspect)?.let { OeaVipVideoSize(it, frameHeight) }
        }
    }

    val widthScale = frameWidth.toDouble() / videoWidth.toDouble()
    val heightScale = frameHeight.toDouble() / videoHeight.toDouble()
    val scale = when (aspect) {
        OeaVipStore.Aspect.FILL -> maxOf(widthScale, heightScale)
        else -> minOf(widthScale, heightScale)
    }
    if (!scale.isFinite() || scale <= 0.0) return null
    val width = dimension(videoWidth.toDouble() * scale) ?: return null
    val height = dimension(videoHeight.toDouble() * scale) ?: return null
    return OeaVipVideoSize(width, height)
}
