package com.eal.lmstudiochat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.eal.lmstudiochat.ui.theme.LocalChatPalette

@Composable
fun MarkdownText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    style: TextStyle? = null,
) {
    val bodyStyle = style ?: MaterialTheme.typography.bodyLarge
    val blocks = remember(text) { markdownBlocks(text) }
    val palette = LocalChatPalette.current
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> Text(
                    text = inlineMarkdown(block.text, palette.codeBackground),
                    color = color,
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineSmall
                        2 -> MaterialTheme.typography.titleLarge
                        else -> MaterialTheme.typography.titleMedium
                    },
                )
                is MdBlock.Bullet -> Row(modifier = Modifier.fillMaxWidth()) {
                    Text(if (block.ordered) "${block.marker} " else "• ", color = color, style = bodyStyle)
                    Text(
                        text = inlineMarkdown(block.text, palette.codeBackground),
                        color = color,
                        style = bodyStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
                is MdBlock.Quote -> Text(
                    text = inlineMarkdown(block.text, palette.codeBackground),
                    color = palette.muted,
                    style = bodyStyle.copy(fontStyle = FontStyle.Italic),
                    modifier = Modifier.padding(start = 10.dp),
                )
                is MdBlock.Code -> Surface(
                    color = palette.codeBackground,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = block.text,
                        color = color,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                is MdBlock.Paragraph -> Text(
                    text = inlineMarkdown(block.text, palette.codeBackground),
                    color = color,
                    style = bodyStyle,
                )
                is MdBlock.Rule -> HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                is MdBlock.Table -> MarkdownTable(block.rows, color, palette.codeBackground, palette.tableHeader)
            }
        }
    }
}

private sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class Bullet(val ordered: Boolean, val marker: String, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val text: String) : MdBlock
    data class Table(val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
}

