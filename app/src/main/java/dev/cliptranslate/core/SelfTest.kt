package dev.cliptranslate.core

import java.io.PrintStream
import java.nio.charset.StandardCharsets

// Windows 下 stdout.encoding 常为 GBK，而 QC 门禁在 Git Bash / CI 里按 UTF-8 读日志，
// 这里固定用 UTF-8 输出，保证中文成功/失败信息始终可读。
private val out = PrintStream(System.out, true, StandardCharsets.UTF_8)
private val err = PrintStream(System.err, true, StandardCharsets.UTF_8)

/** core 层自测入口：kotlinc 编成 jar 后直接运行，断言失败即非零退出。 */
fun main() {
    try {
        runChecks()
    } catch (t: Throwable) {
        err.println("core 自测失败：" + (t.message ?: t.toString()))
        err.flush()
        kotlin.system.exitProcess(1)
    }
    out.println(
        "core 自测全部通过：Languages 共 ${Languages.SUPPORTED.size} 种目标语言（首选 ${Languages.SUPPORTED.first().second}），" +
            "Prompts、TextUtil 与 BlockMerger 行为符合契约。"
    )
}

private fun runChecks() {
    // a) displayName
    check(Languages.displayName("zh-CN") == "简体中文") {
        "displayName(\"zh-CN\") 期望 \"简体中文\"，实际 \"${Languages.displayName("zh-CN")}\""
    }
    check(Languages.displayName("xx") == "xx") {
        "未知 code 应原样返回，实际 \"${Languages.displayName("xx")}\""
    }

    // b) SUPPORTED 清单
    check(Languages.SUPPORTED.isNotEmpty()) { "SUPPORTED 不能为空" }
    check(Languages.SUPPORTED.size >= 16) { "SUPPORTED 至少 16 种语言，实际 ${Languages.SUPPORTED.size}" }
    check(Languages.SUPPORTED.first().first == "zh-CN") {
        "SUPPORTED 第一项应为 zh-CN，实际 \"${Languages.SUPPORTED.first().first}\""
    }
    val codes = Languages.SUPPORTED.map { it.first }
    check(codes.size == codes.toSet().size) {
        "SUPPORTED 存在重复 code：${codes.groupingBy { it }.eachCount().filter { it.value > 1 }.keys}"
    }
    check(codes.all { it.isNotBlank() } && Languages.SUPPORTED.all { it.second.isNotBlank() }) {
        "SUPPORTED 存在空 code 或空显示名"
    }

    // c) 提示词体现目标语言与原文
    val system = Prompts.systemPrompt("ja")
    val user = Prompts.userPrompt("hello", "ja")
    check(system.contains("日")) { "systemPrompt(\"ja\") 未包含目标语言显示名：\n$system" }
    check(user.contains("日")) { "userPrompt(\"hello\", \"ja\") 未包含目标语言显示名：\n$user" }
    check(user.contains("hello")) { "userPrompt 未包含原文：\n$user" }

    // d) 空白处理与截断
    check(TextUtil.clipForRequest("  abc  ") == "abc") {
        "clipForRequest(\"  abc  \") 期望 \"abc\"，实际 \"${TextUtil.clipForRequest("  abc  ")}\""
    }
    check(TextUtil.clipForRequest("   ") == "") { "纯空白应返回空串" }
    check(TextUtil.clipForRequest("abc", maxChars = 10) == "abc") { "未超长时不应改动内容" }
    check(TextUtil.clipForRequest("abcdef", maxChars = 4) == "abc…") {
        "短上限截断应保留 maxChars-1 个字符再加 \"…\"，实际 \"${TextUtil.clipForRequest("abcdef", maxChars = 4)}\""
    }

    val longText = "a".repeat(7000)
    val clipped = TextUtil.clipForRequest(longText)
    check(clipped.length <= 6000) { "截断后长度 ${clipped.length} 超过 6000" }
    check(clipped.endsWith("…")) { "截断后应以 \"…\" 结尾" }

    // 跨代理对（emoji）截断不应切坏字符
    val emojiClipped = TextUtil.clipForRequest("ab😀cd", maxChars = 3)
    check(emojiClipped.length <= 3) { "emoji 截断后长度 ${emojiClipped.length} 超过 3" }
    check(emojiClipped.endsWith("…")) { "emoji 截断后应以 \"…\" 结尾" }
    check(emojiClipped.none { Character.isHighSurrogate(it) || Character.isLowSurrogate(it) }) {
        "截断后留下了半个代理对：$emojiClipped"
    }

    // e) BlockMerger 聚类、过滤、批量提示词与解析
    fun makeLine(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String,
        score: Float = 0.95f,
        vertical: Boolean = false,
        angleDeg: Float = 0f,
    ) = OcrLine(
        quad = floatArrayOf(left, top, right, top, right, bottom, left, bottom),
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        angleDeg = angleDeg,
        vertical = vertical,
        score = score,
        text = text,
    )

    // 多行同段合并（英文加空格，中文不加空格）+ 低置信度过滤
    val multiLine = BlockMerger.merge(
        lines = listOf(
            makeLine(10f, 10f, 200f, 34f, "Hello"),
            makeLine(10f, 40f, 180f, 64f, "world"),
            makeLine(10f, 200f, 120f, 224f, "你好"),
            makeLine(10f, 230f, 120f, 254f, "世界"),
            makeLine(10f, 300f, 100f, 324f, "noise", score = 0.2f),
        ),
        imageWidth = 1000,
        imageHeight = 1000,
    )
    check(multiLine.size == 2) { "期望合并为 2 个块，实际 ${multiLine.size}" }
    check(multiLine[0].id == 0 && multiLine[0].sourceText == "Hello world") {
        "英文行合并错误：${multiLine[0].sourceText}"
    }
    check(multiLine[1].id == 1 && multiLine[1].sourceText == "你好世界") {
        "中文行合并错误：${multiLine[1].sourceText}"
    }

    // 双栏水平分开不合并
    val twoCol = BlockMerger.merge(
        lines = listOf(
            makeLine(10f, 10f, 200f, 34f, "Left line"),
            makeLine(400f, 40f, 600f, 64f, "Right line"),
        ),
        imageWidth = 1000,
        imageHeight = 1000,
    )
    check(twoCol.size == 2) { "双栏不应合并，实际 ${twoCol.size}" }

    // 竖排文本按从右到左合并
    val verticalBlocks = BlockMerger.merge(
        lines = listOf(
            makeLine(220f, 20f, 250f, 200f, "縦書き", vertical = true),
            makeLine(180f, 20f, 210f, 200f, "テスト", vertical = true),
        ),
        imageWidth = 500,
        imageHeight = 500,
    )
    check(verticalBlocks.size == 1 && verticalBlocks[0].vertical) {
        "竖排相邻列应合并为 1 个竖排块，实际 ${verticalBlocks.size}"
    }
    check(verticalBlocks[0].sourceText == "縦書きテスト") {
        "竖排阅读顺序应为从右到左：${verticalBlocks[0].sourceText}"
    }

    // shouldTranslate 过滤纯数字/标点 & 多语言脚本覆盖
    check(!BlockMerger.shouldTranslate("12345.67")) { "纯数字不应翻译" }
    check(!BlockMerger.shouldTranslate("— ! ? ()")) { "纯标点不应翻译" }
    check(BlockMerger.shouldTranslate("Price $12")) { "包含英文应翻译" }
    check(BlockMerger.shouldTranslate("日本語")) { "包含日文应翻译" }
    check(BlockMerger.shouldTranslate("안녕하세요")) { "包含韩文应翻译" }
    check(BlockMerger.shouldTranslate("Привет мир")) { "包含俄文应翻译" }
    check(BlockMerger.shouldTranslate("สวัสดีครับ")) { "包含泰文应翻译" }
    check(BlockMerger.shouldTranslate("Café naïve über")) { "包含拉丁扩展字母应翻译" }
    check(BlockMerger.shouldTranslate("Καλημέρα κόσμε")) { "包含希腊字母应翻译" }
    check(Languages.displayName("el") == "希腊语") {
        "displayName(\"el\") 期望 \"希腊语\"，实际 \"${Languages.displayName("el")}\""
    }

    // 批量提示词与响应解析（正常 / markdown 代码块包裹 / 缺失 id 回退 null）
    val (batchSys, batchUser) = BlockMerger.buildBatchTranslatePrompts(multiLine, "zh-CN")
    check(batchSys.contains("简体中文")) { "batch system prompt 未包含目标语言" }
    check(batchUser.contains("<b id=\"0\">Hello world</b>")) { "batch user prompt 缺少块 0" }
    check(batchUser.contains("<b id=\"1\">你好世界</b>")) { "batch user prompt 缺少块 1" }

    val okParsed = BlockMerger.parseBatchTranslateResponse(
        "<b id=\"0\">你好世界</b>\n<b id=\"1\">Hello world</b>",
        listOf(0, 1),
    )
    check(okParsed != null && okParsed[0] == "你好世界" && okParsed[1] == "Hello world") {
        "批量响应解析失败：$okParsed"
    }

    val fencedParsed = BlockMerger.parseBatchTranslateResponse(
        "```xml\n<b id=\"0\">A &lt; B &amp; C</b>\n<b id=\"1\">测试</b>\n```",
        listOf(0, 1),
    )
    check(fencedParsed != null && fencedParsed[0] == "A < B & C" && fencedParsed[1] == "测试") {
        "代码块包裹的批量响应解析失败：$fencedParsed"
    }

    val missingParsed = BlockMerger.parseBatchTranslateResponse(
        "<b id=\"0\">只有第一块</b>",
        listOf(0, 1),
    )
    check(missingParsed == null) { "缺失期望 id 时应返回 null 触发降级" }
}
