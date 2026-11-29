package com.oea.launcher.miniapps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the sheet says about the phone's recognizer before an hour is spent.
 *
 * The two things that must never be said wrong: that the microphone permission
 * means OEA listens to the room (it reads the film's own track), and that a
 * language will be transcribed when the phone has no pack for it. Both are
 * sentences here, so both are pinned here.
 */
class OeaSpeechSupportTest {

    private fun report(
        onDevice: Boolean = true,
        permission: Boolean = true,
        answered: Boolean = true,
        installed: Boolean = false,
        pending: Boolean = false,
        supportedOffline: Boolean = false,
        online: Boolean = false
    ) = OeaSpeechSupport.Report(
        onDeviceAvailable = onDevice,
        permission = permission,
        answered = answered,
        tag = "hi",
        installed = installed,
        pending = pending,
        supportedOffline = supportedOffline,
        online = online
    )

    @Test fun aRegionTagAndItsBaseLanguageAreTheSameLanguage() {
        assertTrue(OeaSpeechSupport.matches(listOf("hi-IN"), "hi"))
        assertTrue(OeaSpeechSupport.matches(listOf("hi"), "hi-IN"))
        assertTrue(OeaSpeechSupport.matches(listOf("HI-in"), "hi"))
        assertFalse(OeaSpeechSupport.matches(listOf("en-IN", "ta-IN"), "hi"))
        // A language that is not named is not a language: no match, ever.
        assertFalse(OeaSpeechSupport.matches(listOf("hi-IN"), ""))
        assertFalse(OeaSpeechSupport.matches(emptyList(), "hi"))
    }

    @Test fun withoutThePermissionTheSheetSaysWhatThePermissionIsFor() {
        val line = OeaSpeechSupport.summary(report(permission = false), "Hindi")
        assertTrue(line, line.contains("microphone permission"))
        // The two claims that stop this reading as "OEA wants to listen to you".
        assertTrue(line, line.contains("nothing is recorded from the room"))
        assertTrue(line, line.contains("does not need to be playing"))
    }

    @Test fun anInstalledOfflinePackKeepsTheAudioOnThePhone() {
        val line = OeaSpeechSupport.summary(report(installed = true), "Hindi")
        assertTrue(line, line.contains("installed"))
        assertTrue(line, line.contains("never leaves it"))
    }

    @Test fun aPackThatIsStillDownloadingSaysSoRatherThanPromising() {
        val line = OeaSpeechSupport.summary(report(pending = true), "Hindi")
        assertTrue(line, line.contains("queued for download"))
    }

    @Test fun aSupportedLanguageWithNoPackPointsAtTheDownload() {
        val line = OeaSpeechSupport.summary(report(supportedOffline = true), "Hindi")
        assertTrue(line, line.contains("not installed"))
        assertTrue(line, line.contains("Voice input"))
    }

    @Test fun onlineOnlyIsSaidWithWhoseAudioItIs() {
        val line = OeaSpeechSupport.summary(report(onDevice = false, online = true), "Hindi")
        assertTrue(line, line.contains("sent off the phone"))
    }

    @Test fun aLanguageNobodyKnowsIsRefusedRatherThanGuessed() {
        val line = OeaSpeechSupport.summary(report(), "Klingon")
        assertTrue(line, line.contains("Neither the offline nor the online recognizer"))
        assertTrue(line, line.contains("reports rather than guessing"))
    }

    @Test fun aServiceThatDidNotAnswerIsNotTreatedAsANo() {
        val line = OeaSpeechSupport.summary(report(answered = false), "Hindi")
        assertTrue(line, line.contains("did not say"))
        // Never "does not know": unknown and absent are different claims.
        assertFalse(line, line.contains("Neither the offline"))
    }

    @Test fun aPhoneLanguageRatherThanANamedOneSaysWhoseRecognizerItIs() {
        val offline = OeaSpeechSupport.summary(
            OeaSpeechSupport.Report(true, true, true, tag = ""),
            "the phone's language"
        )
        assertTrue(offline, offline.contains("own recognizer"))
        assertTrue(offline, offline.contains("stays on the phone"))
        val online = OeaSpeechSupport.summary(
            OeaSpeechSupport.Report(false, true, true, tag = ""),
            "the phone's language"
        )
        assertTrue(online, online.contains("sent off the phone"))
    }
}
