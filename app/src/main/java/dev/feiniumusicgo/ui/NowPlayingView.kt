package dev.feiniumusicgo.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.media3.common.Player
import dev.feiniumusicgo.R
import dev.feiniumusicgo.data.Song

internal class NowPlayingView(
    context: Context,
    vinyl: Boolean,
    private val advancedAnimations: Boolean,
    private val action: (Action) -> Unit,
) : FrameLayout(context) {
    enum class Action { BACK, QUEUE, ALBUM, MORE, REPEAT, SHUFFLE, PREVIOUS, PLAY, NEXT, RETRY }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startY = 0f
    private var startX = 0f
    private var canDrag = false
    private var dragging = false
    private var closing = false
    private val hitRect = android.graphics.Rect()

    private fun hit(view: View, event: MotionEvent) = view.getGlobalVisibleRect(hitRect) &&
        hitRect.contains(event.rawX.toInt(), event.rawY.toInt())

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (closing) return true
        val dy = event.rawY - startY
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animate().cancel()
                translationY = 0f
                startY = event.rawY
                startX = event.rawX
                canDrag = !hit(progress, event) && !controls.canScrollVertically(-1) &&
                    (!hit(lyrics, event) || event.y <= dp(60) || !lyrics.canScrollUp())
                dragging = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> canDrag = false
            MotionEvent.ACTION_MOVE -> {
                if (canDrag && !dragging) {
                    val dx = abs(event.rawX - startX)
                    if (dy < -slop || dx > slop && dx > dy) canDrag = false
                    if (canDrag && dy > slop && dy > dx * 1.3f) {
                        dragging = true
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (dragging) translationY = (dy - slop).coerceAtLeast(0f)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                val fast = dy > dp(40) && dy > (event.eventTime - event.downTime) * resources.displayMetrics.density * 0.65f
                closing = canDrag && event.actionMasked == MotionEvent.ACTION_UP &&
                    (dy > minOf(height * 0.18f, dp(128).toFloat()) || fast)
                animate().translationY(if (closing) height.toFloat() else 0f)
                    .setDuration(if (advancedAnimations) 180L else 0L)
                    .withEndAction { if (closing && isAttachedToWindow) action(Action.BACK) }.start()
                return true
            }
        }
        if (!dragging) super.dispatchTouchEvent(event)
        return true
    }

    private val screen = resources.configuration
    private val car = context.carLayout != null
    val split = screen.screenWidthDp >= 550 && screen.screenWidthDp >= screen.screenHeightDp
    private val compact = car || screen.screenHeightDp < 480
    private val buttonSize = if (car) 56 else if (compact) 44 else 48
    private val playSize = if (car) 62 else if (compact) 50 else if (split) 58 else 68
    private val panel = column()
    private val stage = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // The outer ScrollView first asks for an unbounded height. Let the panel's
            // weight allocate the remaining space, irrespective of the lyric count.
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(dp(if (car) 48 else 96), MeasureSpec.EXACTLY)
            } else heightMeasureSpec
            super.onMeasure(widthMeasureSpec, height)
        }
    }
    val artwork = PlayerArtworkView(context, vinyl, advancedAnimations)
    val lyrics = PlayerLyricsView(
        context,
        if (car) 25f
        else if (split) (screen.screenHeightDp * 0.039f).coerceIn(17f, 32f)
        else (screen.screenWidthDp * 0.055f).coerceIn(19f, 26f),
        advancedAnimations,
    )
    private val title = UiKit.text(context, "", if (car) 23f else if (compact) 18f else if (split) 21f else 24f,
        Color.WHITE, 400, 1, TextUtils.TruncateAt.END)
    private val artist = UiKit.text(context, "", if (car) 16f else if (split) 12f else 14f, SECONDARY, 400, 1, TextUtils.TruncateAt.END)
    private val repeat = button(R.drawable.ic_player_repeat, "播放模式", Action.REPEAT, if (car) 30 else 22)
    private val single = UiKit.text(context, "1", 9f, Color.WHITE, 700).apply { gravity = Gravity.CENTER }
    private val play = button(R.drawable.ic_player_play, "播放", Action.PLAY, if (car) 46 else if (compact) 32 else 42, playSize)
    private val elapsed = UiKit.text(context, "0:00", 11f, SECONDARY, 600)
    private val total = UiKit.text(context, "0:00", 11f, SECONDARY, 600).apply { gravity = Gravity.END }
    private val format = UiKit.text(context, "", if (car) 13f else 10f, 0xE6FFFFFF.toInt(), 600).apply {
        setPadding(dp(4), dp(1), dp(4), dp(1))
        background = UiKit.rounded(context, 0x1FFFFFFF, 4f)
    }
    val progress = PlaybackSeekBar(context).apply {
        setColors(Color.WHITE, if (car) 0x55FFFFFF else 0x1BFFFFFF)
    }
    private val error = UiKit.text(context, "", 13f, Color.WHITE, 500, 3, TextUtils.TruncateAt.END).apply {
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(12), dp(10), dp(12))
        background = UiKit.clickableBackground(context, 0xEF702A32.toInt(), 14f)
        visibility = GONE
        setOnClickListener { action(Action.RETRY) }
    }
    private val lyricsToggle = UiKit.iconButton(context, R.drawable.ic_subtitles, "显示歌词", SECONDARY, 48) {
        showLyrics(lyrics.visibility != VISIBLE)
    }
    private val controls = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(panel, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    init {
        stage.addView(artwork, LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        if (!split) {
            stage.addView(lyrics)
            showLyrics(false)
        }
        stage.addView(error, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        panel.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        panel.addView(metadata(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(if (compact) 4 else if (split) 16 else 22)
        })
        panel.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(if (car) 32 else if (compact) 24 else 38)).apply {
            if (!compact) {
                topMargin = dp(8)
                bottomMargin = -dp(8)
            }
        })
        val times = row().apply {
            addView(elapsed, weighted())
            addView(format)
            addView(total, weighted())
        }
        panel.addView(times, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        panel.addView(transport(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(if (compact) 4 else if (split) 14 else 22)
        })
        addView(controls)
        if (split) addView(lyrics)
        val back = button(R.drawable.ic_chevron_down, "收起播放页", Action.BACK, if (car) 38 else 26)
        addView(back, LayoutParams(dp(buttonSize), dp(buttonSize), Gravity.START).apply {
            leftMargin = dp(4)
            topMargin = dp(if (split) 12 else 2)
        })
        if (!split) {
            addView(lyricsToggle, LayoutParams(dp(48), dp(48), Gravity.END).apply {
                rightMargin = dp(8)
                topMargin = dp(2)
            })
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val left = controls.layoutParams as LayoutParams
        if (split) {
            val minWidth = dp(buttonSize * 4 + playSize)
            val column = minOf(w * 0.362f, h * (if (car) 1.35f else 0.62f)).toInt().coerceAtLeast(minWidth)
            left.leftMargin = maxOf(dp(buttonSize + 4), (w * 0.266f).toInt() - column / 2)
            left.width = column
            panel.setPadding(0, (h * (if (car) 0.02f else 0.052f)).toInt(), 0, (h * 0.015f).toInt())
            val right = lyrics.layoutParams as LayoutParams
            right.leftMargin = maxOf((w * 0.506f).toInt(), left.leftMargin + column + dp(16))
            right.rightMargin = (w * 0.06f).toInt()
            right.topMargin = (h * 0.083f).toInt()
            right.bottomMargin = (h * 0.045f).toInt()
        } else {
            left.width = minOf((w * 0.87f).toInt(), dp(540))
            left.gravity = Gravity.CENTER_HORIZONTAL
            panel.setPadding(0, dp(54), 0, (h * 0.035f).toInt())
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun metadata() = column().apply {
        minimumHeight = dp(if (car) 48 else buttonSize)
        gravity = Gravity.CENTER_VERTICAL
        addView(title)
        addView(artist, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) })
        setOnClickListener { action(Action.ALBUM) }
        setOnLongClickListener {
            action(Action.MORE)
            true
        }
    }

    private fun transport() = row().apply {
        addView(button(R.drawable.ic_queue_music, "播放列表", Action.QUEUE, if (car) 30 else 22))
        addGap()
        addView(button(R.drawable.ic_skip_previous, "上一首", Action.PREVIOUS, if (car) 42 else 36))
        addGap()
        addView(play)
        addGap()
        addView(button(R.drawable.ic_skip_next, "下一首", Action.NEXT, if (car) 42 else 36))
        addGap()
        repeat.setOnLongClickListener {
            action(Action.SHUFFLE)
            true
        }
        val mode = FrameLayout(context).apply {
            addView(repeat)
            addView(single, LayoutParams(dp(12), dp(12), Gravity.CENTER))
        }
        addView(mode, LinearLayout.LayoutParams(dp(buttonSize), dp(buttonSize)))
    }

    private fun button(icon: Int, label: String, id: Action, iconDp: Int, size: Int = buttonSize): ImageView {
        val tint = when (id) {
            Action.PLAY, Action.PREVIOUS, Action.NEXT -> 0xE0FFFFFF.toInt()
            else -> 0xA0FFFFFF.toInt()
        }
        return UiKit.iconButton(context, icon, label, tint, size) { action(id) }.apply {
            val inset = dp(size - iconDp) / 2
            setPadding(inset, inset, inset, inset)
        }
    }

    fun showLyrics(show: Boolean) {
        if (split) return
        artwork.visibility = if (show) GONE else VISIBLE
        lyrics.visibility = if (show) VISIBLE else GONE
        lyricsToggle.contentDescription = if (show) "显示封面" else "显示歌词"
        lyricsToggle.setImageResource(if (show) R.drawable.ic_album else R.drawable.ic_subtitles)
    }

    fun showSong(song: Song, audioFormat: String, loader: CoverLoader) {
        if (artwork.cover.tag != song.cover) loader.load(artwork.cover, song.cover, 0x77FFFFFF)
        title.text = song.title
        artist.text = listOf(song.artist, song.album).filter(String::isNotBlank).joinToString(" - ")
        format.text = audioFormat
    }

    fun showPlayback(playing: Boolean, repeatMode: Int, shuffle: Boolean, failure: String) {
        artwork.playing = playing
        play.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
        play.contentDescription = if (playing) "暂停" else "播放"
        repeat.contentDescription = "播放模式，" + when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "单曲循环"
            Player.REPEAT_MODE_ALL -> "列表循环"
            else -> "循环关闭"
        } + if (shuffle) "，已开启随机播放" else ""
        repeat.imageTintList = ColorStateList.valueOf(if (repeatMode != Player.REPEAT_MODE_OFF) Color.WHITE else 0xA0FFFFFF.toInt())
        single.visibility = if (repeatMode == Player.REPEAT_MODE_ONE) VISIBLE else GONE
        error.visibility = if (failure.isBlank()) GONE else VISIBLE
        error.text = context.getString(R.string.playback_retry, failure)
    }

    fun showProgress(position: Long, duration: Long, buffered: Long) {
        progress.setProgress(position, duration, buffered)
        if (!progress.isDragging) elapsed.text = formatTime(position)
        total.text = formatTime(duration)
        lyrics.updatePosition(position)
    }

    fun previewPosition(position: Long) {
        elapsed.text = formatTime(position)
    }

    private fun dp(value: Int) = UiKit.dp(context, value)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun weighted() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    private fun LinearLayout.addGap() = addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))

    companion object {
        const val TOP = 0xFF2D293A.toInt()
        const val BOTTOM = 0xFF14121B.toInt()
        private const val SECONDARY = 0xC6FFFFFF.toInt()
        fun backdrop() = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(TOP, BOTTOM))
    }
}
