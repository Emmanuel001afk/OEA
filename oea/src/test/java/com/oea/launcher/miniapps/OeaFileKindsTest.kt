package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which app a file goes to, and why.
 *
 * This is the logic that decides whether a picture opens in EMAGE or in a system
 * chooser, so a wrong answer is not a cosmetic bug: it is the difference between
 * "the launcher's apps work together" and "the launcher's apps are islands". Every
 * case here is a file a phone really contains, and the interesting ones are the
 * files whose names lie.
 */
class OeaFileKindsTest {

    // ---------------------------------------------------------------- extensions

    @Test
    fun theExtensionIsTheLastSegmentAndNothingElse() {
        assertEquals("jpg", OeaFileKinds.extensionOf("holiday.JPG"))
        assertEquals("mp4", OeaFileKinds.extensionOf("clip.mp4"))
        // A name with no dot, or a dot with nothing after it, has no extension.
        assertEquals("", OeaFileKinds.extensionOf("README"))
        assertEquals("", OeaFileKinds.extensionOf("trailing."))
        assertEquals("", OeaFileKinds.extensionOf(".bashrc"))
        // Query strings are not part of the name.
        assertEquals("mp4", OeaFileKinds.extensionOf("clip.mp4?token=abc"))
        // A directory containing a dot must not become the "extension".
        assertEquals("", OeaFileKinds.extensionOf("my.photos/IMG_0001"))
        assertEquals("png", OeaFileKinds.extensionOf("a.b/IMG_0002.png"))
    }

    @Test
    fun compoundArchivesKeepBothExtensions() {
        assertEquals("tar.gz", OeaFileKinds.compoundExtensionOf("backup.tar.gz"))
        assertEquals("tar.xz", OeaFileKinds.compoundExtensionOf("src.tar.xz"))
        assertEquals("zip", OeaFileKinds.compoundExtensionOf("album.zip"))
    }

    // ---------------------------------------------------------------- the names

    @Test
    fun everyFamilyIsRecognisedFromItsName() {
        assertEquals(OeaFileKinds.Kind.IMAGE, OeaFileKinds.kindOfName("a.jpg"))
        assertEquals(OeaFileKinds.Kind.VIDEO, OeaFileKinds.kindOfName("a.mkv"))
        assertEquals(OeaFileKinds.Kind.AUDIO, OeaFileKinds.kindOfName("a.flac"))
        assertEquals(OeaFileKinds.Kind.DOCUMENT, OeaFileKinds.kindOfName("a.pdf"))
        assertEquals(OeaFileKinds.Kind.ARCHIVE, OeaFileKinds.kindOfName("a.zip"))
        assertEquals(OeaFileKinds.Kind.APK, OeaFileKinds.kindOfName("a.apk"))
        assertEquals(OeaFileKinds.Kind.FONT, OeaFileKinds.kindOfName("a.ttf"))
        assertEquals(OeaFileKinds.Kind.OTHER, OeaFileKinds.kindOfName("a.wibble"))
        assertEquals(OeaFileKinds.Kind.OTHER, OeaFileKinds.kindOfName("noextension"))
    }

    @Test
    fun everyKnownExtensionMapsToItsFamily() {
        // Spot-check one per family, and the ones people actually rename wrongly.
        listOf("heic", "webp", "tiff", "dng").forEach {
            assertEquals("$it should be a picture", OeaFileKinds.Kind.IMAGE, OeaFileKinds.kindOfName("x.$it"))
        }
        listOf("mkv", "webm", "m2ts", "3gp").forEach {
            assertEquals("$it should be video", OeaFileKinds.Kind.VIDEO, OeaFileKinds.kindOfName("x.$it"))
        }
        listOf("opus", "aiff", "mka", "amr").forEach {
            assertEquals("$it should be audio", OeaFileKinds.Kind.AUDIO, OeaFileKinds.kindOfName("x.$it"))
        }
        listOf("cbz", "cbr", "7z", "xz", "zst").forEach {
            assertEquals("$it should be an archive", OeaFileKinds.Kind.ARCHIVE, OeaFileKinds.kindOfName("x.$it"))
        }
    }

    // ---------------------------------------------------------------- MIME types

