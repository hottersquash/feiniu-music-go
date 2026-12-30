package dev.feiniumusicgo.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.media3.common.Player
import dev.feiniumusicgo.R
import dev.feiniumusicgo.data.Song
import kotlin.math.abs

/** A persistent, compact transport with the website's three-part layout on wide screens. */
internal class MiniPlayerView(
    context: Context,
    private val colors: UiColors,
    expanded: Boolean,
    liquidGlass: Boolean,
    private val action: (Action) -> Unit,
) : LinearLayout(context) {
    enum class Action { OPEN, PREVIOUS, PLAY, NEXT, MORE, REPEAT, SHUFFLE, FAVORITE, QUEUE }

    private val car = context.carLayout != null
    private val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = UiKit.rounded(context, colors.surfaceContainerHigh, 6f)
        UiKit.roundClip(this, 6f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val title = UiKit.text(context, "还没有播放歌曲", if (car) 17f else 13f, colors.onSurface, 500, 1, TextUtils.TruncateAt.END)
    private val artist = UiKit.text(context, "从曲库选择一首歌曲", 11f, colors.onSurfaceVariant, 400, 1, TextUtils.TruncateAt.END)
    private val previous = button(R.drawable.ic_skip_previous, "上一首", Action.PREVIOUS, 40).apply { id = R.id.mini_player_previous }
    private val play = button(R.drawable.ic_player_play, "播放", Action.PLAY, if (expanded) 48 else 44).apply {
        id = R.id.mini_player_play
        if (!car) setPadding(dp(10), dp(10), dp(10), dp(10))
    }
    private val next = button(R.drawable.ic_skip_next, "下一首", Action.NEXT, 40).apply { id = R.id.mini_player_next }
    private val more = button(R.drawable.ic_more_horizontal, "歌曲操作", Action.MORE, 32)
    private val repeat = button(R.drawable.ic_repeat, "列表循环", Action.REPEAT, 40).apply {
        setOnLongClickListener { action(Action.SHUFFLE); true }
    }
    private val single = UiKit.text(context, "1", 8f, colors.primary, 700).apply {
        gravity = Gravity.CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }
    private val favorite = button(R.drawable.ic_favorite_border, "收藏", Action.FAVORITE, 40)
    private val queue = button(R.drawable.ic_queue_music, "播放队列", Action.QUEUE, 40).apply { id = R.id.mini_player_queue }
    private val progress = PlaybackSeekBar(context, mini = true).apply {
        id = R.id.mini_player_progress
        setColors(colors.primary, UiKit.withAlpha(colors.onSurface, if (car) 0.32f else 0.12f))
    }
    private var songId: String? = null
    private var coverId: String? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val swipeThreshold = maxOf(touchSlop * 2, dp(32))
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var swiping = false

    var onSeek: ((Float, Boolean) -> Unit)?
        get() = progress.onSeek
        set(value) { progress.onSeek = value }

    init {
        id = R.id.mini_player
        isFocusable = true
        contentDescription = "打开正在播放"
        setOnClickListener { action(Action.OPEN) }
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        val vertical = dp(if (car) 2 else 8)
        setPadding(dp(12), vertical, dp(12), vertical)
        background = UiThemeLoader.glassSurface(context, colors, if (expanded) 44f else 28f, liquidGlass)
        elevation = if (liquidGlass) dp(6).toFloat() else 0f

        val metadata = column().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(artist, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(3) })
            isFocusable = true
            setOnClickListener { this@MiniPlayerView.performClick() }
            setOnLongClickListener {
                if (songId != null) action(Action.MORE)
                true
            }
        }
        val information = row().apply {
            val side = dp(if (car) 44 else 38)
            addView(cover, LayoutParams(side, side))
            addView(metadata, LayoutParams(0, if (car) WRAP_CONTENT else MATCH_PARENT, 1f).apply { leftMargin = dp(8) })
            if (expanded) addView(more)
        }
        val transport = row().apply {
            addView(previous)
            addView(play)
            addView(next)
        }
        val bar = row()
        if (expanded) {
            bar.addView(transport)
            val center = column().apply {
                addView(information, LayoutParams(MATCH_PARENT, if (car) WRAP_CONTENT else dp(38)))
                addView(progress, LayoutParams(MATCH_PARENT, dp(if (car) 24 else 16)))
            }
            if (car) {
                bar.addView(center, LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(20), 0, dp(20), 0) })
            } else {
                bar.addView(View(context), LayoutParams(0, 1, 1f))
                bar.addView(center, LayoutParams(dp(320), dp(54)))
                bar.addView(View(context), LayoutParams(0, 1, 1f))
            }
            val repeatHost = FrameLayout(context).apply {
                addView(repeat)
                addView(single, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
            }
            bar.addView(repeatHost, LayoutParams(repeat.layoutParams.width, repeat.layoutParams.height))
            bar.addView(favorite)
            bar.addView(queue)
            addView(bar, LayoutParams(MATCH_PARENT, if (car) WRAP_CONTENT else MATCH_PARENT))
        } else {
            bar.addView(information, LayoutParams(0, dp(44), 1f))
            bar.addView(transport, LayoutParams(WRAP_CONTENT, dp(44)).apply { leftMargin = dp(4) })
            bar.addView(queue)
            addView(bar, LayoutParams(MATCH_PARENT, 0, 1f))
            addView(progress, LayoutParams(MATCH_PARENT, dp(16)))
        }
        setPlayback(false, Player.REPEAT_MODE_OFF, false)
    }

    // Observe the whole bar, including a seek bar that disallows parent interception.
    // Once a vertical drag wins, cancel the original control before it can click or seek.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                tracking = songId != null
                swiping = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> tracking = false
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (tracking && !swiping) {
                val dx = abs(event.x - downX)
                val dy = downY - event.y
                if (maxOf(dx, abs(dy)) > touchSlop) {
                    if (dy > dx) {
                        swiping = true
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    } else tracking = false
                }
            }
        }
        if (!swiping) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && tracking &&
            downY - event.y >= swipeThreshold && downY - event.y > abs(event.x - downX)
        ) performClick()
        return true
    }

    fun showSong(song: Song?, loader: CoverLoader, starred: Boolean?) {
        val hasSong = song != null
        if (songId != song?.id) {
            tracking = false
            songId = song?.id
            progress.reset()
        }
        val nextCover = song?.cover.orEmpty()
        if (coverId != nextCover) {
            coverId = nextCover
            loader.load(cover, nextCover, colors.onSurfaceVariant)
        }
        title.text = song?.title ?: "还没有播放歌曲"
        artist.text = song?.artist?.ifBlank { "未知歌手" } ?: "从曲库选择一首歌曲"
        favorite.setImageResource(if (starred == true) R.drawable.ic_nav_favorites else R.drawable.ic_favorite_border)
        favorite.imageTintList = ColorStateList.valueOf(if (starred == true) colors.primary else colors.onSurfaceVariant)
        favorite.contentDescription = if (starred == true) "取消收藏" else "收藏"
        listOf(previous, play, next, more, repeat, favorite, progress).forEach {
            it.isEnabled = hasSong
            it.alpha = if (hasSong) 1f else 0.35f
        }
    }

    fun setPlayback(playing: Boolean, repeatMode: Int, shuffle: Boolean) {
        play.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
        play.contentDescription = if (playing) "暂停" else "播放"
        repeat.setImageResource(if (shuffle) R.drawable.ic_shuffle else R.drawable.ic_repeat)
        repeat.imageTintList = ColorStateList.valueOf(if (shuffle || repeatMode != Player.REPEAT_MODE_OFF) colors.primary else colors.onSurfaceVariant)
        single.visibility = if (!shuffle && repeatMode == Player.REPEAT_MODE_ONE) View.VISIBLE else View.GONE
        repeat.contentDescription = if (shuffle) "随机播放，长按更改随机策略" else when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "单曲循环"
            Player.REPEAT_MODE_ALL -> "列表循环"
            else -> "循环关闭"
        }
    }

    fun showProgress(position: Long, duration: Long, buffered: Long) {
        progress.setProgress(position, duration, buffered)
        progress.contentDescription = "播放进度，${formatTime(position)} / ${formatTime(duration)}"
    }

    private fun button(icon: Int, label: String, event: Action, size: Int): ImageView {
        val target = if (!car) size else when (event) {
            Action.PLAY -> 64
            Action.PREVIOUS, Action.NEXT -> 58
            Action.MORE -> 48
            else -> 54
        }
        val tint = if (car && target > 54) colors.onSurface else colors.onSurfaceVariant
        return UiKit.iconButton(context, icon, label, tint, target, UiKit.rippleColor(colors)) { action(event) }.apply {
            if (car && target > 54) setPadding(dp(8), dp(8), dp(8), dp(8))
        }
    }

    private fun dp(value: Int) = UiKit.dp(context, value)
    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    private fun row() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
}
