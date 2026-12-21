package com.oea.launcher.miniapps

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File

/**
 * Reads language tags attached to audio tracks and turns them into a source plan.
 *
 * This only reads container metadata. It does not try to identify speech from the
 * sound; the selected language is handed separately to the speech recognizer.
 */
object OeaCaptionAudio {

    /** Raw audio-track metadata tags, in the order the extractor exposes them. */
    fun languages(context: Context, uri: Uri?, path: String?): List<String> {
        val fromExtractor = uri?.let { extractorLanguages(context.applicationContext, it) }.orEmpty()
        // MediaExtractor often supplies only "und" even when the local container
        // header has a real language tag. Preserve any tag it did find, but still
        // let the direct reader fill that gap when the extractor found no usable code.
        if (fromExtractor.any { OeaCaptionLanguage.normalise(it) != null }) return fromExtractor

        val file = path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            ?: return fromExtractor
        val fromContainer = when {
            OeaMatroska.looksMatroska(file) -> OeaMatroska.audioLanguages(file)
            OeaMp4.looksMp4(file) -> OeaMp4.audioLanguages(file)
            else -> emptyList()
        }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return fromContainer.ifEmpty { fromExtractor }
    }

    /** Applies one shared source-language rule for player, batch, and library jobs. */
    fun plan(
        context: Context,
        uri: Uri?,
        path: String?,
        globalDefaultTag: String?,
        phoneTag: String?,
        filmOverrideTag: String? = null
    ): OeaCaptionLanguage.Plan = OeaCaptionLanguage.plan(
        spokenTags = languages(context, uri, path),
        chosenTag = globalDefaultTag,
        phoneTag = phoneTag,
        filmOverrideTag = filmOverrideTag
    )

    private fun extractorLanguages(context: Context, uri: Uri): List<String> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            buildList {
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull()
                    if (mime?.startsWith("audio/") != true) continue
                    val tag = runCatching { format.getString(MediaFormat.KEY_LANGUAGE) }.getOrNull()?.trim()
                    tag?.takeIf { it.isNotBlank() }?.let(::add)
                }
            }.distinct()
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { extractor.release() }
        }
    }
}
