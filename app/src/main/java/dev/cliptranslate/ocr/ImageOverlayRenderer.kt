package dev.cliptranslate.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import dev.cliptranslate.core.MergedTextBlock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 原位译文回贴渲染器（零第三方依赖，纯 Android Canvas + StaticLayout）。
 *
 * 策略：
 * 1. 沿文本框外圈采样 2~3 px 像素，取中位数颜色与平均绝对偏差（MAD）；
 * 2. 平坦背景（截图、文档、漫画气泡）直接用实色圆角矩形擦除原文，复杂实景照片自动降级为
 *    高对比度半透明圆角底色；
 * 3. 按背景亮度自动选黑/白字色；
 * 4. 二分查找最大可容纳字号并用 [StaticLayout] 自动换行，若最小字号仍溢出则适度纵向扩框。
 */
object ImageOverlayRenderer {

    private const val PAD_PX = 3f
    private const val RING_OFFSET_START = 1
    private const val RING_OFFSET_END = 3
    private const val COMPLEX_BG_MAD_THRESHOLD = 38f
    private const val COMPLEX_BG_ALPHA = 220
    private const val ROTATE_ANGLE_THRESHOLD_DEG = 5f
    private const val MAX_EXPAND_FACTOR = 1.4f
    private const val MIN_TEXT_SIZE_PX = 10f
    private const val MAX_TEXT_SIZE_PX = 96f

    private const val LIGHT_TEXT_COLOR = 0xFFF8F8F8.toInt()
    private const val DARK_TEXT_COLOR = 0xFF1A1A1A.toInt()
    private const val LUMINANCE_THRESHOLD = 140f

    private data class BackgroundStyle(
        val fillColor: Int,
        val textColor: Int,
    )

    fun render(source: Bitmap, blocks: List<MergedTextBlock>): Bitmap {
        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(output)
        val imgW = output.width
        val imgH = output.height

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

        for (block in blocks) {
            val translated = block.translatedText.trim()
            if (translated.isEmpty()) continue

            val baseRect = RectF(
                (block.left - PAD_PX).coerceIn(0f, imgW.toFloat()),
                (block.top - PAD_PX).coerceIn(0f, imgH.toFloat()),
                (block.right + PAD_PX).coerceIn(0f, imgW.toFloat()),
                (block.bottom + PAD_PX).coerceIn(0f, imgH.toFloat()),
            )
            if (baseRect.width() < 4f || baseRect.height() < 4f) continue

            val style = sampleBackgroundStyle(source, baseRect)
            bgPaint.color = style.fillColor
            textPaint.color = style.textColor

            val innerPad = (min(baseRect.width(), baseRect.height()) * 0.08f).coerceIn(2f, 8f)
            val availWidth = (baseRect.width() - innerPad * 2f).roundToInt().coerceAtLeast(1)
            val maxHeight = (baseRect.height() - innerPad * 2f).coerceAtLeast(1f)

            val avgLineH = if (block.lines.isNotEmpty()) {
                block.lines.map { if (it.vertical) it.width else it.height }.average().toFloat()
            } else {
                baseRect.height()
            }
            val maxSize = min(MAX_TEXT_SIZE_PX, max(MIN_TEXT_SIZE_PX, avgLineH * 1.15f))
            val (layout, fittedSize) = fitTextLayout(
                text = translated,
                paint = textPaint,
                width = availWidth,
                maxHeight = maxHeight,
                minSize = MIN_TEXT_SIZE_PX,
                maxSize = maxSize,
            )

            // 如果最小字号仍然超出框高，适度纵向扩展（不超过 1.4 倍且不越出图片边界）。
            val drawRect = RectF(baseRect)
            val neededHeight = layout.height + innerPad * 2f
            if (neededHeight > drawRect.height()) {
                val targetHeight = min(neededHeight, baseRect.height() * MAX_EXPAND_FACTOR)
                val extra = targetHeight - drawRect.height()
                drawRect.top = (drawRect.top - extra * 0.5f).coerceAtLeast(0f)
                drawRect.bottom = (drawRect.bottom + extra * 0.5f).coerceAtMost(imgH.toFloat())
            }

            val cornerRadius = (min(drawRect.width(), drawRect.height()) * 0.14f).coerceIn(4f, 14f)
            val shouldRotate = !block.vertical && abs(block.angleDeg) > ROTATE_ANGLE_THRESHOLD_DEG

            canvas.save()
            if (shouldRotate) {
                canvas.rotate(block.angleDeg, drawRect.centerX(), drawRect.centerY())
            }
            canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, bgPaint)

            textPaint.textSize = fittedSize
            val textTop = drawRect.top + (drawRect.height() - layout.height) * 0.5f
            canvas.translate(drawRect.left + innerPad, max(drawRect.top + innerPad * 0.5f, textTop))
            layout.draw(canvas)
            canvas.restore()
        }

