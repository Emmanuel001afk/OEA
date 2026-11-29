package com.oea.launcher.miniapps

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale
import java.util.concurrent.Executor

/**
 * What this phone's recognizer can actually do, asked *before* a three-hour job.
 *
 * Two complaints are answered here, and both are the same complaint: the words
 * "mic system" made the feature look like something it is not.
 *
 * **"It uses the microphone permission."** It does, and it has to: a phone's
 * speech service refuses to run without `RECORD_AUDIO` even when it is handed
 * audio instead of a microphone — it checks the permission when the recognizer is
 * created, not when the microphone opens. What OEA does with that permission is
 * read the *film's own audio track*, which is decoded to PCM in this process and
 * piped to the recognizer. Nothing is recorded from the room, and the film does
 * not have to be playing — or even open, when the queue does the work.
 *
 * **"The mic system is defaulted, not working or limited."** The phone's
 * recognizer is a system service with its own language packs, and a pack that is
 * missing is the difference between a transcript and silence. Android 13 lets an
 * app ask which languages are *installed*, which are *waiting to download*, which
 * the offline engine *supports*, and which the *online* one knows — so the sheet
 * says which of those this film is, instead of failing an hour later.
 */
object OeaSpeechSupport {

    /** Everything the sheet needs, in one value that can be tested without a phone. */
    data class Report(
        /** This phone has a recognizer that runs on the device itself. */
        val onDeviceAvailable: Boolean,
        /** `RECORD_AUDIO` is granted. Without it no recognizer will run at all. */
        val permission: Boolean,
        /** The speech service answered. False means "unknown", never "no". */
        val answered: Boolean,
        /** The language tag that was asked about, for the sentence below. */
        val tag: String,
        /** The offline pack for [tag] is installed. */
        val installed: Boolean = false,
        /** The offline pack for [tag] is queued to download. */
        val pending: Boolean = false,
        /** The offline engine knows [tag] at all. */
        val supportedOffline: Boolean = false,
        /** The online recognizer knows [tag] — which means the audio leaves the phone. */
        val online: Boolean = false
    )

    /**
     * Does a list of language tags from the speech service contain [tag]?
     *
     * `hi` and `hi-IN` are the same language to a viewer and different strings to
     * the service, and the case of a tag is not a promise either.
     */
    fun matches(languages: List<String>, tag: String): Boolean {
        val wanted = tag.trim().lowercase(Locale.ROOT)
        if (wanted.isEmpty()) return false
        val base = wanted.substringBefore('-')
        return languages.any { raw ->
            val have = raw.trim().lowercase(Locale.ROOT)
            have == wanted || have.substringBefore('-') == base
        }
    }

    /**
     * One sentence for the sheet.
     *
     * Written to be read at the moment somebody is deciding whether to spend an
     * hour of battery: it says what will happen, and whose audio is where.
     */
    fun summary(report: Report, language: String): String {
        if (!report.permission) {
            return "The phone's recognizer wants the microphone permission before it will run at all. " +
                "OEA reads the film's own audio track with it — nothing is recorded from the room, and the film " +
                "does not need to be playing."
        }
        if (report.tag.isBlank()) {
            // Nobody named a language: the recognizer uses the phone's own, which is
            // still a real answer about whose audio is where.
            return if (report.onDeviceAvailable) {
                "The words are heard by this phone's own recognizer, listening for the phone's language. " +
                    "The audio stays on the phone."
            } else {
                "This phone has no offline recognizer, so the words come from an online one — the film's " +
                    "audio is sent off the phone for them, and the timing is still measured here."
            }
        }
        if (!report.answered) {
            return if (report.onDeviceAvailable) {
                "This phone has an offline recognizer, but it did not say whether it knows $language. " +
                    "It can still be tried; the audio stays on the phone."
            } else {
                "This phone has no offline recognizer for $language, so the words come from the online one — " +
                    "the film's audio is sent to it for the words, and the timing is still measured here."
            }
        }
        if (report.installed) {
            return "Offline $language is installed: the words are heard on this phone and the audio never leaves it."
        }
        if (report.pending) {
            return "Offline $language is queued for download on this phone. VIP will use it once Android has it."
        }
        if (report.supportedOffline) {
            return "This phone's offline recognizer supports $language, but its language pack is not installed. " +
                "Install it in Settings → System → Languages → Voice input, or let the online recognizer do it " +
                "(the audio then leaves the phone)."
        }
        if (report.online) {
            return "The offline recognizer has no $language pack, but the online one knows $language — so the audio " +
                "is sent off the phone for the words. Install the offline pack to keep it here."
        }
        return "Neither the offline nor the online recognizer on this phone knows $language. " +
            "A run in this language would come back empty, which VIP reports rather than guessing."
    }

    /**
     * Asks Android to download the offline pack for [languageTag].
     *
     * When the phone *supports* a language but has no pack for it, the honest
     * answer is not "go to Settings and find it" — Android 13 can start that
     * download for the app. The result arrives as a progress notification from the
     * speech service; what this reports is only whether the request was sent.
     */
    fun downloadPack(context: Context, languageTag: String, onStarted: (Boolean) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        main.post {
            val sent = runCatching {
                val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    if (languageTag.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                }
                runCatching { recognizer.triggerModelDownload(intent) }
                // The phone's speech service owns the download; the recognizer that
                // asked for it is not needed afterwards, and holding it would hold a
                // service binding for no reason.
                main.postDelayed({ runCatching { recognizer.destroy() } }, 3_000L)
                true
            }.getOrDefault(false)
            onStarted(sent)
        }
    }

    /** True when `RECORD_AUDIO` is granted. */
    fun granted(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * Asks the speech service about [languageTag] and answers on the main thread.
     *
     * Never throws and never hangs the caller: a service that does not answer
     * within two seconds is reported as unknown, which the summary turns into an
     * honest "it did not say" rather than a promise.
     */
    fun ask(context: Context, languageTag: String, onResult: (Report) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val permission = granted(context)
        val onDevice = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !permission) {
            main.post { onResult(Report(onDevice, permission, false, languageTag)) }
            return
        }
        main.post {
            val recognizer = runCatching {
                if (onDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            }.getOrNull()
            if (recognizer == null) {
                onResult(Report(onDevice, permission, false, languageTag))
                return@post
            }
            var answered = false
            val settle = { report: Report ->
                if (!answered) {
                    answered = true
                    runCatching { recognizer.destroy() }
                    onResult(report)
                }
            }
            main.postDelayed({ settle(Report(onDevice, permission, false, languageTag)) }, 2_000L)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                if (languageTag.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            }
            val sent = runCatching {
                recognizer.checkRecognitionSupport(
                    intent,
                    Executor { it.run() },
                    object : RecognitionSupportCallback {
                        override fun onSupportResult(support: RecognitionSupport) {
                            settle(
                                runCatching {
                                    Report(
                                        onDeviceAvailable = onDevice,
                                        permission = true,
                                        answered = true,
                                        tag = languageTag,
                                        installed = matches(support.installedOnDeviceLanguages, languageTag),
                                        pending = matches(support.pendingOnDeviceLanguages, languageTag),
                                        supportedOffline = matches(support.supportedOnDeviceLanguages, languageTag),
                                        online = matches(support.onlineLanguages, languageTag)
                                    )
                                }.getOrElse { Report(onDevice, permission, false, languageTag) }
                            )
                        }

                        override fun onError(error: Int) {
                            settle(Report(onDevice, permission, false, languageTag))
                        }
                    }
                )
                true
            }.getOrDefault(false)
            if (!sent) settle(Report(onDevice, permission, false, languageTag))
        }
    }
}
