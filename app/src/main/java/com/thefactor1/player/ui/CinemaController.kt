package com.thefactor1.player.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateFormat
import android.util.Log
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Display
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.thefactor1.player.BuildConfig
import com.thefactor1.player.R
import com.thefactor1.player.companion.PhoneCompanion
import com.thefactor1.player.companion.CompanionHost
import com.thefactor1.player.companion.CompanionPerson
import com.thefactor1.player.meta.ArtworkLoader
import com.thefactor1.player.meta.CastLoader
import com.thefactor1.player.meta.CastMember
import com.thefactor1.player.meta.MetaDetails
import com.thefactor1.player.meta.MetaQuery
import com.thefactor1.player.meta.NextEpisode
import com.thefactor1.player.meta.OnlineExtras
import com.thefactor1.player.meta.OnlineSubtitle
import com.thefactor1.player.meta.SkipSegment
import com.thefactor1.player.meta.SkipSegments
import com.thefactor1.player.meta.SoundtrackLoader
import com.thefactor1.player.meta.SubtitleLanguages
import com.thefactor1.player.playback.AudioEnhancement
import com.thefactor1.player.playback.Chapter
import com.thefactor1.player.playback.PlayerPrefs
import com.thefactor1.player.playback.StatsOverlay
import com.thefactor1.player.playback.SubtitleDelay
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import kotlin.math.abs

/**
 * The Cinema look: edge-to-edge scrims, a remote-first control bar of round icon buttons and small
 * menu cards that open over their buttons. Nothing is drawn over the video unless asked for, and nothing
 * updates while hidden. Before playback, and after a while paused, the meta screen shows the
 * film's backdrop, logo and details from Stremio's catalogue.
 *
 * When the film is recognised, it also offers "Skip intro" and subtitles from OpenSubtitles.
 *
 * Remote, with controls hidden: OK pauses (or presses "Skip intro" while it shows), Left/Right skip 10 s back / 30 s forward, Up shows the
 * seek bar (a second Up or Down brings the buttons), Down opens subtitles, Back returns to the source app, Menu opens More. Back with
 * controls or a panel showing closes them.
 *
 * Touch, on a phone ([touch]): a tap shows all the controls at once or hides them, the bar is dragged,
 * a double tap on a side skips 10 s, and swipes set brightness and volume ([TouchGestures]). The
 * screen is resized for a phone by [PhoneLayout]; on a TV none of this runs.
 */
