package dev.cliptranslate.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** 单条 OCR 检测+识别结果（纯 Kotlin 数据结构，坐标为原图像素）。 */
data class OcrLine(
    val quad: FloatArray,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val angleDeg: Float,
    val vertical: Boolean,
    val score: Float,
    val text: String,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

/** 聚类后的逻辑文本块（对应一个段落或一个气泡），作为翻译与原位回贴的最小单元。 */
data class MergedTextBlock(
    val id: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val angleDeg: Float,
    val vertical: Boolean,
    val lines: List<OcrLine>,
    val sourceText: String,
    val translatedText: String = "",
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

/**
 * 纯 Kotlin 版面聚类与批量翻译协议工具（零 Android 依赖，可直接在 JVM 自测）。
 */
object BlockMerger {

    private const val MIN_SCORE = 0.45f
    private const val MIN_BOX_DIM = 2f
    private const val MAX_HEIGHT_RATIO = 1.6f
    private const val MIN_VERTICAL_GAP_RATIO = -0.35f
    private const val MAX_VERTICAL_GAP_RATIO = 0.85f
    private const val ALIGN_TOLERANCE_RATIO = 1.5f
    private const val MAX_ANGLE_DIFF_DEG = 12f
    private const val MAX_COLUMN_GAP_RATIO = 0.9f

    private val BATCH_TAG_REGEX = Regex(
        pattern = """<b\s+id=["'](\d+)["']\s*>([\s\S]*?)</b>""",
        option = RegexOption.IGNORE_CASE,
    )

    private val CODE_FENCE_REGEX = Regex(
        pattern = """^\s*```[a-zA-Z0-9_-]*\s*\r?\n([\s\S]*?)\r?\n```\s*$""",
    )

    /**
     * 把单行 OCR 结果聚合成阅读顺序排好的段落/气泡块，并分配连续 id（0, 1, 2...）。
     */
    fun merge(lines: List<OcrLine>, imageWidth: Int, imageHeight: Int): List<MergedTextBlock> {
        val valid = lines.filter { line ->
            line.text.isNotBlank() &&
                line.score >= MIN_SCORE &&
                line.width >= MIN_BOX_DIM &&
                line.height >= MIN_BOX_DIM
        }.map { clampLine(it, imageWidth, imageHeight) }

        if (valid.isEmpty()) return emptyList()

        val horizontal = valid.filterNot { it.vertical }.sortedWith(compareBy({ it.top }, { it.left }))
        val vertical = valid.filter { it.vertical }.sortedWith(compareByDescending<OcrLine> { it.right }.thenBy { it.top })

        val mergedHorizontal = clusterHorizontal(horizontal)
        val mergedVertical = clusterVertical(vertical)

        val allBlocks = (mergedHorizontal + mergedVertical).sortedWith(
            compareBy(
                { (it.top / 24f).toInt() },
                { it.left },
            ),
        )

        return allBlocks.mapIndexed { index, block ->
            block.copy(id = index)
        }
    }

    /** 过滤纯数字、纯标点、符号等无需送往翻译后端的文本。 */
    fun shouldTranslate(text: String): Boolean {
        for (ch in text) {
            if (ch.isLetter() || isCjkOrScriptChar(ch)) {
                return true
            }
        }
        return false
    }

    /**
     * 构造云端批量翻译提示词（一次 HTTP 请求保留全图上下文）。
     * 使用 `<b id="N">...</b>` 包裹，比裸 JSON 对译文里的引号/换行更宽容。
     */
    fun buildBatchTranslatePrompts(
        blocks: List<MergedTextBlock>,
        targetCode: String,
    ): Pair<String, String> {
        val targetName = Languages.displayName(targetCode)
        val system = buildString {
            appendLine("你是一名专业翻译，任务是将用户给出的多个带编号文本块分别翻译成「$targetName」（语言代码：$targetCode）。")
            appendLine("严格遵守以下要求：")
            appendLine("1. 结合所有文本块的上下文进行自然、准确的翻译，保持术语一致。")
            appendLine("2. 必须严格保留每一个 `<b id=\"N\">...</b>` 标签和对应的 id，逐个输出翻译结果。")
            appendLine("3. 不要合并、拆分、遗漏或新增任何标签；标签内只放译文本身。")
            appendLine("4. 不要输出任何解释、注释或多余文字。")
        }
        val user = buildString {
            appendLine("请把下面每个文本块翻译成$targetName，保持 `<b id=\"N\">译文</b>` 格式：")
            appendLine()
            for (block in blocks) {
                append("<b id=\"").append(block.id).append("\">")
                append(escapeTagContent(block.sourceText))
                appendLine("</b>")
            }
        }
        return system to user
    }

    /**
     * 解析云端批量翻译返回；如果缺失任何期望的 id，则返回 null（调用方据此降级为逐块翻译）。
     */
    fun parseBatchTranslateResponse(response: String, expectedIds: List<Int>): Map<Int, String>? {
        if (expectedIds.isEmpty()) return emptyMap()
        val unwrapped = CODE_FENCE_REGEX.find(response)?.groupValues?.get(1) ?: response
        val parsed = LinkedHashMap<Int, String>(expectedIds.size)
        for (match in BATCH_TAG_REGEX.findAll(unwrapped)) {
            val id = match.groupValues[1].toIntOrNull() ?: continue
            val text = unescapeTagContent(match.groupValues[2].trim())
            parsed[id] = text
        }
        return if (expectedIds.all { it in parsed }) parsed else null
    }

    // --- 内部聚类实现 -------------------------------------------------------

    private fun clusterHorizontal(sorted: List<OcrLine>): List<MergedTextBlock> {
        if (sorted.isEmpty()) return emptyList()
        val clusters = ArrayList<MutableList<OcrLine>>()

        for (line in sorted) {
            var bestIdx = -1
            var bestGap = Float.POSITIVE_INFINITY
            for (i in clusters.indices) {
                val cluster = clusters[i]
                val anchor = cluster.last()
                if (!canMergeHorizontal(cluster, anchor, line)) continue
                val gap = abs(line.top - anchor.bottom)
                if (gap < bestGap) {
                    bestGap = gap
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                clusters[bestIdx].add(line)
            } else {
                clusters.add(mutableListOf(line))
            }
        }

        return clusters.map { lines -> buildBlock(lines, vertical = false) }
    }

    private fun canMergeHorizontal(cluster: List<OcrLine>, anchor: OcrLine, next: OcrLine): Boolean {
        val avgH = cluster.map { it.height }.average().toFloat().coerceAtLeast(1f)
        val minH = min(anchor.height, next.height).coerceAtLeast(1f)
        val maxH = max(anchor.height, next.height)
        if (maxH / minH > MAX_HEIGHT_RATIO) return false

        val angleDiff = abs(anchor.angleDeg - next.angleDeg)
        if (angleDiff > MAX_ANGLE_DIFF_DEG) return false

        val vGap = next.top - anchor.bottom
        if (vGap < MIN_VERTICAL_GAP_RATIO * avgH || vGap > MAX_VERTICAL_GAP_RATIO * avgH) {
            return false
        }

        val cLeft = cluster.minOf { it.left }
        val cRight = cluster.maxOf { it.right }
        val cCenterX = (cLeft + cRight) * 0.5f

        // 水平方向明显分开（如双栏排版）则不能合并。
        val hGap = max(next.left - cRight, cLeft - next.right)
        if (hGap > 0f) return false

        val overlap = min(cRight, next.right) - max(cLeft, next.left)
        if (overlap > 0f) {
            // 有水平重叠时，还要避免左/右边缘完全错位的不同块误合：
            val leftAligned = abs(next.left - cLeft) <= ALIGN_TOLERANCE_RATIO * avgH
            val centerAligned = abs(next.centerX - cCenterX) <= ALIGN_TOLERANCE_RATIO * avgH
            val goodOverlap = overlap >= 0.35f * min(cRight - cLeft, next.width)
            return leftAligned || centerAligned || goodOverlap
        }
        return false
    }

    private fun clusterVertical(sorted: List<OcrLine>): List<MergedTextBlock> {
        if (sorted.isEmpty()) return emptyList()
        val clusters = ArrayList<MutableList<OcrLine>>()

        for (line in sorted) {
            var bestIdx = -1
            var bestGap = Float.POSITIVE_INFINITY
            for (i in clusters.indices) {
                val cluster = clusters[i]
                val anchor = cluster.last()
                if (!canMergeVertical(cluster, anchor, line)) continue
                val gap = abs(anchor.left - line.right)
                if (gap < bestGap) {
                    bestGap = gap
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                clusters[bestIdx].add(line)
            } else {
                clusters.add(mutableListOf(line))
            }
        }

        return clusters.map { lines -> buildBlock(lines, vertical = true) }
    }

    private fun canMergeVertical(cluster: List<OcrLine>, anchor: OcrLine, next: OcrLine): Boolean {
        val avgW = cluster.map { it.width }.average().toFloat().coerceAtLeast(1f)
        val minW = min(anchor.width, next.width).coerceAtLeast(1f)
        val maxW = max(anchor.width, next.width)
        if (maxW / minW > MAX_HEIGHT_RATIO) return false

        val angleDiff = abs(anchor.angleDeg - next.angleDeg)
        if (angleDiff > MAX_ANGLE_DIFF_DEG) return false

        // 竖排按从右到左排列：next 应在 anchor 左侧附近。
        val hGap = anchor.left - next.right
        if (hGap < MIN_VERTICAL_GAP_RATIO * avgW || hGap > MAX_COLUMN_GAP_RATIO * avgW) {
            return false
        }

        val cTop = cluster.minOf { it.top }
        val cBottom = cluster.maxOf { it.bottom }
        val vOverlap = min(cBottom, next.bottom) - max(cTop, next.top)
        return vOverlap > 0.3f * min(cBottom - cTop, next.height)
    }

    private fun buildBlock(lines: List<OcrLine>, vertical: Boolean): MergedTextBlock {
        val ordered = if (vertical) {
            lines.sortedWith(compareByDescending<OcrLine> { it.right }.thenBy { it.top })
        } else {
            lines.sortedWith(compareBy({ it.top }, { it.left }))
        }
        val joined = joinLines(ordered.map { it.text.trim() })
        val avgAngle = ordered.map { it.angleDeg }.average().toFloat()
        return MergedTextBlock(
            id = 0,
            left = ordered.minOf { it.left },
            top = ordered.minOf { it.top },
            right = ordered.maxOf { it.right },
            bottom = ordered.maxOf { it.bottom },
            angleDeg = avgAngle,
            vertical = vertical,
            lines = ordered,
            sourceText = joined,
        )
    }

    private fun joinLines(parts: List<String>): String {
        val nonEmpty = parts.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return ""
        return buildString {
            append(nonEmpty[0])
            for (i in 1 until nonEmpty.size) {
                val prevLast = nonEmpty[i - 1].last()
                val nextFirst = nonEmpty[i].first()
                if (!isCjkLike(prevLast) && !isCjkLike(nextFirst)) {
                    append(' ')
                }
                append(nonEmpty[i])
            }
        }
    }

    private fun clampLine(line: OcrLine, imageWidth: Int, imageHeight: Int): OcrLine {
        val maxW = if (imageWidth > 0) imageWidth.toFloat() else Float.MAX_VALUE
        val maxH = if (imageHeight > 0) imageHeight.toFloat() else Float.MAX_VALUE
        return line.copy(
            left = line.left.coerceIn(0f, maxW),
            top = line.top.coerceIn(0f, maxH),
            right = line.right.coerceIn(0f, maxW),
            bottom = line.bottom.coerceIn(0f, maxH),
        )
    }

    private fun isCjkLike(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3000..0x30FF ||
            code in 0x3400..0x4DBF ||
            code in 0x4E00..0x9FFF ||
            code in 0xF900..0xFAFF ||
            code in 0xFF00..0xFFEF
    }

    private fun isCjkOrScriptChar(ch: Char): Boolean {
        val code = ch.code
        return code in 0x0370..0x03FF ||  // Greek
            code in 0x0400..0x04FF ||     // Cyrillic
            code in 0x0600..0x06FF ||     // Arabic
            code in 0x0900..0x097F ||     // Devanagari
            code in 0x0E00..0x0E7F ||     // Thai
            code in 0x1100..0x11FF ||     // Hangul Jamo
            code in 0x3040..0x30FF ||     // Hiragana/Katakana
            code in 0x3130..0x318F ||     // Hangul Compat
            code in 0x3400..0x4DBF ||     // CJK Ext A
            code in 0x4E00..0x9FFF ||     // CJK Unified
            code in 0xAC00..0xD7AF ||     // Hangul Syllables
            code in 0xF900..0xFAFF        // CJK Compat
    }

    private fun escapeTagContent(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun unescapeTagContent(text: String): String =
        text.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
}