@Composable
private fun MarkdownTable(
    rows: List<List<String>>,
    color: Color,
    background: Color,
    headerBackground: Color,
) {
    val columns = rows.maxOf { it.size }
    Surface(
        color = background,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            rows.forEachIndexed { rowIndex, rawCells ->
                val cells = List(columns) { index -> rawCells.getOrElse(index) { "" } }
                if (rowIndex > 0) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                }
                Row(
                    modifier = if (rowIndex == 0) {
                        Modifier.background(headerBackground)
                    } else {
                        Modifier
                    },
                ) {
                    cells.forEach { cell ->
                        Text(
                            text = inlineMarkdown(cell, background),
                            color = color,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (rowIndex == 0) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = TextAlign.Start,
                            modifier = Modifier
                                .width(176.dp)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

private val breakTag = Regex("(?i)<br\\s*/?>")
private val headingPattern = Regex("^(#{1,6})\\s+(.+)$")
private val bulletPattern = Regex("^([-*+])\\s+(.+)$")
private val numberedPattern = Regex("^(\\d+)[.)]\\s+(.+)$")
private val horizontalRulePattern = Regex("^([-*_])\\1{2,}$")

private fun markdownBlocks(source: String): List<MdBlock> {
    val lines = source.replace("\r\n", "\n").replace(breakTag, "\n").split('\n')
    val blocks = mutableListOf<MdBlock>()
    val paragraph = StringBuilder()
    var index = 0

    fun flushParagraph() {
        val text = paragraph.toString().trim()
        if (text.isNotEmpty()) blocks += MdBlock.Paragraph(text)
        paragraph.clear()
    }

    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trim()
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val code = StringBuilder()
            index += 1
            while (index < lines.size && !lines[index].trim().startsWith("```")) {
                if (code.isNotEmpty()) code.append('\n')
                code.append(lines[index])
                index += 1
            }
            blocks += MdBlock.Code(code.toString())
            index += 1
            continue
        }
        if (trimmed.isEmpty()) {
            flushParagraph()
            index += 1
            continue
        }
        val heading = headingPattern.find(trimmed)
        if (heading != null) {
            flushParagraph()
            blocks += MdBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
            index += 1
            continue
        }
        val bullet = bulletPattern.find(trimmed)
        if (bullet != null) {
            flushParagraph()
            blocks += MdBlock.Bullet(ordered = false, marker = "", text = bullet.groupValues[2])
            index += 1
            continue
        }
        val numbered = numberedPattern.find(trimmed)
        if (numbered != null) {
            flushParagraph()
            blocks += MdBlock.Bullet(
                ordered = true,
                marker = "${numbered.groupValues[1]}.",
                text = numbered.groupValues[2],
            )
            index += 1
            continue
        }
        if (trimmed.startsWith(">")) {
            flushParagraph()
            blocks += MdBlock.Quote(trimmed.removePrefix(">").trim())
            index += 1
            continue
        }
        if (isHorizontalRule(trimmed)) {
            flushParagraph()
            blocks += MdBlock.Rule
            index += 1
            continue
        }
        if (isTableHeader(lines, index)) {
            flushParagraph()
            val rows = mutableListOf(splitCells(trimmed))
            index += 2
            while (index < lines.size && isTableRow(lines[index])) {
                rows += splitCells(lines[index].trim())
                index += 1
            }
            blocks += MdBlock.Table(rows)
            continue
        }
        if (paragraph.isNotEmpty()) paragraph.append('\n')
        paragraph.append(trimmed)
        index += 1
    }
    flushParagraph()
    return blocks.ifEmpty { listOf(MdBlock.Paragraph(source)) }
}

private fun isHorizontalRule(line: String): Boolean = horizontalRulePattern.matches(line)

private fun isTableHeader(lines: List<String>, index: Int): Boolean {
    if (index + 1 >= lines.size) return false
    val header = lines[index].trim()
    if (!header.contains('|')) return false
    return isSeparatorLine(lines[index + 1].trim())
}

private fun isTableRow(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.contains('|') && !isSeparatorLine(trimmed)
}

private fun isSeparatorLine(line: String): Boolean {
    if (!line.contains('|')) return false
    val cells = splitCells(line)
    return cells.isNotEmpty() && cells.all { separatorCell.matches(it) }
}

private fun splitCells(line: String): List<String> {
    var text = line.trim()
    if (text.startsWith("|")) text = text.removePrefix("|")
    if (text.endsWith("|")) text = text.removeSuffix("|")
    if (text.isEmpty()) return emptyList()
    return text.split('|').map { it.trim() }
}

private val separatorCell = Regex("^:?-{3,}:?$")

private fun inlineMarkdown(source: String, codeBackground: Color): AnnotatedString = buildAnnotatedString {
    var index = 0
    while (index < source.length) {
        val marker = markerAt(source, index)
        if (marker == null) {
            append(source[index])
            index += 1
            continue
        }
        val close = source.indexOf(marker, startIndex = index + marker.length)
        if (close < 0) {
            append(source[index])
            index += 1
            continue
        }
        val body = source.substring(index + marker.length, close)
        if (body.isEmpty() || body.contains('\n')) {
            append(source[index])
            index += 1
            continue
        }
        when (marker) {
            "`" -> {
                pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBackground,
                    ),
                )
                append(body)
                pop()
            }
            "**", "__" -> {
                pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                append(inlineMarkdown(body, codeBackground))
                pop()
            }
            "*", "_" -> {
                pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                append(inlineMarkdown(body, codeBackground))
                pop()
            }
            "~~" -> {
                pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough))
                append(inlineMarkdown(body, codeBackground))
                pop()
            }
        }
        index = close + marker.length
    }
}

private fun markerAt(source: String, index: Int): String? {
    return when {
        source.startsWith("**", index) -> "**"
        source.startsWith("__", index) -> "__"
        source.startsWith("~~", index) -> "~~"
        source.startsWith("`", index) -> "`"
        source.startsWith("*", index) -> "*"
        source.startsWith("_", index) && (index == 0 || source[index - 1].isWhitespace()) -> "_"
        else -> null
    }
}