@OptIn(UnstableApi::class)
class CinemaController(
    private val activity: Activity,
    private val playerView: PlayerView,
    private val prefs: PlayerPrefs,
    private val stats: StatsOverlay,
    private val enhancement: AudioEnhancement,
    private val subtitleDelay: SubtitleDelay,
    private val onExit: () -> Unit,
) : CompanionHost {
    private enum class Panel { AUDIO, SUBTITLES, PICTURE, MORE }

    /** One line of a menu: a track or mode to pick, a toggle, a stepped setting, or a list one level down. */
    private class Item(
        val label: String,
        /** Beside the name: a track's format, or a setting's current value. */
        val value: String?,
        val checked: Boolean,
        /** Toggles keep the panel open and update in place; picking a track or a mode closes it. */
        val keepOpen: Boolean = false,
        /** A list one level down, for choices that come and go (subtitles found online). */
        val opens: Page? = null,
        /** A setting with a range of values, stepped with Left and Right on its own row. */
        val adjust: Adjust? = null,
        /** Drawn as an on/off switch rather than a check. */
        val switch: Boolean = false,
        /** What the row does, shown in the line under the list while it has focus. */
        val hint: String? = null,
        /** A section name drawn above this row. */
        val section: String? = null,
        /** In a list one level down, picking it closes the menu instead of returning to it. */
        val closesMenu: Boolean = false,
        val action: () -> Unit = {},
    )

    /** Where a stepped setting stands ([index] of [count]) and how to move it. */
    private class Adjust(val index: Int, val count: Int, val set: (Int) -> Unit)

    /** A list of choices one level down; picking one applies it and returns to the panel. */
    private class Page(val title: String, val items: () -> List<Item>)

    /** A phone or tablet: touch controls and the phone layout. False on a TV, which keeps the remote's. */
    val touch = TouchMode.isOn(activity)
    private val phoneLayout = if (touch) PhoneLayout(activity) else null
    private var gestures: TouchGestures? = null

    private val fonts = Fonts(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val easeOut = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    private val density = activity.resources.displayMetrics.density

    private val infoBar: View = activity.findViewById(R.id.info_bar)
    private val controlBar: View = activity.findViewById(R.id.control_bar)
    private val seekBlock: View = activity.findViewById(R.id.seek_block)
    private val buttonFrame: View = activity.findViewById(R.id.button_frame)
    private val labelRow: View = activity.findViewById(R.id.label_row)
    private val sidePanel: View = activity.findViewById(R.id.side_panel)
    private val panelItems: LinearLayout = activity.findViewById(R.id.panel_items)
    private val panelScroll: MaxHeightScrollView = activity.findViewById(R.id.panel_scroll)
    private val panelKicker: TextView = activity.findViewById(R.id.panel_kicker)
    private val panelTitle: TextView = activity.findViewById(R.id.panel_title)
    private val panelHint: TextView = activity.findViewById(R.id.panel_hint)
    private val title: TextView = activity.findViewById(R.id.title)
    private val source: TextView = activity.findViewById(R.id.source)
    private val badges: LinearLayout = activity.findViewById(R.id.badges)
    private val clock: TextView = activity.findViewById(R.id.clock)
    private val endsAt: TextView = activity.findViewById(R.id.ends_at)
    private val elapsed: TextView = activity.findViewById(R.id.elapsed)
    private val remaining: TextView = activity.findViewById(R.id.remaining)
    private val seekBar: SeekBarView = activity.findViewById(R.id.seek_bar)
    private val playButton: ImageView = activity.findViewById(R.id.btn_play)
    private val audioButton: ImageView = activity.findViewById(R.id.btn_audio)
    private val subtitlesButton: ImageView = activity.findViewById(R.id.btn_subtitles)
    private val pictureButton: ImageView = activity.findViewById(R.id.btn_picture)
    private val moreButton: ImageView = activity.findViewById(R.id.btn_more)
    private val focusLabel: TextView = activity.findViewById(R.id.focus_label)
    private val toast: TextView = activity.findViewById(R.id.center_toast)
    private val soundtrackNote: TextView = activity.findViewById(R.id.soundtrack_note)
    private val exitHint: TextView = activity.findViewById(R.id.exit_hint)
    private val centerGlyph: ImageView = activity.findViewById(R.id.center_glyph)
    private val skipBack: View = activity.findViewById(R.id.skip_back)
    private val skipForward: View = activity.findViewById(R.id.skip_forward)
    private val skipBackAmount: TextView = activity.findViewById(R.id.skip_back_amount)
    private val skipForwardAmount: TextView = activity.findViewById(R.id.skip_forward_amount)
    private val miniBar: View = activity.findViewById(R.id.mini_bar)
    private val miniSeek: SeekBarView = activity.findViewById(R.id.mini_seek)
    private val miniTime: TextView = activity.findViewById(R.id.mini_time)
    private val loadingCard: View = activity.findViewById(R.id.loading_card)
    private val loadingTitle: TextView = activity.findViewById(R.id.loading_title)
    private val loadingLine: TextView = activity.findViewById(R.id.loading_line)
    private val loadingSource: TextView = activity.findViewById(R.id.loading_source)
    private val loadingSpinner: View = activity.findViewById(R.id.loading_spinner)
    private val metaBackdrop: ImageView = activity.findViewById(R.id.meta_backdrop)
    private val metaClock: TextView = activity.findViewById(R.id.meta_clock)
    private val metaKicker: TextView = activity.findViewById(R.id.meta_kicker)
    private val metaLogo: ImageView = activity.findViewById(R.id.meta_logo)
    private val metaEpisode: TextView = activity.findViewById(R.id.meta_episode)
    private val metaDescription: TextView = activity.findViewById(R.id.meta_description)
    private val errorActions: View = activity.findViewById(R.id.error_actions)
    private val retryButton: TextView = activity.findViewById(R.id.btn_retry)
    private val otherPlayerButton: TextView = activity.findViewById(R.id.btn_other_player)
    private val metaBlock: ViewGroup = activity.findViewById(R.id.meta_block)
    private val preShow = PreShow(activity.findViewById(R.id.booth), fonts, ::displayInfo)
    private val buttons = listOf(playButton, audioButton, subtitlesButton, pictureButton, moreButton)

    private val ink = activity.getColor(R.color.ink)
    private val inkSoft = activity.getColor(R.color.ink_soft)
    private val inkDim = activity.getColor(R.color.ink_dim)
    private val onFocus = activity.getColor(R.color.on_focus)
    private val onFocusSecondary = activity.getColor(R.color.on_focus_secondary)

    /** One white disc glides under the buttons; the icon on it turns dark as it arrives. */
    private val buttonGlide = FocusGlide(activity.findViewById(R.id.button_glide)) { button, amount ->
        (button as ImageView).imageTintList = ColorStateList.valueOf(ColorUtils.blendARGB(inkSoft, onFocus, amount))
    }
    /** The same for a menu's rows, behind the list. */
    private val panelGlide = FocusGlide(activity.findViewById(R.id.panel_glide)) { row, amount -> paintRow(row, amount) }

    /** The error card's two ways out. */
    var onRetry: (() -> Unit)? = null
    var onOpenElsewhere: (() -> Unit)? = null
    /**
     * A speed other than 1× was picked but the audio is passed through, which can only play at 1×,
     * so the sink put the speed back. The player answers by switching to decoded audio, then
     * applies the speed it is given again.
     */
    var onSpeedNeedsDecodedAudio: ((speed: Float) -> Unit)? = null
    /** The lip-sync correction changed, in ms. */
    var onAudioDelayChanged: ((Int) -> Unit)? = null
    /** This title's lip-sync, in ms: its own if one was picked for it, otherwise the default. */
    var audioDelayMs: Int = prefs.audioDelayMs
    /** The subtitle timing changed for this video, in ms. */
    var onSubtitleDelayChanged: ((Int) -> Unit)? = null
    /** This stream is HDR, the screen isn't, and the player can convert it: the Picture menu offers the switch. */
    var hdrOnSdrScreen = false
    /** The viewer switched the player's HDR conversion on or off; the stream has to start again for it. */
    var onToneMapChanged: (() -> Unit)? = null
    /** The viewer picked an audio or subtitle track from a menu, or (null, for subtitles) turned them off. */
    var onTrackPicked: ((type: Int, format: Format?) -> Unit)? = null
    /** Night mode or dialogue boost was switched on while audio is passed through, so it must be decoded. */
    var onNeedsDecodedAudio: (() -> Unit)? = null
    /** The stream's chapters, oldest first; empty when it has none (or they're still being read). */
    var chapters: List<Chapter> = emptyList()
        set(value) {
            field = value
            val marks = LongArray(value.size) { value[it].startMs }
            seekBar.setMarks(marks)
            miniSeek.setMarks(marks)
        }
    /** The film or episode, once recognised; the home screen lists it with these. */
    var onDetails: ((MetaDetails) -> Unit)? = null
    /** "Skip credits" at the end of the video: finish as if it had played out. */
    var onSkipCredits: (() -> Unit)? = null
    /** "Next episode" at the credits: open it in the source app, as offered by [offerNextEpisode]. */
    var onNextEpisode: (() -> Unit)? = null
    /** Add a subtitle file from the web as a track and switch to it. */
    var onAddSubtitle: ((url: String, language: String?, label: String) -> Unit)? = null

    private var player: ExoPlayer? = null
    private var controlsVisible = false
    /** The controls' first step: only the seek bar and its times, until Up or Down asks for the rest. */
    private var barOnly = false
    private var exitArmedAt = 0L
    private var panel: Panel? = null
    private var panelOpener: View? = null
    private var page: Page? = null
    private var pageOpenerIndex = -1
    private var loading = true
    private var errorShown = false
    private var sourceApp: String? = null
    private var firstFrameRendered = false
    private val artwork = ArtworkLoader(activity)
    private var artworkQuery: MetaQuery? = null
    private var artworkStartedAt = 0L
    /** The art lookup has given all it will (a logo, or nothing), or the wait for it ran out. */
    private var artSettled = false
    /** The film is held on its first frame behind the pre-show until [canReveal]. */
    private var revealHeld = false
    private var holdStartedAt = 0L
    private var logoShownAt = 0L
    private var details: MetaDetails? = null
    /** The detail the source app gave ("S1 E1", "2024"), shown until the catalogue says more. */
    private var launchDetail: String? = null
    private var pauseScreenShown = false
    private val extras = OnlineExtras()
    private val cast = CastLoader(activity, BuildConfig.TMDB_API_KEY)
    private val soundtracks = SoundtrackLoader("Player/${BuildConfig.VERSION_NAME}")
    /** This film's skip times, kept to know when its credits start. */
    private var skipSegments: List<SkipSegment> = emptyList()
    /** The soundtrack note has been shown for this film. */
    private var soundtrackAnnounced = false
    private val metaCast = CastRow(activity.findViewById(R.id.meta_cast), fonts, faceDp = 48, nameSp = 15f, maxPeople = 5)
    private val metaCastView: View = activity.findViewById(R.id.meta_cast)
    private var castShown: List<CastMember> = emptyList()
    private val skipPrompt = SkipPrompt(activity.findViewById(R.id.skip_prompt), { onSkipCredits?.invoke() }, { onNextEpisode?.invoke() })
    private var onlineSearch = OnlineSearch.UNMATCHED
    private var onlineSubtitles: List<OnlineSubtitle> = emptyList()

    private enum class OnlineSearch { UNMATCHED, SEARCHING, DONE }

    // Keys handled on press have their release swallowed too, so nothing behind them reacts.
    private var swallowReleaseOf = KeyEvent.KEYCODE_UNKNOWN
    private var centerPressedWhileHidden = false
    private var skipTotalMs = 0L
    private var skipShownUntil = 0L
    private var speedIndex = 0
    // Stalls while playing faster than 1×; seeks aren't stalls, so the last one is remembered.
    private var fastStalls = 0
    private var lastSeekAtMs = 0L

    init {
        fonts.apply(fonts.bold, title, panelTitle, loadingTitle, skipBackAmount, skipForwardAmount, metaKicker)
        fonts.apply(fonts.semibold, activity.findViewById<TextView>(R.id.skip_prompt), clock, metaClock, endsAt, elapsed, remaining, panelKicker, toast, focusLabel, miniTime,
            metaEpisode, loadingLine, retryButton, otherPlayerButton)
        fonts.apply(fonts.medium, source, loadingSource, metaDescription, exitHint, panelHint)
        retryButton.setOnClickListener { onRetry?.invoke() }
        otherPlayerButton.setOnClickListener { onOpenElsewhere?.invoke() }

        // Title card while loading: the film's own art and name, with only the cue mark from the booth.
        activity.findViewById<View>(R.id.booth_block).visibility = View.GONE
        playButton.setOnClickListener { togglePlayPause(); scheduleHide() }
        audioButton.setOnClickListener { pressPanelButton(Panel.AUDIO, it) }
        subtitlesButton.setOnClickListener { pressPanelButton(Panel.SUBTITLES, it) }
        pictureButton.setOnClickListener { pressPanelButton(Panel.PICTURE, it) }
        moreButton.setOnClickListener { pressPanelButton(Panel.MORE, it) }
        for (button in buttons) {
            // The gliding disc is the focus; the buttons themselves draw none.
            button.background = null
            button.imageTintList = ColorStateList.valueOf(inkSoft)
            // While a menu is open its opener stays lit, whatever focus does as the list is rebuilt.
            button.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus && panel == null) {
                    labelFocused(view)
                    buttonGlide.moveTo(view)
                }
            }
        }
        // The skip progress line only shows position; it never takes focus.
        miniSeek.isFocusable = false
        seekBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && panel == null) {
                labelFocused(null)
                buttonGlide.release()
            }
        }
        // A menu grows from its bottom edge, over the button that opened it.
        sidePanel.addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ -> view.pivotY = (bottom - top).toFloat() }
        seekBar.onScrub = { delta ->
            seekBy(delta)
            updateProgress()
            scheduleHide()
        }

        playerView.resizeMode = prefs.resizeMode
        applySubtitleStyle()
        if (touch) setUpTouch()
    }

    // ---- Touch, on a phone -----------------------------------------------------------------------

    private fun setUpTouch() {
        gestures = TouchGestures(
            activity,
            activity.findViewById(R.id.touch_surface),
            canAdjust = { !loading && panel == null && !pauseScreenShown },
            onTap = ::touchTap,
            onDoubleTap = ::touchDoubleTap,
        )
        // The bar follows the finger and the time with it; the film only seeks once it lets go.
        seekBar.onDragMove = { ms ->
            handler.removeCallbacks(autoHide)
            elapsed.text = elapsedText(ms)
        }
        seekBar.onDragEnd = { ms ->
            if (ms != null) player?.seekTo(ms)
            updateProgress()
            scheduleHide()
        }
        activity.findViewById<View>(R.id.skip_prompt).setOnClickListener { skipPrompt.press() }
        // A tap inside the card, between its rows, stays in the card rather than closing it.
        sidePanel.isClickable = true
        // One level down, the heading is the way back.
        for (heading in listOf(panelKicker, panelTitle)) heading.setOnClickListener { if (page != null) closePage() }
    }

    /** A tap on the picture: closes a menu, leaves the pause screen, or shows or hides the controls. */
    private fun touchTap() {
        if (loading) return
        when {
            pauseScreenShown -> {
                hidePauseScreen()
                showControls(playButton)
            }
            panel != null -> closePanel(showControlsAfter = true)
            controlsVisible -> hideControls()
            else -> showControls(playButton)
        }
        if (!pauseScreenShown) schedulePauseScreen()
    }

    /** A double tap: 10 s back on the left, forward on the right; play or pause in the middle. */
    private fun touchDoubleTap(side: Int) {
        if (loading) return
        if (panel != null) {
            closePanel(showControlsAfter = true)
            return
        }
        if (pauseScreenShown) leavePauseScreen() else schedulePauseScreen()
        if (side == 0) {
            togglePlayPause()
            showGlyph(if (player?.playWhenReady == true) R.drawable.ic_play else R.drawable.ic_pause)
            if (controlsVisible) scheduleHide()
        } else {
            skip(side * TOUCH_SKIP_MS)
            if (controlsVisible) scheduleHide()
        }
    }

    /** A menu's button: opens its menu, or on a touchscreen closes it again if it's the one open. */
    private fun pressPanelButton(which: Panel, button: View) {
        if (touch && panel == which) closePanel(showControlsAfter = true) else openPanel(which, button)
    }

    /** [detail] is the episode or year shown under the title, e.g. "S1 E1". */
    /** [imdbId] is one the source app sent with the stream, which lets the art skip the name search. */
    /** The phone app asking to connect, put to whoever is watching. */
    private val askToConnect: (String, (Boolean) -> Unit) -> Unit = { device, answer -> PairingCard.ask(activity, fonts, device, answer) }

    fun attach(exo: ExoPlayer, titleText: String?, detail: String?, sourceApp: String?, imdbId: String? = null) {
        player = exo
        exo.addListener(listener)
        this.sourceApp = sourceApp
        title.text = titleText.orEmpty()
        launchDetail = detail
        showDetails()
        loadArtwork(MetaQuery.from(titleText, detail), imdbId)
        val sourceLine = listOfNotNull(detail, sourceApp?.let { activity.getString(R.string.source_from, it) }).joinToString("  ·  ")
        source.text = sourceLine
        source.visibility = if (sourceLine.isEmpty()) View.GONE else View.VISIBLE
        loadingSource.text = activity.getString(R.string.loading_source, sourceApp ?: activity.getString(R.string.another_app))
        exo.setPlaybackSpeed(SPEEDS[speedIndex])
        updatePlayButton()
        updateBadges(exo.currentTracks)
        preShow.attach(exo, sourceApp)
        skipPrompt.attach(exo)
        updateSkipPrompt()
        PhoneCompanion.host = this
        PhoneCompanion.approver = askToConnect
    }

    fun detach() {
        if (PhoneCompanion.host === this) PhoneCompanion.host = null
        if (PhoneCompanion.approver === askToConnect) PhoneCompanion.approver = null
        gestures?.release()
        player?.removeListener(listener)
        player = null
        handler.removeCallbacksAndMessages(null)
        revealHeld = false
        hidePauseScreen(animate = false)
        // Their fade-out timers just went with the handler's queue, so nothing may outlive the player on screen.
        dismissAll()
        skipPrompt.detach()
        preShow.detach()
    }

    /**
     * Puts away, at once, everything the viewer had up: controls, a panel, and the skip, play and
     * exit cues. Used when the player goes and when a new wait begins, so the film comes back clean.
     */
    private fun dismissAll() {
        handler.removeCallbacks(progressTicker)
        handler.removeCallbacks(autoHide)
        controlsVisible = false
        barOnly = false
        panel = null
        page = null
        for (view in listOf(infoBar, controlBar, sidePanel, toast, exitHint, centerGlyph, skipBack, skipForward, miniBar, soundtrackNote)) {
            view.animate().cancel()
            view.alpha = 0f
            view.visibility = View.INVISIBLE
        }
        for (part in listOf(seekBlock, buttonFrame, labelRow)) {
            part.animate().cancel()
            part.alpha = 1f
            part.translationY = 0f
            part.visibility = View.VISIBLE
        }
        buttonGlide.clear()
        panelGlide.clear()
        exitArmedAt = 0L
        skipShownUntil = 0L
        playerView.subtitleView?.setBottomPaddingFraction(subtitleLift())
        updateSkipPrompt()
    }

    // ---- Meta screen: film art and details, for loading and for the pause screen ---------------

    /** Re-attaching to the same film (after Home and back) keeps the art already on screen. */
    private fun loadArtwork(query: MetaQuery?, imdbId: String?) {
        if (query == artworkQuery) return
        artworkQuery = query
        artwork.cancel()
        artSettled = false
        logoShownAt = 0L
        extras.cancel()
        cast.cancel()
        soundtracks.cancel()
        castShown = emptyList()
        skipSegments = emptyList()
        soundtrackAnnounced = false
        skipPrompt.nextEpisode = null
        PhoneCompanion.reset()
        PhoneCompanion.loadTranscript(PhoneCompanion.launchSubtitles)
        metaCast.clear()
        skipPrompt.setSegments(emptyList())
        onlineSearch = OnlineSearch.UNMATCHED
        onlineSubtitles = emptyList()
        details = null
        metaBackdrop.animate().cancel()
        metaBackdrop.alpha = 0f
        metaBackdrop.setImageDrawable(null)
        metaLogo.setImageDrawable(null)
        metaLogo.visibility = View.GONE
        preShow.setLogo(null)
        setAccent(ContextCompat.getColor(activity, R.color.ink))
        loadingTitle.visibility = if (loadingTitle.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        showDetails()
        if (query == null) return
        artworkStartedAt = SystemClock.uptimeMillis()
        artwork.load(query, imdbHint = imdbId, listener = object : ArtworkLoader.Listener {
            override fun onDetails(details: MetaDetails) {
                this@CinemaController.details = details
                // What the film was recognised as decides the cast and the phone's transcript, so note it.
                Log.i(TAG, "Recognised \"${query.name}\" as \"${details.name}\" (${details.imdbId ?: "no IMDb id"})")
                onDetails?.invoke(details)
                showDetails()
                details.imdbId?.let { loadExtras(it, query) }
                if (!query.isSeries) loadSoundtrack(details, query)
            }

            override fun onBackdrop(bitmap: Bitmap) {
                // The full backdrop takes the small one's place in the same frame, with no second fade.
                val sharpening = metaBackdrop.drawable != null
                metaBackdrop.setImageBitmap(bitmap)
                if (!sharpening) {
                    metaBackdrop.animate().alpha(1f).setStartDelay(0).setDuration(artFadeMs()).setInterpolator(easeOut).start()
                }
            }

            override fun onAccent(color: Int) {
                if (prefs.filmColours) setAccent(color)
            }

            override fun onLogo(bitmap: Bitmap) {
                metaLogo.setImageBitmap(bitmap)
                metaLogo.alpha = 0f
                metaLogo.visibility = View.VISIBLE
                metaLogo.animate().alpha(1f).setDuration(artFadeMs()).start()
                loadingTitle.visibility = View.GONE
                preShow.setLogo(bitmap, artFadeMs())
                logoShownAt = SystemClock.uptimeMillis()
            }

            override fun onNoArt() {
                artSettled = true
            }
        })
    }

    /** The art lookup is still out and could yet put the film's logo on the pre-show. */
    private fun artPending(): Boolean = artworkQuery != null && !artSettled && metaLogo.visibility != View.VISIBLE

    /**
     * The title card lifts as soon as the film is ready; the cue mark's flashes are always seen,
     * but there's no minimum time. On a first play it waits up to [ART_WAIT_MS] for the logo,
     * which then stays a moment before the cut.
     */
    private fun canReveal(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (artPending() && now - holdStartedAt >= ART_WAIT_MS) artSettled = true
        return !artPending() && (logoShownAt == 0L || now - logoShownAt >= ART_LOGO_BEAT_MS)
    }

    /** Holds the film on its first frame, behind the pre-show, until [canReveal]. */
    private fun holdReveal() {
        revealHeld = true
        holdStartedAt = SystemClock.uptimeMillis()
        player?.pause()
        handler.removeCallbacks(checkReveal)
        handler.postDelayed(checkReveal, REVEAL_CHECK_MS)
    }

    private val checkReveal: Runnable = object : Runnable {
        override fun run() {
            if (!revealHeld) return
            if (!canReveal()) {
                handler.postDelayed(this, REVEAL_CHECK_MS)
                return
            }
            revealHeld = false
            // Playing again calls hideLoading, which now reveals.
            player?.play()
        }
    }

    /** Art that was already on the box comes up almost at once; art that took a while eases in. */
    private fun artFadeMs(): Long =
        if (SystemClock.uptimeMillis() - artworkStartedAt < ART_QUICK_WINDOW_MS) ART_QUICK_FADE_MS else ART_FADE_MS

    /** The film's own colour on the seek bars; white until (and unless) its backdrop lends one. */
    private fun setAccent(color: Int) {
        seekBar.setProgressColor(color)
        miniSeek.setProgressColor(color)
    }

    /** Skip times and online subtitles for the recognised film or episode. */
    private fun loadExtras(imdbId: String, query: MetaQuery) {
        cast.load(imdbId, details?.name, query.season, query.episode, object : CastLoader.Listener {
            override fun onCast(people: List<CastMember>) {
                castShown = people
                // Keep loading across Home and back (the same film skips loadArtwork), but a late answer
                // from a screen another one has replaced mustn't reach the phone.
                if (PhoneCompanion.host === this@CinemaController || PhoneCompanion.host == null) PhoneCompanion.cast = people.map { CompanionPerson(it.name, it.character, it.photoPath?.let { path -> TMDB_PHOTOS + path }) }
                metaCast.show(people)
                showDetails()
                // Cast found while the pause screen is up still arrives face by face.
                if (pauseScreenShown) metaCast.appear()
            }

            override fun onPhoto(member: CastMember, bitmap: Bitmap) {
                metaCast.setPhoto(member, bitmap)
            }
        })
        extras.skipSegments(imdbId, query.season, query.episode) {
            skipSegments = it
            skipPrompt.setSegments(it)
        }
        onlineSearch = OnlineSearch.SEARCHING
        refreshSubtitlePanel()
        extras.subtitles(imdbId, query.season, query.episode) { found ->
            onlineSubtitles = found
            Log.i(TAG, "Online subtitles for $imdbId: ${found.size}")
            val preferred = listOf(prefs.subtitleLanguage.ifEmpty { Locale.getDefault().language }, "en")
            // The launching app's own files first (they match this release), then the best few found online.
            PhoneCompanion.loadTranscript(PhoneCompanion.launchSubtitles + SubtitleLanguages.rank(found, preferred, TRANSCRIPT_TRIES).map { it.url })
            onlineSearch = OnlineSearch.DONE
            refreshSubtitlePanel()
        }
    }

    /** The film's soundtrack, looked up once it's recognised; the phone gets it at the credits. */
    private fun loadSoundtrack(details: MetaDetails, query: MetaQuery) {
        val year = query.year ?: details.kicker?.let { YEAR_FIRST.find(it)?.value?.toIntOrNull() }
        soundtracks.load(details.name, year) { album ->
            PhoneCompanion.soundtrack = album
            watchCredits()
        }
    }

    /**
     * Once the credits start (the skip time for them, or the last few minutes of a feature without
     * one), the phone is told to show the soundtrack and a quiet note says so. Checks every couple
     * of seconds while playing, and only while there is a soundtrack still to announce.
     */
    private fun watchCredits() {
        handler.removeCallbacks(creditsCheck)
        if (PhoneCompanion.soundtrack != null && !soundtrackAnnounced) creditsCheck.run()
    }

    private val creditsCheck = object : Runnable {
        override fun run() {
            val exo = player ?: return
            val album = PhoneCompanion.soundtrack ?: return
            if (soundtrackAnnounced || !exo.isPlaying) return
            val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
            val start = SkipSegments.usable(skipSegments, duration).lastOrNull { it.kind == SkipSegment.Kind.CREDITS }?.startMs
                ?: (duration - FILM_CREDITS_MS).takeIf { duration >= FEATURE_MS }
            val position = exo.currentPosition
            if (start != null && position >= start && position < duration - CREDITS_END_MARGIN_MS) {
                soundtrackAnnounced = true
                PhoneCompanion.soundtrackSent = true
                showSoundtrackNote(album.shortName, album.artist)
                return
            }
            handler.postDelayed(this, CREDITS_CHECK_MS)
        }
    }

    /** "Soundtrack · on your phone" over the album's name and composer, rising softly in the corner. */
    private fun showSoundtrackNote(name: String, artist: String?) {
        val kicker = activity.getString(if (PhoneCompanion.phoneListening) R.string.soundtrack_on_phone else R.string.soundtrack_kicker)
        val text = SpannableStringBuilder(kicker)
        text.setSpan(ForegroundColorSpan(inkDim), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(RelativeSizeSpan(SOUNDTRACK_KICKER_SIZE), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.append("\n").append(listOfNotNull(name, artist).joinToString("  ·  "))
        soundtrackNote.typeface = fonts.semibold
        soundtrackNote.text = text
        soundtrackNote.animate().cancel()
        soundtrackNote.alpha = 0f
        soundtrackNote.translationY = Motion.RISE_DP * activity.resources.displayMetrics.density
        soundtrackNote.visibility = View.VISIBLE
        soundtrackNote.animate().alpha(1f).translationY(0f).setDuration(Motion.ENTER_MS).setInterpolator(Motion.enter).start()
        handler.removeCallbacks(hideSoundtrackNote)
        handler.postDelayed(hideSoundtrackNote, SOUNDTRACK_NOTE_MS)
    }

    private val hideSoundtrackNote = Runnable {
        soundtrackNote.animate().cancel()
        soundtrackNote.animate().alpha(0f).setDuration(Motion.EXIT_MS).setInterpolator(Motion.exit)
            .withEndAction { soundtrackNote.visibility = View.INVISIBLE }.start()
    }

    /** Offers [next] on the credits button, or takes the offer back with null. */
    fun offerNextEpisode(next: NextEpisode?) {
        skipPrompt.nextEpisode = next?.let { activity.getString(R.string.next_episode_number, it.season, it.episode) }
    }

    private fun refreshSubtitlePanel() {
        if (panel == Panel.SUBTITLES && page == null) buildPanel(focusIndex = focusedIndex())
    }

    /** The skip button gives way to anything else on screen. */
    private fun updateSkipPrompt() {
        skipPrompt.blocked = loading || controlsVisible || panel != null || pauseScreenShown
    }

    private fun showDetails() {
        val known = details
        if (metaLogo.visibility != View.VISIBLE) {
            loadingTitle.text = title.text
            loadingTitle.visibility = if (title.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        val kicker = known?.kicker ?: launchDetail?.takeIf { artworkQuery?.isSeries != true }
        metaKicker.text = kicker?.uppercase()
        metaKicker.visibility = if (kicker.isNullOrEmpty()) View.GONE else View.VISIBLE
        val episode = known?.episodeLine ?: launchDetail?.takeIf { artworkQuery?.isSeries == true }
        metaEpisode.text = episode
        metaEpisode.visibility = if (episode.isNullOrEmpty()) View.GONE else View.VISIBLE
        metaDescription.text = known?.description
        // The synopsis is for the pause screen; while loading, the status line has the floor.
        metaDescription.visibility = if (pauseScreenShown && !known?.description.isNullOrEmpty()) View.VISIBLE else View.GONE
        metaCastView.visibility = if (pauseScreenShown && castShown.isNotEmpty()) View.VISIBLE else View.GONE
        preShow.setHeader(title.text, kicker, episode)
    }

    /** After a while paused, the picture gives way to the film's art and synopsis, like a TV app's detail page. */
    private val showPauseScreen = Runnable {
        val exo = player ?: return@Runnable
        if (loading || panel != null || exo.playWhenReady || exo.playbackState == Player.STATE_ENDED) return@Runnable
        hideControls()
        pauseScreenShown = true
        updateSkipPrompt()
        showDetails()
        loadingSpinner.visibility = View.GONE
        loadingSource.visibility = View.GONE
        metaClock.visibility = View.VISIBLE
        metaClock.text = DateFormat.getTimeFormat(activity).format(Date())
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        loadingLine.text = if (duration != null) {
            activity.getString(R.string.paused_at, formatTime(exo.currentPosition), formatTime(duration))
        } else {
            activity.getString(R.string.toast_paused)
        }
        // Without art the frozen frame shows through, dimmed, so the screen never goes blank.
        loadingCard.setBackgroundColor(ContextCompat.getColor(activity, R.color.pause_veil))
        loadingCard.animate().cancel()
        loadingCard.alpha = 0f
        loadingCard.visibility = View.VISIBLE
        loadingCard.animate().alpha(1f).setStartDelay(0).setDuration(PAUSE_FADE_MS).setInterpolator(Motion.enter).withLayer().start()
        // The art settles in a little after the veil, then a slow drift keeps it alive; transform only, and it stops with the screen.
        metaBackdrop.animate().cancel()
        if (metaBackdrop.drawable != null) {
            metaBackdrop.alpha = 0f
            metaBackdrop.scaleX = PAUSE_ART_SCALE
            metaBackdrop.scaleY = PAUSE_ART_SCALE
            metaBackdrop.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(PAUSE_ART_DELAY_MS).setDuration(PAUSE_ART_MS)
                .setInterpolator(Motion.enter)
                .withEndAction { startDrift() }
                .start()
        } else {
            startDrift()
        }
        // Then the words, one line after another.
        metaBlock.animate().cancel()
        metaBlock.alpha = 1f
        var line = 0
        for (index in 0 until metaBlock.childCount) {
            val child = metaBlock.getChildAt(index)
            if (child.visibility != View.VISIBLE) continue
            val delay = PAUSE_WORDS_DELAY_MS + line++ * PAUSE_WORDS_STAGGER_MS
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = PAUSE_WORDS_RISE_DP * density
            child.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(PAUSE_WORDS_MS)
                .setInterpolator(Motion.enter).start()
            if (child === metaCastView) metaCast.appear(delay)
        }
    }

    private fun startDrift() {
        if (!pauseScreenShown) return
        metaBackdrop.scaleX = 1f
        metaBackdrop.scaleY = 1f
        metaBackdrop.animate().scaleX(DRIFT_SCALE).scaleY(DRIFT_SCALE).setStartDelay(0).setDuration(DRIFT_MS)
            .setInterpolator(android.view.animation.LinearInterpolator()).start()
    }

    /** The pause screen's words back where they rest, for the next time the meta block shows. */
    private fun settleMetaBlock() {
        metaBlock.animate().cancel()
        metaBlock.alpha = 1f
        for (index in 0 until metaBlock.childCount) {
            val child = metaBlock.getChildAt(index)
            child.animate().cancel()
            child.alpha = 1f
            child.translationY = 0f
        }
    }

    private fun schedulePauseScreen() {
        handler.removeCallbacks(showPauseScreen)
        val exo = player ?: return
        if (!loading && !exo.playWhenReady && exo.playbackState != Player.STATE_ENDED) {
            handler.postDelayed(showPauseScreen, PAUSE_SCREEN_DELAY_MS)
        }
    }

    /** A skip while paused shows where it landed; the pause screen comes back after the usual quiet spell. */
    private fun leavePauseScreen() {
        hidePauseScreen()
        schedulePauseScreen()
    }

    private fun hidePauseScreen(animate: Boolean = true) {
        handler.removeCallbacks(showPauseScreen)
        if (!pauseScreenShown) return
        pauseScreenShown = false
        updateSkipPrompt()
        loadingCard.animate().cancel()
        val reset = Runnable {
            loadingCard.visibility = View.GONE
            loadingCard.setBackgroundColor(ContextCompat.getColor(activity, R.color.loading_ground))
            metaBackdrop.animate().cancel()
            metaBackdrop.scaleX = 1f
            metaBackdrop.scaleY = 1f
            if (metaBackdrop.drawable != null) metaBackdrop.alpha = 1f
            metaClock.visibility = View.GONE
            loadingSource.visibility = View.VISIBLE
            settleMetaBlock()
            showDetails()
        }
        if (animate) {
            loadingCard.animate().alpha(0f).setStartDelay(0).setDuration(PAUSE_OUT_MS).setInterpolator(Motion.exit).withLayer()
                .withEndAction(reset).start()
        } else {
            reset.run()
        }
    }

    /**
     * Shows the loading card again, e.g. for a new stream. [waitForNewFrame] is false when the
     * same player is only re-preparing, which may not render a fresh first frame.
     */
    fun showLoading(
        line: String = activity.getString(R.string.loading_connecting),
        waitForNewFrame: Boolean = true,
    ) {
        loading = true
        updateSkipPrompt()
        errorShown = false
        errorActions.visibility = View.GONE
        if (waitForNewFrame) firstFrameRendered = false
        revealHeld = false
        handler.removeCallbacks(checkReveal)
        hidePauseScreen(animate = false)
        // A pause screen still fading out has its tidy-up cancelled below, so tidy here too.
        metaClock.visibility = View.GONE
        // A panel or the controls left open would come back over the next stream with stale tracks.
        dismissAll()
        loadingCard.setBackgroundColor(ContextCompat.getColor(activity, R.color.loading_ground))
        loadingLine.text = line
        loadingLine.setTextColor(ContextCompat.getColor(activity, R.color.ink_dim))
        loadingSpinner.visibility = View.VISIBLE
        loadingSource.text = activity.getString(R.string.loading_source, sourceApp ?: activity.getString(R.string.another_app))
        loadingCard.animate().cancel()
        loadingCard.alpha = 1f
        loadingCard.visibility = View.VISIBLE
        settleMetaBlock()
        preShow.begin(line)
        setBooth(true)
    }

    fun setLoadingLine(line: String) {
        loadingLine.text = line
        preShow.setStatus(line)
    }

    /** The frame rate the display was matched to, or left at, for the pre-show's log. */
    fun noteFrameRate(fps: Float) = preShow.setFrameRate(fps)

    /**
     * While a stream loads the card is a title card: the film's art, softened, under its name and
     * the status line, with the pre-show's cue mark in the corner filling as it buffers. Errors and
     * the pause screen use the same meta block over the art left sharp.
     */
    private fun setBooth(on: Boolean) {
        if (on) preShow.show() else preShow.hide()
        settleMetaBlock()
        // The cue mark already shows the buffering, so the sweep line gives way to it.
        if (on) loadingSpinner.visibility = View.GONE
        loadingSource.visibility = if (on) View.GONE else View.VISIBLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val blur = TITLE_CARD_BLUR_DP * density
            metaBackdrop.setRenderEffect(if (on) RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP) else null)
        }
        metaBackdrop.animate().cancel()
        metaBackdrop.scaleX = 1f
        metaBackdrop.scaleY = 1f
        if (metaBackdrop.drawable != null) metaBackdrop.alpha = 1f
    }

    @Suppress("DEPRECATION")
    private fun displayInfo(): DisplayInfo {
        val display = activity.windowManager.defaultDisplay
        val mode = display.mode
        val hdr = display.hdrCapabilities?.supportedHdrTypes?.toList()?.mapNotNull {
            when (it) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> HdrType.DOLBY_VISION
                Display.HdrCapabilities.HDR_TYPE_HDR10, HDR_TYPE_HDR10_PLUS -> HdrType.HDR10
                Display.HdrCapabilities.HDR_TYPE_HLG -> HdrType.HLG
                else -> null
            }
        }?.toSet().orEmpty()
        return DisplayInfo(mode.physicalWidth, mode.physicalHeight, mode.refreshRate, hdr)
    }

    /** Errors stay on screen until Back, so they can be read; [code] is small print for bug reports. */
    fun showError(message: String, code: String) {
        hideControls()
        closePanel(showControlsAfter = false)
        showLoading(message)
        loadingSpinner.visibility = View.GONE
        loadingLine.setTextColor(ContextCompat.getColor(activity, R.color.ink))
        loadingSource.text = activity.getString(R.string.error_footer, code)
        errorShown = true
        setBooth(false)
        errorActions.visibility = View.VISIBLE
        retryButton.requestFocus()
    }

    // ---- Keys ----------------------------------------------------------------------------------

    /** A long press of OK was taken for something else; forget the press that started it. */
    fun cancelPendingPress() {
        centerPressedWhileHidden = false
        swallowReleaseOf = KeyEvent.KEYCODE_UNKNOWN
    }

    fun handleKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            if (code != swallowReleaseOf) return false
            swallowReleaseOf = KeyEvent.KEYCODE_UNKNOWN
            if (isCenter(code) && centerPressedWhileHidden) {
                centerPressedWhileHidden = false
                if (skipPrompt.press()) return true
                togglePlayPause()
                showGlyph(if (player?.playWhenReady == true) R.drawable.ic_play else R.drawable.ic_pause)
                showBar()
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        // Any press counts as someone watching; the pause screen waits for a quiet spell.
        if (!pauseScreenShown) schedulePauseScreen()

        if (code == KeyEvent.KEYCODE_BACK) {
            if (event.repeatCount == 0) onBack()
            return swallow(code)
        }
        // On the error card the remote moves between its buttons; while loading it does nothing.
        if (loading) return if (errorShown) false else swallow(code, isRemoteKey(code))

        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (event.repeatCount == 0) {
                    when (code) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> player?.playWhenReady = true
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> player?.playWhenReady = false
                        else -> togglePlayPause()
                    }
                    if (panel == null) showBar()
                }
                return swallow(code)
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP ->
                if (chapters.isNotEmpty()) return swallow(code).also { if (event.repeatCount == 0) { leavePauseScreen(); stepChapter(1) } }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN ->
                if (chapters.isNotEmpty()) return swallow(code).also { if (event.repeatCount == 0) { leavePauseScreen(); stepChapter(-1) } }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> return swallow(code).also { leavePauseScreen(); skip(FORWARD_MS) }
            KeyEvent.KEYCODE_MEDIA_REWIND -> return swallow(code).also { leavePauseScreen(); skip(-BACK_MS) }
        }

        if (pauseScreenShown && isRemoteKey(code)) {
            if (event.repeatCount == 0) {
                // OK resumes straight from the pause screen; any other key brings back the controls.
                if (isCenter(code)) player?.playWhenReady = true
                hidePauseScreen()
                showBar()
            }
            return swallow(code)
        }

        return when {
            panel != null -> handlePanelKey(code)
            !controlsVisible -> handleHiddenKey(event)
            else -> handleVisibleKey(event)
        }
    }

    private fun handleHiddenKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        when {
            isCenter(code) -> if (event.repeatCount == 0) centerPressedWhileHidden = true
            code == KeyEvent.KEYCODE_DPAD_LEFT -> skip(-BACK_MS)
            code == KeyEvent.KEYCODE_DPAD_RIGHT -> skip(FORWARD_MS)
            code == KeyEvent.KEYCODE_DPAD_UP -> showBar()
            code == KeyEvent.KEYCODE_DPAD_DOWN -> openPanel(Panel.SUBTITLES, subtitlesButton)
            code == KeyEvent.KEYCODE_MENU -> openPanel(Panel.MORE, moreButton)
            else -> return false
        }
        return swallow(code)
    }

    private fun handleVisibleKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        scheduleHide()
        // The first step has only the bar: Up or Down asks for the buttons, OK plays or pauses
        // (on release, as with the controls hidden, so a long press can still mean something else).
        if (barOnly) when {
            code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.repeatCount == 0) showControls(if (code == KeyEvent.KEYCODE_DPAD_DOWN) playButton else seekBar)
                return swallow(code)
            }
            isCenter(code) -> {
                if (event.repeatCount == 0) centerPressedWhileHidden = true
                return swallow(code)
            }
        }
        when (code) {
            KeyEvent.KEYCODE_MENU -> openPanel(Panel.MORE, moreButton)
            // Everything else is focus movement and clicks, which the views handle themselves.
            else -> return false
        }
        return swallow(code)
    }

    private fun handlePanelKey(code: Int): Boolean = when (code) {
        // On a stepped setting Left and Right change it (held, they keep going). Elsewhere they step
        // to the menu beside this one, as the buttons sit; Left from the first, or in a list one
        // level down, steps back out.
        KeyEvent.KEYCODE_DPAD_LEFT -> swallow(code).also {
            if (!stepFocused(-1)) if (page != null) closePage() else hopPanel(-1)
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> swallow(code).also { if (!stepFocused(1) && page == null) hopPanel(1) }
        KeyEvent.KEYCODE_MENU -> swallow(code)
        else -> false
    }

    /**
     * Back, from the key or from Android's back callback: closes whatever is on screen (a panel or
     * the controls); with nothing showing, or while loading, it returns to the source app.
     */
    fun onBack() {
        when {
            loading -> onExit()
            pauseScreenShown -> { hidePauseScreen(); showBar() }
            page != null -> closePage()
            panel != null -> closePanel(showControlsAfter = false)
            controlsVisible -> hideControls()
            SystemClock.uptimeMillis() - exitArmedAt < EXIT_CONFIRM_MS -> onExit()
            else -> {
                // A stray Back mid-film shouldn't drop you out; ask for a second press.
                exitArmedAt = SystemClock.uptimeMillis()
                showExitHint()
            }
        }
    }

    private fun swallow(code: Int, swallowIt: Boolean = true): Boolean {
        if (swallowIt) swallowReleaseOf = code
        return swallowIt
    }

    private fun isCenter(code: Int) =
        code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun isRemoteKey(code: Int) = isCenter(code) || code == KeyEvent.KEYCODE_BACK ||
        code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
        code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_MENU

    // ---- Controls ------------------------------------------------------------------------------

    /**
     * The first step: only the seek bar and its times, down where the buttons would be, with the
     * bar focused. Up or Down asks for the rest ([showControls]); Left and Right scrub.
     */
    private fun showBar() {
        if (panel != null) return
        if (controlsVisible) {
            scheduleHide()
            return
        }
        // A touchscreen has no second press to ask for the buttons, so they come with the bar.
        if (touch) {
            showControls(playButton)
            return
        }
        controlsVisible = true
        barOnly = true
        hideMiniBar()
        updatePlayButton()
        updateProgress()
        buttonGlide.clear()
        for (part in listOf(buttonFrame, labelRow)) {
            part.animate().cancel()
            part.alpha = 0f
            part.visibility = View.INVISIBLE
        }
        fadeIn(controlBar)
        val drop = barDrop()
        seekBlock.animate().cancel()
        seekBlock.alpha = 0f
        seekBlock.translationY = drop + Motion.RISE_DP * density
        seekBlock.visibility = View.VISIBLE
        seekBlock.animate().alpha(1f).translationY(drop).setStartDelay(0).setDuration(Motion.ENTER_MS)
            .setInterpolator(Motion.enter).withLayer().start()
        playerView.subtitleView?.setBottomPaddingFraction(subtitleLift())
        restartTicker()
        updateSkipPrompt()
        seekBar.requestFocus()
        scheduleHide()
    }

    /** How far down the seek block sits in the first step: to where the buttons' labels end. */
    private fun barDrop(): Float = (labelRow.bottom - seekBlock.bottom).coerceAtLeast(0).toFloat()

    /**
     * Everything: the title above, the bar, and the buttons with [focus] lit, each part arriving
     * just after the one before. From the first step the bar rises to make room for the buttons.
     */
    private fun showControls(focus: View) {
        val fresh = !controlsVisible
        controlsVisible = true
        barOnly = false
        if (fresh) {
            hideMiniBar()
            updatePlayButton()
            for (part in listOf(seekBlock, buttonFrame, labelRow)) {
                part.animate().cancel()
                part.visibility = View.INVISIBLE
            }
            seekBlock.translationY = 0f
            fadeIn(controlBar)
            playerView.subtitleView?.setBottomPaddingFraction(subtitleLift())
            updateSkipPrompt()
        }
        updateProgress()
        if (seekBlock.visibility == View.VISIBLE && seekBlock.translationY != 0f) {
            seekBlock.animate().cancel()
            seekBlock.animate().alpha(1f).translationY(0f).setStartDelay(0).setDuration(Motion.ENTER_MS)
                .setInterpolator(Motion.enter).withLayer().start()
        } else {
            riseIn(seekBlock)
        }
        riseIn(buttonFrame, delay = Motion.STAGGER_MS)
        riseIn(labelRow, delay = Motion.STAGGER_MS * 2)
        riseIn(infoBar, delay = Motion.STAGGER_MS, from = -Motion.RISE_DP)
        restartTicker()
        focus.requestFocus()
        // Focus that was already there sends no change, so the disc is placed here too. A
        // touchscreen has no focus to show, so the disc only marks an open menu's button.
        if (touch) {
            buttonGlide.release()
            labelFocused(null)
        } else if (focus in buttons) {
            buttonGlide.moveTo(focus, animate = !fresh)
            labelFocused(focus)
        } else {
            labelFocused(null)
        }
        scheduleHide()
    }

    private fun hideControls() {
        if (!controlsVisible) return
        controlsVisible = false
        barOnly = false
        handler.removeCallbacks(progressTicker)
        handler.removeCallbacks(autoHide)
        fadeOut(infoBar)
        fadeOut(controlBar) { buttonGlide.clear() }
        playerView.subtitleView?.setBottomPaddingFraction(subtitleLift())
        updateSkipPrompt()
    }

    private fun restartTicker() {
        handler.removeCallbacks(progressTicker)
        handler.post(progressTicker)
    }

    /** Arrives with a short rise ([from], in dp; negative comes down from above), after [delay]. */
    private fun riseIn(view: View, delay: Long = 0L, from: Float = Motion.RISE_DP) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.translationY = from * density
            view.visibility = View.VISIBLE
        }
        view.animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(Motion.ENTER_MS)
            .setInterpolator(Motion.enter).withLayer().start()
    }

    private fun fadeIn(view: View) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
        }
        view.translationY = 0f
        view.animate().alpha(1f).setStartDelay(0).setDuration(Motion.ENTER_MS).setInterpolator(Motion.enter).withLayer().start()
    }

    /** Leaves where it is, a fade only, and quicker than it came. */
    private fun fadeOut(view: View, then: (() -> Unit)? = null) {
        view.animate().cancel()
        view.animate().alpha(0f).setStartDelay(0).setDuration(Motion.EXIT_MS).setInterpolator(Motion.exit).withLayer()
            .withEndAction {
                view.visibility = View.INVISIBLE
                then?.invoke()
            }
            .start()
    }

    /** Controls fade after a few seconds of no input, but only while playing. */
    private fun scheduleHide() {
        handler.removeCallbacks(autoHide)
        if (player?.isPlaying == true) handler.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    private val autoHide = Runnable { if (panel == null && player?.isPlaying == true) hideControls() }

    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, PROGRESS_MS)
        }
    }

    private fun updateProgress() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        val position = exo.currentPosition
        seekBar.update(position, exo.bufferedPosition, duration)
        // While a finger drags the bar, the time shows where it is, not where the film is.
        if (!seekBar.isDragging) elapsed.text = elapsedText(position)
        clock.text = DateFormat.getTimeFormat(activity).format(Date())
        if (duration > 0) {
            val left = ((duration - position) / exo.playbackParameters.speed).toLong()
            endsAt.text = activity.getString(R.string.ends_at, DateFormat.getTimeFormat(activity).format(Date(System.currentTimeMillis() + left)))
            // With only the bar up, the info bar's "Ends" time comes along beside the time left.
            remaining.text = if (barOnly) "−${formatTime(duration - position)}  ·  ${endsAt.text}" else "−${formatTime(duration - position)}"
        } else {
            remaining.text = ""
            endsAt.text = ""
        }
    }

    private fun updatePlayButton() {
        val playing = player?.playWhenReady == true && player?.playbackState != Player.STATE_ENDED
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = activity.getString(if (playing) R.string.control_pause else R.string.control_play)
        if (playButton.isFocused) focusLabel.text = playButton.contentDescription
    }

    // ---- Phone companion -----------------------------------------------------------------------

    override fun companionState(): JSONObject {
        val exo = player ?: return JSONObject().put("idle", true)
        val duration = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        return JSONObject()
            .put("title", details?.name ?: title.text.toString())
            .put("kicker", details?.kicker ?: "")
            .put("positionMs", exo.currentPosition)
            .put("durationMs", duration)
            .put("playing", exo.playWhenReady)
    }

    override fun companionControl(action: String, ms: Long) {
        val exo = player ?: return
        if (loading) return
        when (action) {
            "play" -> exo.playWhenReady = true
            "pause" -> exo.playWhenReady = false
            "toggle" -> {
                togglePlayPause()
                showGlyph(if (exo.playWhenReady) R.drawable.ic_play else R.drawable.ic_pause)
            }
            "skip" -> {
                leavePauseScreen()
                skip(ms)
            }
            "seek" -> {
                leavePauseScreen()
                val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
                exo.seekTo(ms.coerceIn(0L, duration))
                showToast(activity.getString(R.string.companion_jumped, formatTime(ms)), ADD_TOAST_MS)
                if (controlsVisible) updateProgress() else showMiniBar()
            }
        }
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
        exo.playWhenReady = !exo.playWhenReady
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        exo.seekTo((exo.currentPosition + deltaMs).coerceIn(0L, duration))
    }

    /** Skips with the remote while controls are hidden; quick repeats add up in one toast. */
    private fun skip(deltaMs: Long) {
        val now = SystemClock.uptimeMillis()
        skipTotalMs = if (now < skipShownUntil && (skipTotalMs > 0) == (deltaMs > 0)) skipTotalMs + deltaMs else deltaMs
        skipShownUntil = now + TOAST_MS
        seekBy(deltaMs)
        val seconds = abs(skipTotalMs) / 1000
        val amount = if (seconds < 60) "$seconds" else "${seconds / 60}:${"%02d".format(seconds % 60)}"
        showSkip(forward = skipTotalMs > 0, amount = amount)
        if (controlsVisible) updateProgress() else showMiniBar()
    }

    /**
     * The skip glyph on the side that was pressed; the other side's glyph gives way at once. A
     * repeat press rolls the number over to the new total rather than bumping the glyph.
     */
    private fun showSkip(forward: Boolean, amount: String) {
        val shown = if (forward) skipForward else skipBack
        val other = if (forward) skipBack else skipForward
        val number = if (forward) skipForwardAmount else skipBackAmount
        other.animate().cancel()
        other.alpha = 0f
        other.visibility = View.INVISIBLE
        shown.animate().cancel()
        if (shown.visibility != View.VISIBLE || shown.alpha < 1f) {
            if (shown.visibility != View.VISIBLE) {
                val nudge = (if (forward) Motion.RISE_DP else -Motion.RISE_DP) * density
                shown.alpha = 0f
                shown.translationX = -nudge
                shown.visibility = View.VISIBLE
            }
            number.animate().cancel()
            number.alpha = 1f
            number.translationY = 0f
            fitInRing(number, amount)
            shown.animate().alpha(1f).translationX(0f).setStartDelay(0).setDuration(SKIP_IN_MS).setInterpolator(Motion.enter).start()
        } else {
            rollNumber(number, amount)
        }
        handler.removeCallbacks(hideSkip)
        handler.postDelayed(hideSkip, TOAST_MS)
    }

    /** The old total slips up and out, the new one comes up from below. Quick presses always end on the latest. */
    private fun rollNumber(number: TextView, amount: String) {
        val travel = SKIP_ROLL_DP * density
        number.animate().cancel()
        number.animate().alpha(0f).translationY(-travel).setStartDelay(0).setDuration(SKIP_ROLL_OUT_MS).setInterpolator(Motion.exit)
            .withEndAction {
                fitInRing(number, amount)
                number.translationY = travel
                number.animate().alpha(1f).translationY(0f).setStartDelay(0).setDuration(SKIP_ROLL_IN_MS).setInterpolator(Motion.enter).start()
            }
            .start()
    }

    /**
     * Sets the skip time at the largest whole size that fits the box inside the ring, so "10" stays big and "34:00"
     * steps down rather than running over the stroke. Digits are tabular, so the size only changes with the length.
     */
    private fun fitInRing(view: TextView, amount: String) {
        val maxWidth = activity.resources.getDimension(R.dimen.skip_amount_width)
        var sp = SKIP_AMOUNT_MAX_SP
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        while (sp > SKIP_AMOUNT_MIN_SP && view.paint.measureText(amount) > maxWidth) {
            sp -= 1f
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }
        view.text = amount
    }

    private val hideSkip = Runnable {
        for (glyph in listOf(skipBack, skipForward)) {
            if (glyph.visibility != View.VISIBLE) continue
            glyph.animate().alpha(0f).setStartDelay(0).setDuration(SKIP_OUT_MS).setInterpolator(Motion.exit)
                .withEndAction { glyph.visibility = View.INVISIBLE }.start()
        }
    }

    /** A slim progress line while skipping with the controls hidden. */
    private fun showMiniBar() {
        val exo = player ?: return
        val duration = exo.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        miniSeek.update(exo.currentPosition, exo.bufferedPosition, duration)
        miniTime.text = formatTime(exo.currentPosition)
        miniBar.animate().cancel()
        if (miniBar.visibility != View.VISIBLE) {
            miniBar.alpha = 0f
            miniBar.visibility = View.VISIBLE
        }
        miniBar.animate().alpha(1f).setDuration(SKIP_IN_MS).start()
        handler.removeCallbacks(hideMiniBarLater)
        handler.postDelayed(hideMiniBarLater, MINI_BAR_MS)
    }

    private val hideMiniBarLater = Runnable { hideMiniBar() }

    private fun hideMiniBar() {
        handler.removeCallbacks(hideMiniBarLater)
        if (miniBar.visibility != View.VISIBLE) return
        miniBar.animate().cancel()
        miniBar.animate().alpha(0f).setDuration(HIDE_MS).withEndAction { miniBar.visibility = View.INVISIBLE }.start()
    }

    /** Play or pause with the controls hidden: the new state's symbol pops in the middle and fades. */
    private fun showGlyph(icon: Int) {
        centerGlyph.setImageResource(icon)
        centerGlyph.animate().cancel()
        centerGlyph.alpha = 0f
        centerGlyph.scaleX = 0.8f
        centerGlyph.scaleY = 0.8f
        centerGlyph.visibility = View.VISIBLE
        // The view's animator keeps its settings between runs, so each run sets its own delay.
        centerGlyph.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(SKIP_IN_MS).setInterpolator(easeOut)
            .withEndAction {
                centerGlyph.animate().alpha(0f).scaleX(1.15f).scaleY(1.15f).setStartDelay(GLYPH_HOLD_MS).setDuration(HIDE_MS)
                    .withEndAction { centerGlyph.visibility = View.INVISIBLE }
                    .start()
            }
            .start()
    }

    /** Slides the one label under the focused round button; [button] null (the seek bar) hides it. */
    private fun labelFocused(button: View?) {
        focusLabel.animate().cancel()
        if (button == null) {
            focusLabel.animate().alpha(0f).setDuration(LABEL_MS).start()
            return
        }
        focusLabel.text = button.contentDescription
        focusLabel.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val row = button.parent as View
        val centre = buttonFrame.left + row.left + button.left + button.width / 2f - labelRow.left
        val target = (centre - focusLabel.measuredWidth / 2f).coerceAtLeast(0f)
        if (focusLabel.alpha == 0f) {
            focusLabel.translationX = target
            focusLabel.animate().alpha(1f).setDuration(LABEL_MS).start()
        } else {
            focusLabel.animate().alpha(1f).translationX(target).setDuration(LABEL_MS).setInterpolator(easeOut).start()
        }
    }

    private fun setSpeed(speed: Float) {
        speedIndex = SPEEDS.indexOfFirst { it == speed }.coerceAtLeast(0)
        fastStalls = 0
        player?.setPlaybackSpeed(SPEEDS[speedIndex])
    }

    /**
     * A stream that stalls again and again at 2× is coming in slower than it plays: no buffer fixes
     * that, so after the second stall the viewer is told, once for each speed they pick.
     */
    private fun noteStall() {
        val speed = SPEEDS[speedIndex]
        if (loading || speed <= 1f || player?.playWhenReady != true) return
        if (SystemClock.uptimeMillis() - lastSeekAtMs < SEEK_SETTLE_MS) return
        fastStalls++
        if (fastStalls == STALLS_BEFORE_HINT) showToast(activity.getString(R.string.speed_cant_keep_up, speedName(speed)), STALL_TOAST_MS)
    }

    private fun speedLabel(): String = speedName(SPEEDS[speedIndex])

    private fun speedName(speed: Float): String =
        if (speed == 1f) "1×" else "${speed.toString().trimEnd('0').trimEnd('.')}×"

    private fun showToast(text: String, durationMs: Long = TOAST_MS) {
        toast.text = text
        toast.animate().cancel()
        if (toast.visibility != View.VISIBLE) {
            toast.alpha = 0f
            toast.scaleX = 0.92f
            toast.scaleY = 0.92f
            toast.visibility = View.VISIBLE
        }
        toast.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(easeOut).start()
        handler.removeCallbacks(hideToast)
        handler.postDelayed(hideToast, durationMs)
    }

    /** "Back again to exit": a quiet line in the corner, so the film stays the only thing on screen. */
    private fun showExitHint() {
        exitHint.animate().cancel()
        if (exitHint.visibility != View.VISIBLE) {
            exitHint.alpha = 0f
            exitHint.visibility = View.VISIBLE
        }
        exitHint.animate().alpha(1f).setDuration(LABEL_MS).start()
        handler.removeCallbacks(hideExitHint)
        handler.postDelayed(hideExitHint, EXIT_CONFIRM_MS)
    }

    private val hideExitHint = Runnable {
        exitHint.animate().alpha(0f).setDuration(HIDE_MS).withEndAction { exitHint.visibility = View.INVISIBLE }.start()
    }

    private val hideToast = Runnable {
        toast.animate().alpha(0f).setDuration(220).withEndAction { toast.visibility = View.INVISIBLE }.start()
    }

    /**
     * While held, the loading card stays up even once frames play, so the player can measure the
     * frame rate and switch the display out of sight.
     */
    var holdLoading = false
        set(value) {
            field = value
            if (!value && loading && firstFrameRendered && player?.isPlaying == true) hideLoading()
        }

    private fun hideLoading() {
        if (!loading || holdLoading || revealHeld) return
        if (preShow.isShowing && !canReveal()) {
            holdReveal()
            return
        }
        loading = false
        updateSkipPrompt()
        // Measuring the frame rate borrows the speed; give the viewer's choice back.
        player?.let { if (it.playbackParameters.speed != SPEEDS[speedIndex]) it.setPlaybackSpeed(SPEEDS[speedIndex]) }
        if (!preShow.isShowing) {
            loadingCard.animate().alpha(0f).setStartDelay(0).setDuration(Motion.ENTER_MS).setInterpolator(Motion.exit).withLayer()
                .withEndAction { loadingCard.visibility = View.GONE }
                .start()
            showBar()
            return
        }
        // The film is already playing under the card: the cue mark flashes twice as the words
        // fade, then the card gives way.
        metaBlock.animate().cancel()
        metaBlock.animate().alpha(0f).setStartDelay(TITLE_WORDS_DELAY_MS).setDuration(TITLE_WORDS_FADE_MS)
            .setInterpolator(Motion.exit).withLayer().start()
        preShow.reveal {
            if (loading) return@reveal
            loadingCard.animate().alpha(0f).setStartDelay(0).setDuration(CUT_MS).setInterpolator(Motion.exit).withLayer()
                .withEndAction {
                    loadingCard.visibility = View.GONE
                    setBooth(false)
                }
                .start()
            showBar()
        }
    }

    // ---- Panels --------------------------------------------------------------------------------

    /**
     * Opens a menu as a small card over the button that opened it. The buttons stay, with the
     * opener lit; the bar and the title step away. Opened while another is up, the card and the
     * disc glide across to the new button.
     */
    private fun openPanel(which: Panel, opener: View) {
        val hop = panel != null
        panelOpener = opener
        panel = which
        page = null
        updateSkipPrompt()
        handler.removeCallbacks(autoHide)
        if (!controlsVisible) {
            controlsVisible = true
            barOnly = false
            hideMiniBar()
            updatePlayButton()
            for (part in listOf(seekBlock, labelRow, buttonFrame)) {
                part.animate().cancel()
                part.alpha = 0f
                part.visibility = View.INVISIBLE
            }
            seekBlock.translationY = 0f
            fadeIn(controlBar)
            riseIn(buttonFrame)
            playerView.subtitleView?.setBottomPaddingFraction(subtitleLift())
        } else {
            if (barOnly) {
                barOnly = false
                riseIn(buttonFrame)
            }
            fadeOut(seekBlock) { seekBlock.translationY = 0f }
            fadeOut(labelRow)
            fadeOut(infoBar)
        }
        buttonGlide.moveTo(opener)

        val x = popupX(opener)
        sidePanel.pivotX = opener.centreIn(sidePanel.parent as View) - x
        sidePanel.animate().cancel()
        if (sidePanel.visibility != View.VISIBLE) {
            sidePanel.alpha = 0f
            sidePanel.scaleX = POPUP_SCALE_IN
            sidePanel.scaleY = POPUP_SCALE_IN
            sidePanel.translationX = x
            sidePanel.visibility = View.VISIBLE
        }
        setPanelHeading()
        buildPanel(focusIndex = -1)
        sidePanel.animate().alpha(1f).scaleX(1f).scaleY(1f).translationX(x).setStartDelay(0)
            .setDuration(if (hop) Motion.ENTER_MS else POPUP_IN_MS).setInterpolator(Motion.enter).withLayer().start()
    }

    /** Where the card goes across: centred over [opener], kept on screen. */
    private fun popupX(opener: View): Float {
        val root = sidePanel.parent as View
        val start = phoneLayout?.left?.toFloat() ?: (POPUP_EDGE_DP * density)
        val end = phoneLayout?.right?.toFloat() ?: (POPUP_EDGE_DP * density)
        val width = sidePanel.layoutParams.width.toFloat()
        return (opener.centreIn(root) - width / 2f).coerceIn(start, maxOf(start, root.width - width - end))
    }

    /** The card sits just above the buttons and grows up from there, scrolling past the room it has. */
    private fun fitPopup() {
        val root = sidePanel.parent as View
        val buttonsTop = buttonFrame.topIn(root)
        val gap = (POPUP_GAP_DP * density).toInt()
        val params = sidePanel.layoutParams as FrameLayout.LayoutParams
        val bottom = root.height - buttonsTop + gap
        if (params.bottomMargin != bottom) {
            params.bottomMargin = bottom
            sidePanel.layoutParams = params
        }
        val heading = if (page != null) POPUP_HEADING_DP else 0f
        val hint = if (panelHint.visibility == View.VISIBLE) POPUP_HINT_DP else 0f
        val top = if (touch) TOUCH_POPUP_TOP_DP else POPUP_TOP_DP
        val room = buttonsTop - gap - (top + heading + hint) * density - sidePanel.paddingTop - sidePanel.paddingBottom
        panelScroll.maxHeight = room.toInt().coerceAtLeast((POPUP_MIN_LIST_DP * density).toInt())
    }

    /** The view's place in [ancestor] as laid out, leaving out any animation under way. */
    private fun View.topIn(ancestor: View): Int {
        var y = 0
        var view: View = this
        while (view !== ancestor) {
            y += view.top
            view = view.parent as? View ?: break
        }
        return y
    }

    private fun View.centreIn(ancestor: View): Float {
        var x = width / 2f
        var view: View = this
        while (view !== ancestor) {
            x += view.left
            view = view.parent as? View ?: break
        }
        return x
    }

    private fun buttonFor(which: Panel): View = when (which) {
        Panel.AUDIO -> audioButton
        Panel.SUBTITLES -> subtitlesButton
        Panel.PICTURE -> pictureButton
        Panel.MORE -> moreButton
    }

    /** Left or Right off the edge of a menu: the one beside it, or back to the buttons from the first. */
    private fun hopPanel(delta: Int) {
        val which = panel ?: return
        val next = Panel.entries.getOrNull(which.ordinal + delta)
        when {
            next != null -> openPanel(next, buttonFor(next))
            delta < 0 -> closePanel(showControlsAfter = true)
        }
    }

    private fun setPanelHeading() {
        val which = panel ?: return
        val current = page
        // At the top the lit button says which menu this is; one level down, the heading is the way back.
        if (current == null) {
            panelKicker.visibility = View.GONE
            panelTitle.visibility = View.GONE
        } else {
            panelKicker.text = activity.getString(titleFor(which)).uppercase()
            panelKicker.visibility = View.VISIBLE
            panelTitle.text = current.title
            panelTitle.visibility = View.VISIBLE
        }
    }

    private fun openPage(next: Page, fromIndex: Int) {
        page = next
        pageOpenerIndex = fromIndex
        setPanelHeading()
        buildPanel(focusIndex = -1)
    }

    private fun closePage() {
        page = null
        setPanelHeading()
        buildPanel(focusIndex = pageOpenerIndex)
    }

    /** Closes the menu: back to all the controls with its button focused, or ([showControlsAfter] false) to the film. */
    private fun closePanel(showControlsAfter: Boolean) {
        if (panel == null) return
        panel = null
        page = null
        updateSkipPrompt()
        sidePanel.animate().cancel()
        sidePanel.animate().alpha(0f).scaleX(POPUP_SCALE_OUT).scaleY(POPUP_SCALE_OUT).setStartDelay(0).setDuration(POPUP_OUT_MS)
            .setInterpolator(Motion.exit).withLayer()
            .withEndAction {
                sidePanel.visibility = View.INVISIBLE
                panelGlide.clear()
            }
            .start()
        if (showControlsAfter) showControls(panelOpener ?: playButton) else hideControls()
    }

    /** Fills the open panel; [focusIndex] -1 focuses the checked row, or the first. */
    private fun buildPanel(focusIndex: Int) {
        val which = panel ?: return
        val inPage = page
        val items = inPage?.items?.invoke() ?: itemsFor(which)
        panelItems.removeAllViews()
        panelHint.text = null
        // Room for a hint only in lists that have one, and always the same room, so the card never jumps.
        // A touchscreen has no focused row to explain, so no hint.
        panelHint.visibility = if (!touch && items.any { it.hint != null }) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(activity)
        val rows = items.mapIndexed { index, item ->
            if (item.section != null && index > 0) panelItems.addView(sectionDivider())
            val row = inflater.inflate(R.layout.item_menu_row, panelItems, false)
            row.background = null
            row.layoutParams.height = ((if (touch) TOUCH_ROW_DP else ROW_DP) * density).toInt()
            row.findViewById<TextView>(R.id.item_label).apply {
                typeface = fonts.semibold
                setTextSize(TypedValue.COMPLEX_UNIT_SP, ROW_LABEL_SP)
            }
            row.findViewById<TextView>(R.id.item_value).apply {
                typeface = fonts.semibold
                setTextSize(TypedValue.COMPLEX_UNIT_SP, ROW_VALUE_SP)
            }
            if (touch) makeArrowsTappable(row)
            bindRow(row, item)
            row.id = View.generateViewId()
            row.setTag(R.id.item_label, index)
            row.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    panelHint.text = (v.tag as Item).hint
                    panelGlide.moveTo(v)
                }
            }
            row.setOnClickListener {
                val current = row.tag as Item
                val opens = current.opens
                val adjust = current.adjust
                when {
                    opens != null -> openPage(opens, fromIndex = index)
                    // OK runs through a short set of choices; on a long range it means done. A tap steps
                    // up, and its arrows step either way.
                    adjust != null -> when {
                        adjust.count <= CYCLE_MAX -> stepRow(row, 1, wrap = true)
                        touch -> stepRow(row, 1)
                        else -> closePanel(showControlsAfter = true)
                    }
                    inPage != null && current.closesMenu -> { current.action(); closePanel(showControlsAfter = true) }
                    inPage != null -> { current.action(); closePage() }
                    current.keepOpen -> { current.action(); refreshRow(row) }
                    else -> { current.action(); closePanel(showControlsAfter = true) }
                }
            }
            (row.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin = (2 * density).toInt()
            panelItems.addView(row)
            row
        }
        // Keep focus inside the panel at both ends of the list.
        rows.firstOrNull()?.let { it.nextFocusUpId = it.id }
        rows.lastOrNull()?.let { it.nextFocusDownId = it.id }
        rows.forEach { it.nextFocusLeftId = it.id; it.nextFocusRightId = it.id }

        val target = when {
            focusIndex in rows.indices -> focusIndex
            else -> items.indexOfFirst { it.checked && !it.switch }.takeIf { it >= 0 } ?: 0
        }
        fitPopup()
        if (touch) {
            // No highlight to place; the checked row's tick says where the list stands.
            panelGlide.clear()
            rows.getOrNull(target)?.let { row -> row.post { panelScroll.scrollTo(0, (row.top - panelScroll.verticalFadingEdgeLength).coerceAtLeast(0)) } }
            return
        }
        rows.getOrNull(target)?.let { row ->
            // A rebuilt list lands on its row at once; only moves within a list glide.
            panelGlide.clear()
            row.requestFocus()
            panelGlide.moveTo(row, animate = false)
            panelHint.text = (row.tag as Item).hint
            row.post { panelScroll.scrollTo(0, (row.top - panelScroll.verticalFadingEdgeLength).coerceAtLeast(0)) }
        }
    }

    private fun focusedIndex(): Int = panelItems.focusedChild?.getTag(R.id.item_label) as? Int ?: -1

    /** Redraws one row from fresh items; rebuilding the list would make the focused row jump. */
    private fun refreshRow(row: View) {
        val which = panel ?: return
        val index = row.getTag(R.id.item_label) as? Int ?: return
        val items = page?.items?.invoke() ?: itemsFor(which)
        val item = items.getOrNull(index) ?: return
        bindRow(row, item)
        if (row.hasFocus()) panelHint.text = item.hint
    }

    /** Left or Right on a stepped setting. False when the focused row isn't one, so Left can step out instead. */
    private fun stepFocused(delta: Int, wrap: Boolean = false): Boolean {
        val row = panelItems.focusedChild ?: return false
        return stepRow(row, delta, wrap)
    }

    /** Steps [row]'s setting by [delta]; false when it isn't a stepped setting. */
    private fun stepRow(row: View, delta: Int, wrap: Boolean = false): Boolean {
        val adjust = (row.tag as? Item)?.adjust ?: return false
        val next = if (wrap) (adjust.index + delta).mod(adjust.count) else (adjust.index + delta).coerceIn(0, adjust.count - 1)
        if (next != adjust.index) {
            adjust.set(next)
            refreshRow(row)
        }
        return true
    }

    /** On a touchscreen a stepped row's arrows are buttons, sized for a finger; on a list row, the arrow opens it. */
    private fun makeArrowsTappable(row: View) {
        val size = (TOUCH_ARROW_DP * density).toInt()
        val pad = ((TOUCH_ARROW_DP - 16f) / 2f * density).toInt()
        for ((id, delta) in listOf(R.id.item_less to -1, R.id.item_more to 1)) {
            row.findViewById<ImageView>(id).apply {
                layoutParams = (layoutParams as ViewGroup.MarginLayoutParams).apply {
                    width = size
                    height = size
                    marginStart = 0
                }
                setPadding(pad, pad, pad, pad)
                setOnClickListener { if (!stepRow(row, delta)) row.performClick() }
            }
        }
    }

    /** Between a menu's groups (tracks, then sound settings): a hairline rather than a heading. */
    private fun sectionDivider() = View(activity).apply {
        setBackgroundColor(activity.getColor(R.color.hairline))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, density.toInt())).apply {
            val side = (12 * density).toInt()
            val gap = (DIVIDER_GAP_DP * density).toInt()
            setMargins(side, gap, side, gap)
        }
    }

    /** Colours a row for how much of the gliding highlight is under it, 0 to 1. */
    private fun paintRow(row: View, amount: Float) {
        row.setTag(R.id.item_switch, amount)
        val item = row.tag as? Item ?: return
        row.findViewById<TextView>(R.id.item_label).setTextColor(ColorUtils.blendARGB(ink, onFocus, amount))
        row.findViewById<TextView>(R.id.item_value).setTextColor(ColorUtils.blendARGB(inkDim, onFocusSecondary, amount))
        // Stepping arrows show only under the highlight; the arrow into a list always shows. On a
        // touchscreen there's no highlight, and the arrows are what you tap, so they always show.
        val stepArrow = ColorStateList.valueOf(ColorUtils.blendARGB(if (touch) inkDim else 0, onFocusSecondary, amount))
        row.findViewById<ImageView>(R.id.item_less).imageTintList = stepArrow
        row.findViewById<ImageView>(R.id.item_more).imageTintList =
            if (item.adjust != null) stepArrow else ColorStateList.valueOf(ColorUtils.blendARGB(inkDim, onFocusSecondary, amount))
        row.findViewById<ImageView>(R.id.item_check).imageTintList = ColorStateList.valueOf(ColorUtils.blendARGB(ink, onFocus, amount))
        row.findViewById<SwitchMark>(R.id.item_switch).focusAmount = amount
    }

    private fun bindRow(row: View, item: Item) {
        row.tag = item
        row.findViewById<TextView>(R.id.item_label).text = item.label
        val value = row.findViewById<TextView>(R.id.item_value)
        value.text = item.value
        value.visibility = if (item.value.isNullOrEmpty()) View.GONE else View.VISIBLE
        val adjust = item.adjust
        val less = row.findViewById<ImageView>(R.id.item_less)
        val more = row.findViewById<ImageView>(R.id.item_more)
        less.visibility = if (adjust != null) View.VISIBLE else View.GONE
        more.visibility = if (adjust != null || item.opens != null) View.VISIBLE else View.GONE
        // At either end of a range that arrow fades: there is nowhere further to go.
        less.alpha = if (adjust != null && adjust.index == 0) END_ARROW_ALPHA else 1f
        more.alpha = if (adjust != null && adjust.index == adjust.count - 1) END_ARROW_ALPHA else 1f
        val switch = row.findViewById<SwitchMark>(R.id.item_switch)
        switch.visibility = if (item.switch) View.VISIBLE else View.GONE
        switch.on = item.checked
        // Picks keep the check's space when unchecked, so their formats line up.
        row.findViewById<ImageView>(R.id.item_check).visibility = when {
            item.checked && !item.switch -> View.VISIBLE
            item.switch || adjust != null || item.opens != null -> View.GONE
            else -> View.INVISIBLE
        }
        paintRow(row, row.getTag(R.id.item_switch) as? Float ?: 0f)
    }

    private fun itemsFor(which: Panel): List<Item> = when (which) {
        Panel.AUDIO -> audioItems()
        Panel.SUBTITLES -> subtitleItems()
        Panel.PICTURE -> pictureItems()
        Panel.MORE -> moreItems()
    }

    private fun audioItems(): List<Item> {
        val exo = player ?: return emptyList()
        val items = mutableListOf<Item>()
        var number = 0
        for (group in exo.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                number++
                if (!group.isTrackSupported(i, /* allowExceedsCapabilities = */ true)) continue
                val format = group.getTrackFormat(i)
                items += Item(
                    label = uniqueName(FormatNames.language(format) ?: activity.getString(R.string.track_unknown, number), items),
                    value = FormatNames.audioDetail(format),
                    checked = group.isTrackSelected(i),
                    section = activity.getString(R.string.menu_track).takeIf { items.isEmpty() },
                ) { selectTrack(group, i) }
            }
        }
        val delays = PlayerPrefs.AUDIO_DELAYS_MS
        items += Item(
            activity.getString(R.string.audio_sync),
            AudioSyncNames.short(activity, audioDelayMs),
            checked = false,
            adjust = Adjust(indexIn(delays, audioDelayMs), delays.size) { i ->
                audioDelayMs = delays[i]
                onAudioDelayChanged?.invoke(delays[i])
            },
            hint = AudioSyncNames.hint(activity, audioDelayMs) ?: activity.getString(R.string.audio_sync_none_hint),
            section = activity.getString(R.string.menu_sound),
        )
        items += Item(
            activity.getString(R.string.night_mode),
            value = null,
            checked = prefs.nightMode,
            keepOpen = true,
            switch = true,
            hint = activity.getString(R.string.night_mode_detail),
        ) {
            prefs.nightMode = !prefs.nightMode
            enhancement.nightMode = prefs.nightMode
            if (prefs.nightMode) needDecodedAudio()
        }
        items += Item(
            activity.getString(R.string.dialogue_boost),
            value = null,
            checked = prefs.dialogueBoost,
            keepOpen = true,
            switch = true,
            hint = activity.getString(R.string.dialogue_boost_detail),
        ) {
            prefs.dialogueBoost = !prefs.dialogueBoost
            enhancement.dialogueBoost = prefs.dialogueBoost
            if (prefs.dialogueBoost) needDecodedAudio()
        }
        return items
    }

    /** Sound shaping only works on decoded audio; passthrough has to give way first. */
    private fun needDecodedAudio() {
        if (stats.isPassthrough) onNeedsDecodedAudio?.invoke()
    }

    private fun subtitleItems(): List<Item> {
        val exo = player ?: return emptyList()
        val textDisabled = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        var anySelected = false
        val tracks = mutableListOf<Item>()
        val forcedTracks = mutableListOf<Item>()
        var number = 0
        for (group in exo.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                number++
                if (!group.isTrackSupported(i, true)) continue
                val format = group.getTrackFormat(i)
                val selected = !textDisabled && group.isTrackSelected(i)
                anySelected = anySelected || selected
                // Forced tracks go below the full ones: picked by mistake they look like broken subtitles.
                val forced = FormatNames.isForced(format)
                val name = FormatNames.language(format) ?: activity.getString(R.string.subs_unknown, number)
                val item = Item(
                    label = uniqueName(name, tracks + forcedTracks),
                    value = FormatNames.textCodec(format).takeIf { it != "Unknown" },
                    checked = selected,
                    hint = if (forced) activity.getString(R.string.subs_forced_hint) else null,
                ) { selectTrack(group, i) }
                if (forced) forcedTracks += item else tracks += item
            }
        }
        tracks += forcedTracks
        val delays = PlayerPrefs.SUBTITLE_DELAYS_MS
        val style = PlayerPrefs.SUBTITLE_STYLES[prefs.subtitleStyle]
        val position = PlayerPrefs.SUBTITLE_POSITIONS[prefs.subtitlePosition]
        return buildList {
            add(Item(
                activity.getString(R.string.subs_off),
                value = null,
                checked = !anySelected,
                hint = activity.getString(R.string.subs_off_detail),
                section = activity.getString(R.string.menu_track),
            ) {
                player?.let {
                    it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                }
                onTrackPicked?.invoke(C.TRACK_TYPE_TEXT, null)
            })
            addAll(tracks)
            add(findOnlineItem())
            add(Item(
                activity.getString(R.string.menu_timing),
                subtitleTimingLabel(subtitleDelayMs),
                checked = false,
                adjust = Adjust(indexIn(delays, subtitleDelayMs), delays.size) { setSubtitleDelay(delays[it]) },
                hint = subtitleTimingHint(subtitleDelayMs) ?: activity.getString(R.string.subs_timing_none_hint),
                section = activity.getString(R.string.menu_look),
            ))
            add(Item(
                activity.getString(R.string.menu_style),
                style.name,
                checked = false,
                adjust = Adjust(prefs.subtitleStyle, PlayerPrefs.SUBTITLE_STYLES.size) {
                    prefs.subtitleStyle = it
                    applySubtitleStyle()
                },
                hint = style.detail,
            ))
            add(Item(
                activity.getString(R.string.menu_size),
                PlayerPrefs.SUBTITLE_SIZES[prefs.subtitleSize].name,
                checked = false,
                adjust = Adjust(prefs.subtitleSize, PlayerPrefs.SUBTITLE_SIZES.size) {
                    prefs.subtitleSize = it
                    applySubtitleStyle()
                },
                hint = activity.getString(R.string.menu_size_hint),
            ))
            add(Item(
                activity.getString(R.string.menu_position),
                position.name,
                checked = false,
                adjust = Adjust(prefs.subtitlePosition, PlayerPrefs.SUBTITLE_POSITIONS.size) {
                    prefs.subtitlePosition = it
                    applySubtitleStyle()
                },
                hint = position.detail,
            ))
        }
    }

    /** "Find online": a list of OpenSubtitles results once the search is back. */
    private fun findOnlineItem(): Item {
        val (value, hint) = when (onlineSearch) {
            OnlineSearch.UNMATCHED -> R.string.menu_find_unmatched to activity.getString(R.string.subs_find_unmatched)
            OnlineSearch.SEARCHING -> R.string.menu_find_searching to activity.getString(R.string.subs_find_searching)
            OnlineSearch.DONE -> if (onlineSubtitles.isEmpty()) {
                R.string.menu_find_none to activity.getString(R.string.subs_find_none)
            } else {
                R.string.menu_find_count to activity.getString(R.string.subs_find_count, onlineSubtitles.size)
            }
        }
        val results = onlineResults()
        return Item(
            activity.getString(R.string.menu_find),
            activity.getString(value, onlineSubtitles.size),
            checked = false,
            // With nothing to list, the row stays put instead of opening an empty page.
            keepOpen = results.isEmpty(),
            opens = if (results.isEmpty()) null else Page(activity.getString(R.string.subs_find_title)) { results },
            hint = hint,
        )
    }

    /** The viewer's subtitle language first, then English, each numbered in the database's order. */
    private fun onlineResults(): List<Item> {
        val preferred = listOf(prefs.subtitleLanguage.ifEmpty { Locale.getDefault().language }, "en")
        val counts = HashMap<String?, Int>()
        return SubtitleLanguages.rank(onlineSubtitles, preferred, MAX_ONLINE_RESULTS).map { sub ->
            val n = (counts[sub.language] ?: 0) + 1
            counts[sub.language] = n
            val name = languageName(sub.language)
            val source = activity.getString(R.string.subs_find_source, n)
            Item(name, source, checked = false, hint = source) {
                showToast(activity.getString(R.string.subs_adding), ADD_TOAST_MS)
                // The phone's transcript follows the file the TV is now showing.
                PhoneCompanion.loadTranscript(listOf(sub.url))
                onAddSubtitle?.invoke(sub.url, sub.language, "$name · OpenSubtitles $n")
            }
        }
    }

    private fun languageName(code: String?): String {
        if (code.isNullOrEmpty()) return activity.getString(R.string.language_unknown)
        PlayerPrefs.LANGUAGES.firstOrNull { it.code == code }?.let { return it.name }
        return Locale(code).getDisplayLanguage(Locale.ENGLISH).replaceFirstChar { it.uppercase() }.ifEmpty { code }
    }

    // ---- Subtitle timing: per video, kept for this file only (PlayerActivity remembers it) ----------

    private val subtitleDelayMs: Int get() = (subtitleDelay.offsetUs / 1_000).toInt()

    private fun setSubtitleDelay(ms: Int) {
        // Applies from the next line on, with no seek or stall.
        subtitleDelay.offsetUs = ms * 1_000L
        onSubtitleDelayChanged?.invoke(ms)
    }

    private fun subtitleTimingLabel(ms: Int): String {
        if (ms == 0) return activity.getString(R.string.menu_in_sync)
        val seconds = String.format(Locale.US, "%.2f", abs(ms) / 1000f).trimEnd('0').trimEnd('.')
        return activity.getString(if (ms > 0) R.string.subs_timing_later else R.string.subs_timing_earlier, seconds)
    }

    private fun subtitleTimingHint(ms: Int): String? = when {
        ms > 0 -> activity.getString(R.string.subs_timing_later_hint)
        ms < 0 -> activity.getString(R.string.subs_timing_earlier_hint)
        else -> null
    }

    /** Where [value] sits in a stepped setting's [values], or the nearest step to it. */
    private fun indexIn(values: List<Int>, value: Int): Int =
        values.indexOf(value).takeIf { it >= 0 } ?: values.indices.minBy { abs(values[it] - value) }

    private fun pictureItems(): List<Item> {
        fun mode(label: Int, detail: Int, mode: Int, first: Boolean = false) = Item(
            activity.getString(label),
            value = null,
            checked = prefs.resizeMode == mode,
            hint = activity.getString(detail),
            section = activity.getString(R.string.menu_shape).takeIf { first },
        ) {
            prefs.resizeMode = mode
            playerView.resizeMode = mode
        }
        return listOfNotNull(
            mode(R.string.picture_fit, R.string.picture_fit_detail, AspectRatioFrameLayout.RESIZE_MODE_FIT, first = true),
            mode(R.string.picture_fill, R.string.picture_fill_detail, AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
            mode(R.string.picture_stretch, R.string.picture_stretch_detail, AspectRatioFrameLayout.RESIZE_MODE_FILL),
            Item(
                activity.getString(R.string.picture_match),
                value = null,
                checked = prefs.matchFrameRate,
                keepOpen = true,
                switch = true,
                hint = activity.getString(if (prefs.matchFrameRate) R.string.picture_match_on else R.string.picture_match_off),
                section = activity.getString(R.string.menu_display),
            ) { prefs.matchFrameRate = !prefs.matchFrameRate },
            Item(
                activity.getString(R.string.picture_hdr_to_sdr),
                value = null,
                checked = prefs.hdrToSdr,
                keepOpen = true,
                switch = true,
                hint = activity.getString(if (prefs.hdrToSdr) R.string.picture_hdr_to_sdr_on else R.string.picture_hdr_to_sdr_off),
            ) {
                prefs.hdrToSdr = !prefs.hdrToSdr
                onToneMapChanged?.invoke()
            }.takeIf { hdrOnSdrScreen },
        )
    }

    private fun moreItems(): List<Item> = listOfNotNull(
        chaptersItem(),
        Item(
            activity.getString(R.string.companion_title),
            // The code shows on the pairing card only (it works only while that's up).
            PhoneCompanion.address()
                ?: activity.getString(R.string.companion_offline_value),
            checked = false,
            hint = activity.getString(R.string.pair_hint),
        ) { PairingCard.show(activity, fonts) },
        Item(
            activity.getString(R.string.more_stats),
            value = null,
            checked = stats.isVisible,
            keepOpen = true,
            switch = true,
            hint = activity.getString(R.string.menu_stats_hint),
        ) { stats.toggle() },
        Item(
            activity.getString(R.string.menu_speed),
            speedLabel(),
            checked = false,
            adjust = Adjust(SPEED_CHOICES.indexOf(SPEEDS[speedIndex]), SPEED_CHOICES.size) { setSpeed(SPEED_CHOICES[it]) },
            hint = activity.getString(R.string.menu_speed_hint),
        ),
    )

    // ---- Chapters ------------------------------------------------------------------------------

    /** Which chapter [ms] falls in, or -1 before the first or when there are none. */
    private fun chapterAt(ms: Long): Int = chapters.indexOfLast { it.startMs <= ms }

    private fun chapterName(index: Int): String =
        chapters[index].title ?: activity.getString(R.string.chapter_number, index + 1)

    /** The time, with the chapter it's in beside it, quieter. */
    private fun elapsedText(ms: Long): CharSequence {
        val time = formatTime(ms)
        val index = chapterAt(ms)
        if (index < 0) return time
        val text = SpannableString("$time  ·  ${chapterName(index)}")
        text.setSpan(ForegroundColorSpan(inkDim), time.length, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /** "Chapters  3 of 12" ("12 chapters" before the first), opening the list; none when the stream has no chapters. */
    private fun chaptersItem(): Item? {
        if (chapters.isEmpty()) return null
        val current = chapterAt(player?.currentPosition ?: 0L)
        return Item(
            activity.getString(R.string.menu_chapters),
            if (current < 0) activity.getString(R.string.chapters_count, chapters.size)
            else activity.getString(R.string.chapters_value, current + 1, chapters.size),
            checked = false,
            opens = Page(activity.getString(R.string.menu_chapters)) {
                val now = chapterAt(player?.currentPosition ?: 0L)
                chapters.indices.map { i ->
                    Item(chapterName(i), formatTime(chapters[i].startMs), checked = i == now, closesMenu = true) { goToChapter(i) }
                }
            },
            hint = activity.getString(R.string.chapters_hint),
        )
    }

    /**
     * Next or previous chapter. Back goes to the start of this chapter first, unless it only just
     * began, as a CD player's previous button does.
     */
    private fun stepChapter(direction: Int) {
        val exo = player ?: return
        val current = chapterAt(exo.currentPosition)
        val target = if (direction > 0) {
            current + 1
        } else if (current >= 0 && exo.currentPosition - chapters[current].startMs > CHAPTER_RESTART_MS) {
            current
        } else {
            current - 1
        }
        if (target !in chapters.indices) return
        goToChapter(target)
        showToast(chapterName(target))
        if (controlsVisible) updateProgress() else showMiniBar()
    }

    private fun goToChapter(index: Int) {
        player?.seekTo(chapters[index].startMs)
        updateProgress()
    }

    /** Two tracks that clean up to the same name get numbered, so each row is still tellable apart. */
    private fun uniqueName(name: String, existing: List<Item>): String {
        if (existing.none { it.label == name }) return name
        var n = 2
        while (existing.any { it.label == "$name $n" }) n++
        return "$name $n"
    }

    private fun selectTrack(group: Tracks.Group, index: Int) {
        val exo = player ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(group.type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
        onTrackPicked?.invoke(group.type, group.getTrackFormat(index))
    }

    private fun titleFor(which: Panel) = when (which) {
        Panel.AUDIO -> R.string.panel_audio
        Panel.SUBTITLES -> R.string.panel_subtitles
        Panel.PICTURE -> R.string.panel_picture
        Panel.MORE -> R.string.panel_more
    }

    // ---- Badges and subtitles ------------------------------------------------------------------

    private fun updateBadges(tracks: Tracks) {
        val video = selectedFormat(tracks, C.TRACK_TYPE_VIDEO)
        val audio = selectedFormat(tracks, C.TRACK_TYPE_AUDIO)
        val labels = buildList {
            if (video != null) {
                when {
                    video.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION -> add("Dolby Vision")
                    video.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> add("HDR10")
                    video.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> add("HLG")
                }
            }
            when (audio?.sampleMimeType) {
                MimeTypes.AUDIO_E_AC3_JOC -> add("Atmos")
                MimeTypes.AUDIO_TRUEHD -> add("TrueHD")
                MimeTypes.AUDIO_DTS_X -> add("DTS:X")
                MimeTypes.AUDIO_DTS_HD -> add("DTS-HD")
            }
            if (video != null && (video.height >= 2000 || video.width >= 3800)) add("4K")
        }
        badges.removeAllViews()
        labels.forEach { text ->
            badges.addView(TextView(activity).apply {
                this.text = text.uppercase()
                textSize = 11f
                typeface = fonts.bold
                letterSpacing = 0.08f
                setTextColor(ContextCompat.getColor(activity, R.color.ink))
                setBackgroundResource(R.drawable.badge_bg)
                val h = (7 * density).toInt()
                val v = (3 * density).toInt()
                setPadding(h, v, h, v)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (6 * density).toInt()
            })
        }
    }

    private fun selectedFormat(tracks: Tracks, type: Int): Format? {
        for (group in tracks.groups) {
            if (group.type != type || !group.isSelected) continue
            for (i in 0 until group.length) if (group.isTrackSelected(i)) return group.getTrackFormat(i)
        }
        return null
    }

    private fun applySubtitleStyle() {
        val view = playerView.subtitleView ?: return
        val style = PlayerPrefs.SUBTITLE_STYLES[prefs.subtitleStyle]
        view.setStyle(
            CaptionStyleCompat(
                style.text,
                style.background,
                0x00000000,
                style.edgeType,
                0xFF000000.toInt(),
                fonts.semibold,
            ),
        )
        view.setFractionalTextSize(PlayerPrefs.SUBTITLE_SIZES[prefs.subtitleSize].fraction)
        view.setBottomPaddingFraction(subtitleLift())
    }

    /** Subtitles sit at the viewer's chosen height, and clear of the controls while they show. */
    private fun subtitleLift(): Float {
        val rest = PlayerPrefs.SUBTITLE_POSITIONS[prefs.subtitlePosition].lift
        return if (controlsVisible) maxOf(rest, SUBTITLE_LIFT_CONTROLS) else rest
    }

    // ---- Player events -------------------------------------------------------------------------

    private val listener = object : Player.Listener {
        // The loading card stays until the picture is moving, so a display mode switch happens behind it.
        override fun onRenderedFirstFrame() {
            firstFrameRendered = true
            if (player?.isPlaying == true) hideLoading()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Audio-only streams never render a frame. A video track switched off for a moment (to
            // restart it with HDR to SDR) is still listed, so its picture is waited for.
            val audioOnly = player?.let { it.videoFormat == null && !it.currentTracks.containsType(C.TRACK_TYPE_VIDEO) } ?: true
            if (isPlaying && (firstFrameRendered || audioOnly)) hideLoading()
            if (controlsVisible) scheduleHide()
            if (isPlaying) hidePauseScreen() else schedulePauseScreen()
            if (isPlaying) watchCredits()
            updatePlayButton()
        }

        override fun onPlaybackStateChanged(state: Int) {
            updatePlayButton()
            if (state == Player.STATE_BUFFERING) noteStall()
        }

        // Whatever subtitles are on screen also feed the phone's transcript when no file could be read.
        override fun onCues(cueGroup: CueGroup) {
            val text = cueGroup.cues.mapNotNull { it.text?.toString() }.joinToString(" ")
            val position = player?.currentPosition ?: return
            if (text.isNotBlank()) PhoneCompanion.liveCue(position, text)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            updatePlayButton()
            skipPrompt.refresh()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) lastSeekAtMs = SystemClock.uptimeMillis()
            skipPrompt.refresh()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            if (!loading && SPEEDS[speedIndex] != 1f && playbackParameters.speed == 1f) {
                onSpeedNeedsDecodedAudio?.invoke(SPEEDS[speedIndex])
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateBadges(tracks)
            if (page == null && (panel == Panel.AUDIO || panel == Panel.SUBTITLES)) buildPanel(focusIndex = focusedIndex())
        }

    }

    private companion object {
        const val TAG = "Cinema"
        const val TRANSCRIPT_TRIES = 3
        val SPEEDS = floatArrayOf(1f, 1.25f, 1.5f, 2f, 0.75f)
        /** The same speeds, slowest first, as the speed list shows them. */
        val SPEED_CHOICES = SPEEDS.sorted()
        const val BACK_MS = 10_000L
        const val FORWARD_MS = 30_000L
        const val EXIT_CONFIRM_MS = 2_500L
        const val AUTO_HIDE_MS = 4_000L
        const val PROGRESS_MS = 500L
        const val TOAST_MS = 800L
        const val STALL_TOAST_MS = 3_500L
        const val STALLS_BEFORE_HINT = 2
        const val SEEK_SETTLE_MS = 1_500L
        const val TMDB_PHOTOS = "https://image.tmdb.org/t/p/w185"
        const val HIDE_MS = 220L
        const val SKIP_IN_MS = 180L
        const val SKIP_OUT_MS = 200L
        const val SKIP_ROLL_OUT_MS = 80L
        const val SKIP_ROLL_IN_MS = 160L
        const val SKIP_ROLL_DP = 6f
        const val SKIP_AMOUNT_MAX_SP = 22f
        const val SKIP_AMOUNT_MIN_SP = 12f
        const val GLYPH_HOLD_MS = 280L
        const val LABEL_MS = 160L
        const val MINI_BAR_MS = 1_600L
        const val ART_FADE_MS = 600L
        const val ART_QUICK_FADE_MS = 200L
        const val ART_WAIT_MS = 1_500L
        const val REVEAL_CHECK_MS = 100L
        const val ART_LOGO_BEAT_MS = 900L
        const val ART_QUICK_WINDOW_MS = 400L
        const val CUT_MS = 160L
        /** The title card's words fade as the cue mark flashes. */
        const val TITLE_WORDS_DELAY_MS = 200L
        const val TITLE_WORDS_FADE_MS = 250L
        const val TITLE_CARD_BLUR_DP = 14f
        // Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS, which needs API 29 by name.
        const val HDR_TYPE_HDR10_PLUS = 4
        const val PAUSE_FADE_MS = 500L
        const val PAUSE_OUT_MS = 200L
        const val PAUSE_ART_DELAY_MS = 250L
        const val PAUSE_ART_MS = 900L
        const val PAUSE_ART_SCALE = 1.03f
        const val PAUSE_WORDS_DELAY_MS = 650L
        const val PAUSE_WORDS_STAGGER_MS = 70L
        const val PAUSE_WORDS_MS = 360L
        const val PAUSE_WORDS_RISE_DP = 8f
        const val POPUP_IN_MS = 240L
        const val POPUP_OUT_MS = 160L
        const val POPUP_SCALE_IN = 0.97f
        const val POPUP_SCALE_OUT = 0.99f
        /** The card stays this far from the screen's sides, above the buttons by the gap. */
        const val POPUP_EDGE_DP = 48f
        const val POPUP_GAP_DP = 12f
        /** Room kept clear above the card, and for its heading and hint when it has them. */
        const val POPUP_TOP_DP = 40f
        const val POPUP_HEADING_DP = 54f
        const val POPUP_HINT_DP = 44f
        const val POPUP_MIN_LIST_DP = 120f
        const val ROW_DP = 34f
        /** Touch: rows tall enough for a finger, arrow buttons likewise, and less room kept above the card. */
        const val TOUCH_ROW_DP = 44f
        const val TOUCH_ARROW_DP = 36f
        const val TOUCH_POPUP_TOP_DP = 12f
        /** Touch: each double tap, or further tap, on a side skips this far, either way. */
        const val TOUCH_SKIP_MS = 10_000L
        const val ROW_LABEL_SP = 15f
        const val ROW_VALUE_SP = 13f
        const val DIVIDER_GAP_DP = 5f
        const val PAUSE_SCREEN_DELAY_MS = 8_000L
        const val DRIFT_MS = 40_000L
        const val DRIFT_SCALE = 1.06f
        const val SUBTITLE_LIFT_CONTROLS = 0.26f
        const val MAX_ONLINE_RESULTS = 40
        const val ADD_TOAST_MS = 1_500L
        /** A stepped setting with this many choices or fewer also steps round on OK. */
        const val CYCLE_MAX = 6
        const val END_ARROW_ALPHA = 0.3f
        const val CHAPTER_RESTART_MS = 3_000L
        /** A feature without a credits time is taken to be in its credits for its last few minutes. */
        const val FILM_CREDITS_MS = 4 * 60_000L
        const val FEATURE_MS = 60 * 60_000L
        const val CREDITS_END_MARGIN_MS = 5_000L
        const val CREDITS_CHECK_MS = 2_000L
        const val SOUNDTRACK_NOTE_MS = 8_000L
        const val SOUNDTRACK_KICKER_SIZE = 0.78f
        val YEAR_FIRST = Regex("""^(19|20)\d{2}""")

        fun formatTime(ms: Long): String {
            val total = (ms.coerceAtLeast(0) / 1000)
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }
    }
}
