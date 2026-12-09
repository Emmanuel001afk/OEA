package com.oea.launcher.miniapps

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.oea.launcher.R
import com.oea.launcher.ui.OeaAppKit
import com.oea.launcher.ui.OeaKit
import com.oea.launcher.ui.OeaPalette
import com.oea.launcher.ui.OeaType
import com.oea.launcher.voice.OeaSpeechEngine
import java.util.Locale

/**
 * Voice — the assistant that listens, and speaks.
 *
 * This used to be a shell with no screen of its own: the `"voice"` slot in
 * [OeaMiniApps] was handed over to H&S, so opening Voice showed a clone manager.
 * Both are back to being separate apps.
 *
 * The screen itself is deliberately plain: a transcript, a live partial-result line,
 * a level meter that follows the microphone, and one button. The intelligence is
 * [OeaSpeechEngine]'s — it already knew how to listen through whatever recogniser the
 * phone has and how to turn "open calculator" into a command. What was missing was a
 * way to *see* it working and a way to choose how it listens, which is what this adds.
 */
object OeaVoiceApp {

    fun build(host: Activity, palette: OeaPalette): View {
        val kit = OeaAppKit(host, palette)
        val shell = kit.appShell(
            title = "Voice",
            subtitle = "Talk to your phone",
            onBack = host.miniIndexBack()
        )
        val body = shell.body

        // ------------------------------------------------------------ state
        var listening = false

        val transcript = ArrayList<Pair<Boolean, String>>() // true = OEA spoke
        val log = kit.text("", 14f, palette.text).apply {
            setLineSpacing(0f, 1.25f)
            setPadding(0, kit.dp(8), 0, kit.dp(8))
        }
        val partial = kit.text("", 14f, palette.textSecondary)
        val meter = android.widget.ProgressBar(
            host, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.cardHigh)
        }
        val status = kit.text("Tap the microphone and speak", 12f, palette.textSecondary)

        fun redraw() {
            log.text = transcript.joinToString("\n\n") { (oea, text) ->
                if (oea) "OEA  $text" else "You  $text"
            }
        }

        fun say(text: String) {
            transcript.add(true to text)
            OeaSpeechEngine.speak(host, text)
            redraw()
        }

        fun setState(listeningNow: Boolean, message: String) {
            listening = listeningNow
            meter.visibility = if (listeningNow) View.VISIBLE else View.GONE
            partial.text = ""
            status.text = message
        }

        // ------------------------------------------------------------ layout
        body.addView(status, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(4) })
        body.addView(partial, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(12) })
        body.addView(meter, LinearLayout.LayoutParams(-1, kit.dp(6)))
        body.addView(
            log,
            LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = kit.dp(12) }
        )

        val mic = kit.circleIconButton(R.drawable.oic_mic, "Start listening", palette.accent, palette.background) {
            if (listening) {
                OeaSpeechEngine.stopListening()
                return@circleIconButton
            }
            if (!OeaSpeechEngine.hasPermission(host)) {
                host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
                return@circleIconButton
            }
            if (!OeaSpeechEngine.isAvailable(host)) {
                kit.sheet("No speech recogniser") { panel, _ ->
                    kit.note(panel, OeaSpeechEngine.recognizerAdvice(host))
                    kit.row(panel, R.drawable.oic_settings, "Open Settings", "Check available voice input") {
                        host.startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                return@circleIconButton
            }
            transcript.add(false to "…")
            redraw()
            OeaSpeechEngine.startListening(
                host,
                object : OeaSpeechEngine.Listener {
                    override fun onReady() {
                        host.runOnUiThread { setState(true, "Listening…") }
                    }

                    override fun onPartial(text: String) {
                        host.runOnUiThread {
                            partial.text = text
                            if (transcript.isNotEmpty()) transcript[transcript.lastIndex] = false to text
                            redraw()
                        }
                    }

                    override fun onResult(text: String, command: OeaSpeechEngine.LauncherCommand?) {
                        host.runOnUiThread {
                            setState(false, "Heard: $text")
                            if (transcript.isNotEmpty()) transcript[transcript.lastIndex] = false to text
                            if (command != null) {
                                val ran = OeaSpeechEngine.executeCommand(host, command)
                                say(
                                    if (ran) "Done — ${command.type.name.lowercase().replace('_', ' ')}"
                                    else "I heard you, but could not do that."
                                )
                            } else {
                                say("I heard \"$text\", but that is not a command I know.")
                            }
                            say("Tell me to open an app, set a timer or alarm, or call someone.")
                        }
                    }

                    override fun onError(message: String) {
                        host.runOnUiThread { setState(false, message) }
                    }

                    override fun onLevel(level: Float) {
                        host.runOnUiThread { meter.progress = (level * 100).toInt() }
                    }

                    override fun onStateChanged(state: OeaSpeechEngine.State) {
                        if (state == OeaSpeechEngine.State.ERROR || state == OeaSpeechEngine.State.IDLE) {
                            host.runOnUiThread { if (listening) setState(false, status.text.toString()) }
                        }
                    }
                },
                preferOffline = true,
                language = Locale.getDefault().toLanguageTag()
            )
        }

        val bottom = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        bottom.addView(mic, LinearLayout.LayoutParams(kit.dp(64), kit.dp(64)))
        body.addView(bottom, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(10) })

        host.miniDestroyHook = { OeaSpeechEngine.destroy() }

        host.miniResultHook = { requestCode, _, _ ->
            if (requestCode == REQ_AUDIO) {
                host.runOnUiThread { mic.callOnClick() }
                true
            } else false
        }

        return shell.root
    }

    private const val REQ_AUDIO = 0x5153
}