        return output
    }

    private fun fitTextLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        maxHeight: Float,
        minSize: Float,
        maxSize: Float,
    ): Pair<StaticLayout, Float> {
        var lo = minSize
        var hi = max(minSize, maxSize)
        var bestSize = minSize
        var bestLayout = buildLayout(text, paint, width, minSize)

        repeat(10) {
            val mid = (lo + hi) * 0.5f
            val candidate = buildLayout(text, paint, width, mid)
            if (candidate.height <= maxHeight) {
                bestSize = mid
                bestLayout = candidate
                lo = mid
            } else {
                hi = mid
            }
        }
        return bestLayout to bestSize
    }

    private fun buildLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        textSize: Float,
    ): StaticLayout {
        paint.textSize = textSize
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()
    }

    private fun sampleBackgroundStyle(bitmap: Bitmap, rect: RectF): BackgroundStyle {
        val w = bitmap.width
        val h = bitmap.height
        val left = rect.left.toInt().coerceIn(0, w - 1)
        val top = rect.top.toInt().coerceIn(0, h - 1)
        val right = rect.right.toInt().coerceIn(0, w - 1)
        val bottom = rect.bottom.toInt().coerceIn(0, h - 1)

        val stepX = max(1, (right - left) / 24)
        val stepY = max(1, (bottom - top) / 24)

        val rs = ArrayList<Int>(96)
        val gs = ArrayList<Int>(96)
        val bs = ArrayList<Int>(96)

        fun collect(x: Int, y: Int) {
            if (x < 0 || x >= w || y < 0 || y >= h) return
            val px = bitmap.getPixel(x, y)
            rs.add(Color.red(px))
            gs.add(Color.green(px))
            bs.add(Color.blue(px))
        }

        for (ring in RING_OFFSET_START..RING_OFFSET_END) {
            var x = left
            while (x <= right) {
                collect(x, top - ring)
                collect(x, bottom + ring)
                x += stepX
            }
            var y = top
            while (y <= bottom) {
                collect(left - ring, y)
                collect(right + ring, y)
                y += stepY
            }
        }

        if (rs.isEmpty()) {
            return BackgroundStyle(
                fillColor = Color.argb(COMPLEX_BG_ALPHA, 255, 255, 255),
                textColor = DARK_TEXT_COLOR,
            )
        }

        val medR = medianOf(rs)
        val medG = medianOf(gs)
        val medB = medianOf(bs)

        var madSum = 0f
        for (i in rs.indices) {
            madSum += abs(rs[i] - medR) + abs(gs[i] - medG) + abs(bs[i] - medB)
        }
        val mad = madSum / (rs.size * 3f)

        val lum = 0.299f * medR + 0.587f * medG + 0.114f * medB
        val isDark = lum < LUMINANCE_THRESHOLD
        val textColor = if (isDark) LIGHT_TEXT_COLOR else DARK_TEXT_COLOR

        val fillColor = if (mad < COMPLEX_BG_MAD_THRESHOLD) {
            Color.rgb(medR, medG, medB)
        } else if (isDark) {
            Color.argb(COMPLEX_BG_ALPHA, 24, 24, 28)
        } else {
            Color.argb(COMPLEX_BG_ALPHA, 248, 248, 250)
        }
        return BackgroundStyle(fillColor = fillColor, textColor = textColor)
    }

    private fun medianOf(values: MutableList<Int>): Int {
        values.sort()
        return values[values.size / 2]
    }
}
