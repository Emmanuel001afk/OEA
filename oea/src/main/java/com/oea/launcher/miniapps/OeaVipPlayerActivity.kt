package com.oea.launcher.miniapps

import android.app.Activity
import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.oea.launcher.R
import com.oea.launcher.fault.OeaFaultShield
import com.oea.launcher.ui.OeaIconToggle
import com.oea.launcher.ui.OeaInsets
import com.oea.launcher.ui.OeaScrubBar
import com.oea.launcher.ui.OeaTheme
import com.oea.launcher.ui.OeaThumbnails
import com.oea.launcher.ui.OeaType
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * VIP — the player.
 *
 * It is its own activity because the behaviours that matter here need a real
 * window: Picture-in-Picture with its own transport buttons, rotation without
 * restarting playback, a brightness override that belongs to this window only, and
 * audio that keeps playing when you leave.
 *
 * What it does, all of it wired to the file on disk:
 *  * a **queue** — VIP hands over the list you were looking at, so previous, next,
 *    "play the rest when this one ends" and repeat-all are real;
 *  * resume — a clip you stopped is reopened at the second you left it, with the
 *    choice to start over;
 *  * subtitles in every language a clip has beside it: `.srt`, `.vtt` and the
 *    dialogue of `.ass`/`.ssa`, found by name and read in whatever encoding they
 *    were written in, a language named from the file name or a distinctive script,
 *    a preferred language remembered per clip, a second language under the first,
 *    text size, delay, right-to-left lines and a copy written out as `.srt`;
 *  * speed 0.25×–4×, five aspect modes, three repeat modes, a sleep timer, and the
 *    phone's own equaliser, bass boost, loudness and reverb on the audio session;
 *  * drag the left half for brightness, the right half for the media volume,
 *    hold to run at double speed, double-tap either side for ten seconds;
 *  * a scrub preview: the frame at your finger, grabbed from the file itself.
 */
class OeaVipPlayerActivity : Activity(), OeaVipAudioService.Control {

    private data class Entry(val uri: Uri, val title: String)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private var entries: List<Entry> = listOf()
    private var index = 0
    private var title: String = ""
    private var album: String = ""
    private var isAudio = false
    private var startAtMs = 0L
    private var sidecar: String? = null
    /* The real path of every clip in the queue, in the same order as the queue.
       Without it the player only has a content URI and no folder to look in. */
    private var queuePaths: List<String> = emptyList()

    private var player: MediaPlayer? = null
    private var fx: OeaVipAudioFx? = null
    private var frames: OeaVipFrames? = null
    private var durationMs = 0L
    private var positionMs = 0L
    private var lastPipProgressSaveMs = 0L
    private var videoWidth = 0
    private var videoHeight = 0
    private var surfaceReady = false
    private var prepared = false
    private var locked = false
    private var inPip = false
    /** A custom-PiP expansion is a live handoff and must not offer a restart prompt. */
    private var exactPipHandoff = false
    private var chromeUp = true
    private var seeking = false
    private var boosting = false
    private var failed: String? = null
    private var sleepDeadline = 0L
    private var sleepAfterClip = false
    private var brightness = -1f
    private var previewSeq = 0
    private var subtitleSeq = 0

    /**
     * When this clip's transcripts last changed on disk.
     *
     * A run in the queue finishes while the player is sitting in the background;
     * coming back to a film that has subtitles and showing none of them is the
     * player telling the user a lie by omission, so a changed stamp reloads them.
     */
    private var transcriptStamp = 0L
    private var subtitleLoadInFlight = false
    private var transcriptCheckInFlight = false
    private var lastTranscriptCheckElapsed = 0L

    /* When the ticker last checked whether a background run finished. */
    private var lastStampCheckMs = 0L
    /* Draw the second-language line above the first instead of under it. */
    private var subtitleSecondOnTop = false
    /* The subtitle-queue sheet's live rows and the loop refreshing them. */
    private var captionQueueGroup: LinearLayout? = null
    private var captionQueuePanel: OeaVipSheet? = null
    private var captionQueueRefresh: Runnable? = null

    /* Audio-track tags, read once per clip from container metadata—not inferred
       from the sound—and the identity those tags belong to. */
    private var spokenCache: List<String>? = null
    private var spokenCacheUri: String? = null

    /* The language the run that is going was started in. Not the setting: the
     * language is decided when the run starts (the film first), and a film written
     * in French under a stored preference of English must be filed as French —
     * otherwise the file is named for a language its words are not in. */
    private var captionSpeechTag = ""
    private var captionQueuePlanning = false
    private var lastPaintedMs = -1L

    // One brightness/volume slide. The value is read ONCE, when the slide
    // starts, and the finger's displacement from that point is what moves it.
    // (onScroll reports the movement since its own last call, so feeding the
    // total distance from the gesture's start into the current value added the
    // whole drag again on every event: a short flick swept the entire range.)
    private var slideMode = SLIDE_NONE
    private var slideStartY = 0f
    private var slideBase = 0f

    private var aspect = OeaVipStore.Aspect.FIT
    private var rotation = OeaVipStore.Rotation.AUTO
    private var loop = OeaVipStore.Loop.OFF
    private var speed = 1f
    /* What the decoder is actually running at — a device may refuse a rate. */
    private var appliedSpeed = 1f
    /* Cover art for the notification and the lock screen, read off the frame thread. */
    private var artwork: Bitmap? = null
    private var subtitlesOn = true
    /* The line on screen, and the one under it, both already carrying the offset. */
    private var subtitleTrack: OeaSubtitles.Track? = null
    private var secondaryTrack: OeaSubtitles.Track? = null
    /* Every track this clip has, one per language, read once when it opens. */
    private var subtitleTracks: List<OeaSubtitles.Track> = emptyList()
    /* The track waiting for Android's create-a-document sheet to come back. */
    private var exportTrack: OeaSubtitles.Track? = null
    /* Re-open a job's verification sheet after a reference subtitle is picked. */
    private var accuracyCheckJob: OeaCaptionQueue.Job? = null

    /**
     * The run that writes subtitles from the soundtrack, if one is going, and
     * the sheet reporting on it. Kept so leaving the player stops the work
     * instead of leaving a thread reading a film that is no longer playing.
     */
    private var captionJob: OeaAutoCaption? = null

    /** True when the run on screen is the whole clip, not a twenty-minute slice. */
    private var captionWholeFilm = true

    /** What to do once the recognizer's microphone permission has been answered. */
    private var afterMic: (() -> Unit)? = null
    private var captionSheet: OeaVipSheet? = null
    private var subtitleOffset = 0L
    private var subtitleScale = 1f