    @Test
    fun imageTypesAreRealTypesNotGuessedFromTheExtension() {
        // image/jpe and image/tif are not real MIME types, and svg needs +xml.
        assertEquals("image/jpeg", OeaFileKinds.mimeOfName("a.jpg"))
        assertEquals("image/jpeg", OeaFileKinds.mimeOfName("a.jpeg"))
        assertEquals("image/jpeg", OeaFileKinds.mimeOfName("a.jpe"))
        assertEquals("image/tiff", OeaFileKinds.mimeOfName("a.tif"))
        assertEquals("image/tiff", OeaFileKinds.mimeOfName("a.tiff"))
        assertEquals("image/svg+xml", OeaFileKinds.mimeOfName("a.svg"))
        assertEquals("image/webp", OeaFileKinds.mimeOfName("a.webp"))
    }

    @Test
    fun documentAndArchiveTypesAreTheOnesAppsAskFor() {
        assertEquals("application/pdf", OeaFileKinds.mimeOfName("a.pdf"))
        assertEquals("application/zip", OeaFileKinds.mimeOfName("a.zip"))
        assertEquals("application/vnd.android.package-archive", OeaFileKinds.mimeOfName("a.apk"))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            OeaFileKinds.mimeOfName("a.docx")
        )
    }

    // ---------------------------------------------------------------- the bytes

    @Test
    fun aHeaderBeatsANameThatLies() {
        // A .zip that is really an MP4, which is what a browser produces when it
        // names a download from the URL instead of the Content-Type.
        val mp4 = byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D)
        val verdict = OeaFileKinds.decide("download.zip", null, mp4)
        assertEquals(OeaFileKinds.Kind.VIDEO, verdict.kind)
        assertEquals(OeaFileKinds.Route.VIP, verdict.route)
        assertEquals("file header", verdict.evidence)

        // And the reverse: a film named .mp4 that is really a FLAC.
        val flac = byteArrayOf(0x66, 0x4C, 0x61, 0x43, 0, 0, 0, 0x22)
        val audio = OeaFileKinds.decide("movie.mp4", null, flac)
        assertEquals(OeaFileKinds.Kind.AUDIO, audio.kind)
        assertEquals(OeaFileKinds.Route.VIP, audio.route)
    }

    @Test
    fun everyContainerHeaderIsIdentified() {
        val cases = listOf(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) to OeaFileKinds.Kind.IMAGE,
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) to OeaFileKinds.Kind.IMAGE,
            "GIF89a".toByteArray() to OeaFileKinds.Kind.IMAGE,
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01) to OeaFileKinds.Kind.VIDEO,
            "fLaC".toByteArray() to OeaFileKinds.Kind.AUDIO,
            "OggS".toByteArray() to OeaFileKinds.Kind.AUDIO,
            "%PDF-1.7".toByteArray() to OeaFileKinds.Kind.DOCUMENT,
            byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14) to OeaFileKinds.Kind.ARCHIVE,
            byteArrayOf(0x1F, 0x8B.toByte(), 0x08) to OeaFileKinds.Kind.ARCHIVE,
            "OTTO".toByteArray() to OeaFileKinds.Kind.FONT
        )
        cases.forEach { (head, expected) ->
            assertEquals(expected, OeaFileKinds.sniff(head))
        }
    }

    @Test
    fun anApkIsAZipButNotAnArchive() {
        // Both start PK\x03\x04; only one has an AndroidManifest.xml inside.
        val manifest = "PK\u0003\u0004\u0014\u0000".toByteArray() + "AndroidManifest.xml".toByteArray()
        assertEquals(OeaFileKinds.Kind.APK, OeaFileKinds.sniff(manifest))
        val plain = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        assertEquals(OeaFileKinds.Kind.ARCHIVE, OeaFileKinds.sniff(plain))
    }

    @Test
    fun anUnknownHeaderFallsBackInsteadOfGuessing() {
        // An unknown header must not override a name that is right.
        val junk = byteArrayOf(0, 0, 0, 0)
        assertNull(OeaFileKinds.sniff(junk))
        assertEquals(OeaFileKinds.Kind.IMAGE, OeaFileKinds.decide("photo.jpg", null, junk).kind)
        // Too few bytes is not evidence either — but two is enough for the shortest
        // signature here. Requiring four made gzip files unidentifiable, which the
        // port caught: a real .tar.gz is not four bytes of signature, it is two.
        assertNull(OeaFileKinds.sniff(byteArrayOf(0xFF.toByte())))
        assertEquals(OeaFileKinds.Kind.ARCHIVE, OeaFileKinds.sniff(byteArrayOf(0x1F, 0x8B.toByte())))
    }

    @Test
    fun theTypeOrderIsHeaderThenProviderThenName() {
        // No header: the provider's type wins over a wrong name.
        assertEquals(OeaFileKinds.Kind.IMAGE, OeaFileKinds.decide("x.bin", "image/png").kind)
        // No header, no useful type: the name decides.
        assertEquals(OeaFileKinds.Kind.AUDIO, OeaFileKinds.decide("song.mp3", "application/octet-stream").kind)
        // Nothing at all: it is a file, and it is not sent to the wrong app.
        assertEquals(OeaFileKinds.Kind.OTHER, OeaFileKinds.decide("mystery.dat", null).kind)
    }

    // ---------------------------------------------------------------- routing

    @Test
    fun picturesGoToEmageAndMediaGoesToVip() {
        assertEquals(OeaFileKinds.Route.EMAGE, OeaFileKinds.routeFor(OeaFileKinds.Kind.IMAGE))
        assertEquals(OeaFileKinds.Route.VIP, OeaFileKinds.routeFor(OeaFileKinds.Kind.VIDEO))
        assertEquals(OeaFileKinds.Route.VIP, OeaFileKinds.routeFor(OeaFileKinds.Kind.AUDIO))
    }

    @Test
    fun archivesAndInstallersBelongToConsole() {
        // OEA browses zips and reads an APK's manifest itself now. Routing them to
        // Android would send the user to a chooser for something OEA does better.
        assertEquals(OeaFileKinds.Route.CONSOLE, OeaFileKinds.routeFor(OeaFileKinds.Kind.ARCHIVE))
        assertEquals(OeaFileKinds.Route.CONSOLE, OeaFileKinds.routeFor(OeaFileKinds.Kind.APK))
    }

    @Test
    fun theKindsOeaStillHasNoReaderForGoToAndroid() {
        // A spreadsheet or a font is out of scope, and saying so is better than
        // routing to a screen that would show nothing.
        listOf(
            OeaFileKinds.Kind.FONT,
            OeaFileKinds.Kind.OTHER
        ).forEach { kind ->
            assertEquals("$kind has no OEA app", OeaFileKinds.Route.SYSTEM, OeaFileKinds.routeFor(kind))
        }
    }

    @Test
    fun aPdfIsExplainedAsOpeningInConsole() {
        val verdict = OeaFileKinds.decide("report.pdf", null)
        assertEquals(OeaFileKinds.Kind.DOCUMENT, verdict.kind)
        assertEquals("application/pdf", verdict.mime)
        // The row must not claim "no OEA app reads this" while Console opens it.
        assertTrue(OeaFileKinds.explain(verdict).contains("Console"))
    }

    @Test
    fun theExplanationNamesTheAppAndTheEvidence() {
        val picture = OeaFileKinds.decide("a.jpg", null)
        assertTrue(OeaFileKinds.explain(picture).contains("EMAGE"))
        assertTrue(OeaFileKinds.explain(picture).contains("extension"))
        assertTrue(picture.handledInOea)

        val zip = OeaFileKinds.decide("a.zip", null)
        assertFalse(OeaFileKinds.explain(zip).contains("EMAGE"))
        assertFalse(zip.handledInOea)
    }

    @Test
    fun anAudioOnlyMp4GoesToVipNotToEmage() {
        // The M4A brand is audio in an MP4 container. Routing it by container
        // alone would send a song to the gallery.
        val head = "\u0000\u0000\u0000\u0020ftypM4A ".toByteArray(Charsets.ISO_8859_1)
        assertEquals(OeaFileKinds.Kind.AUDIO, OeaFileKinds.sniff(head))
        assertEquals(OeaFileKinds.Route.VIP, OeaFileKinds.decide("voice.mp4", null, head).route)
    }
}
