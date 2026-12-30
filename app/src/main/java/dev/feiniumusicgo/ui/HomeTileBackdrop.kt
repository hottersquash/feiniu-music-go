package dev.feiniumusicgo.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import dev.feiniumusicgo.data.CoverRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/** Cover mosaic and soft colour fields for the four home shortcuts. */
internal class HomeTileBackdrop(
    context: Context, private val index: Int, private val animations: Boolean,
) : View(context) {
    var paused = false
        set(value) {
            field = value
            if (!value) invalidate()
        }
    private val scroll = android.view.ViewTreeObserver.OnScrollChangedListener {
        if (animations && !paused && getLocalVisibleRect(visible)) invalidate()
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val destination = RectF()
    private val visible = Rect()
    private val covers = mutableListOf<Bitmap>()
    private var loading: Job? = null
    private val palette = when (index) {
        1 -> intArrayOf(0xFFFF384F.toInt(), 0xFFFF970C.toInt(), 0xFFFFDA46.toInt())
        2 -> intArrayOf(0xFF174634.toInt(), 0xFF25C376.toInt(), 0xFF37D597.toInt())
        else -> intArrayOf(0xFF434344.toInt(), 0xFF99999B.toInt(), 0xFFCBCAC8.toInt())
    }
    private val fields = palette.drop(1).map { RadialGradient(0f, 0f, 1f,
        intArrayOf(it, it, it and 0x00ffffff), floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP) }

    fun bind(ids: List<String>, repository: CoverRepository, scope: CoroutineScope) {
        loading?.cancel()
        loading = scope.launch {
            for (id in ids.filter(String::isNotBlank).distinct().take(if (animations) 10 else 1)) {
                val cover = try { repository.load(id, if (animations) 192 else 384) } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) { null }
                if (cover != null) {
                    covers.add(cover)
                    invalidate()
                }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(scroll)
    }

    override fun onDetachedFromWindow() {
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(scroll)
        loading?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val moving = animations && ValueAnimator.areAnimatorsEnabled()
        val seconds = if (moving) (SystemClock.uptimeMillis() % 120000L) / 1000f else 0f
        if (index == 0) {
            if (covers.isEmpty()) return
            if (!moving || covers.size == 1) {
                drawCover(canvas, covers.first(), 0f, 0f, width.toFloat(), height.toFloat())
                return
            }
            canvas.save()
            canvas.rotate(-6f, width / 2f, height / 2f)
            val edge = maxOf(width / 2.35f, height / 2.1f)
            val left = (width - 3 * edge) / 2f
            val position = seconds / 4f
            for (row in -1..3) {
                val y = (row - position % 1f) * edge
                for (col in 0..2) {
                    val i = Math.floorMod((row + position.toInt()) * 3 + col, covers.size)
                    drawCover(canvas, covers[i], left + col * edge, y, edge + 1, edge + 1)
                }
            }
            canvas.restore()
        } else if (moving) {
            canvas.drawColor(palette[0])
            val t = seconds * (Math.PI * 2 / (10 + index * 2)) + index
            for (i in fields.indices) {
                val x = width * (0.5 + 0.44 * cos(t + 1.9 * i))
                val y = height * (0.5 + 0.46 * sin(t * 2 + i))
                val radius = maxOf(width, height) * (if (i == 0) 1.05f else 0.68f)
                paint.shader = fields[i]
                canvas.save()
                canvas.translate(x.toFloat(), y.toFloat())
                canvas.scale(radius, radius)
                canvas.drawRect(-1f, -1f, 1f, 1f, paint)
                canvas.restore()
            }
        }
        if (moving && !paused && isShown && windowVisibility == VISIBLE && getLocalVisibleRect(visible)) postInvalidateDelayed(40)
    }

    private fun drawCover(canvas: Canvas, bitmap: Bitmap, x: Float, y: Float, w: Float, h: Float) {
        val scale = maxOf(w / bitmap.width, h / bitmap.height)
        val dx = (w - bitmap.width * scale) / 2
        val dy = (h - bitmap.height * scale) / 2
        destination.set(x + dx, y + dy, x + w - dx, y + h - dy)
        canvas.save()
        canvas.clipRect(x, y, x + w, y + h)
        canvas.drawBitmap(bitmap, null, destination, paint)
        canvas.restore()
    }
}