    private lateinit var root: FrameLayout
    private lateinit var videoFrame: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var poster: ImageView
    private lateinit var posterScrim: View
    private lateinit var posterTitle: TextView
    private lateinit var errorCard: LinearLayout
    private lateinit var chrome: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var pillRow: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var albumView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var subtitleParams: FrameLayout.LayoutParams
    private lateinit var scrub: OeaScrubBar
    private lateinit var elapsed: TextView
    private lateinit var remaining: TextView
    private lateinit var thumbPreview: ImageView
    private lateinit var playToggle: OeaIconToggle
    private lateinit var speedPill: TextView
    private lateinit var aspectPill: TextView
    private lateinit var ccPill: TextView
    private lateinit var sleepPill: TextView
    private var queuePill: TextView? = null
    private lateinit var lockPill: View
    private lateinit var hud: LinearLayout
    private lateinit var hudLabel: TextView
    private lateinit var hudBar: View
    private lateinit var resumeBar: LinearLayout
    private lateinit var seekHint: TextView
    private lateinit var guard: View

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            // Native PiP still needs a live position for expanding/closing at the
            // right second, but the hidden full-player chrome does not need 4 Hz.
            handler.postDelayed(this, if (inPip) 1_000L else 240L)
        }
    }

    private val hideChrome = Runnable { if (!locked && player?.isPlaying == true && !seeking) setChrome(false) }
    private val hideHud = Runnable { hud.visibility = View.GONE }
    private val hideSeekHint = Runnable { seekHint.visibility = View.GONE }
    private val hideLockPill = Runnable { if (locked) lockPill.visibility = View.GONE }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_PLAY -> togglePlay()
                ACTION_PIP_PREV -> step(-1)
                ACTION_PIP_NEXT -> step(1)
            }
        }
    }

    /**
     * Automatic rotation stops turning while the screen is locked. Locking a
     * phone in your hand, or putting it down, must not spin the picture: the
     * player holds whichever way up it was when the screen went off and lets
     * go again the moment it is unlocked.
     */
    private val lockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> applyRotation()
            }
        }
    }

    private val touch by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                slideMode = SLIDE_NONE
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    lockPill.visibility = View.VISIBLE
                    handler.removeCallbacks(hideLockPill)
                    handler.postDelayed(hideLockPill, 2600L)
                } else {
                    setChrome(!chromeUp)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                val forward = e.x >= root.width / 2f
                seekBy(if (forward) SEEK_MS else -SEEK_MS)
                flashSeek(forward)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (locked || isAudio || speed >= 2f) return
                boosting = true
                applySpeed()
                flash("Double speed while you hold")
            }

            override fun onScroll(down: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (locked || inPip) return false
                val from = down ?: return false
                val travelled = from.y - event.y
                if (slideMode == SLIDE_NONE) {
                    // Sideways drags are not ours. Vertical ones only start
                    // after a deliberate movement, so a tap or a wobble never
                    // moves the brightness by itself.
                    if (Math.abs(travelled) < Math.abs(event.x - from.x)) return false
                    if (Math.abs(travelled) < dp(12).toFloat()) return false
                    slideMode = if (from.x < root.width / 2f) SLIDE_BRIGHTNESS else SLIDE_VOLUME
                    slideStartY = from.y
                    slideBase = if (slideMode == SLIDE_BRIGHTNESS) brightnessNow() else volumeNow()
                }
                val delta = (slideStartY - event.y) / root.height.toFloat()
                if (slideMode == SLIDE_BRIGHTNESS) applyBrightness(slideBase + delta * BRIGHTNESS_GAIN)
                else applyVolume(slideBase + delta * VOLUME_GAIN)
                return true
            }
        })
    }

    // ------------------------------------------------------------------- setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // One player at a time. Opening VIP while a picture-in-picture window
        // is up hands playback back to the full screen.
        if (OeaVipPip.showing()) OeaVipPip.stop()
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        window.setStatusBarColor(Color.TRANSPARENT)
        window.setNavigationBarColor(Color.TRANSPARENT)
        OeaInsets.edgeToEdge(window, lightBars = false)
        if (!readIntent()) return
        OeaFaultShield.guard("vip:player:build") { buildUi() }
        OeaFaultShield.guard("vip:player:open") { openEntry(index, startAtMs) }
        handler.post(ticker)
        runCatching {
            val filter = IntentFilter().apply {
                addAction(ACTION_PIP_PLAY)
                addAction(ACTION_PIP_PREV)
                addAction(ACTION_PIP_NEXT)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(pipReceiver, filter)
        }
        runCatching {
            // Screen on/off and unlock are only ever delivered to a receiver
            // registered from code, never to one declared in the manifest.
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(lockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(lockReceiver, filter)
        }
    }

    /** VIP is `singleTask`, so a second clip arrives here instead of in onCreate. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (OeaVipPip.showing()) OeaVipPip.stop()
        val before = current()?.uri
        if (!readIntent()) return
        if (current()?.uri == before) {
            // The same clip was requested again: bring the player forward.
            setChrome(true)
            return
        }
        openEntry(index, startAtMs)
    }

    private fun current(): Entry? = entries.getOrNull(index)

    /**
     * Where the clip at [at] lives on disk, or null when Android only gave VIP a
     * content URI. Per clip matters: the sidecar used to be a single path on the
     * Intent, so when the queue moved to the next episode the first episode's
     * track could be painted over it.
     */
    private fun localClipAt(at: Int): File? =
        queuePaths.getOrNull(at)?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }

    /** @return false when the Intent carries nothing playable and the activity is finishing. */
    private fun readIntent(): Boolean {
        val data = intent?.data
        val single = intent?.getStringExtra(EXTRA_URI)?.let { Uri.parse(it) }
        val uri = data ?: single
        val uris = intent?.getStringArrayListExtra(EXTRA_QUEUE)
        val names = intent?.getStringArrayListExtra(EXTRA_QUEUE_TITLES)
        entries = if (!uris.isNullOrEmpty()) {
            uris.mapIndexed { position, raw ->
                Entry(Uri.parse(raw), names?.getOrNull(position) ?: raw.substringAfterLast('/'))
            }
        } else if (uri != null) {
            listOf(Entry(uri, intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { uri.lastPathSegment ?: "Media" }))
        } else {
            emptyList()
        }
        index = (intent?.getIntExtra(EXTRA_INDEX, 0) ?: 0).coerceIn(0, (entries.size - 1).coerceAtLeast(0))
        if (entries.isEmpty()) {
            toast("There is nothing to play")
            finish()
            return false
        }
        title = entries[index].title
        album = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        isAudio = intent.getBooleanExtra(EXTRA_AUDIO, false) ||
            title.substringAfterLast('.', "").lowercase(Locale.getDefault()) in AUDIO_ONLY
        startAtMs = intent.getLongExtra(EXTRA_START_AT, 0L)
        exactPipHandoff = intent.getBooleanExtra(EXTRA_PIP_HANDOFF, false)
        durationMs = intent.getLongExtra(EXTRA_DURATION, 0L).coerceAtLeast(0L)
        sidecar = intent.getStringExtra(EXTRA_SIDECAR)
        queuePaths = runCatching { intent.getStringArrayListExtra(EXTRA_QUEUE_PATHS) }.getOrNull().orEmpty()
        rotation = OeaVipStore.rotationOf(this)
        applyRotation()
        aspect = OeaVipStore.aspectOf(this)
        loop = OeaVipStore.loopOf(this)
        speed = OeaVipStore.speedOf(this)
        subtitlesOn = OeaVipStore.subtitlesOn(this)
        subtitleSecondOnTop = OeaVipStore.secondSubtitleOnTop(this)
        subtitleOffset = OeaVipStore.subtitleOffset(this)
        subtitleScale = OeaVipStore.subtitleSize(this)
        sleepDeadline = 0L
        sleepAfterClip = false
        return true
    }

    private fun buildUi() {
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    if (boosting) {
                        boosting = false
                        applySpeed()
                    }
                }
                runCatching { touch.onTouchEvent(event) }
                true
            }
        }
        videoFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        surface = SurfaceView(this).apply {
            holder.setFormat(PixelFormat.TRANSPARENT)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = true
                    runCatching { player?.setDisplay(holder) }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    runCatching { player?.setDisplay(null as SurfaceHolder?) }
                }
            })
        }
        videoFrame.addView(surface, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(videoFrame, FrameLayout.LayoutParams(-1, -1))

        poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF0B0D12.toInt())
        }
        posterScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x99000000.toInt())
            )
        }
        posterTitle = text(title, 16f, 0xF2FFFFFF.toInt(), OeaType.medium).apply {
            maxLines = 2
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        val posterColumn = FrameLayout(this).apply {
            addView(poster, FrameLayout.LayoutParams(-1, -1))
            addView(posterScrim, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM))
            addView(posterTitle, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        root.addView(posterColumn, FrameLayout.LayoutParams(-1, -1))
        posterHolder = posterColumn

        errorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(26), dp(26), dp(26))
            background = GradientDrawable().apply {
                setColor(0xF214161C.toInt())
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            visibility = View.GONE
        }
        root.addView(errorCard, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        subtitleView = text("", 19f, Color.WHITE, OeaType.medium).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            // A right-to-left film centres its lines the same way, and each line's
            // own direction comes from its first strong character (or the isolate
            // [OeaSubtitles.display] adds), not from the phone's language.
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTextColor(Color.WHITE)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(0xAA0A0B0F.toInt())
                cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }
        subtitleParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(132)
        }
        root.addView(subtitleView, subtitleParams)

        hud = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(0xCC0A0B0F.toInt())
                cornerRadius = dp(18).toFloat()
            }
            visibility = View.GONE
        }
        hudLabel = text("", 13.5f, Color.WHITE, OeaType.medium)
        hudBar = View(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF8AB4F8.toInt())
                cornerRadius = dp(3).toFloat()
            }
            pivotX = 0f
        }
        hud.addView(hudLabel)
        hud.addView(
            hudBar,
            LinearLayout.LayoutParams(dp(120), dp(5)).apply { topMargin = dp(7) }
        )
        root.addView(hud, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        seekHint = text("", 14f, Color.WHITE, OeaType.medium).apply {
            maxWidth = dp(300)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(0xB30A0B0F.toInt())
                cornerRadius = dp(16).toFloat()
            }
            visibility = View.GONE
        }
        root.addView(seekHint, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x00000000)
        }
        topBar = buildTopBar()
        bottomBar = buildBottomBar()
        chrome.addView(topBar, LinearLayout.LayoutParams(-1, -2))
        // The scrub thumbnail used to be a row in the bottom bar, so showing
        // it pushed the whole bar up the screen while you dragged. Floated
        // over the picture instead, the bar never moves.
        val stage = FrameLayout(this).apply {
            addView(thumbPreview, FrameLayout.LayoutParams(dp(148), dp(84)).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                bottomMargin = dp(10)
                marginEnd = dp(14)
            })
        }
        chrome.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        chrome.addView(bottomBar, LinearLayout.LayoutParams(-1, -2))
        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))

        resumeBar = buildResumeBar()
        root.addView(resumeBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        guard = View(this).apply {
            isClickable = true
            visibility = View.GONE
            setOnClickListener {
                lockPill.visibility = if (lockPill.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                handler.removeCallbacks(hideLockPill)
                handler.postDelayed(hideLockPill, 2600L)
            }
        }
        root.addView(guard, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitVideo()
            applyChromeHeight()
        }
        lockPill = buildLockPill()
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = OeaInsets.bars(insets)
            chrome.setPadding(bars[0], bars[1], bars[2], bars[3])
            val lockParams = lockPill.layoutParams as FrameLayout.LayoutParams
            lockParams.topMargin = bars[1] + dp(12)
            lockParams.marginEnd = bars[2] + dp(16)
            lockPill.layoutParams = lockParams
            insets
        }
        setChrome(true)
    }

    private var posterHolder: View? = null

    private fun buildLockPill(): View {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(0xCC0A0B0F.toInt())
                cornerRadius = dp(22).toFloat()
            }
            isClickable = true
            setOnClickListener { setLocked(false) }
            visibility = View.GONE
        }
        pill.addView(
            iconView(R.drawable.oic_lock_open, Color.WHITE, 20),
            LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) }
        )
        pill.addView(text("Unlock", 13.5f, Color.WHITE, OeaType.medium))
        root.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(28)
            marginEnd = dp(16)
        })
        return pill
    }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB3000000.toInt(), 0x00000000)
            )
            setPadding(dp(4), dp(8), dp(6), dp(12))
        }
        bar.addView(iconButton(R.drawable.oic_arrow_back, "Close the player") { finish() }, buttonSize())
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = text(title, 15.5f, Color.WHITE, OeaType.medium).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        albumView = text(album, 11.5f, 0xB3FFFFFF.toInt()).apply {
            maxLines = 1
            setPadding(0, dp(1), 0, 0)
            visibility = if (album.isBlank()) View.GONE else View.VISIBLE
        }
        info.addView(titleView)
        info.addView(albumView)
        // The name takes the room that is left and gives it back when the
        // buttons need it — it used to be pinned at 150dp, which is what
        // pushed eight more controls into a bar that then had to scroll
        // sideways, with a scrollbar, over a film.
        bar.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(6) })
        // The sleep pill only takes a place when a timer is actually counting:
        // a row of controls nobody has touched yet is what made this bar look
        // like a cockpit.
        sleepPill = pill("Sleep", R.drawable.oic_timer, null) { showSleepSheet() }.apply {
            visibility = View.GONE
        }
        bar.addView(sleepPill, LinearLayout.LayoutParams(-2, dp(44)))
        if (!isAudio) bar.addView(iconButton(R.drawable.ic_vip_pip, "Picture in picture") { enterPip() }, buttonSize())
        bar.addView(iconButton(R.drawable.oic_lock, "Lock the screen controls") { setLocked(true) }, buttonSize())
        bar.addView(iconButton(R.drawable.oic_more_vert, "Everything else") { showMoreSheet() }, buttonSize())
        return bar
    }

    private fun buttonSize() = LinearLayout.LayoutParams(dp(48), dp(48))

    private fun buildBottomBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xCC000000.toInt(), 0x00000000)
            )
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        thumbPreview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(0xFF181B22.toInt())
                cornerRadius = dp(8).toFloat()
            }
            visibility = View.GONE
        }

        // Elapsed and remaining sit either side of the scrubber on one line.
        // As two rows above it they spent a whole line of a landscape screen
        // on two numbers.
        val timeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        elapsed = text("0:00", 12.5f, 0xE6FFFFFF.toInt(), OeaType.medium)
        remaining = text("0:00", 12.5f, 0xB3FFFFFF.toInt(), OeaType.medium).apply { gravity = Gravity.END }
        timeRow.addView(elapsed, LinearLayout.LayoutParams(-2, -2))
        timeRow.addView(remaining, LinearLayout.LayoutParams(-2, -2))
        bar.addView(timeRow)

        scrub = OeaScrubBar(this).apply {
            accentColor = 0xFF8AB4F8.toInt()
            durationMs = 0L
            format = { pos, dur -> "%s / %s".format(clock(pos), clock(dur)) }
            onSeek = { target, final ->
                if (!final) {
                    seeking = true
                    showPreview(target)
                    handler.removeCallbacks(hideChrome)
                } else {
                    seeking = false
                    thumbPreview.visibility = View.GONE
                    jumpTo(target)
                    scheduleHide()
                }
            }
        }
        timeRow.addView(scrub, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginStart = dp(10); marginEnd = dp(10)
        })

        val transport = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Previous and next came out of the top bar to sit with play, where
        // every other player keeps them.
        transport.addView(iconButton(R.drawable.oic_skip_previous, "Previous clip") { step(-1) }, buttonSize())
        transport.addView(iconButton(R.drawable.oic_fast_rewind, "Back ten seconds") { seekBy(-SEEK_MS) }, buttonSize())
        playToggle = OeaIconToggle(this).apply {
            circleSizeDp = 56
            icon = drawable(R.drawable.oic_pause, Color.BLACK)
            selectedBg = Color.WHITE
            idleBg = 0x33FFFFFF
            tint = Color.WHITE
            selectedTint = Color.BLACK
            contentDescription = "Play or pause"
            isClickable = true
            setOnClickListener { togglePlay() }
        }
        transport.addView(playToggle, LinearLayout.LayoutParams(dp(56), dp(56)).apply {
            marginStart = dp(14); marginEnd = dp(14)
        })
        transport.addView(iconButton(R.drawable.oic_fast_forward, "Forward ten seconds") { seekBy(SEEK_MS) }, buttonSize())
        transport.addView(iconButton(R.drawable.oic_skip_next, "Next clip") { step(1) }, buttonSize())
        bar.addView(transport, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        // Speed, picture, subtitles and the queue keep their own row, but only
        // where there is height for it: held sideways the picture needs that
        // row more, and every one of these is in the ⋮ sheet as well.
        pillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        speedPill = pill(OeaVipStore.speedLabel(speed), R.drawable.oic_speed, null) { showSpeedSheet() }
        aspectPill = pill(aspect.label, R.drawable.oic_aspect_ratio, null) { cycleAspect() }
        ccPill = pill("Subtitles", R.drawable.oic_subtitles, null) { showSubtitleSheet() }
        val queue = pill(queueLabel(), R.drawable.oic_queue_music, null) { showQueueSheet() }
        queuePill = queue
        listOf(speedPill, aspectPill, ccPill, queue).forEach { chip ->
            pillRow.addView(chip, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
        }
        bar.addView(pillRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        return bar
    }

    private fun buildResumeBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xE60A0B0F.toInt(), 0x990A0B0F.toInt())
        )
        visibility = View.GONE
        addView(
            text("", 13f, Color.WHITE, OeaType.medium).apply { maxLines = 2 },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) }
        )
        addView(
            TextView(context).apply {
                text = "Start over"
                setTextColor(0xFF8AB4F8.toInt())
                textSize = 13.5f
                typeface = OeaType.medium
                setPadding(dp(10), dp(6), dp(10), dp(6))
                minimumHeight = dp(48)
                isFocusable = true
                background = GradientDrawable().apply {
                    setColor(0x22FFFFFF)
                    cornerRadius = dp(16).toFloat()
                }
                isClickable = true
                setOnClickListener {
                    jumpTo(0L)
                    resumeBar.visibility = View.GONE
                }
            }
        )
    }

    private fun queueLabel(): String = if (entries.size > 1) "${index + 1}/${entries.size}" else "Queue"

    private fun iconButton(res: Int, description: String, onClick: () -> Unit): ImageView = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(Color.WHITE)
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(10), dp(10), dp(10))
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        background = GradientDrawable().apply {
            setColor(0x00000000)
            cornerRadius = dp(22).toFloat()
        }
        setOnClickListener { runCatching { onClick() } }
    }

    private fun pill(label: String, iconRes: Int, tint: Int?, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        typeface = OeaType.medium
        setTextColor(tint ?: Color.WHITE)
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(dp(11), 0, dp(11), 0)
        minimumHeight = dp(48)
        isFocusable = true
        background = GradientDrawable().apply {
            setColor(0x33000000.toInt())
            cornerRadius = dp(17).toFloat()
            setStroke(dp(1), 0x33FFFFFF)
        }
        isClickable = true
        setOnClickListener { runCatching { onClick() } }
        if (iconRes != 0) {
            // The icon rides inside the pill as a compound drawable, so the label
            // stays centred and the pill never clips a child view.
            val badge = drawable(iconRes, tint ?: Color.WHITE)
            if (badge != null) {
                badge.setBounds(0, 0, dp(15), dp(15))
                setCompoundDrawablesRelativeWithIntrinsicBounds(badge, null, null, null)
                compoundDrawablePadding = dp(6)
            }
        }
    }

    private fun iconView(res: Int, tint: Int, sizeDp: Int): ImageView = ImageView(this).apply {
        setImageResource(res)
        setColorFilter(tint)
        layoutParams = android.widget.FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun drawable(res: Int, tint: Int) = runCatching {
        getDrawable(res)?.mutate()?.apply { setTint(tint) }
    }.getOrNull()

    private fun text(value: CharSequence, size: Float, color: Int, face: android.graphics.Typeface = OeaType.regular) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            typeface = face
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    // ----------------------------------------------------------------- playback

    private fun openEntry(at: Int, resumeAt: Long) {
        val entry = entries.getOrNull(at) ?: return
        index = at
        saveProgress()
        stopFx()
        // Frames belong to the clip they were opened on: closing is threaded, so
        // the old retriever is released on its own thread instead of on the UI one.
        frames?.close()
        frames = OeaVipFrames()
        artwork = null
        lastPaintedMs = -1L
        player?.let { old ->
            runCatching { old.reset(); old.release() }
        }
        player = null
        prepared = false
        failed = null
        durationMs = 0L
        positionMs = 0L
        lastPipProgressSaveMs = 0L
        videoWidth = 0
        videoHeight = 0
        errorCard.visibility = View.GONE

        title = entry.title
        isAudio = intent.getBooleanExtra(EXTRA_AUDIO, false) ||
            title.substringAfterLast('.', "").lowercase(Locale.getDefault()) in AUDIO_ONLY
        titleView.text = title
        posterTitle.text = title
        albumView.text = album
        playToggle.selected = false
        albumView.visibility = if (album.isBlank()) View.GONE else View.VISIBLE
        updateQueueUi()
        updatePipParams()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching { setRecentsScreenshotEnabled(false) }
        }

        val created = MediaPlayer()
        player = created
        created.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(if (isAudio) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        )
        created.setScreenOnWhilePlaying(true)
        if (surfaceReady) runCatching { created.setDisplay(surface.holder) }
        created.setOnVideoSizeChangedListener { _, width, height ->
            videoWidth = width
            videoHeight = height
            fitVideo()
        }
        created.setOnPreparedListener { mp ->
            prepared = true
            durationMs = runCatching { mp.duration.toLong() }.getOrDefault(durationMs).coerceAtLeast(0L)
            scrub.durationMs = durationMs
            maybeShowGestureHint()
            val resumeTarget = oeaVipResumeTarget(resumeAt, durationMs, exactPipHandoff)
            if (resumeTarget != null) {
                runCatching { mp.seekTo(resumeTarget, MediaPlayer.SEEK_CLOSEST) }
                positionMs = resumeTarget
                if (!exactPipHandoff) offerResume(resumeTarget)
                else resumeBar.visibility = View.GONE
            } else {
                resumeBar.visibility = View.GONE
            }
            fx = OeaVipAudioFx(mp.audioSessionId)
            applySpeed()
            requestFocus()
            runCatching { mp.start() }
            onPlayStateChanged()
            loadSubtitles()
            openFrames()
        }
        created.setOnInfoListener { _, what, _ ->
            // MEDIA_INFO_VIDEO_RENDERING_START: the decoder has a frame on screen,
            // so the poster stops being the picture and can get out of the way.
            if (what == 3 && !isAudio) hidePoster()
            false
        }
        created.setOnCompletionListener { onFinished() }
        created.setOnErrorListener { _, what, extra ->
            failed = "Android's decoder stopped on this file (code $what/$extra)."
            prepared = false
            showError()
            true
        }
        val opened = runCatching {
            created.setDataSource(this, entry.uri)
            created.prepareAsync()
            true
        }.getOrDefault(false)
        if (!opened) {
            failed = "VIP could not open this file. It may have been moved, or another app still holds it."
            showError()
        }
        posterHolder?.visibility = View.VISIBLE
        poster.alpha = 1f
        OeaThumbnails.loadFull(poster, entry.uri, dp(720), true) { ok ->
            if (!ok) poster.setImageResource(if (isAudio) R.drawable.oic_music_note else R.drawable.ic_oea_video)
        }
        if (!isAudio) handler.postDelayed(
            { if (runCatching { player?.isPlaying == true }.getOrDefault(false)) hidePoster() }, 900L
        )
    }

    private fun hidePoster() {
        val holder = posterHolder ?: return
        if (holder.visibility != View.VISIBLE) return
        holder.animate().alpha(0f).setDuration(220L).withEndAction {
            holder.visibility = View.GONE
            holder.alpha = 1f
        }.start()
    }

    /**
     * Hands the clip to the frame thread. Nothing is opened here: a `setDataSource`
     * on the UI thread is a file open and a container parse in the middle of
     * playback starting, which is the one hitch a player cannot afford.
     */
    private fun openFrames() {
        val entry = current() ?: return
        if (isAudio) {
            // No frames under the scrubber for a song, but the shade wants a cover.
            if (OeaVipStore.backgroundAudio(this)) loadArtwork(entry)
            return
        }
        frames?.open(this, entry.uri)
    }

    /**
     * The picture on the notification, the lock screen and a car's display. Read on
     * the frame thread (embedded cover art where the file has it, a frame from ten
     * seconds in otherwise), then handed to the service once it arrives.
     */
    private fun loadArtwork(entry: Entry) {
        if (artwork != null) return
        frames?.open(this, entry.uri)
        frames?.artwork(ARTWORK_SIZE, ARTWORK_AT_MS) { bitmap ->
            artwork = bitmap
            if (OeaVipAudioService.running) syncService()
        }
    }

    private fun showPreview(at: Long) {
        val grabber = frames ?: return
        if (inPip || isAudio) return
        val sequence = ++previewSeq
        // Measured here: dp() reads the display metrics and belongs to the UI thread.
        val width = dp(150) * 16 / 9
        val height = dp(150)
        grabber.frame(at, width, height) { bitmap ->
            if (sequence != previewSeq || bitmap == null) return@frame
            thumbPreview.setImageBitmap(bitmap)
            thumbPreview.visibility = View.VISIBLE
        }
    }

    /**
     * Every subtitle file this clip has, in every language it has them in.
     *
     * Files come from three places, in this order of authority: the one VIP
     * remembered for this exact clip (a language chosen by hand last time), the
     * files found beside it — same folder and `Subs/`, matched by name — and the
     * track the launcher already knew about. All of them are parsed here, on the
     * probe thread: subtitle files are small, and switching language while the
     * film runs must not go back to the card.
     *
     * Precedence for what opens: the remembered track, else the viewer's exact
     * preferred language and then an unqualified same-language fallback, else the
     * first complete named track, else anything.
     */
    private fun loadSubtitles() {
        subtitleLoadInFlight = true
        base = null
        baseSecondary = null
        subtitleTrack = null
        secondaryTrack = null
        subtitleTracks = emptyList()
        subtitleView.visibility = View.GONE
        updateSubtitlePill()
        val entry = current() ?: run {
            subtitleLoadInFlight = false
            return
        }
        val clip = localClipAt(index)
        val single = sidecar?.takeIf { index == 0 }
        val remembered = OeaVipStore.subtitleFor(this, entry.uri)
        val preferred = OeaVipStore.preferredSubtitleLanguage(this)
        val second = OeaVipStore.secondSubtitleLanguage(this)
        val sequence = ++subtitleSeq
        PROBE.execute {
            try {
                val app = applicationContext
                // Capture the stamp before reading files: if the queue writes a track
                // during this load, the next poll still sees the change and reloads it.
                val stampAtStart = OeaCaptionQueue.stamp(app, entry.uri.toString(), clip?.absolutePath)
                // The folder walk runs here, on the probe thread, not on the tap that
                // started the film: a folder of a thousand files is a disk read.
                val files = ArrayList<File>(4)
                if (clip != null) files += OeaMediaProbe.subtitleFilesFor(clip, preferred)
                single?.let { path ->
                    val file = File(path)
                    if (file.isFile && files.none { it.absolutePath == file.absolutePath }) files.add(file)
                }
                val loaded = ArrayList<OeaSubtitles.Track>(files.size + 1)
                files.forEach { file ->
                    // ASS/SSA is read for its dialogue; the styling is dropped. Fansubs
                    // are almost always ASS, and finding nothing beside a film that has
                    // a perfect subtitle file was its own kind of wrong.
                    runCatching { OeaSubtitles.loadFile(file) }.getOrNull()
                        ?.takeIf { !it.isEmpty }
                        ?.let { track -> if (loaded.none { other -> other.name == track.name }) loaded.add(track) }
                }
                // Subtitles muxed into the container itself. A season download almost
                // always has them and almost never has files beside it, and the player
                // used to say "no subtitle files found" about a film that had four.
                if (clip != null) {
                    // Matroska hands text over as a stream of blocks; MP4 keeps it in
                    // sample tables. Both are read here, on the probe thread, never on
                    // the tap that started the film.
                    val embedded = when {
                        OeaMatroska.looksMatroska(clip) -> OeaMatroska.read(clip)
                        OeaMp4.looksMp4(clip) -> OeaMp4.read(clip)
                        else -> emptyList()
                    }
                    embedded.forEach { track ->
                        if (loaded.none { other -> other.origin == track.origin }) loaded.add(track)
                    }
                }
                // A transcript written earlier — in the background queue, or by an
                // earlier run of the sheet — is a track like any other. Finding it
                // here is what makes a film that has already been transcribed open
                // instantly instead of being transcribed again.
                // Whichever identity this player holds — a content URI from the
                // library, a path from a file manager, neither — the queue wrote the
                // transcript under what *it* had. `tracksFor` tries them all, including
                // through the job rows that remember both. A finished transcript that
                // showed nothing was, in practice, filed under the other one.
                OeaCaptionQueue.tracksFor(app, entry.uri.toString(), clip?.absolutePath).forEach { track ->
                    loaded.removeAll { it.name == track.name }
                    loaded.add(track)
                }
                // Files dropped into Downloads/VIP subtitles by hand — the folder
                // VIP publishes written transcripts into. The same name rule as
                // sidecars decides which film a file belongs to, so another film's
                // subtitles sitting there are never attached to this one. A file
                // VIP itself published is the same cues a second time; the
                // fingerprint (language, cue count, first cue) keeps one copy.
                if (clip != null) {
                    val placed = OeaCaptionQueue.publicFolderFiles(app, clip.name)
                    if (placed.isNotEmpty()) {
                        OeaSubtitleFiles.candidates(clip.name, placed.map { it.name }).forEach { candidate ->
                            val placedFile = placed.firstOrNull { it.name == candidate.name } ?: return@forEach
                            val track = (
                                placedFile.file?.let { runCatching { OeaSubtitles.loadFile(it) }.getOrNull() }
                                    ?: placedFile.uri?.let {
                                        runCatching { OeaSubtitles.load(app, it, placedFile.name) }.getOrNull()
                                    }
                                )?.takeIf { !it.isEmpty } ?: return@forEach
                            loaded.removeAll { other ->
                                other.name == track.name ||
                                    (
                                        other.language == track.language &&
                                            other.cues.size == track.cues.size &&
                                            other.cues.firstOrNull()?.startMs == track.cues.firstOrNull()?.startMs
                                        )
                            }
                            loaded.add(track)
                        }
                    }
                }
                remembered?.let { uri ->
                    // An embedded track has no file to reopen: it is found again by
                    // walking the container, which has just happened above.
                    if (uri.toString().startsWith(OeaMatroska.ORIGIN_PREFIX)) return@let
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "subtitles"
                    val track = OeaSubtitles.load(app, uri, name)?.takeIf { !it.isEmpty }
                    if (track != null) {
                        loaded.removeAll { it.name == track.name || it.origin == track.origin }
                        loaded.add(0, track)
                    }
                }
                handler.post {
                    // The probe can outlive the clip that asked for it — a big file on a
                    // slow card, a subtitle behind a content provider. Without this token
                    // the previous clip's cues were painted over the one now playing.
                    if (sequence != subtitleSeq) return@post
                    subtitleLoadInFlight = false
                    if (isDestroyed) return@post
                    subtitleTracks = loaded
                    transcriptStamp = stampAtStart
                    val rememberedTrack = remembered?.let { uri -> loaded.firstOrNull { it.origin == uri.toString() } }
                    val open = rememberedTrack
                        ?: loaded.firstOrNull {
                            OeaSubtitleLanguages.preferenceRank(it.language, preferred) == 0 && !it.forced
                        }
                        ?: loaded.firstOrNull { OeaSubtitleLanguages.preferenceRank(it.language, preferred) == 0 }
                        ?: loaded.firstOrNull {
                            OeaSubtitleLanguages.preferenceRank(it.language, preferred) == 1 && !it.forced
                        }
                        ?: loaded.firstOrNull { OeaSubtitleLanguages.preferenceRank(it.language, preferred) == 1 }
                        ?: loaded.firstOrNull { !it.forced }
                        ?: loaded.firstOrNull()
                    if (open != null) {
                        base = open
                        subtitleTrack = OeaSubtitles.shifted(open, subtitleOffset)
                    }
                    // A second line only when it is a different track: two copies of
                    // the same cues stacked is not "bilingual", it is a doubled line.
                    if (second != null) {
                        val other = loaded.firstOrNull {
                            OeaSubtitleLanguages.preferenceRank(it.language, second) == 0 && it.name != open?.name
                        } ?: loaded.firstOrNull {
                            OeaSubtitleLanguages.preferenceRank(it.language, second) == 1 && it.name != open?.name
                        }
                        if (other != null) {
                            baseSecondary = other
                            secondaryTrack = OeaSubtitles.shifted(other, subtitleOffset)
                        }
                    }
                    updateSubtitlePill()
                    paintSubtitle()
                }
            } catch (failure: Exception) {
                android.util.Log.w("OeaVipPlayer", "Unable to load subtitle tracks", failure)
                handler.post {
                    if (sequence != subtitleSeq) return@post
                    subtitleLoadInFlight = false
                    if (isDestroyed) return@post
                    updateSubtitlePill()
                }
            }
        }
    }

    private fun offerResume(at: Long) {
        val label = resumeBar.getChildAt(0) as? TextView ?: return
        label.text = "Picking up at ${clock(at)}"
        resumeBar.visibility = View.VISIBLE
        handler.postDelayed({ resumeBar.visibility = View.GONE }, 5200L)
    }

    private fun showError() {
        errorCard.removeAllViews()
        errorCard.addView(
            iconView(R.drawable.oic_warning_fill, 0xFFFF8A80.toInt(), 30),
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        )
        errorCard.addView(
            text("This one will not play", 16f, Color.WHITE, OeaType.medium).apply {
                setPadding(0, dp(10), 0, 0)
                gravity = Gravity.CENTER
            }
        )
        errorCard.addView(
            text(failed ?: "The file is unreadable.", 12.5f, 0xB3FFFFFF.toInt()).apply {
                setPadding(0, dp(6), 0, 0)
                maxWidth = dp(280)
                gravity = Gravity.CENTER
            }
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(
            pill("Try another app", R.drawable.oic_open_in_new, 0xFF8AB4F8.toInt()) {
                current()?.let { openExternally(it.uri) }
            },
            LinearLayout.LayoutParams(-2, dp(38)).apply { marginEnd = dp(8) }
        )
        row.addView(pill("Dismiss", 0, null) { errorCard.visibility = View.GONE }, LinearLayout.LayoutParams(-2, dp(38)))
        errorCard.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        errorCard.visibility = View.VISIBLE
    }

    /**
     * The controls are gestures as much as buttons, and a
     * player whose best features are invisible is a player
     * people call "horrible". Say them once, on the first
     * clip, then never again.
     */
    private fun maybeShowGestureHint() {
        if (OeaVipStore.hintSeen(this)) return
        OeaVipStore.setHintSeen(this, true)
        handler.postDelayed({
            flash("Slide left = brightness • right = volume • double-tap = seek • hold = 2×")
            handler.postDelayed({ flash("Tap once for controls • lock keeps them still") }, 2600L)
        }, 900L)
    }

    private fun togglePlay() {
        val mp = player ?: return
        if (!prepared) return
        if (mp.isPlaying) {
            mp.pause()
        } else {
            requestFocus()
            runCatching { mp.start() }
        }
        onPlayStateChanged()
    }

    private fun onPlayStateChanged() {
        val playing = runCatching { player?.isPlaying == true }.getOrDefault(false)
        playToggle.selected = playing
        playToggle.contentDescription = if (playing) "Pause" else "Play"
        playToggle.icon = drawable(
            if (playing) R.drawable.oic_pause else R.drawable.oic_play_arrow,
            if (playing) Color.BLACK else Color.WHITE
        )
        if (playing) {
            requestFocus()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            scheduleHide()
        } else {
            releaseFocus()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            saveProgress()
            if (!inPip) setChrome(true)
        }
        updatePipParams()
        syncService()
    }

    private fun onFinished() {
        when (loop) {
            OeaVipStore.Loop.ONE -> {
                runCatching { player?.seekTo(0) }
                runCatching { player?.start() }
                onPlayStateChanged()
                return
            }

            OeaVipStore.Loop.ALL -> {
                step(1)
                return
            }

            OeaVipStore.Loop.OFF -> Unit
        }
        if (sleepAfterClip) {
            sleepAfterClip = false
            pauseForSleep("Finished on your cue, at the end of the clip")
            return
        }
        if (index < entries.lastIndex && OeaVipStore.autoNext(this)) {
            saveProgress()
            openEntry(index + 1, 0L)
            return
        }
        onPlayStateChanged()
        clearProgressMark()
        setChrome(true)
    }

    private fun clearProgressMark() {
        current()?.let { OeaVipStore.rememberPosition(this, it.uri, durationMs, durationMs) }
    }

    private fun step(delta: Int) {
        if (entries.size < 2) {
            toast("There is nothing else in the queue")
            return
        }
        val target = when {
            loop == OeaVipStore.Loop.ALL -> (index + delta + entries.size) % entries.size
            else -> (index + delta).coerceIn(0, entries.lastIndex)
        }
        if (target == index) {
            toast(if (delta > 0) "This is the last clip in the queue" else "This is the first clip")
            return
        }
        saveProgress()
        openEntry(target, 0L)
    }

    private fun seekBy(delta: Long) {
        if (!prepared) return
        val now = runCatching { player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
        val limit = if (durationMs > 0L) durationMs else Int.MAX_VALUE.toLong()
        jumpTo((now + delta).coerceIn(0L, limit))
    }

    /**
     * `jumpTo`, not `seekTo`: [OeaVipAudioService.Control] declares `seekTo(position)`
     * for the lock screen and a car, and a private method of the same signature would
     * have had the override call itself.
     */
    private fun jumpTo(target: Long) {
        if (!prepared) return
        val mp = player ?: return
        runCatching { if (Build.VERSION.SDK_INT >= 26) mp.seekTo(target, MediaPlayer.SEEK_CLOSEST) else mp.seekTo(target.toInt()) }
        positionMs = target
        scrub.positionMs = target
        elapsed.text = clock(target)
        saveProgress()
        // The shade's position is pushed, not polled: one call per seek is what the
        // old four-second timer was standing in for.
        syncService()
    }

    private fun applySpeed() {
        val mp = player ?: return
        val value = if (boosting) (speed * 2f).coerceAtMost(4f) else speed
        var applied = value
        runCatching {
            val params = mp.playbackParams
            params.speed = value
            // Faster without going up: the pitch stays where it was, so 1.5× is the
            // same voice sooner rather than a chipmunk. Devices that time-stretch
            // already did this; the ones that resample did not.
            params.pitch = 1f
            mp.playbackParams = params
            // Some decoders clamp or refuse a rate. Ask what took rather than
            // printing a number the player is not running at.
            applied = runCatching { mp.playbackParams.speed }.getOrDefault(value)
        }
        appliedSpeed = applied
        speedPill.text = OeaVipStore.speedLabel(applied) + if (boosting) " held" else ""
        syncService()
    }

    private fun saveProgress() {
        val entry = current() ?: return
        if (durationMs <= 0L) return
        OeaVipStore.rememberPosition(this, entry.uri, positionMs, durationMs)
    }

    private fun tick() {
        val mp = player ?: return
        checkForBackgroundTranscript()
        if (!seeking && prepared) {
            val at = runCatching { mp.currentPosition.toLong() }.getOrDefault(positionMs)
            positionMs = at
            // A PiP activity can sit paused for a long time. Persist its live
            // position periodically so a process reclaim does not lose the whole
            // background viewing session.
            if (inPip && kotlin.math.abs(at - lastPipProgressSaveMs) >= 5_000L) {
                lastPipProgressSaveMs = at
                saveProgress()
            }
            // A paused player reports the same position four times a second. Two
            // formatted strings and a cue lookup per report is work for nothing, so
            // the labels repaint when the position moves, not when the timer fires.
            if (at != lastPaintedMs) {
                lastPaintedMs = at
                scrub.positionMs = at
                elapsed.text = clock(at)
                remaining.text = if (durationMs > 0L) "− ${clock((durationMs - at).coerceAtLeast(0L))} left" else "unknown length"
                paintSubtitle()
            }
        }
        if (runCatching { mp.isPlaying }.getOrDefault(false) != playToggle.selected) onPlayStateChanged()
        // A background run can finish while this player stays open. Without
        // this, lines written minutes ago stayed invisible until the film was
        // reopened — the queue said "written", the player showed nothing, and
        // the queue pill kept showing the last percentage it had painted. The
        // check is a stat and a small folder listing, throttled to a few
        // seconds, and a reload only happens when something actually changed.
        val stampNow = SystemClock.elapsedRealtime()
        if (!subtitleLoadInFlight && stampNow - lastStampCheckMs >= 4_000L) {
            lastStampCheckMs = stampNow
            val entry = current()
            if (entry != null) {
                val fresh = OeaCaptionQueue.stamp(this, entry.uri.toString(), localClipAt(index)?.absolutePath)
                if (fresh != transcriptStamp) loadSubtitles()
            }
            updateQueueUi()
        }
        if (sleepDeadline > 0L) {
            val left = sleepDeadline - SystemClock.elapsedRealtime()
            if (left <= 0L) {
                sleepDeadline = 0L
                pauseForSleep("Sleep timer reached")
            } else {
                sleepPill.text = "${(left / 60_000L) + 1}m"
                if (sleepPill.visibility != View.VISIBLE) sleepPill.visibility = View.VISIBLE
            }
        }
    }

    /**
     * A background queue can finish while this exact clip is still on screen.
     * Watch the private transcript index off the UI thread and load the new track
     * as soon as its verified SRT appears, rather than making the user reopen VIP.
     */
    private fun checkForBackgroundTranscript() {
        if (!prepared || subtitleLoadInFlight || transcriptCheckInFlight) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTranscriptCheckElapsed < 2_000L) return
        lastTranscriptCheckElapsed = now
        val entry = current() ?: return
        val uri = entry.uri.toString()
        val path = localClipAt(index)?.absolutePath
        val knownStamp = transcriptStamp
        transcriptCheckInFlight = true
        PROBE.execute {
            val fresh = runCatching {
                OeaCaptionQueue.stamp(applicationContext, uri, path)
            }.getOrDefault(knownStamp)
            handler.post {
                transcriptCheckInFlight = false
                if (isDestroyed || current()?.uri?.toString() != uri || localClipAt(index)?.absolutePath != path) {
                    return@post
                }
                if (!subtitleLoadInFlight && fresh != transcriptStamp) loadSubtitles()
            }
        }
    }

    private fun pauseForSleep(reason: String) {
        runCatching { player?.pause() }
        onPlayStateChanged()
        setChrome(true)
        flash(reason)
        setSleepPill(null)
    }

    /** @param label null clears it; the pill only shows while a timer is set. */
    private fun setSleepPill(label: String?) {
        if (label == null) {
            sleepPill.visibility = View.GONE
            sleepPill.text = "Sleep"
        } else {
            sleepPill.text = label
            sleepPill.visibility = View.VISIBLE
        }
    }

    /**
     * Draws the cue under the picture — in one language, or in two when a second
     * was chosen, with each line carrying its own direction.
     *
     * The track already has the offset baked in, so the lookup is at the position
     * on the clock. It used to be position + offset on a track that had already
     * been shifted, which applied the delay twice: a five-second nudge moved the
     * words ten.
     */
    private fun paintSubtitle() {
        if (!subtitlesOn) {
            if (subtitleView.visibility != View.GONE) subtitleView.visibility = View.GONE
            return
        }
        // Either line can be the top one. `together` draws its first
        // argument above its second, so the on-top choice is only which track
        // is handed first — one renderer, no second paint path to keep honest.
        val top = if (subtitleSecondOnTop) secondaryTrack else subtitleTrack
        val bottom = if (subtitleSecondOnTop) subtitleTrack else secondaryTrack
        val line = OeaSubtitles.together(top, bottom, positionMs)
        if (line == null) {
            if (subtitleView.visibility != View.GONE) subtitleView.visibility = View.GONE
            return
        }
        if (subtitleView.text != line) {
            subtitleView.text = line
            subtitleView.textSize = 19f * subtitleScale * subtitleTypeScale()
        }
        subtitleView.visibility = View.VISIBLE
    }

    /** Chinese, Japanese and Korean need a little more size to read as easily. */
    private fun subtitleTypeScale(): Float =
        if (subtitleTrack?.language?.wideGlyphs == true || secondaryTrack?.language?.wideGlyphs == true) 1.12f else 1f

    /**
     * Keeps the pill saying what is actually under the picture: the language
     * badge (`EN`), both when two are drawn (`EN + YO`), and never a cue count —
     * the count belongs in the sheet, not in a control you glance at.
     */
    private fun updateSubtitlePill() {
        val primary = subtitleTrack
        val second = secondaryTrack
        ccPill.text = when {
            !subtitlesOn -> "Subtitles off"
            primary == null -> "Subtitles"
            second != null -> "${badgeOf(primary)} + ${badgeOf(second)}"
            else -> badgeOf(primary)
        }
    }

    private fun badgeOf(track: OeaSubtitles.Track?): String = track?.language?.badge ?: "CC"

    /** Everything about this clip's subtitles in one line, for the sheet header. */
    private fun subtitleSummary(): String {
        val primary = subtitleTrack
        val found = subtitleTracks.size
        val files = when {
            found == 0 -> "nothing to read for this clip"
            found == 1 -> "one track for this clip"
            else -> "$found tracks for this clip"
        }
        val now = primary?.let { "${it.language?.english ?: "language not named"} • ${it.count} cues" }
        return listOfNotNull(now, files).joinToString(" • ")
    }

    /** Full tracks before forced ones, named languages first, then by name. */
    private fun orderedTracks(): List<OeaSubtitles.Track> = subtitleTracks.sortedWith(
        compareBy<OeaSubtitles.Track> { if (it.forced) 1 else 0 }
            .thenBy { if (it.language == null) 1 else 0 }
            .thenBy { it.language?.english ?: "" }
            .thenBy { it.name.lowercase(Locale.getDefault()) }
    )

    /** Keeps the strip of pills describing what is actually happening. */
    private fun updateQueueUi() {
        queuePill?.text = queueLabel()
        aspectPill.text = aspect.label
        playToggle.contentDescription = if (runCatching { player?.isPlaying == true }.getOrDefault(false)) "Pause" else "Play"
    }

    // ---------------------------------------------------------------- gestures

    /** The brightness this window is showing, before a slide moves it. */
    private fun brightnessNow(): Float = if (brightness < 0f) systemBrightness() else brightness

    private fun applyBrightness(value: Float) {
        val clamped = value.coerceIn(0.01f, 1f)
        brightness = clamped
        window.attributes = window.attributes.apply { screenBrightness = clamped }
        val percent = (clamped * 100).roundToInt()
        showHud("Brightness", percent / 100f, "$percent%")
    }

    /** The media volume as a fraction, before a slide moves it. */
    private fun volumeNow(): Float =
        runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0).toFloat() /
            volumeSteps().toFloat()

    private fun volumeSteps(): Int =
        runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(15).coerceAtLeast(1)

    private fun applyVolume(value: Float) {
        val max = volumeSteps()
        val clamped = value.coerceIn(0f, 1f)
        runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (clamped * max).roundToInt(), 0) }
        showHud("Volume", clamped, "${(clamped * max).roundToInt()} of $max")
    }

    private fun systemBrightness(): Float = runCatching {
        (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f).coerceIn(0.02f, 1f)
    }.getOrDefault(0.5f)

    private fun clearBrightnessOverride() {
        if (brightness < 0f) return
        brightness = -1f
        window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    private fun showHud(label: String, fraction: Float, value: String) {
        hudLabel.text = "$label  •  $value"
        hudBar.scaleX = fraction.coerceIn(0.04f, 1f)
        hudBar.alpha = 1f
        hud.visibility = View.VISIBLE
        handler.removeCallbacks(hideHud)
        handler.postDelayed(hideHud, 1100L)
    }

    private fun flashSeek(forward: Boolean) {
        seekHint.text = if (forward) "+10s" else "−10s"
        seekHint.alpha = 1f
        seekHint.translationX = if (forward) dp(70).toFloat() else -dp(70).toFloat()
        seekHint.visibility = View.VISIBLE
        seekHint.animate().translationX(0f).setDuration(150L).start()
        handler.removeCallbacks(hideSeekHint)
        handler.postDelayed(hideSeekHint, 700L)
    }

    private fun flash(message: String) {
        seekHint.text = message
        seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHint)
        handler.postDelayed(hideSeekHint, 1800L)
    }

    // ------------------------------------------------------------------ chrome

    /**
     * Held sideways the picture has the least room to spare, so the row of
     * chips — speed, picture, subtitles, queue — steps aside; every one of them
     * is in the ⋮ sheet as well. Standing up they are one tap away again.
     */
    private fun applyChromeHeight() {
        if (!::pillRow.isInitialized || !::bottomBar.isInitialized) return
        val upright = resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE
        val wanted = if (upright) View.VISIBLE else View.GONE
        if (pillRow.visibility != wanted) pillRow.visibility = wanted
        // The "carry on from where you left off" bar sits on top of the
        // controls, so it has to follow their height instead of a number
        // guessed once — the bar is shorter sideways now.
        if (::resumeBar.isInitialized && bottomBar.height > 0) {
            val margin = bottomBar.height + dp(8)
            val params = resumeBar.layoutParams as? FrameLayout.LayoutParams ?: return
            if (params.bottomMargin != margin) {
                params.bottomMargin = margin
                resumeBar.layoutParams = params
            }
        }
    }

    private fun setChrome(visible: Boolean) {
        if (inPip) return
        chromeUp = visible
        if (::subtitleParams.isInitialized) {
            subtitleParams.bottomMargin = if (visible) dp(132) else dp(30)
            subtitleView.layoutParams = subtitleParams
        }
        chrome.animate().cancel()
        if (visible) {
            chrome.visibility = View.VISIBLE
            chrome.alpha = 1f
            scheduleHide()
        } else {
            chrome.animate().alpha(0f).setDuration(160L).withEndAction {
                if (!chromeUp) chrome.visibility = View.GONE
            }.start()
        }
        if (locked) chrome.visibility = View.GONE
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideChrome)
        if (!locked && player?.isPlaying == true) {
            handler.postDelayed(hideChrome, OeaVipStore.hideControlsAfter(this))
        }
    }

    private fun setLocked(value: Boolean) {
        locked = value
        guard.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            setChrome(false)
            lockPill.visibility = View.VISIBLE
            handler.removeCallbacks(hideLockPill)
            handler.postDelayed(hideLockPill, 2600L)
        } else {
            lockPill.visibility = View.GONE
            setChrome(true)
        }
    }

    private fun cycleAspect() {
        val values = OeaVipStore.Aspect.values()
        val next = values[(values.indexOf(aspect) + 1) % values.size]
        aspect = next
        OeaVipStore.setAspect(this, next)
        aspectPill.text = next.label
        fitVideo()
        flash(next.label + " — " + next.blurb)
    }

    // ------------------------------------------------------------------- video

    private fun fitVideo() {
        if (videoWidth <= 0 || videoHeight <= 0) return
        videoFrame.post {
            // Re-read and validate at execution time. openEntry() resets the old
            // dimensions to zero while an earlier posted sizing pass can still
            // be queued; using those torn values used to crash Home on NaN.
            val size = oeaVipVideoSize(
                frameWidth = videoFrame.width,
                frameHeight = videoFrame.height,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                aspect = aspect
            ) ?: return@post
            surface.layoutParams = FrameLayout.LayoutParams(size.width, size.height, Gravity.CENTER)
            surface.requestLayout()
            if (inPip) updatePipParams()
        }
    }

    // --------------------------------------------------------------------- PiP

    private fun enterPip() {
        if (isAudio) {
            toast("A picture-in-picture window needs a video")
            return
        }
        enterPipModeOrFallback()
    }

    /** Use the platform task when the transition actually succeeds; otherwise
     * take the same custom-window path for a missing feature, false return or OEM
     * exception. Both the button and Home/gesture entry go through this rule. */
    private fun enterPipModeOrFallback() {
        val fallback = shouldUseOeaVipPipFallback(platformPipAvailable()) {
            enterPictureInPictureMode(pipParams())
        }
        if (fallback) {
            runCatching { oeaPip() }
                .onFailure { toast("VIP could not open a picture-in-picture window") }
        }
    }

    /**
     * Android 13 hides any notification the app was never allowed to post, and the
     * background-audio notification is the transport controls — without it the
     * feature still plays but cannot be paused from the shade or a headset.
     *
     * Asked where the user turns the feature on rather than at launch: a permission
     * dialog on a video player's first frame is noise.
     */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = runCatching {
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
        }.getOrDefault(android.content.pm.PackageManager.PERMISSION_DENIED)
        if (granted == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        runCatching {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
    }

    /**
     * Runs [action] once the recognizer has the permission it insists on.
     *
     * A phone's speech service refuses to run without `RECORD_AUDIO` even when it
     * is handed a file's audio instead of a microphone — it checks the permission
     * when the recognizer is created. Asking for it here, at the moment the button
     * is tapped, is the difference between "it works" and "it failed an hour later
     * with a message about permissions". Nothing is recorded from the room.
     */
    private fun withMicPermission(action: () -> Unit) {
        if (OeaSpeechSupport.granted(this)) {
            action()
            return
        }
        afterMic = action
        val asked = runCatching {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            true
        }.getOrDefault(false)
        if (!asked) {
            afterMic = null
            toast("Android will not ask for the microphone permission; grant it in OEA's app settings")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MIC) return
        val action = afterMic
        afterMic = null
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
        } else {
            toast(
                "The recognizer needs the microphone permission before it will read a film's own audio — " +
                    "nothing is recorded from the room, and the film does not have to be playing"
            )
        }
    }

    /** Android's own PiP: a system task this phone may simply not have. */
    private fun platformPipAvailable(): Boolean =
        runCatching {
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
        }.getOrDefault(false)

    /**
     * OEA's own picture-in-picture.
     *
     * Android's PiP is a device feature, not an app setting: without
     * FEATURE_PICTURE_IN_PICTURE there is no PiP task for any app to enter.
     * OEA cannot create that task, so it draws its own floating window from
     * the multitasking family instead — the video is VIP's own decoder, so it
     * goes straight into that window's surface with no virtual display and no
     * launch ladder in between.
     *
     * The player hands the clip over and finishes; the window owns playback
     * from here until the user expands it again or closes it.
     */
    private fun oeaPip() {
        if (isAudio) {
            toast("A picture-in-picture window needs a video")
            return
        }
        val blocked = OeaVipPip.blocked(this)
        if (blocked != null) {
            toast(blocked)
            return
        }
        val livePosition = if (prepared) {
            runCatching { player?.currentPosition?.toLong() }.getOrNull()?.takeIf { it > 0L }
        } else {
            null
        }
        val at = livePosition ?: positionMs.coerceAtLeast(0L)
        saveProgress()
        val handoff = Intent(intent).apply {
            // The queue and index already describe the list; only the position
            // moves, because the window starts a fresh decoder.
            putExtra(EXTRA_START_AT, at)
        }
        val error = OeaVipPip.start(applicationContext, handoff, at)
        if (error != null) {
            toast(error)
            return
        }
        // Playback now belongs to the window. Finishing also stops this
        // activity's decoder, which is exactly what must happen: two decoders
        // on one file would fight over the audio focus.
        runCatching { player?.stop() }
        finish()
    }

    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (videoWidth > 0 && videoHeight > 0) {
            val ratio = videoWidth.toFloat() / videoHeight.toFloat()
            builder.setAspectRatio(Rational((ratio.coerceIn(1f / 2.39f, 2.39f) * 1000).roundToInt(), 1000))
        }
        val queueActions = oeaVipPipQueueActions(index, entries.size, loop)
        val actions = ArrayList<RemoteAction>(3)
        if (queueActions.previous) {
            actions.add(remote(R.drawable.oic_skip_previous, "Previous clip", ACTION_PIP_PREV))
        }
        actions.add(
            remote(
                if (runCatching { player?.isPlaying == true }.getOrDefault(false)) R.drawable.oic_pause else R.drawable.oic_play_arrow,
                if (runCatching { player?.isPlaying == true }.getOrDefault(false)) "Pause" else "Play",
                ACTION_PIP_PLAY
            )
        )
        if (queueActions.next) {
            actions.add(remote(R.drawable.oic_skip_next, "Next clip", ACTION_PIP_NEXT))
        }
        runCatching { builder.setActions(actions) }
        return builder.build()
    }

    private fun remote(icon: Int, label: String, action: String): RemoteAction {
        val intent = Intent(action).setPackage(packageName)
        val pending = android.app.PendingIntent.getBroadcast(
            this, action.hashCode(), intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        // The notification shade tints action icons itself, so the vector goes in
        // as the system drew it rather than with a hand-picked colour.
        val badge = android.graphics.drawable.Icon.createWithResource(packageName, icon)
        return RemoteAction(badge, label, label, pending)
    }

    private fun updatePipParams() {
        if (!inPip) return
        runCatching { setPictureInPictureParams(pipParams()) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isAudio || locked || inPip || isInPictureInPictureMode) return
        if (!runCatching { player?.isPlaying == true }.getOrDefault(false)) return
        enterPipModeOrFallback()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration?) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) {
            lastPipProgressSaveMs = positionMs
            // onPause may precede this callback on some builds; keep the
            // lightweight PiP ticker alive for exact position saves/expansion.
            handler.removeCallbacks(ticker)
            handler.post(ticker)
            chrome.visibility = View.GONE
            subtitleView.visibility = View.GONE
            resumeBar.visibility = View.GONE
            guard.visibility = View.GONE
        } else {
            setChrome(true)
            fitVideo()
        }
        updatePipParams()
    }

    // ------------------------------------------------------------------ audio

    private fun requestFocus() {
        if (focusRequest != null) return
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(if (isAudio) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                val playing = runCatching { player?.isPlaying == true }.getOrDefault(false)
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) {
                        runCatching { player?.pause() }
                        onPlayStateChanged()
                    }

                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> if (playing) {
                        runCatching { player?.setVolume(0.35f, 0.35f) }
                    }

                    AudioManager.AUDIOFOCUS_GAIN -> runCatching { player?.setVolume(1f, 1f) }
                }
            }
            .build()
        focusRequest = request
        val granted = runCatching { audio.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        // A refusal is not a request we hold: keeping the field non-null here meant
        // VIP never asked again for the rest of the clip.
        if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focusRequest = null
    }

    /**
     * Hands the audio back the moment VIP stops making noise.
     *
     * Focus used to be abandoned only in `onDestroy`, so a paused VIP sat on the
     * `AUDIOFOCUS_GAIN` it took while playing: music that ducked or paused for the
     * video stayed down until the player itself was destroyed.
     */
    private fun releaseFocus() {
        val request = focusRequest ?: return
        focusRequest = null
        runCatching { audio.abandonAudioFocusRequest(request) }
        // The duck is a player volume as well as a focus state: clear it, so the next
        // clip does not start at the level a call or a notification left behind.
        runCatching { player?.setVolume(1f, 1f) }
    }

    private fun stopFx() {
        runCatching { fx?.release() }
        fx = null
    }

    private fun syncService() {
        val keep = isAudio && OeaVipStore.backgroundAudio(this)
        if (!keep) {
            if (OeaVipAudioService.running) OeaVipAudioService.stop(this)
            return
        }
        if (OeaVipAudioService.running) OeaVipAudioService.update(this, status()) else OeaVipAudioService.start(this, this, status())
    }

    // -------------------------------------------------- OeaVipAudioService.Control

    override fun status(): OeaVipAudioService.Status = OeaVipAudioService.Status(
        title = title.substringBeforeLast('.'),
        subtitle = listOfNotNull(album.takeIf { it.isNotBlank() }, queueLabel().takeIf { entries.size > 1 }).joinToString("  •  "),
        playing = runCatching { player?.isPlaying == true }.getOrDefault(false),
        positionMs = positionMs,
        durationMs = durationMs,
        speed = appliedSpeed,
        art = artwork
    )

    override fun togglePlayPause() = togglePlay()

    override fun next() = step(1)

    override fun previous() = step(-1)

    override fun skipBy(deltaMs: Long) = seekBy(deltaMs)

    /** A lock-screen or car seek: an absolute position, clamped to the clip. */
    override fun seekTo(positionMs: Long) {
        val limit = if (durationMs > 0L) durationMs else positionMs.coerceAtLeast(0L)
        jumpTo(positionMs.coerceIn(0L, limit))
    }

    override fun dismiss() {
        saveProgress()
        OeaVipAudioService.stop(this)
        finishAndRemoveTask()
    }

    // -------------------------------------------------------------------- sheets

    private fun sheet(title: String, subtitle: String? = null, build: (OeaVipSheet) -> Unit): OeaVipSheet {
        val sheet = OeaVipSheet.build(this, OeaTheme.resolve(this), title, subtitle)
        build(sheet)
        sheet.show()
        return sheet
    }

    private fun showSpeedSheet() {
        sheet("Speed", "Long-press the picture for a temporary 2×") { panel ->
            panel.heading("Playback rate")
            val labels = OeaVipStore.SPEEDS.map { OeaVipStore.speedLabel(it) }
            val current = OeaVipStore.SPEEDS.indexOfFirst { Math.abs(it - speed) < 0.01f }.coerceAtLeast(0)
            panel.chips(panel.panel, labels, current) { pick ->
                speed = OeaVipStore.SPEEDS[pick]
                OeaVipStore.setSpeed(this, speed)
                applySpeed()
            }
            panel.heading("Repeat")
            val group = panel.group()
            OeaVipStore.Loop.values().forEachIndexed { position, mode ->
                panel.row(group, R.drawable.oic_repeat, mode.label, loopBlurb(mode),
                    selected = loop == mode, onClick = {
                        loop = mode
                        OeaVipStore.setLoop(this, mode)
                        panel.dismiss()
                        flash(mode.label)
                    })
            }
            panel.note("Speed is kept for the next clip too. Audio pitch follows the rate, because that is what Android's player does.")
        }
    }

    private fun loopBlurb(mode: OeaVipStore.Loop): String = when (mode) {
        OeaVipStore.Loop.OFF -> if (OeaVipStore.autoNext(this)) "Move to the next clip in the queue" else "Stop when this clip ends"
        OeaVipStore.Loop.ONE -> "Start this clip over, forever"
        OeaVipStore.Loop.ALL -> "Round the whole queue"
    }

    private fun showSleepSheet() {
        sheet("Sleep timer", if (sleepDeadline > 0L) "Pauses in ${((sleepDeadline - SystemClock.elapsedRealtime()) / 60_000L) + 1} min" else "Nothing scheduled") { panel ->
            val group = panel.group()
            listOf(10L, 20L, 30L, 45L, 60L, 90L).forEach { minutes ->
                panel.row(group, R.drawable.oic_timer, "$minutes minutes", "Pause when the time is up", onClick = {
                    sleepDeadline = SystemClock.elapsedRealtime() + minutes * 60_000L
                    sleepAfterClip = false
                    setSleepPill("$minutes m")
                    panel.dismiss()
                })
            }
            panel.row(group, R.drawable.oic_bedtime, "After this clip", "Finish the clip you are on, then stop",
                selected = sleepAfterClip, onClick = {
                    sleepAfterClip = !sleepAfterClip
                    sleepDeadline = 0L
                    setSleepPill(if (sleepAfterClip) "1 clip" else null)
                    panel.dismiss()
                })
            panel.row(group, R.drawable.oic_close, "Turn it off", selected = false, onClick = {
                sleepDeadline = 0L
                sleepAfterClip = false
                setSleepPill(null)
                panel.dismiss()
            })
        }
    }

    private fun showSubtitleSheet() {
        val found = orderedTracks()
        val remembered = OeaVipStore.subtitleFor(this, current()?.uri)
        val pickedByHand = remembered?.takeIf { uri -> found.none { it.origin == uri.toString() } }
        sheet("Subtitles", subtitleSummary()) { panel ->
            val group = panel.group()
            panel.switch(group, R.drawable.oic_subtitles, "Show them", "Drawn over the picture, above the controls", subtitlesOn) { value ->
                subtitlesOn = value
                OeaVipStore.setSubtitlesOn(this, value)
                paintSubtitle()
                updateSubtitlePill()
            }
            panel.slider(
                panel.panel, "Text size", 0.6f, 2.4f, 0, subtitleScale,
                { value -> "${(value * 100).roundToInt()}%" },
                { value, final ->
                    subtitleScale = value
                    paintSubtitle()
                    if (final) OeaVipStore.setSubtitleSize(this, value)
                }
            )
            panel.slider(
                panel.panel, "Time offset", -10_000f, 10_000f, 0, subtitleOffset.toFloat(),
                { value -> "%+.1f s".format(value / 1000f) },
                { value, final ->
                    subtitleOffset = value.toLong()
                    base?.let { subtitleTrack = OeaSubtitles.shifted(it, subtitleOffset) }
                    baseSecondary?.let { secondaryTrack = OeaSubtitles.shifted(it, subtitleOffset) }
                    paintSubtitle()
                    if (final) OeaVipStore.setSubtitleOffset(this, subtitleOffset)
                }
            )

            if (found.isEmpty()) {
                panel.heading("No subtitles in this clip")
                panel.note("VIP looks beside the clip and one folder down — Subs, Subtitles, Captions — for .srt, .vtt, .ass and .ssa files named after it, and inside an MKV or MP4 for tracks muxed into it. One that lives somewhere else can be picked below, and one that does not exist at all can be written from the sound.")
            } else {
                panel.heading(if (found.size == 1) "The file beside this clip" else "${found.size} subtitle files")
                val list = panel.group()
                found.forEach { track ->
                    val chosen = track.name == subtitleTrack?.name
                    panel.row(
                        list,
                        if (chosen) R.drawable.oic_check else R.drawable.oic_subtitles,
                        track.language?.label ?: track.name,
                        listOfNotNull(
                            "${track.count} cues",
                            if (track.forced) "forced" else null,
                            if (track.sdh) "SDH" else null
                        ).joinToString(" • "),
                        value = track.language?.badge,
                        selected = chosen,
                        onClick = {
                            chooseSubtitle(track)
                            panel.dismiss()
                        }
                    )
                }
                panel.row(
                    list, R.drawable.oic_close, "Nothing",
                    "Take the words off the picture without forgetting this choice",
                    selected = subtitleTrack == null || !subtitlesOn,
                    onClick = {
                        subtitlesOn = false
                        OeaVipStore.setSubtitlesOn(this, false)
                        paintSubtitle()
                        updateSubtitlePill()
                        panel.dismiss()
                    }
                )
            }

            if (found.size > 1) {
                panel.heading("Second language")
                val second = panel.group()
                panel.row(second, R.drawable.oic_close, "Off", "One language at a time",
                    selected = secondaryTrack == null, onClick = {
                        chooseSecond(null)
                        panel.dismiss()
                    })
                found.filter { it.name != subtitleTrack?.name }.forEach { track ->
                    val chosen = track.name == secondaryTrack?.name
                    panel.row(
                        second,
                        if (chosen) R.drawable.oic_check else R.drawable.oic_subtitles,
                        track.language?.label ?: track.name,
                        if (subtitleSecondOnTop) "Above the first line" else "Under the first line",
                        value = track.language?.badge,
                        selected = chosen,
                        onClick = {
                            chooseSecond(track)
                            panel.dismiss()
                        }
                    )
                }
                panel.switch(
                    second, R.drawable.oic_subtitles, "Second language on top",
                    "Read the second line above the first one", subtitleSecondOnTop
                ) { value ->
                    subtitleSecondOnTop = value
                    OeaVipStore.setSecondSubtitleOnTop(this, value)
                    paintSubtitle()
                }
            }

            panel.heading("Preferred language")
            val preference = panel.group()
            val preferred = OeaVipStore.preferredSubtitleLanguage(this)
            panel.row(
                preference, R.drawable.oic_public,
                preferred?.label ?: "Language not in the list",
                if (OeaVipStore.subtitleLanguageTag(this) == OeaVipStore.LANGUAGE_AUTO) "The phone's own language" else "Opened first when a clip has it",
                onClick = {
                    panel.dismiss()
                    showPreferredLanguageSheet()
                }
            )

            panel.heading("From the internet")
            val online = panel.group()
            // The one thing VIP could not do: a film nobody transcibed here, with a
            // subtitle that exists somewhere. It says where the file goes and what
            // it will be called before anything is downloaded.
            panel.row(
                online, R.drawable.oic_public,
                "Search OpenSubtitles",
                if (OeaSubtitleWeb.hasKey(this)) {
                    "For \"${OeaSubtitleSearch.parse(title).title}\" — the file is kept with the film"
                } else {
                    "Needs a free API key — tap to add yours"
                },
                onClick = {
                    panel.dismiss()
                    if (OeaSubtitleWeb.hasKey(this)) showSubtitleSearchSheet() else showApiKeySheet(null)
                }
            )
            panel.row(
                online, R.drawable.oic_lock,
                if (OeaSubtitleWeb.hasKey(this)) "OpenSubtitles key" else "OpenSubtitles key — not set",
                if (OeaSubtitleWeb.hasKey(this)) "Set on this phone • tap to change or remove"
                else "Searching the internet is off until one is added",
                onClick = {
                    panel.dismiss()
                    showApiKeySheet(null)
                }
            )

            panel.heading("Load a file")
            val load = panel.group()
            panel.row(
                load, R.drawable.oic_folder, "Pick a subtitle file",
                "A .srt or .vtt anywhere on this phone", onClick = {
                    panel.dismiss()
                    pickSubtitleFile()
                }
            )
            panel.note(
                "No picking needed for the VIP subtitles folder: drop a file named like the film " +
                    "(Moonlight.en.srt) into Downloads › VIP subtitles and it appears here by itself."
            )
            subtitleTrack?.let { current ->
                panel.row(
                    load, R.drawable.oic_file_download, "Save this language as .srt",
                    current.language?.let { "${it.english}, ${current.count} cues, as it is drawn" } ?: "${current.count} cues",
                    onClick = {
                        panel.dismiss()
                        saveSubtitleFile(current)
                    }
                )
            }
            if (pickedByHand != null) {
                panel.row(
                    load, R.drawable.oic_refresh,
                    "Forget ${pickedByHand.lastPathSegment ?: "the picked file"}",
                    "VIP goes back to the files beside the clip", onClick = {
                        forgetSubtitles()
                        panel.dismiss()
                    }
                )
            }
            panel.heading("From the sound")
            val sound = panel.group()
            val sourcePlan = captionPlan()
            val spoken = OeaSubtitleLanguages.resolve(sourcePlan.tag)
            panel.row(
                sound, R.drawable.oic_mic,
                "Write subtitles from the sound",
                spoken?.let { "Audio metadata/default plan: ${it.english} • not live" }
                    ?: sourcePlan.summary(),
                onClick = {
                    panel.dismiss()
                    showCaptionSheet()
                }
            )
            val captionKey = current()?.let { entry ->
                OeaCaptionQueue.key(entry.uri.toString(), localClipAt(index)?.absolutePath)
            }
            val queued = captionKey?.let { OeaCaptionQueue.job(this, it) }
            panel.row(
                sound, R.drawable.oic_schedule,
                if (queued == null) "Write it for later, in the background" else "In the subtitle queue",
                queued?.let { OeaCaptionQueue.progressText(it) }
                    ?: "Runs while you watch something else, so it never delays this film",
                onClick = {
                    panel.dismiss()
                    queueCurrent()
                }
            )
            val captionTarget = OeaVipStore.captionTarget(this)
            panel.row(
                sound, R.drawable.oic_public,
                "Also write it in another language",
                captionTarget?.let { "Into ${it.english}, in the same background run" }
                    ?: "Off — the transcript stays in the language spoken",
                onClick = {
                    panel.dismiss()
                    showCaptionTargetSheet()
                }
            )
            val queuedCount = OeaCaptionQueue.jobs(this).size
            if (queuedCount > 0) {
                panel.row(
                    sound, R.drawable.oic_view_list, "Subtitle queue",
                    if (queuedCount == 1) "1 clip" else "$queuedCount clips",
                    onClick = {
                        panel.dismiss()
                        showCaptionQueue()
                    }
                )
            }
            val translatable = subtitleTrack?.takeIf { OeaTranslate.supports(it.language?.tag) }
            if (translatable != null) {
                panel.row(
                    sound, R.drawable.oic_public,
                    "Translate this into another language",
                    "${translatable.language?.english}, ${translatable.count} cues, on the phone",
                    onClick = {
                        panel.dismiss()
                        showTranslateSheet(translatable)
                    }
                )
            }
            panel.note("VIP reads .srt, .vtt and the dialogue of .ass/.ssa itself, plus the text tracks muxed into an MKV or MP4, so the size, the delay and which language sits under which are yours. What it cannot find it can write from the soundtrack on Android 13 or newer — timed from the audio, worded by the phone's recognizer — and any track it has can be translated on the device.")
        }
    }

    /**
     * Switches the language under the picture and remembers it for this clip: the
     * same episode a week later opens on the language you watched it in.
     */
    private fun chooseSubtitle(track: OeaSubtitles.Track) {
        base = track
        subtitleTrack = OeaSubtitles.shifted(track, subtitleOffset)
        subtitlesOn = true
        OeaVipStore.setSubtitlesOn(this, true)
        // The same file cannot be both lines.
        if (secondaryTrack?.name == track.name) {
            baseSecondary = null
            secondaryTrack = null
            OeaVipStore.setSecondSubtitleTag(this, OeaVipStore.LANGUAGE_OFF)
        }
        OeaVipStore.rememberSubtitle(this, current()?.uri, sourceOf(track))
        paintSubtitle()
        updateSubtitlePill()
    }

    /** Puts a second language under the first, or takes it away with null. */
    private fun chooseSecond(track: OeaSubtitles.Track?) {
        if (track == null || track.name == subtitleTrack?.name) {
            baseSecondary = null
            secondaryTrack = null
            OeaVipStore.setSecondSubtitleTag(this, OeaVipStore.LANGUAGE_OFF)
        } else {
            baseSecondary = track
            secondaryTrack = OeaSubtitles.shifted(track, subtitleOffset)
            subtitlesOn = true
            OeaVipStore.setSubtitlesOn(this, true)
            OeaVipStore.setSecondSubtitleTag(this, track.language?.tag ?: OeaVipStore.LANGUAGE_OFF)
        }
        paintSubtitle()
        updateSubtitlePill()
    }

    /** Where a track's cues were read from, as a URI that can be read again. */
    private fun sourceOf(track: OeaSubtitles.Track): Uri? =
        track.origin?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /**
     * Writes the language on screen out as SubRip, through Android's own
     * create-a-document sheet: a track that exists only beside this film can then
     * travel to another player, another phone or a translator.
     */
    private fun saveSubtitleFile(track: OeaSubtitles.Track) {
        val stem = title.substringBeforeLast('.').ifBlank { "subtitles" }
        val name = "$stem.${track.language?.primary ?: "und"}.srt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/x-subrip"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        val started = runCatching {
            startActivityForResult(intent, REQUEST_EXPORT_SUBTITLE)
            true
        }.getOrDefault(false)
        if (!started) {
            toast("Android would not open the save sheet")
            return
        }
        exportTrack = track
    }

    /**
     * The language VIP reaches for first. The languages beside this clip come
     * before the full list: finding the three you own among a hundred is not a
     * setting, it is a search.
     */
    private fun showPreferredLanguageSheet() {
        val current = OeaVipStore.subtitleLanguageTag(this)
        sheet("Preferred language", "Opened first whenever a clip has more than one") { panel ->
            val auto = panel.group()
            val phone = OeaSubtitleLanguages.deviceDefault()
            panel.row(
                auto, R.drawable.oic_public, "The phone's language",
                phone?.let { "Now $it" } ?: "Taken from the phone's own setting",
                selected = current == OeaVipStore.LANGUAGE_AUTO, onClick = {
                    OeaVipStore.setSubtitleLanguageTag(this, OeaVipStore.LANGUAGE_AUTO)
                    panel.dismiss()
                    toast("Preferred subtitle language: the phone's")
                }
            )
            val here = orderedTracks().mapNotNull { it.language }.distinctBy { it.tag }
            if (here.isNotEmpty()) {
                panel.heading("Beside this clip")
                val local = panel.group()
                here.forEach { language -> languageRow(panel, local, language, current) }
            }
            panel.heading("Every language VIP knows")
            val all = panel.group()
            OeaSubtitleLanguages.all.forEach { language -> languageRow(panel, all, language, current) }
            panel.note("A language VIP does not have a name for still works: the cues are drawn exactly the same, and the badge says CC. This is only the order VIP looks in.")
        }
    }

    private fun languageRow(
        panel: OeaVipSheet,
        group: LinearLayout,
        language: OeaSubtitleLanguages.Language,
        current: String,
        onPick: ((OeaSubtitleLanguages.Language) -> Unit)? = null
    ) {
        val chosen = current == language.tag
        panel.row(
            group,
            if (chosen) R.drawable.oic_check else 0,
            language.label,
            null,
            value = language.badge,
            selected = chosen,
            onClick = {
                if (onPick != null) {
                    onPick(language)
                } else {
                    OeaVipStore.setSubtitleLanguageTag(this, language.tag)
                    toast("Preferred subtitle language: ${language.english}")
                }
                panel.dismiss()
            }
        )
    }

    // ------------------------------------------------- writing from the sound

    /**
     * The sheet that writes subtitles for a clip that has none.
     *
     * The spoken language is asked for separately from the subtitle language on
     * purpose: a viewer may read Yoruba subtitles over English films, and
     * transcribing an English film as Yoruba produces confident nonsense. The
     * first thing the sheet says is who does the listening, because an online
     * recognizer means the film's audio leaves the phone.
     */
    private fun showCaptionSheet() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast("Writing subtitles from the sound needs Android 13 or newer")
            return
        }
        val plan = captionPlan()
        val spoken = OeaSubtitleLanguages.resolve(plan.tag)
        val onDevice = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(this) }.getOrDefault(false)
        sheet(
            "Write from sound — delayed, not live",
            if (onDevice) "The phone starts with its offline recognizer" else "The audio goes to an online recognizer"
        ) { panel ->
            panel.note(
                "Not live: VIP first reads and transcribes the selected part of the film. Its cues appear only after that work " +
                    "finishes; this run cannot subtitle the current scene with acceptable live latency. For hands-off work, use " +
                    "the background queue."
            )
            panel.note(
                if (onDevice) {
                    "The phone's offline recognizer is tried first. If it hears no words, VIP retries with the online recognizer, " +
                        "which sends the film audio off this phone. The timing is measured here; install the spoken-language pack " +
                        "or stop the run if you do not want that fallback."
                } else {
                    "This phone has no offline recognizer OEA can use, so it sends the film audio to an online recognizer. " +
                        "The timing is still measured here from the audio."
                }
            )
            val health = panel.status("Checking this phone's recognizer…")
            health.maxLines = 8
            val askedTag = plan.tag.takeIf { it.isNotBlank() }
                ?: OeaSubtitleLanguages.deviceDefault()?.tag.orEmpty()
            OeaSpeechSupport.ask(this, askedTag) { report ->
                val label = spoken?.english
                    ?: OeaSubtitleLanguages.deviceDefault()?.english
                    ?: "the phone's language"
                health.text = OeaSpeechSupport.summary(report, label)
                if (report.permission && report.answered && report.supportedOffline &&
                    !report.installed && !report.pending
                ) {
                    health.text = "${health.text}\nTap here to download the $label pack now."
                    health.setOnClickListener {
                        OeaSpeechSupport.downloadPack(this, report.tag) { sent ->
                            health.text = if (sent) {
                                "Android is downloading the $label pack. VIP uses it as soon as it is installed."
                            } else {
                                "Android would not start the download — install it in Settings → System → Languages → Voice input."
                            }
                        }
                    }
                }
            }
            val language = panel.group()
            panel.row(
                language, R.drawable.oic_mic,
                "Film audio / recognition language — ${spoken?.english ?: "not chosen"}",
                plan.summary(),
                value = spoken?.badge ?: "CC",
                onClick = {
                    panel.dismiss()
                    showCaptionLanguageSheet()
                }
            )
            if (plan.ambiguous) {
                panel.note(
                    "The file lists ${plan.spoken.size} audio-language tags. VIP tries to decode the stream matching " +
                        "${spoken?.english ?: plan.tag}; if the tags are wrong, correct this film's language above."
                )
            }
            panel.heading("Choose a part to write (cues appear after processing)")
            val range = panel.group()
            panel.row(range, R.drawable.oic_subtitles, "Write the whole clip", "Full transcript, after the audio pass finishes", onClick = {
                panel.dismiss()
                startCaption(0L, Long.MAX_VALUE)
            })
            panel.row(
                range, R.drawable.oic_timer, "Write a 20-minute section",
                "From ${clock(positionMs)} • still delayed, not live", onClick = {
                    panel.dismiss()
                    startCaption(positionMs, positionMs + 20 * 60_000L)
                }
            )
            panel.note(
                "A film-length transcript can take a long time—often around a third of the film's length on a recent phone, " +
                    "longer if the phone heats up. In-player writing shows progress but does not feed live captions. The queue " +
                    "does the same work with the player closed; stopping keeps checkpointed lines for a later resume."
            )
        }
    }

    /**
     * The language the film's own sound is in, as the container states it.
     *
     * Reading a container's track list is a disk walk, so the raw tags are cached
     * for the clip on screen. The list is metadata, not a sound-based identification;
     * an empty/undetermined tag means the file did not state a language.
     */
    private fun filmSpokenLanguages(): List<String> {
        val entry = current() ?: return emptyList()
        val path = localClipAt(index)?.absolutePath
        val identity = "${entry.uri}\u001F${path.orEmpty()}"
        if (spokenCacheUri == identity && spokenCache != null) return spokenCache.orEmpty()
        val found = OeaCaptionAudio.languages(this, entry.uri, path)
        spokenCacheUri = identity
        spokenCache = found
        return found
    }

    /** What this film should be listened for in, and who decided. */
    private fun captionPlan(): OeaCaptionLanguage.Plan = OeaCaptionLanguage.plan(
        spokenTags = filmSpokenLanguages(),
        chosenTag = OeaVipStore.captionLanguageTag(this).takeIf { it != OeaVipStore.LANGUAGE_AUTO },
        phoneTag = OeaSubtitleLanguages.deviceDefault()?.tag,
        filmOverrideTag = OeaVipStore.captionAudioOverride(
            this,
            current()?.uri,
            localClipAt(index)?.absolutePath
        )
    )

    /**
     * The viewer's chosen output language for a film written from the sound, when
     * this phone can actually translate the spoken language into it. The
     * background queue has done write-then-translate in one run for a while; the
     * player does the same now instead of leaving the second half as an extra tap.
     */
    private fun captionTargetLanguage(fromTag: String): OeaSubtitleLanguages.Language? {
        val tag = OeaVipStore.captionTargetTag(this).takeIf { it.isNotBlank() } ?: return null
        val target = OeaSubtitleLanguages.resolve(tag) ?: return null
        return target.takeIf { OeaTranslate.canTranslate(fromTag, it.tag) }
    }

    // ------------------------------------------------- searching the internet

    /**
     * Asks OpenSubtitles what exists for the clip on screen.
     *
     * The query is built from the file name — release noise, codec, group and
     * resolution all removed — because a database has the film's title in it and
     * nothing else. The language is the one the viewer reads, not the one the film is
     * spoken in: they are different questions, and this one is about reading.
     */
    private fun showSubtitleSearchSheet() {
        val entry = current() ?: return
        val parsed = OeaSubtitleSearch.parse(title.ifBlank { entry.title })
        val wanted = OeaVipStore.subtitleLanguageTag(this)
            .takeIf { it != OeaVipStore.LANGUAGE_AUTO }
            ?: OeaSubtitleLanguages.deviceDefault()?.tag
        // Built, not shown by the helper: the answer has to be able to close this
        // sheet, and the sheet has to be on screen while the request is in flight.
        val searching = OeaVipSheet.build(
            this, OeaTheme.resolve(this), "Search OpenSubtitles",
            "${parsed.display} • subtitles from the internet"
        )
        // `panel` is the sheet's own root view: the builder hands back the sheet, and
        // its panel is what rows go into.
        val panel = searching
        panel.note(
            "VIP asks OpenSubtitles for the film's own title, not its file name: \"${parsed.title}\" " +
                (parsed.year?.let { "($it) " } ?: "") +
                "is what a database has. The file it downloads is saved beside the film and kept, so it opens instantly next time and belongs to you like any file on this phone."
        )

        if (!OeaSubtitleWeb.hasKey(this)) {
            panel.row(
                panel.group(), R.drawable.oic_lock, "Add your OpenSubtitles API key",
                "Free, from opensubtitles.com — VIP does not ship one", onClick = {
                    panel.dismiss()
                    showApiKeySheet(null)
                }
            )
            searching.show()
            return
        }

        panel.heading("What to search for")
        val details = panel.group()
        panel.row(
            details, R.drawable.oic_search,
            parsed.title,
            listOfNotNull(
                parsed.year?.toString(),
                parsed.season?.let { s -> "season $s" },
                parsed.episode?.let { e -> "episode $e" }
            ).joinToString(" • ").ifBlank { "Title read from the file" }
        )
        panel.row(
            details, R.drawable.oic_public,
            wanted?.let { OeaSubtitleLanguages.resolve(it)?.english } ?: "Any language",
            "Change it in the preferred-language row above",
            value = wanted?.let { OeaSubtitleLanguages.resolve(it)?.badge } ?: "ALL"
        )

        panel.status("Asking OpenSubtitles…")

        // Searching starts once the sheet is actually on screen, not while it is
        // being built: on a slow connection the "asking…" line has to be visible
        // while it asks, and the answer must land on a sheet that exists.
        searching.show()
        OeaSubtitleWeb.searchLater(
            this,
            OeaSubtitleWeb.Query(
                title = title.ifBlank { entry.title },
                year = parsed.year,
                season = parsed.season,
                episode = parsed.episode,
                language = wanted
            ),
            clipName = title.ifBlank { entry.title }
        ) { outcome ->
            searching.dismiss()
            outcome.onSuccess { showSubtitleHitsSheet(it) }
            outcome.onFailure { showSubtitleSearchFailed(it, parsed) }
        }
    }

    /** The results, ranked, with what each one claims to be. */
    private fun showSubtitleHitsSheet(result: OeaSubtitleSearch.Result) {
        sheet("Subtitles found", result.note) { panel ->
            if (result.hits.isEmpty()) {
                panel.note(result.note)
                panel.buttons("Search again" to {
                    panel.dismiss()
                    showSubtitleSearchSheet()
                })
                return@sheet
            }
            val languages = OeaSubtitleSearch.languagesIn(result.hits)
            panel.note(result.note)
            panel.heading("Closest to this film first")
            val group = panel.group()
            result.hits.take(30).forEach { hit ->
                panel.row(
                    group,
                    R.drawable.oic_file_download,
                    OeaSubtitleLanguages.resolve(hit.language)?.english ?: hit.language.uppercase(Locale.ROOT),
                    hit.summary(),
                    value = OeaSubtitleLanguages.resolve(hit.language)?.badge,
                    onClick = {
                        panel.dismiss()
                        downloadSubtitle(hit)
                    }
                )
            }
            if (languages.size > 1) {
                panel.note(
                    "This search came back in ${languages.size} languages. Changing the preferred language makes the next " +
                        "search ask only for that one, which is faster than reading the list."
                )
            }
        }
    }

    /** A search that failed, in words that say which thing to fix. */
    private fun showSubtitleSearchFailed(error: Throwable, parsed: OeaSubtitleSearch.Parsed) {
        val failure = error as? OeaSubtitleWeb.Failure
        sheet("The search did not work", parsed.display) { panel ->
            panel.note(failure?.message ?: (error.message ?: "The search failed and did not say why."))
            val group = panel.group()
            if (failure?.needsKey == true) {
                panel.row(
                    group, R.drawable.oic_lock, "Add your OpenSubtitles API key",
                    "opensubtitles.com issues one for free", onClick = {
                        panel.dismiss()
                        showApiKeySheet(null)
                    }
                )
            }
            if (failure?.retryable != false) {
                panel.row(
                    group, R.drawable.oic_refresh, "Try again",
                    "The same search, once more", onClick = {
                        panel.dismiss()
                        showSubtitleSearchSheet()
                    }
                )
            }
            // Always available: the film can still be written from its own sound, or
            // a file picked by hand. A failed search is not a dead end.
            panel.row(
                group, R.drawable.oic_folder, "Pick a subtitle file instead",
                "A .srt on this phone", onClick = {
                    panel.dismiss()
                    pickSubtitleFile()
                }
            )
        }
    }

    /**
     * Fetches one hit, saves it, and switches the picture to it.
     *
     * The file goes where every other subtitle for this clip goes — beside it when
     * that folder is writable, otherwise into VIP's own downloaded-subtitles folder —
     * and the outcome says which. A download that produced a file is reported by its
     * cue count, read back from the file, not by the fact that the request finished.
     */
    private fun downloadSubtitle(hit: OeaSubtitleSearch.Hit) {
        val entry = current() ?: return
        val clip = localClipAt(index)
        val folder = clip?.parentFile?.takeIf { it.isDirectory && it.canWrite() }
            ?: File(OeaCaptionQueue.folder(this), "internet")
        val name = clip?.let { file ->
            // Beside the film, named so every player matches it: Film (2024).fr.srt.
            OeaCaptionQueue.publicName(file.name, hit.language)
        } ?: OeaCaptionQueue.publicName(entry.title.ifBlank { hit.fileName }, hit.language)
        val file = File(folder, name)
        val progress = OeaVipSheet.build(this, OeaTheme.resolve(this), "Downloading", hit.summary())
        progress.status("Saving ${file.name}…")
        progress.show()
        OeaSubtitleWeb.downloadLater(this, hit, file) { outcome ->
            progress.dismiss()
            outcome.onSuccess { cues ->
                // Re-read from the disk, so what is shown is what the file holds.
                val track = OeaSubtitles.loadFile(file)
                if (track == null || track.isEmpty) {
                    toast("The file was saved but VIP cannot read it as subtitles")
                    return@onSuccess
                }
                applySubtitles(track)
                OeaVipStore.rememberSubtitle(this, entry.uri, Uri.fromFile(file))
                OeaVipStore.setSubtitlesOn(this, true)
                val where = if (file.parentFile == clip?.parentFile) "beside the film" else "in VIP's subtitles folder"
                toast("${track.count} cues in ${track.language?.english ?: hit.language}$where — ${file.name}")
            }
            outcome.onFailure { error ->
                val failure = error as? OeaSubtitleWeb.Failure
                sheet("The download did not work", hit.fileName) { panel ->
                    panel.note(failure?.message ?: (error.message ?: "The download failed and did not say why."))
                    panel.buttons(
                        "Try again" to { panel.dismiss(); downloadSubtitle(hit) },
                        if (failure?.needsKey == true) {
                            "Add API key" to { panel.dismiss(); showApiKeySheet(null) }
                        } else {
                            "Close" to { }
                        }
                    )
                }
            }
        }
    }

    /**
     * Where the OpenSubtitles key is entered.
     *
     * The key is the user's own, and the note says so plainly: an app that shipped
     * one would be spending somebody else's quota and would be banned the moment it
     * became popular.
     */
    private fun showApiKeySheet(after: String?) {
        sheet("OpenSubtitles API key", "Free from opensubtitles.com — one key per person") { panel ->
            panel.note(
                "VIP searches OpenSubtitles for the film's title and downloads the file you pick. The key is stored on this " +
                    "phone and sent only to OpenSubtitles. Sign in there, open API, and copy the key it shows you."
            )
            val field = panel.input(panel.panel, "Paste the API key", OeaSubtitleWeb.apiKey(this))
            val status = panel.status("")
            status.maxLines = 6
            panel.buttons(
                "Save" to {
                    val key = field.text.toString().trim()
                    if (key.isEmpty()) {
                        // Said in the sheet rather than closing it: a key that saved
                        // nothing must not look like one that did.
                        status.text = "An empty key cannot search anything. Paste the key OpenSubtitles gave you."
                    } else {
                        OeaSubtitleWeb.setApiKey(this, key)
                        panel.dismiss()
                        toast("Key saved")
                        if (after != null) showSubtitleSearchSheet()
                    }
                },
                "Remove" to {
                    OeaSubtitleWeb.setApiKey(this, "")
                    status.text = "Key removed. Searching the internet is off; everything else in VIP still works."
                },
                "Cancel" to { }
            )
        }
    }

    /** The source language the recognizer listens for; separate from output subtitles. */
    private fun showCaptionLanguageSheet() {
        val entry = current()
        val path = localClipAt(index)?.absolutePath
        val override = OeaVipStore.captionAudioOverride(this, entry?.uri, path)
        val plan = captionPlan()
        val choice = OeaCaptionLanguage.normalise(override) ?: plan.tag
        sheet("Film audio language", "What the recognizer listens for—not the subtitle output language") { panel ->
            panel.note(
                "VIP reads audio-language tags stored in the file; it does not identify language from speech. Tags can be wrong. " +
                    "A correction here applies only to this film. The global default only selects among tagged tracks when a file has more than one, " +
                    "or becomes the fallback when no recognised tag is present."
            )
            panel.heading("This film")
            val automatic = panel.group()
            panel.row(
                automatic, if (override == null) R.drawable.oic_check else R.drawable.oic_refresh,
                "Use the file's audio tags",
                plan.summary(),
                selected = override == null,
                onClick = {
                    OeaVipStore.setCaptionAudioOverride(this, entry?.uri, path, null)
                    panel.dismiss()
                    toast("Using this film's audio tags and the spoken-language default if needed")
                }
            )
            if (plan.spoken.isNotEmpty()) {
                panel.heading("Tags found in this film")
                val detected = panel.group()
                plan.spoken.forEach { tag ->
                    val named = OeaSubtitleLanguages.resolve(tag)
                    panel.row(
                        detected, if (choice == tag) R.drawable.oic_check else R.drawable.oic_subtitles,
                        named?.english ?: tag,
                        if (override == tag) "Your per-film choice" else "Metadata from an audio track",
                        value = named?.badge ?: tag.uppercase(Locale.ROOT),
                        selected = choice == tag,
                        onClick = {
                            OeaVipStore.setCaptionAudioOverride(this, entry?.uri, path, tag)
                            panel.dismiss()
                            toast("This film will be listened to as ${named?.english ?: tag}")
                        }
                    )
                }
            } else if (plan.unrecognisedTags.isNotEmpty()) {
                panel.note(
                    "The file carries unrecognised audio-language metadata (${plan.unrecognisedTags.joinToString()}). " +
                        "The global default will not be substituted for a present but unsupported tag; correct this film below."
                )
            } else {
                panel.note("No recognised audio-language tag was found in this file. VIP will use the default below unless you correct this film.")
            }
            panel.heading("Correct the language for this film")
            val corrections = panel.group()
            OeaSubtitleLanguages.all.forEach { language ->
                languageRow(panel, corrections, language, choice) { picked ->
                    OeaVipStore.setCaptionAudioOverride(this, entry?.uri, path, picked.tag)
                    toast("This film will be listened to as ${picked.english}")
                }
            }
            val default = OeaVipStore.captionLanguage(this)
            panel.heading("Only when audio tags are missing")
            panel.row(
                panel.group(), R.drawable.oic_public,
                "Spoken-language default — ${default?.english ?: "not set"}",
                if (OeaVipStore.captionLanguageTag(this) == OeaVipStore.LANGUAGE_AUTO) {
                    "Selects a matching tagged track; otherwise the phone's language is the fallback"
                } else {
                    "Selects only a matching tagged track; otherwise it is the fallback"
                },
                onClick = {
                    panel.dismiss()
                    showCaptionDefaultLanguageSheet()
                }
            )
        }
    }

    /** Global selector for multi-audio files and fallback for files with no recognised tag. */
    private fun showCaptionDefaultLanguageSheet() {
        val current = OeaVipStore.captionLanguageTag(this)
        val phone = OeaSubtitleLanguages.deviceDefault()
        sheet("Default spoken language", "Selects a matching tagged track, or falls back when tags are absent") { panel ->
            panel.note(
                "This is the language spoken in the audio, not the subtitle language you want to read. " +
                    "On a single-tag film it cannot override the file's metadata; a per-film correction can. " +
                    "On a multi-audio film it selects only a track whose tag matches."
            )
            val fallbacks = panel.group()
            panel.row(
                fallbacks, if (current == OeaVipStore.LANGUAGE_AUTO) R.drawable.oic_check else R.drawable.oic_public,
                "The phone's language",
                phone?.let { "Now $it" } ?: "Read from this phone's language setting",
                selected = current == OeaVipStore.LANGUAGE_AUTO,
                onClick = {
                    OeaVipStore.setCaptionLanguageTag(this, OeaVipStore.LANGUAGE_AUTO)
                    panel.dismiss()
                    toast("Untagged films use the phone's language")
                }
            )
            panel.heading("Choose a fixed fallback")
            val options = panel.group()
            OeaSubtitleLanguages.all.forEach { language ->
                panel.row(
                    options,
                    if (current == language.tag) R.drawable.oic_check else R.drawable.oic_subtitles,
                    language.label,
                    null,
                    value = language.badge,
                    selected = current == language.tag,
                    onClick = {
                        OeaVipStore.setCaptionLanguageTag(this, language.tag)
                        panel.dismiss()
                        toast("Untagged films use ${language.english}")
                    }
                )
            }
        }
    }

    /** Starts the run and puts a sheet on screen that says how it is going. */
    private fun startCaption(fromMs: Long, toMs: Long) {
        val uri = current()?.uri ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast("Writing subtitles from the sound needs Android 13 or newer")
            return
        }
        if (!OeaSpeechSupport.granted(this)) {
            withMicPermission { startCaption(fromMs, toMs) }
            return
        }
        captionJob?.stop()
        // Use the same metadata / per-film correction / global-default / phone
        // fallback plan used by every background queue entry point.
        val spokenTag = captionPlan().tag
        if (spokenTag.isBlank()) {
            toast("Choose the spoken language before writing subtitles")
            showCaptionLanguageSheet()
            return
        }
        captionSpeechTag = spokenTag
        // Whether this request is the whole film or a section decides whether its
        // new cues may be filed as a complete sidecar.
        captionWholeFilm = fromMs <= 0L && toMs == Long.MAX_VALUE
        val captionKey = current()?.let { entry ->
            OeaCaptionQueue.key(entry.uri.toString(), localClipAt(index)?.absolutePath)
        }
        val existing = captionKey?.let { OeaCaptionQueue.readVerified(this, it, spokenTag) }
        if (existing != null) {
            val language = OeaSubtitleLanguages.resolve(spokenTag)
            val track = OeaSubtitles.Track(
                name = OeaSubtitles.trackName(title, language, translated = false),
                cues = existing.lines,
                language = language,
                origin = Uri.fromFile(existing.file).toString()
            )
            applySubtitles(track)
            OeaVipStore.setSubtitlesOn(this, true)
            // Hand in hand, as in the queue: a chosen output language is part of
            // "written from the sound", not a second manual errand afterwards.
            val target = captionTargetLanguage(spokenTag)
            if (target != null) {
                val done = captionKey?.let {
                    OeaCaptionQueue.readVerified(this, it, target.tag, translated = true)
                }
                if (done != null) {
                    applySubtitles(
                        OeaSubtitles.Track(
                            name = OeaSubtitles.trackName(title, target, translated = true),
                            cues = done.lines,
                            language = target,
                            origin = Uri.fromFile(done.file).toString()
                        )
                    )
                    toast("Reused the verified source and its ${target.english} translation")
                } else {
                    toast("Reused the verified source SRT — translating into ${target.english} next")
                    translateInto(track, target, persistResult = true)
                }
            } else {
                toast("Reused the verified source SRT — the film was not transcribed again")
            }
            return
        }
        val job = OeaAutoCaption(this, uri, spokenTag)
        captionJob = job
        val sheet = OeaVipSheet.build(
            this, OeaTheme.resolve(this), "Writing subtitles",
            "Timing from the sound • words from the recognizer"
        )
        val line = sheet.status("Listening to the sound")
        val detail = sheet.status("")
        sheet.buttons("Stop" to { job.stop() })
        sheet.show()
        captionSheet = sheet
        job.start(
            fromMs = fromMs,
            toMs = toMs,
            onProgress = { progress ->
                line.text = if (progress.total == 0) {
                    progress.line
                } else {
                    "Transcribing ${progress.index} of ${progress.total}"
                }
                detail.text = if (progress.total == 0) {
                    ""
                } else {
                    "${progress.heard} lines heard\n${progress.line}"
                }
            },
            onCheckpoint = { cues ->
                // Stopping a run in the player used to throw away everything it had
                // heard. The cues go where the queue keeps its unfinished work, so
                // stopping costs the last minute and queueing the film afterwards
                // carries on from there.
                if (captionKey != null) OeaCaptionQueue.savePartial(this, captionKey, spokenTag, cues)
            },
            onDone = { outcome -> finishCaption(outcome) }
        )
    }

    /**
     * Hands the film on screen to the background queue.
     *
     * Writing a feature's subtitles takes minutes, and doing it in the player
     * means watching a progress sheet instead of the film. The queue does the
     * same work with the player closed, so this is the button that makes a
     * film "already done" the next time it is opened.
     */
    private fun queueCurrent() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            toast("Writing subtitles from the sound needs Android 13 or newer")
            return
        }
        val entry = current() ?: return
        OeaAutoCaption.blocker(this)?.let { reason ->
            toast(reason)
            return
        }
        if (!OeaSpeechSupport.granted(this)) {
            withMicPermission { queueCurrent() }
            return
        }
        if (captionQueuePlanning) {
            toast("Checking this film's audio-track tags")
            return
        }
        val path = localClipAt(index)?.absolutePath
        val defaults = OeaCaptionQueue.planDefaults(this)
        captionQueuePlanning = true
        toast("Checking this film's audio-language tags")
        PROBE.execute {
            val planned = runCatching {
                OeaCaptionQueue.enqueuePlanned(applicationContext, entry.uri, entry.title, path, defaults)
            }.getOrNull()
            if (planned != null && !planned.needsLanguageChoice) {
                OeaCaptionService.start(applicationContext)
            }
            handler.post {
                captionQueuePlanning = false
                if (planned == null) {
                    toast("Could not read this film's audio tracks")
                    return@post
                }
                if (planned.needsLanguageChoice) {
                    toast(planned.plan.summary())
                    showCaptionLanguageSheet()
                    return@post
                }
                val language = OeaSubtitleLanguages.resolve(planned.plan.tag)
                toast(
                    if (planned.added) {
                        "Queued for ${language?.english ?: planned.plan.tag} — the film is not delayed"
                    } else {
                        "Already in the subtitle queue"
                    }
                )
                showCaptionQueue()
            }
        }
    }

    /**
     * The language a finished transcript is also written into.
     *
     * This is the Hindi-film question answered in one screen: transcribe the
     * dialogue in Hindi, and have VIP write the English in the same background
     * run, on the phone, so opening the film needs nothing at all.
     */
    private fun showCaptionTargetSheet() {
        val options: List<OeaSubtitleLanguages.Language?> = listOf(null) + OeaTranslate.languages()
        val current = OeaVipStore.captionTarget(this)?.tag
        sheet("Default subtitle output", "For new background jobs • separate from film audio language") { panel ->
            panel.note(
                "VIP first transcribes the film's spoken language. This default asks it to create an additional translated " +
                    "subtitle file, keeping the same cue timings. Existing queue jobs keep their chosen target; each film can " +
                    "override this default in its job details."
            )
            panel.heading("Also write subtitles in")
            val labels = options.map { it?.english ?: "Keep the source language only" }
            val selected = options.indexOfFirst { it?.tag == current }.coerceAtLeast(0)
            panel.chips(panel.panel, labels, selected) { pick ->
                val chosen = options.getOrNull(pick)
                OeaVipStore.setCaptionTargetTag(this, chosen?.tag.orEmpty())
                toast(if (chosen == null) "New jobs keep the spoken-language subtitles only" else "New jobs also target ${chosen.english}")
            }
            panel.note(
                "Translation is on-device after the model is available. VIP offers ${OeaTranslate.TAGS.size} target languages; " +
                    "unsupported languages such as Yoruba are not offered as translation targets. The source transcript is kept " +
                    "even when a requested translation cannot be produced. It also needs a model for the film's spoken " +
                        "language: a film spoken in Yoruba or Malayalam is transcribed in its own language and kept that way."
            )
        }
    }

    /** Rebuilds the subtitle queue's rows from the stored jobs, as they stand right now. */
    private fun fillCaptionQueue(group: LinearLayout, panel: OeaVipSheet) {
        OeaCaptionQueue.jobs(this).forEach { job ->
            panel.row(
                group,
                R.drawable.oic_subtitles,
                OeaCaptionQueue.titleOf(job),
                OeaCaptionQueue.progressText(job),
                value = job.language.uppercase(Locale.getDefault()).ifBlank { "CC" },
                onClick = {
                    panel.dismiss()
                    captionJobActions(OeaCaptionQueue.job(this, job.key) ?: job)
                }
            )
        }
    }

    /** What is waiting, how far along it is, and the way to start or stop it. */
    private fun showCaptionQueue() {
        captionQueueRefresh?.let { handler.removeCallbacks(it) }
        captionQueueRefresh = null
        captionQueueGroup = null
        captionQueuePanel = null
        val jobs = OeaCaptionQueue.jobs(this)
        val running = OeaCaptionQueue.running(this)
        sheet(
            "Subtitle queue",
            when {
                jobs.isEmpty() -> "Nothing waiting"
                running != null -> "Writing ${OeaCaptionQueue.titleOf(running)}"
                else -> if (jobs.size == 1) "1 clip" else "${jobs.size} clips"
            }
        ) { panel ->
            if (jobs.isEmpty()) {
                panel.note(
                    "Add a film here and VIP writes its subtitles while you watch something else, or with the player closed. " +
                        "A film that has been transcribed opens instantly afterwards — it is never transcribed twice."
                )
            } else {
                val group = panel.group()
                captionQueueGroup = group
                captionQueuePanel = panel
                fillCaptionQueue(group, panel)
                panel.buttons(
                    "Write now" to {
                        panel.dismiss()
                        OeaCaptionService.start(this)
                        toast("Writing in the background")
                    },
                    "Stop" to {
                        panel.dismiss()
                        OeaCaptionService.stop(this)
                        toast("Stopping now; verified checkpoints are kept")
                    },
                    "Clear finished" to {
                        panel.dismiss()
                        OeaCaptionQueue.clearFinished(this)
                    }
                )
            }
            if (entries.size > 1) {
                panel.heading("This list")
                val list = panel.group()
                panel.row(
                    list, R.drawable.oic_playlist, "Queue every film in this list",
                    if (entries.size == 1) "Nothing else to add" else "${entries.size} films, in the order they play",
                    onClick = {
                        panel.dismiss()
                        queueWholeList()
                    }
                )
            }
            panel.note(
                "The queue runs one film at a time — the phone's recognizer is a single shared engine, so two at once would " +
                    "make both slower and both wrong. It keeps going with the player closed, the screen off and the phone " +
                    "locked. Progress refreshes here; only verified checkpoint lines are promised after a stop, and the next " +
                    "run carries on from those lines."
            )
        }
        // Rebuild the visible rows from persisted progress while the queue sheet
        // stays open. Stop the refresh loop when that sheet leaves the window.
        if (captionQueueGroup != null && captionQueuePanel != null) {
            val refresh = object : Runnable {
                override fun run() {
                    val group = captionQueueGroup ?: return
                    val panel = captionQueuePanel ?: return
                    if (isDestroyed || !group.isAttachedToWindow) {
                        captionQueueGroup = null
                        captionQueuePanel = null
                        captionQueueRefresh = null
                        return
                    }
                    group.removeAllViews()
                    fillCaptionQueue(group, panel)
                    handler.postDelayed(this, 2_500L)
                }
            }
            captionQueueRefresh = refresh
            handler.postDelayed(refresh, 2_500L)
        }
    }

    /** Adds every clip in the current list, so "three films before I sit down" is one tap. */
    private fun queueWholeList() {
        OeaAutoCaption.blocker(this)?.let { reason ->
            toast(reason)
            return
        }
        if (!OeaSpeechSupport.granted(this)) {
            withMicPermission { queueWholeList() }
            return
        }
        if (captionQueuePlanning) {
            toast("Already checking the queue's audio-language tags")
            return
        }
        val list = entries.toList()
        val paths = queuePaths.toList()
        val defaults = OeaCaptionQueue.planDefaults(this)
        captionQueuePlanning = true
        toast("Checking ${list.size} films' audio-language tags")
        PROBE.execute {
            var added = 0
            var eligible = 0
            var needsChoice = 0
            list.forEachIndexed { position, entry ->
                val path = paths.getOrNull(position)?.takeIf { it.isNotBlank() }
                val planned = runCatching {
                    OeaCaptionQueue.enqueuePlanned(applicationContext, entry.uri, entry.title, path, defaults)
                }.getOrNull()
                when {
                    planned == null -> needsChoice++
                    planned.needsLanguageChoice -> needsChoice++
                    else -> {
                        eligible++
                        if (planned.added) added++
                    }
                }
            }
            if (eligible > 0) OeaCaptionService.start(applicationContext)
            handler.post {
                captionQueuePlanning = false
                if (added == 0 && needsChoice == 0) {
                    toast("Everything here is already in the queue")
                    return@post
                }
                val queuedText = when (added) {
                    0 -> "No new films queued"
                    1 -> "1 film queued"
                    else -> "$added films queued"
                }
                val choiceText = if (needsChoice > 0) {
                    " • $needsChoice skipped: choose a spoken language for those films"
                } else ""
                toast(queuedText + choiceText)
            }
        }
    }

    /** One queued film: what can be done with it. */
    private fun captionJobActions(job: OeaCaptionQueue.Job) {
        sheet(OeaCaptionQueue.titleOf(job), OeaCaptionQueue.progressText(job)) { panel ->
            val group = panel.group()
            val sourceReady = job.state == OeaCaptionQueue.State.DONE || job.state == OeaCaptionQueue.State.PARTIAL
            if (sourceReady) {
                panel.row(group, R.drawable.oic_play_arrow, "Play with these subtitles", "Opens this film", onClick = {
                    panel.dismiss()
                    openQueuedFilm(job.uri)
                })
                panel.row(
                    group, R.drawable.oic_check, "Check the source file",
                    "Read back from disk, and whether the player finds it",
                    onClick = {
                        panel.dismiss()
                        showTranscriptCheck(job)
                    }
                )
            }
            if (job.state == OeaCaptionQueue.State.PARTIAL) {
                panel.row(
                    group, R.drawable.oic_refresh, "Retry the incomplete output",
                    "Uses the verified source SRT; it will not transcribe the film again",
                    onClick = {
                        panel.dismiss()
                        OeaCaptionQueue.prioritize(this, job.key)
                        OeaCaptionService.start(this)
                        toast("Retrying the missing translation or public copy")
                    }
                )
            } else if (job.state != OeaCaptionQueue.State.DONE && job.state != OeaCaptionQueue.State.RUNNING) {
                panel.row(group, R.drawable.oic_schedule, "Write it now", "Moves it to the front of the waiting queue", onClick = {
                    panel.dismiss()
                    OeaCaptionQueue.prioritize(this, job.key)
                    OeaCaptionService.start(this)
                    toast("Moved to the front of the queue")
                })
            }
            if (job.state == OeaCaptionQueue.State.RUNNING) {
                panel.row(group, R.drawable.oic_mic_off, "Stop writing", "It goes back to waiting, keeping what it has written", onClick = {
                    panel.dismiss()
                    OeaCaptionService.stop(this)
                })
            }

            // A mismatch warning is based on tags attached to actual audio tracks,
            // never a guess from speech. A per-film correction that matches the job
            // is intentional and must not be presented as an error.
            if (job.state == OeaCaptionQueue.State.QUEUED) {
                val spoken = runCatching {
                    OeaCaptionAudio.languages(this, Uri.parse(job.uri), job.path)
                }.getOrDefault(emptyList())
                val correction = OeaVipStore.captionAudioOverride(this, Uri.parse(job.uri), job.path)
                val correctedAs = OeaCaptionLanguage.normalise(correction)
                if (OeaCaptionLanguage.mismatch(job.language, spoken) && correctedAs != OeaCaptionLanguage.normalise(job.language)) {
                    val right = OeaSubtitleLanguages.resolve(spoken.first())
                    panel.note(
                        "This file's audio-track tags say ${spoken.joinToString(", ") { OeaSubtitleLanguages.resolve(it)?.english ?: it }}, " +
                            "but the job listens for ${spokenLabel(job)}. Tags are metadata, not speech recognition; correct this film if the tags are wrong."
                    )
                    if (right != null) {
                        panel.row(
                            group, R.drawable.oic_refresh, "Listen for ${right.english} instead",
                            "Use the first tagged track", onClick = {
                                panel.dismiss()
                                if (OeaCaptionQueue.setLanguage(this, job.key, right.tag)) {
                                    OeaCaptionQueue.prioritize(this, job.key)
                                    OeaCaptionService.start(this)
                                    toast("Set to ${right.english}")
                                }
                            }
                        )
                    }
                }
            }

            if (job.state != OeaCaptionQueue.State.RUNNING) {
                panel.row(
                    group, R.drawable.oic_public,
                    "Film audio — ${spokenLabel(job)}",
                    "Source language this job transcribes; change it if metadata is wrong",
                    onClick = {
                        panel.dismiss()
                        showJobLanguageSheet(job)
                    }
                )
                val globalTarget = OeaVipStore.captionTargetTag(this)
                panel.row(
                    group, R.drawable.oic_public,
                    "Subtitle output — ${jobTargetLabel(job, globalTarget)}",
                    "Saved on this job; changes to the global default will not alter it",
                    onClick = {
                        panel.dismiss()
                        showJobTargetSheet(job)
                    }
                )
            }
            panel.row(group, R.drawable.oic_delete, "Remove from the queue", job.note.ifBlank { null }, destructive = true, onClick = {
                panel.dismiss()
                OeaCaptionQueue.remove(this, job.key)
                toast("Removed from the queue")
            })
        }
    }

    private fun jobTargetLabel(job: OeaCaptionQueue.Job, globalTag: String): String {
        if (job.targetLanguage == null) {
            val inherited = globalTag.takeIf { it.isNotBlank() }?.let { OeaSubtitleLanguages.resolve(it) }
            return "follow default${inherited?.let { " (${it.english})" }.orEmpty()}"
        }
        if (job.targetLanguage.isBlank()) return "source language only"
        return OeaSubtitleLanguages.resolve(job.targetLanguage)?.english ?: job.targetLanguage
    }

    /** Chooses this job's saved output target without changing the global default. */
    private fun showJobTargetSheet(job: OeaCaptionQueue.Job) {
        val global = OeaVipStore.captionTargetTag(this)
        sheet("Subtitle output for ${OeaCaptionQueue.titleOf(job)}", "This choice is saved on this job") { panel ->
            panel.note(
                "The verified source transcript is kept as-is. Changing output can reuse it, so it does not decode or transcribe the film again."
            )
            val group = panel.group()
            fun choose(tag: String?) {
                if (!tag.isNullOrBlank() && !OeaTranslate.canTranslate(job.language, tag)) {
                    toast(
                        "This phone cannot translate ${spokenLabel(job)} into " +
                            "${OeaSubtitleLanguages.resolve(tag)?.english ?: tag} — no on-device model for one side. " +
                            "The source SRT will still be written."
                    )
                    return
                }
                panel.dismiss()
                if (job.targetLanguage == tag) {
                    toast("That output choice is already set")
                    return
                }
                if (OeaCaptionQueue.setTargetLanguage(this, job.key, tag)) {
                    OeaCaptionQueue.prioritize(this, job.key)
                    OeaCaptionService.start(this)
                    toast(
                        when {
                            tag == null -> "This job now follows the global output default"
                            tag.isBlank() -> "This job will keep only its source-language subtitles"
                            else -> "This job will also be written in ${OeaSubtitleLanguages.resolve(tag)?.english ?: tag}"
                        }
                    )
                } else {
                    toast("Stop the run first, then change its subtitle output")
                }
            }
            panel.row(
                group, if (job.targetLanguage == null) R.drawable.oic_check else R.drawable.oic_public,
                "Follow the global default",
                global.takeIf { it.isNotBlank() }?.let { tag -> "Current default: ${OeaSubtitleLanguages.resolve(tag)?.english ?: tag}" }
                    ?: "Currently off; future changes to the default will apply to this job",
                selected = job.targetLanguage == null,
                onClick = { choose(null) }
            )
            panel.row(
                group, if (job.targetLanguage == "") R.drawable.oic_check else R.drawable.oic_subtitles,
                "Keep the source language only",
                "Do not make a translated subtitle file",
                selected = job.targetLanguage == "",
                onClick = { choose("") }
            )
            panel.heading("Also translate into")
            OeaTranslate.languages().forEach { language ->
                panel.row(
                    group,
                    if (job.targetLanguage == language.tag) R.drawable.oic_check else R.drawable.oic_public,
                    language.label,
                    null,
                    value = language.badge,
                    selected = job.targetLanguage == language.tag,
                    onClick = { choose(language.tag) }
                )
            }
        }
    }

    /** How a job's language reads on screen. */
    private fun spokenLabel(job: OeaCaptionQueue.Job): String =
        OeaSubtitleLanguages.resolve(job.language)?.english ?: "the phone's language"

    /**
     * Changes the language of a film that is already in the queue.
     *
     * The queue used to be a list you could only add to and remove from, so a film
     * queued as the phone's language had no way back: the only correction was to
     * remove it and start the two-hour job again from nothing. What is kept is said
     * plainly before the tap, because changing the language does throw away the
     * lines written in the old one — they are words in the wrong language.
     */
    private fun showJobLanguageSheet(job: OeaCaptionQueue.Job) {
        val kept = OeaCaptionQueue.partialCues(this, job.key, job.language).size
        sheet("Language for ${OeaCaptionQueue.titleOf(job)}", "What the recognizer is told to listen for") { panel ->
            if (kept > 0) {
                panel.note(
                    "$kept lines were already written for this film. Changing the language starts it again in the new " +
                        "one and drops them — they are the wrong language, and keeping them would put two languages " +
                        "under one film."
                )
            }
            if (job.state == OeaCaptionQueue.State.DONE) {
                panel.note(
                    "The transcript that exists stays in ${spokenLabel(job)} and keeps working; this asks for a second " +
                        "one in the language you pick."
                )
            }
            panel.heading("Every language VIP knows")
            val group = panel.group()
            OeaSubtitleLanguages.all.forEach { language ->
                languageRow(panel, group, language, job.language) { picked ->
                    if (OeaCaptionQueue.setLanguage(this, job.key, picked.tag)) {
                        toast("${OeaCaptionQueue.titleOf(job)} will be written in ${picked.english}")
                        OeaCaptionService.start(this)
                    } else {
                        toast("Stop the run first, then change its language")
                    }
                }
            }
        }
    }

    /**
     * What was actually written, read back from the disk.
     *
     * "Written" is a claim about a file, so the file is opened and parsed again
     * here: its name, its size, how many cues it holds, the span they cover — and
     * whether the player, holding this film's URI and no path at all, would find it.
     * That last line is the one that was silently "no" when a finished subtitle
     * showed nothing.
     */
    private fun showTranscriptCheck(job: OeaCaptionQueue.Job) {
        val file = OeaCaptionQueue.transcript(this, job.key, job.language)
        val found = OeaCaptionQueue.tracksFor(this, job.uri, job.path)
        val origin = Uri.fromFile(file).toString()
        val mine = found.firstOrNull { it.origin == origin }
        val kib = if (file.isFile) (file.length() + 1023L) / 1024L else 0L
        sheet("Written subtitles", OeaCaptionQueue.titleOf(job)) { panel ->
            val group = panel.group()
            if (mine == null) {
                panel.note(
                    if (!file.isFile) {
                        "There is no transcript file for this film in VIP's folder. Whatever the row says, " +
                            "nothing was kept — run it again, and the reason will be in the row."
                    } else {
                        "The file exists (${kib} KB) but the player cannot read it as subtitles for this film. " +
                            "That is a fault in VIP, not in the film: the file is at " + file.name + "."
                    }
                )
            } else {
                panel.row(
                    group, R.drawable.oic_subtitles, "${mine.cues.size} lines",
                    "From ${clock(mine.cues.first().startMs)} to ${clock(mine.cues.last().endMs)}",
                    value = mine.language?.badge ?: "CC"
                )
                panel.row(group, R.drawable.oic_public, "The player finds it", "It will show when this film plays")
            }
            panel.row(
                group, R.drawable.oic_folder, file.name, "$kib KB in VIP's subtitle folder"
            )
            // Query MediaStore as well as the legacy path: scoped-storage Android
            // does not expose Downloads as a normal filesystem directory.
            val published = OeaCaptionQueue.findPublicCopy(
                this, OeaCaptionQueue.titleOf(job), job.language, written = true
            )
            if (published?.isPublic == true) {
                panel.row(
                    group, R.drawable.oic_file_download, published.name,
                    "${(published.bytes + 1023L) / 1024L} KB in ${published.described}"
                )
            } else {
                panel.row(
                    group, R.drawable.oic_file_download,
                    if (published == null) "No verified public Downloads copy" else "Fallback copy is not public Downloads",
                    published?.described ?: "Create it in Downloads/${OeaCaptionQueue.PUBLIC_FOLDER}",
                    onClick = {
                        panel.dismiss()
                        val cues = mine?.cues.orEmpty()
                        val copy = OeaCaptionQueue.publishCopy(
                            this, OeaCaptionQueue.titleOf(job), job.language, cues, written = true
                        )
                        when {
                            copy?.isPublic == true -> {
                                toast("Verified ${copy.name} in ${copy.described}")
                                OeaCaptionService.start(this)
                            }
                            copy != null -> toast("Saved at ${copy.described}, but it is not a public Downloads copy")
                            else -> toast("There is no verified source SRT to copy")
                        }
                    }
                )
            }
            val targetTag = OeaCaptionQueue.targetTag(job, OeaVipStore.captionTargetTag(this))
            val target = targetTag?.let { OeaSubtitleLanguages.resolve(it) }
            if (target != null && OeaTranslate.code(job.language) != OeaTranslate.code(target.tag)) {
                val translated = OeaCaptionQueue.readVerified(this, job.key, target.tag, translated = true)
                if (translated == null) {
                    panel.note("Requested ${target.english} output has no verified translated SRT yet.")
                } else {
                    panel.row(
                        group, R.drawable.oic_public,
                        "${translated.cues} translated lines in ${target.english}",
                        "From ${clock(translated.firstMs)} to ${clock(translated.lastMs)}"
                    )
                    val quality = mine?.let { OeaTranslate.quality(it.cues, translated.lines) }
                    if (quality != null && !quality.complete) {
                        val parts = buildList {
                            if (quality.unchangedLines > 0) add("${quality.unchangedLines} unchanged")
                            if (quality.missingLines > 0) add("${quality.missingLines} missing")
                            if (quality.extraLines > 0) add("${quality.extraLines} extra")
                        }
                        panel.note("Translation is incomplete: ${parts.joinToString(", ")}.")
                    }
                    val translatedCopy = OeaCaptionQueue.findPublicCopy(this, OeaCaptionQueue.titleOf(job), target.tag)
                    panel.note(
                        when {
                            translatedCopy?.isPublic == true -> "Translated copy verified in ${translatedCopy.described}."
                            translatedCopy != null -> "Translated fallback is at ${translatedCopy.described}, not in public Downloads."
                            else -> "No verified public Downloads copy exists for the translation."
                        }
                    )
                }
            }
            if (mine != null) {
                val isCurrentClip = current()?.uri?.toString() == job.uri
                panel.heading("Check that the subtitles work")
                if (isCurrentClip) {
                    panel.row(
                        group, R.drawable.oic_subtitles, "Preview the first generated cue",
                        "Seek to ${clock(mine.cues.first().startMs)} and draw it over this video",
                        onClick = {
                            panel.dismiss()
                            if (!prepared) {
                                toast("Wait for the video to finish opening, then run the preview again")
                            } else {
                                val first = OeaSubtitles.shifted(mine, subtitleOffset).cues.firstOrNull()
                                if (first == null) {
                                    toast("This transcript has no usable cue to preview")
                                } else {
                                    chooseSubtitle(mine)
                                    val target = first.startMs.coerceAtLeast(0L)
                                        .let { if (durationMs > 0L) it.coerceAtMost(durationMs) else it }
                                    jumpTo(target)
                                    paintSubtitle()
                                    val expected = OeaSubtitles.together(subtitleTrack, secondaryTrack, positionMs)
                                    val drawn = expected != null && subtitleView.visibility == View.VISIBLE &&
                                        subtitleView.text == expected
                                    toast(if (drawn) "Preview passed: a generated cue is drawing over the video" else "Preview failed: no generated cue was drawn at ${clock(target)}")
                                }
                            }
                        }
                    )

                    val sourceTag = OeaCaptionLanguage.normalise(job.language)
                    val references = subtitleTracks.filter { candidate ->
                        sourceTag != null && candidate.name != mine.name && candidate.origin != mine.origin &&
                            OeaCaptionLanguage.normalise(candidate.language?.tag) == sourceTag &&
                            !candidate.name.contains("written from the sound", ignoreCase = true) &&
                            !candidate.name.contains("translated (", ignoreCase = true)
                    }
                    panel.heading("Test transcript accuracy")
                    if (references.isEmpty()) {
                        panel.note(
                            "Load a separate subtitle in ${spokenLabel(job)} as a reference. VIP will compare the generated words " +
                                "and cue windows with it; the reference should be for this same clip and language."
                        )
                    } else {
                        panel.note(
                            "Compare against an independent ${spokenLabel(job)} track. This estimates agreement; it cannot prove the reference itself is correct. Prefer dialogue-only subtitles: SDH sound descriptions count as text differences."
                        )
                        references.forEach { reference ->
                            panel.row(
                                group, R.drawable.oic_check,
                                "Compare with ${reference.name}",
                                "${reference.count} reference cues • same language${if (reference.sdh) " • SDH" else ""}",
                                onClick = {
                                    panel.dismiss()
                                    compareCaptionAccuracy(reference, mine)
                                }
                            )
                        }
                    }
                    panel.row(
                        group, R.drawable.oic_folder,
                        "Load a reference subtitle file",
                        "Pick a same-language .srt, .vtt, .ass or .ssa; VIP returns here after loading it",
                        onClick = {
                            accuracyCheckJob = job
                            panel.dismiss()
                            if (!pickSubtitleFile()) accuracyCheckJob = null
                        }
                    )
                } else {
                    panel.note("Open this film in VIP to preview a cue and compare its accuracy against a same-language reference subtitle.")
                }
                panel.row(
                    group, R.drawable.oic_play_arrow, "Open the film now",
                    "Subtitles switch on with it", onClick = {
                        panel.dismiss()
                        openQueuedFilm(job.uri)
                    }
                )
            } else {
                panel.row(
                    group, R.drawable.oic_schedule, "Run it again",
                    "The file is checked as it is written", onClick = {
                        panel.dismiss()
                        OeaCaptionQueue.requeue(this, job.key, "Second attempt")
                        OeaCaptionService.start(this)
                        toast("Writing again")
                    }
                )
            }
        }
    }

    /** Compares a generated transcript with a same-language reference off the UI thread. */
    private fun compareCaptionAccuracy(
        reference: OeaSubtitles.Track,
        generated: OeaSubtitles.Track
    ) {
        val progress = OeaVipSheet.build(
            this,
            OeaTheme.resolve(this),
            "Testing subtitle accuracy",
            "Comparing the transcript with ${reference.name}"
        )
        progress.status("Measuring word/character errors and cue-window overlap…")
        progress.show()
        PROBE.execute {
            val result = runCatching { OeaCaptionAccuracy.compare(reference, generated) }.getOrNull()
            handler.post {
                progress.dismiss()
                if (isDestroyed) return@post
                if (result == null) {
                    toast("These tracks do not have matching language tags, so accuracy cannot be compared")
                    return@post
                }
                sheet("Subtitle accuracy estimate", reference.name) { panel ->
                    val group = panel.group()
                    val error = result.errorPercent
                    if (error == null) {
                        panel.note("No reference words were found, so a text error rate cannot be calculated.")
                    } else {
                        panel.row(
                            group, R.drawable.oic_check,
                            "${result.unit.shortName}: ${"%.1f%%".format(Locale.ROOT, error)} error",
                            "${result.edits} edits across ${result.referenceUnits} reference ${result.unit.plural} • lower is better"
                        )
                    }
                    val timing = result.timingOverlapPercent
                    if (timing == null) {
                        panel.note("No valid cue time windows were available for a timing comparison.")
                    } else {
                        panel.row(
                            group, R.drawable.oic_schedule,
                            "Cue-window overlap: ${"%.1f%%".format(Locale.ROOT, timing)}",
                            "${result.overlappingCueMs} ms shared out of ${result.unionCueMs} ms combined"
                        )
                    }
                    panel.note(
                        "This is a comparison, not proof of truth: use a trusted subtitle for the same clip and language. " +
                            "WER/CER ignores case and punctuation; timing overlap compares when captions are on screen, " +
                            "not exact word-level alignment."
                    )
                }
            }
        }
    }

    /** Opens a clip that is already in the player's list, by its URI. */
    private fun openQueuedFilm(uri: String) {
        val at = entries.indexOfFirst { it.uri.toString() == uri }
        if (at < 0) {
            toast("Open it from the video library")
            return
        }
        openEntry(at, 0L)
    }

    private fun finishCaption(outcome: OeaAutoCaption.Outcome) {
        captionJob = null
        captionSheet?.dismiss()
        captionSheet = null
        when (outcome) {
            is OeaAutoCaption.Outcome.Done -> {
                // The run's source language is fixed at start, not re-read from a
                // global setting that may have changed while it was listening —
                // except that the run itself may have proven the planned
                // language hears nothing here and switched to one that does.
                // The cues are in the language that heard them, so they are
                // stored, badged and later translated as that language.
                val speech = outcome.language.takeIf { it.isNotBlank() } ?: captionSpeechTag
                val language = OeaSubtitleLanguages.resolve(speech)
                val kept = current()?.let { entry ->
                    OeaCaptionQueue.key(entry.uri.toString(), localClipAt(index)?.absolutePath)
                }
                var written: OeaCaptionQueue.Written? = null
                var copy: OeaCaptionQueue.Copy? = null
                var partialSaved = false
                if (kept != null) {
                    if (captionWholeFilm) {
                        // A whole-film source is only durable after it reads back
                        // from the private SRT. A public export is checked separately.
                        written = OeaCaptionQueue.storeVerified(
                            this, kept, speech, outcome.cues, title
                        )
                        copy = OeaCaptionQueue.publishCopy(
                            this, title, speech, written?.lines ?: outcome.cues, written = true
                        )
                        if (written != null) {
                            OeaCaptionQueue.clearPartial(this, kept, speech)
                        } else {
                            toast("The full transcript is visible now, but VIP could not verify its saved SRT")
                        }
                    } else {
                        // A bounded section is not a complete film subtitle: keep it
                        // as resumable work only if its partial SRT reads back cleanly.
                        partialSaved = OeaCaptionQueue.savePartial(this, kept, speech, outcome.cues)
                        toast(
                            if (partialSaved) {
                                "Verified ${outcome.cues.size} checkpoint lines saved — queue the film to continue"
                            } else {
                                "The section is visible now, but VIP could not verify a saved checkpoint file"
                            }
                        )
                    }
                }
                val displayed = written?.lines ?: outcome.cues
                val track = OeaSubtitles.Track(
                    name = OeaSubtitles.trackName(title, language, translated = false),
                    cues = displayed,
                    language = language,
                    origin = null
                )
                applySubtitles(track)
                OeaVipStore.setSubtitlesOn(this, true)
                showCaptionResult(track, outcome, captionWholeFilm, written, copy, partialSaved)
            }
            is OeaAutoCaption.Outcome.Failed -> toast(outcome.reason)
            OeaAutoCaption.Outcome.Cancelled -> toast("Stopped — any verified checkpoint lines are saved; queue this film to resume")
        }
    }

    private fun showCaptionResult(
        track: OeaSubtitles.Track,
        outcome: OeaAutoCaption.Outcome.Done,
        wholeFilm: Boolean,
        written: OeaCaptionQueue.Written?,
        copy: OeaCaptionQueue.Copy?,
        partialSaved: Boolean
    ) {
        sheet(
            if (wholeFilm) "Written from the sound" else "Section written from the sound",
            "${track.count} cues • ${outcome.heard} lines heard"
        ) { panel ->
            panel.note(OeaCaptions.provenance(outcome.onDevice))
            if (!wholeFilm) {
                panel.heading("This is not a full-film subtitle")
                panel.note(
                    if (partialSaved) {
                        "These cues cover only the selected section. VIP verified and kept them as resumable work, but did not publish a normal " +
                            "sidecar file that another player could mistake for subtitles for the whole film. Queue the film to continue."
                    } else {
                        "These cues cover only the selected section and are visible in VIP now, but the partial SRT could not be verified on disk. " +
                            "They may be lost when this player closes; queue the film again to create a verified checkpoint."
                    }
                )
            } else {
                if (written != null) {
                    panel.heading("Source SRT verified inside VIP")
                    panel.note("${written.cues} cues read back from ${written.file.name} in VIP's subtitle storage.")
                } else {
                    panel.heading("VIP could not verify a complete source SRT")
                    panel.note("The cues are visible in this player now, but they are not claimed as a saved VIP transcript.")
                }
                when {
                    copy?.isPublic == true -> panel.note(
                        "Public copy verified: ${copy.name} in ${copy.described}."
                    )
                    copy != null -> panel.note(
                        "A fallback copy was verified at ${copy.described}, but it is app-specific—not a public Downloads copy."
                    )
                    else -> panel.note("No verified public Downloads copy was created. Use Save below to choose a location.")
                }
            }
            val group = panel.group()
            panel.row(
                group, R.drawable.oic_file_download, "Save it somewhere else",
                "Choose a location for this ${if (wholeFilm) "transcript" else "section"}", onClick = {
                    panel.dismiss()
                    saveSubtitleFile(track)
                }
            )
            val defaultTarget = if (wholeFilm && written != null) {
                track.language?.tag?.let { captionTargetLanguage(it) }
            } else null
            panel.row(
                group, R.drawable.oic_public,
                when {
                    defaultTarget != null -> "Translate into ${defaultTarget.english} — your output default"
                    wholeFilm -> "Translate it into another language"
                    else -> "Translate this section"
                },
                when {
                    defaultTarget != null -> "Runs now, on the phone, keeping these timings — like the background queue"
                    wholeFilm -> "On the phone, keeping these timings"
                    else -> "In the player only; not saved as a full-film track"
                },
                onClick = {
                    panel.dismiss()
                    if (defaultTarget != null) {
                        translateInto(track, defaultTarget, persistResult = true)
                    } else {
                        showTranslateSheet(track, persistResult = wholeFilm)
                    }
                }
            )
            panel.row(group, R.drawable.oic_close, "Use it as it is", "Nothing else asked of it", onClick = {
                panel.dismiss()
            })
            panel.note("A transcript written from sound is never a studio subtitle: names, accents and hard words will be wrong somewhere. The timings are measured from the audio, so those are exact.")
        }
    }

    // ------------------------------------------------------------ translating

    /** The languages a ready-made track can become, on this phone. */
    private fun showTranslateSheet(track: OeaSubtitles.Track, persistResult: Boolean = true) {
        val targets = OeaTranslate.targets(track.language)
        val source = track.language
        sheet(
            "Translate",
            "${track.count} cues • ${source?.english ?: "language not named"} in"
        ) { panel ->
            if (source == null) {
                panel.heading("The language is not named")
                panel.note("Translation needs to know what it is reading. A file named after its language — Movie.fr.srt — is named for free; something else can be picked in the subtitle sheet by choosing a file whose name says so.")
            } else if (targets.isEmpty()) {
                panel.heading("No model for this language")
                panel.note("The on-device translator has no model that reads ${source.english}.")
            } else {
                panel.heading("Into")
                val group = panel.group()
                targets.forEach { language ->
                    panel.row(
                        group, R.drawable.oic_public, language.label, null,
                        value = language.badge, onClick = {
                            panel.dismiss()
                            translateInto(track, language, persistResult)
                        }
                    )
                }
                panel.note(OeaTranslate.DOWNLOAD_NOTE + " Translation goes through English, so the result reads like a translation rather than an original.")
            }
        }
    }

    /** Runs translation and file verification off the UI thread. */
    private fun translateInto(
        track: OeaSubtitles.Track,
        target: OeaSubtitleLanguages.Language,
        persistResult: Boolean = true
    ) {
        val sourceEntry = current()
        val sourceUri = sourceEntry?.uri
        val sourcePath = localClipAt(index)?.absolutePath
        val sourceTitle = sourceEntry?.title ?: title
        val sourceKey = sourceEntry?.let { OeaCaptionQueue.key(it.uri.toString(), sourcePath) }
        val app = applicationContext
        val sheet = OeaVipSheet.build(
            this, OeaTheme.resolve(this), "Translating",
            "Into ${target.english} • on the phone"
        )
        val status = sheet.status("Downloading the model, if this is the first time")
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        sheet.buttons("Stop" to { stopped.set(true) })
        sheet.show()
        PROBE.execute {
            val translated = OeaTranslate.translate(track, target,
                onProgress = { done, total ->
                    handler.post { if (!isDestroyed) status.text = "Translating $done of $total cues" }
                },
                cancelled = { stopped.get() }
            )
            val quality = translated?.let { OeaTranslate.quality(track.cues, it.cues) }
            val saved = if (persistResult && sourceKey != null && translated != null) {
                OeaCaptionQueue.storeVerified(
                    app, sourceKey, target.tag, translated.cues, sourceTitle, translated = true
                )
            } else null
            val copy = if (saved != null) {
                OeaCaptionQueue.publishCopy(app, sourceTitle, target.tag, saved.lines)
            } else null
            handler.post {
                sheet.dismiss()
                if (translated == null || quality == null) {
                    toast(
                        if (stopped.get()) "Translation stopped — nothing was saved or changed"
                        else "That translation could not be completed on this phone"
                    )
                    return@post
                }
                if (sourceUri == null || current()?.uri == sourceUri) applySubtitles(translated)
                val incomplete = !quality.complete
                val result = when {
                    !persistResult -> "Translated this section in the player only; no full-film file was written"
                    saved == null -> "Translation produced text, but VIP could not verify a saved translated SRT"
                    copy?.isPublic == true -> "Translated into ${target.english}; saved as ${copy.name} in ${copy.described}"
                    copy != null -> "Translated SRT saved in VIP; fallback copy at ${copy.described}, not in public Downloads"
                    else -> "Translated SRT saved in VIP; public Downloads copy could not be verified"
                }
                val qualityNote = buildList {
                    if (quality.unchangedLines > 0) add("${quality.unchangedLines} lines remain unchanged")
                    if (quality.missingLines > 0) add("${quality.missingLines} source lines are missing")
                    if (quality.extraLines > 0) add("${quality.extraLines} unexpected lines")
                }.joinToString("; ")
                toast(if (incomplete) "$result • incomplete translation: $qualityNote" else result)
            }
        }
    }

    /** The un-shifted cues, so the offset slider never stacks up on itself. */
    private var base: OeaSubtitles.Track? = null
    private var baseSecondary: OeaSubtitles.Track? = null

    private fun showAspectSheet() {
        sheet("Picture", "${videoWidth}×${videoHeight} in the file") { panel ->
            val group = panel.group()
            OeaVipStore.Aspect.values().forEach { mode ->
                panel.row(group, if (mode == aspect) R.drawable.oic_check else R.drawable.oic_aspect_ratio, mode.label, mode.blurb,
                    selected = mode == aspect, onClick = {
                        aspect = mode
                        OeaVipStore.setAspect(this, mode)
                        aspectPill.text = mode.label
                        fitVideo()
                        panel.dismiss()
                    })
            }
        }
    }

    private fun showEqualizerSheet() {
        val fx = fx
        sheet("Sound", if (fx == null || !fx.equalizerAvailable) "This phone exposes no equaliser" else "Android's own audio effects") { panel ->
            if (fx == null) {
                panel.note("The effects attach to a playing audio session, so play the clip first.")
                return@sheet
            }
            val presets = fx.presets()
            if (presets.isNotEmpty()) {
                panel.heading("Device presets")
                panel.chips(panel.panel, presets, fx.currentPreset()) { pick ->
                    fx.usePreset(pick)
                    flash("Equaliser: ${presets.getOrNull(pick).orEmpty()}")
                }
            }
            val bands = fx.bands()
            if (bands.isNotEmpty()) {
                panel.heading("Bands")
                bands.forEach { band ->
                    panel.slider(
                        panel.panel, band.label, band.minMilliBel.toFloat(), band.maxMilliBel.toFloat(), 0, band.level.toFloat(),
                        { value -> "%+.1f dB".format(value / 100f) },
                        { value, final ->
                            fx.setBand(band.index, value.toInt())
                            if (final) flash("${band.label} %+.1f dB".format(value / 100f))
                        }
                    )
                }
                panel.buttons("Reset to flat" to { fx.resetBands() })
            }
            if (fx.bassAvailable) {
                panel.heading("Bass")
                panel.slider(panel.panel, "Bass boost", 0f, 1000f, 0, fx.bassStrength().toFloat(),
                    { value -> "${(value / 10).roundToInt()}%" },
                    { value, _ -> fx.setBassStrength(value.toInt()) })
            }
            if (fx.loudnessAvailable) {
                panel.heading("Loudness")
                panel.slider(panel.panel, "Boost", 0f, 6000f, 0, fx.loudnessGain().toFloat(),
                    { value -> "%+.1f dB".format(value / 100f) },
                    { value, _ -> fx.setLoudnessGain(value.toInt()) })
            }
            panel.heading("Room")
            panel.chips(panel.panel, fx.reverbs, fx.currentReverb()) { pick ->
                fx.setReverb(pick)
            }
            panel.note("These are this phone's own effects. If a slider does nothing here, the device has no implementation for it — VIP says so instead of faking a change.")
        }
    }

    /**
     * The queue, without building a row for every clip it holds.
     *
     * VIP is handed the whole library as a queue, so a phone with a few
     * thousand videos used to ask the main thread for a few thousand rows —
     * an ImageView, two TextViews and a ripple each — just to open this
     * sheet. What anybody opens a queue for is what is playing and what comes
     * next, so that is all that gets built: one row for now, a bounded window
     * for up next, and a count of what is behind it.
     */
    /** Resume position (ms) for a queue entry, or 0 if never started. */
    private fun resumePosition(uri: Uri): Long =
        runCatching { OeaVipStore.position(this, uri) }.getOrDefault(0L)

    private fun showQueueSheet() {
        val total = entries.size
        sheet("Queue", "$total ${if (total == 1) "clip" else "clips"} • playing ${index + 1}") { panel ->
            val now = panel.group()
            current()?.let { entry ->
                val pos = resumePosition(entry.uri)
                val detail = if (pos > 0L) "Resumed at ${clock(pos)}" else "Now playing"
                panel.row(
                    now,
                    R.drawable.oic_play_arrow,
                    entry.title.substringBeforeLast('.'),
                    detail,
                    selected = true
                )
                panel.row(now, R.drawable.oic_delete, "Remove from queue", null) {
                    panel.dismiss()
                    saveProgress()
                    entries = entries.filterIndexed { position, _ -> position != index }
                    index = index.coerceAtMost(entries.lastIndex)
                    if (entries.isEmpty()) {
                        finish()
                    } else {
                        openEntry(index, 0L)
                    }
                }
            }

            val remaining = entries.filterIndexed { position, _ -> position != index }
            if (remaining.isNotEmpty()) {
                panel.heading("Up next (${remaining.size})")
                val group = panel.group()
                remaining.forEachIndexed { offset, entry ->
                    val position = if (offset < index) offset else offset + 1
                    val pos = resumePosition(entry.uri)
                    val detail = if (pos > 0L) "Resumed at ${clock(pos)}" else "Clip ${position + 1}"
                    panel.row(
                        group,
                        R.drawable.oic_queue_music,
                        entry.title.substringBeforeLast('.'),
                        detail,
                        onClick = {
                            panel.dismiss()
                            saveProgress()
                            openEntry(position, 0L)
                        }
                    )
                    panel.row(group, R.drawable.oic_delete, "Remove", null) {
                        val newIndex = if (position < index) index - 1 else index
                        entries = entries.filterIndexed { p, _ -> p != position }
                        index = newIndex.coerceAtMost(entries.lastIndex)
                        panel.dismiss()
                        showQueueSheet()
                    }
                }
            }

            panel.buttons(
                if (total > 1) "Clear queue" to {
                    saveProgress()
                    val currentEntry = current()
                    entries = if (currentEntry != null) listOf(currentEntry) else emptyList()
                    index = 0
                    if (entries.isEmpty()) {
                        finish()
                    } else {
                        openEntry(0, 0L)
                    }
                } else "There is nothing else in the queue" to { },
                "Close" to { }
            )
        }
    }

    private fun showMoreSheet() {
        sheet(title.substringBeforeLast('.'), album.ifBlank { null } ?: "Clip ${index + 1} of ${entries.size}") { panel ->
            val primary = panel.group()
            panel.row(primary, R.drawable.oic_aspect_ratio, "Picture", aspect.label + " — " + aspect.blurb, onClick = {
                panel.dismiss()
                showAspectSheet()
            })
            panel.row(primary, R.drawable.oic_speed, "Speed and repeat", "${OeaVipStore.speedLabel(speed)} • ${loop.label}", onClick = {
                panel.dismiss()
                showSpeedSheet()
            })
            panel.row(primary, R.drawable.oic_tune, "Sound", "Equaliser, bass, loudness, room", onClick = {
                panel.dismiss()
                showEqualizerSheet()
            })
            panel.row(primary, R.drawable.oic_subtitles, "Subtitles", subtitleSummary(), onClick = {
                panel.dismiss()
                showSubtitleSheet()
            })
            panel.row(primary, R.drawable.oic_timer, "Sleep timer",
                if (sleepDeadline > 0L) "on" else if (sleepAfterClip) "after this clip" else "off", onClick = {
                    panel.dismiss()
                    showSleepSheet()
                })
            panel.row(primary, R.drawable.ic_vip_rotate, "Rotation", "${rotation.label} — tap for the next", onClick = {
                panel.dismiss()
                cycleRotation()
            })
            if (!isAudio) {
                panel.row(primary, R.drawable.ic_vip_pip, "Picture in picture", "Shrink the player into a corner window", onClick = {
                    panel.dismiss()
                    enterPip()
                })
            }
            val library = panel.group()
            panel.row(library, R.drawable.oic_layers, "Add to a playlist", "VIP keeps it in the library", onClick = {
                panel.dismiss()
                addToPlaylist()
            })
            panel.row(library, R.drawable.oic_history, "Save my place",
                "Bookmarked at ${clock(positionMs)} so VIP's library can put you back here", onClick = {
                    saveProgress()
                    panel.dismiss()
                    flash("Saved at ${clock(positionMs)}")
                })
            panel.row(library, R.drawable.oic_queue_music, "Queue", "${entries.size} clips", onClick = {
                panel.dismiss()
                showQueueSheet()
            })
            val info = panel.group()
            panel.row(info, R.drawable.oic_info, "File details", "Codec, tracks, bitrate, path", onClick = {
                panel.dismiss()
                showDetails()
            })
            panel.row(info, R.drawable.oic_share_filled, "Share the file", onClick = { shareCurrent() })
            panel.row(info, R.drawable.oic_open_in_new, "Play with the phone's player",
                "The device's own video app takes over, the way the phone plays video anywhere else", onClick = {
                    current()?.let { openExternally(it.uri) }
                })
            panel.switch(info, R.drawable.oic_music_note, "Audio keeps playing", "Music continues when you leave VIP",
                OeaVipStore.backgroundAudio(this)) { value ->
                OeaVipStore.setBackgroundAudio(this, value)
                if (value) {
                    askNotificationPermission()
                    current()?.let { loadArtwork(it) }
                }
                syncService()
            }
            panel.switch(info, R.drawable.oic_play_arrow, "Next clip automatically", "When one ends, start the next in the queue",
                OeaVipStore.autoNext(this)) { value -> OeaVipStore.setAutoNext(this, value) }
            panel.slider(
                info, "Controls stay up", 1200f, 10_000f, 0, OeaVipStore.hideControlsAfter(this).toFloat(),
                { value -> "%.1f s".format(value / 1000f) },
                { value, final ->
                    OeaVipStore.setHideControlsAfter(this, value.toLong())
                    if (final) scheduleHide()
                }
            )
        }
    }

    private fun showDetails() {
        val entry = current() ?: return
        sheet(entry.title, "Reading the file…") { panel ->
            val group = panel.group()
            panel.row(group, R.drawable.oic_info, "Container", "reading…")
            PROBE.execute {
                val clip = runCatching { OeaMediaProbe.probe(applicationContext, entry.uri) }.getOrNull()
                handler.post {
                    if (clip == null) panel.titleView?.text = "Could not read the file"
                    else panel.titleView?.text = "${clip.container.uppercase(Locale.getDefault())} • ${clip.resolution}"
                    renderDetails(panel, group, clip, entry)
                }
            }
        }
    }

    private fun renderDetails(sheet: OeaVipSheet, group: LinearLayout, clip: OeaMediaProbe.Clip?, entry: Entry) {
        if (clip == null) {
            sheet.note("This file is private to the app that wrote it, or it has gone. VIP can still play it while the owner allows access.")
            return
        }
        group.removeAllViews()
        sheet.row(group, R.drawable.oic_schedule, "Length", clock(if (clip.durationMs > 0L) clip.durationMs else durationMs))
        sheet.row(group, R.drawable.oic_high_quality, "Picture", clip.resolution + if (clip.videoTracks.isNotEmpty()) " • ${clip.frameRateLabel()}" else "")
        sheet.row(group, R.drawable.oic_volume_up, "Sound", clip.audioLabel())
        if (clip.bitrate > 0L) sheet.row(group, R.drawable.oic_show_chart, "Bitrate", "%.1f Mbit/s".format(clip.bitrate / 1_000_000.0))
        if (clip.sizeBytes > 0L) sheet.row(group, R.drawable.oic_memory, "Size", OeaMediaLibrary.formatSize(clip.sizeBytes))
        if (clip.rotationDeg != 0) sheet.row(group, R.drawable.ic_vip_rotate, "Stored rotation", "${clip.rotationDeg}°")
        if (clip.tracks.size > 1) {
            clip.tracks.forEach { track ->
                sheet.row(group, R.drawable.oic_layers, track.label, listOfNotNull(track.kind, track.language.takeIf { it.isNotBlank() }).joinToString(" • "))
            }
            sheet.note("Android's player takes one video and one audio track at a time; the rest stay in the file.")
        }
        sheet.row(group, R.drawable.oic_folder, "Path", entry.uri.path ?: "hidden inside the media provider")
    }

    /**
     * Three ways to hold the screen — the three anybody looks for. A fourth
     * ("upside down") used to sit here too and bought nothing but a picture
     * the wrong way up while the phone lay flat.
     */
    private fun cycleRotation() {
        rotation = when (rotation) {
            OeaVipStore.Rotation.AUTO -> OeaVipStore.Rotation.LANDSCAPE
            OeaVipStore.Rotation.LANDSCAPE -> OeaVipStore.Rotation.PORTRAIT
            OeaVipStore.Rotation.PORTRAIT -> OeaVipStore.Rotation.AUTO
        }
        OeaVipStore.setRotation(this, rotation)
        applyRotation()
        flash("Rotation: ${rotation.label} — ${rotation.blurb}")
    }

    /** Puts the chosen rotation on the window, honouring a locked screen. */
    private fun applyRotation() {
        requestedOrientation = when (rotation) {
            OeaVipStore.Rotation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            OeaVipStore.Rotation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            OeaVipStore.Rotation.AUTO ->
                if (screenLocked()) frozenOrientation() else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    private fun screenLocked(): Boolean {
        val keys = runCatching { getSystemService(KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
        return keys?.isKeyguardLocked == true
    }

    /**
     * The orientation the screen is showing right now, as a fixed request.
     * Used to hold the picture still while the screen is locked: automatic
     * keeps whatever you locked it in, portrait stays portrait and landscape
     * stays landscape, however the phone is turned afterwards.
     */
    private fun frozenOrientation(): Int {
        val turn = if (Build.VERSION.SDK_INT >= 30) {
            runCatching { display?.rotation }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { windowManager.defaultDisplay.rotation }.getOrNull()
        } ?: Surface.ROTATION_0
        return when (turn) {
            Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun addToPlaylist() {
        val entry = current() ?: return
        val uri = entry.uri
        sheet("Playlists", "${OeaVipStore.playlists(this).size} in your library") { panel ->
            val group = panel.group()
            OeaVipStore.playlists(this).forEach { data ->
                panel.row(group, R.drawable.oic_layers, data.name, "${data.size} clips",
                    value = if (data.uris.contains(uri.toString())) "in it" else null, onClick = {
                        val added = OeaVipStore.addToPlaylist(this, data.name, uri)
                        panel.dismiss()
                        flash(if (added) "Added to ${data.name}" else "It is already in ${data.name}")
                    })
            }
            panel.row(group, R.drawable.oic_add, "New playlist", "It appears in VIP's library", onClick = {
                panel.dismiss()
                namePlaylist(uri)
            })
        }
    }

    private fun namePlaylist(uri: Uri) {
        sheet("New playlist", "It shows up in VIP's library straight away") { panel ->
            val field = panel.input(panel.panel, "Playlist name", "")
            panel.row(panel.group(), R.drawable.oic_info, "What goes in it", "This clip, and anything you add later")
            panel.buttons("Create" to {
                val name = field.text.toString().trim()
                if (name.isEmpty()) {
                    flash("Give it a name")
                } else if (!OeaVipStore.createPlaylist(this, name)) {
                    flash("That name is taken")
                } else {
                    OeaVipStore.addToPlaylist(this, name, uri)
                    flash("Playlist created")
                }
            }, "Cancel" to { })
        }
    }

    private fun pickSubtitleFile(): Boolean {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-subrip", "text/plain", "text/vtt", "text/x-ssa", "application/octet-stream"))
        }
        val started = runCatching {
            startActivityForResult(intent, REQUEST_SUBTITLE)
            true
        }.getOrDefault(false)
        if (!started) toast("Android would not open the file picker")
        return started
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EXPORT_SUBTITLE) {
            val track = exportTrack
            exportTrack = null
            val target = data?.data
            if (resultCode != RESULT_OK || target == null || track == null) return
            PROBE.execute {
                val text = OeaSubtitles.toSrt(track)
                val written = runCatching {
                    contentResolver.openOutputStream(target)?.use { stream -> stream.write(text.toByteArray()) }
                    true
                }.getOrDefault(false)
                handler.post {
                    toast(if (written) "Saved ${track.count} cues as ${track.language?.english ?: "subtitles"}" else "That file could not be written")
                }
            }
            return
        }
        if (requestCode != REQUEST_SUBTITLE) return
        val accuracyJob = accuracyCheckJob
        accuracyCheckJob = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val name = uri.lastPathSegment ?: "subtitles"
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        PROBE.execute {
            val track = OeaSubtitles.load(applicationContext, uri, name)
            handler.post {
                if (track == null) {
                    toast("No cues could be read from that file")
                    return@post
                }
                applySubtitles(track)
                OeaVipStore.rememberSubtitle(this, current()?.uri, uri)
                OeaVipStore.setSubtitlesOn(this, true)
                val language = track.language
                toast(
                    if (language != null) "Subtitles loaded — ${track.count} cues in ${language.english}"
                    else "Subtitles loaded — ${track.count} cues"
                )
                if (accuracyJob != null) {
                    if (current()?.uri?.toString() == accuracyJob.uri) {
                        showTranscriptCheck(accuracyJob)
                    } else {
                        toast("Reference loaded; open the matching film to compare accuracy")
                    }
                }
            }
        }
    }

    /**
     * A file picked by hand joins this clip's tracks instead of replacing them, so
     * the languages found beside the film stay one tap away.
     */
    private fun applySubtitles(track: OeaSubtitles.Track) {
        // A track the run just produced has no origin of its own, and `none {}`
        // against null matched the first origin-less track — so a second written
        // language replaced the first instead of joining it, and the subtitles sheet
        // listed a language the player could no longer switch to. Track identity is
        // the name: it is what the sheet shows and what choosing it compares.
        if (subtitleTracks.none { it.name == track.name }) {
            subtitleTracks = subtitleTracks + track
        }
        base = track
        subtitleTrack = OeaSubtitles.shifted(track, subtitleOffset)
        subtitlesOn = true
        paintSubtitle()
        updateSubtitlePill()
    }

    /** Forgets the file picked by hand; the ones beside the clip are found again. */
    private fun forgetSubtitles() {
        OeaVipStore.rememberSubtitle(this, current()?.uri, null)
        loadSubtitles()
        toast("Forgetting the file picked for this clip")
    }

    private fun safeExternalUri(uri: Uri): Uri? {
        if (uri.scheme != "file") return uri
        val file = uri.path?.let { java.io.File(it) }?.takeIf { it.isFile } ?: return null
        return runCatching {
            androidx.core.content.FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        }.getOrNull()
    }

    private fun shareCurrent() {
        val entry = current() ?: return
        val uri = safeExternalUri(entry.uri)
        if (uri == null) {
            toast("That file is no longer available")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (isAudio) "audio/*" else "video/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newUri(contentResolver, entry.title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share")) }
            .onFailure { toast("Nothing on this phone accepts that file") }
    }

    private fun openExternally(uri: Uri) {
        val safeUri = safeExternalUri(uri)
        if (safeUri == null) {
            toast("That file is no longer available")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(safeUri, if (isAudio) "audio/*" else "video/*")
            clipData = android.content.ClipData.newUri(contentResolver, safeUri.lastPathSegment, safeUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Open with")) }
            .onFailure { toast("No other app can open this") }
    }

    // -------------------------------------------------------------------- life

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        setChrome(true)
        // A background run may have finished while this screen was away.
        val entry = current() ?: return
        val fresh = OeaCaptionQueue.stamp(this, entry.uri.toString(), localClipAt(index)?.absolutePath)
        // A transcript that did not exist when this screen last looked is a change
        // too. Requiring a non-zero previous stamp meant a player that had opened
        // before the run started never noticed it finish — the run said "written",
        // the player kept showing nothing, and reopening the film was the only way
        // to find out it had worked.
        if (!subtitleLoadInFlight && fresh != transcriptStamp) loadSubtitles()
    }

    override fun onPause() {
        saveProgress()
        val remainsInPip = inPip || runCatching { isInPictureInPictureMode }.getOrDefault(false)
        handler.removeCallbacks(ticker)
        if (remainsInPip) {
            inPip = true
            lastPipProgressSaveMs = positionMs
            handler.post(ticker)
        }
        super.onPause()
    }

    override fun onStop() {
        val keepPlaying = isAudio && OeaVipStore.backgroundAudio(this)
        val remainsInPip = inPip || runCatching { isInPictureInPictureMode }.getOrDefault(false)
        if (!remainsInPip && !isChangingConfigurations && !keepPlaying) {
            if (runCatching { player?.isPlaying == true }.getOrDefault(false)) {
                runCatching { player?.pause() }
                onPlayStateChanged()
            }
        }
        if (keepPlaying) syncService()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fitVideo()
        if (!inPip) setChrome(true)
    }

    override fun onDestroy() {
        captionJob?.stop()
        captionJob = null
        handler.removeCallbacksAndMessages(null)
        saveProgress()
        runCatching { unregisterReceiver(pipReceiver) }
        runCatching { unregisterReceiver(lockReceiver) }
        stopFx()
        frames?.close()
        frames = null
        runCatching { player?.release() }
        player = null
        releaseFocus()
        clearBrightnessOverride()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (OeaVipAudioService.running) OeaVipAudioService.stop(this)
        OeaVipAudioService.pendingControl = null
        super.onDestroy()
    }

    override fun onBackPressed() {
        saveProgress()
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun toast(message: String) {
        runCatching { android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun clock(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val s = total % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    companion object {
        const val EXTRA_URI = "oea.vip.uri"
        const val EXTRA_TITLE = "oea.vip.title"
        const val EXTRA_SUBTITLE = "oea.vip.subtitle"
        const val EXTRA_AUDIO = "oea.vip.audio"
        const val EXTRA_START_AT = "oea.vip.start_at"
        /** Marks an overlay-PiP expansion so a near-end position is resumed exactly. */
        const val EXTRA_PIP_HANDOFF = "oea.vip.pip_handoff"
        const val EXTRA_DURATION = "oea.vip.duration"
        const val EXTRA_SIDECAR = "oea.vip.sidecar"

        /**
         * One absolute path per clip in the queue, in queue order, empty when the
         * clip has none. Sent by VIP's library because only it knows where a
         * MediaStore row lives; the player walks that folder on its probe thread.
         */
        const val EXTRA_QUEUE_PATHS = "oea.vip.queue_paths"
        const val EXTRA_QUEUE = "oea.vip.queue"
        const val EXTRA_QUEUE_TITLES = "oea.vip.queue_titles"
        const val EXTRA_INDEX = "oea.vip.index"

        /** Set when VIP was started from a VIEW intent, so it does not reopen the same clip. */
        const val EXTRA_HANDLED = "oea.vip.view_handled"

        private const val SEEK_MS = 10_000L

        /** How many clips the queue sheet lists after the one playing. */
        private const val QUEUE_WINDOW = 20

        /** Which side of the screen a slide is driving. */
        private const val SLIDE_NONE = 0
        private const val SLIDE_BRIGHTNESS = 1
        private const val SLIDE_VOLUME = 2

        /**
         * How much of the range a full-height drag covers. Below 1 a drag has
         * to travel further than the screen is tall to cross every step, which
         * is what makes a slide feel like a control instead of a switch. Kept
         * deliberately low so a short flick cannot sweep the whole range — the
         * sliders felt twitchy at 1.0 / 0.85.
         */
        private const val BRIGHTNESS_GAIN = 0.5f
        private const val VOLUME_GAIN = 0.6f

        private const val REQUEST_SUBTITLE = 4321
        private const val REQUEST_EXPORT_SUBTITLE = 4323
        private const val REQUEST_NOTIFICATIONS = 4322
        private const val REQUEST_MIC = 4324

        /** Big enough for the shade and a lock screen, small enough to be free. */
        private const val ARTWORK_SIZE = 512

        /** Where a cover is taken from when a file carries no embedded art. */
        private const val ARTWORK_AT_MS = 10_000L
        private const val ACTION_PIP_PLAY = "com.oea.launcher.vip.PIP_PLAY"
        private const val ACTION_PIP_PREV = "com.oea.launcher.vip.PIP_PREV"
        private const val ACTION_PIP_NEXT = "com.oea.launcher.vip.PIP_NEXT"
        private val AUDIO_ONLY = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma", "amr", "mid")

        private val PROBE = java.util.concurrent.Executors.newFixedThreadPool(2) { task ->
            Thread(task, "OeaVipInfo").apply { isDaemon = true }
        }
    }
}
