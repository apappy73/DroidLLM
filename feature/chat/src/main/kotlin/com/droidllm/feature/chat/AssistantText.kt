package com.droidllm.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

internal data class SplitAssistantText(
    val reasoning: String,
    val answer: String,
)

/**
 * Separates `<think>...</think>` from user-facing text without changing the stored model output.
 * An unclosed think block is treated as reasoning too, which keeps streamed thought text hidden
 * from the answer while generation is in progress.
 */
internal fun splitAssistantText(raw: String): SplitAssistantText {
    val reasoning = StringBuilder()
    val answer = StringBuilder()
    var cursor = 0
    var inReasoning = false

    while (cursor < raw.length) {
        if (!inReasoning) {
            val open = raw.indexOf("<think", cursor, ignoreCase = true)
            if (open < 0) {
                val rest = raw.substring(cursor)
                val partial = trailingMarkerPrefixLength(rest, "<think")
                answer.append(rest.dropLast(partial))
                break
            }

            answer.append(raw, cursor, open)
            val openEnd = raw.indexOf('>', open + "<think".length)
            if (openEnd < 0) break
            cursor = openEnd + 1
            inReasoning = true
        } else {
            val close = raw.indexOf("</think", cursor, ignoreCase = true)
            if (close < 0) {
                val rest = raw.substring(cursor)
                val partial = trailingMarkerPrefixLength(rest, "</think")
                reasoning.append(rest.dropLast(partial))
                break
            }

            reasoning.append(raw, cursor, close)
            val closeEnd = raw.indexOf('>', close + "</think".length)
            if (closeEnd < 0) break
            cursor = closeEnd + 1
            inReasoning = false
            if (cursor < raw.length) reasoning.append('\n')
        }
    }

    return SplitAssistantText(
        reasoning = reasoning.toString().trim(),
        answer = answer.toString().trim(),
    )
}

private fun trailingMarkerPrefixLength(text: String, marker: String): Int {
    for (length in minOf(text.length, marker.length) downTo 1) {
        if (text.regionMatches(text.length - length, marker, 0, length, ignoreCase = true)) {
            return length
        }
    }
    return 0
}

internal sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val text: String, val level: Int) : MarkdownBlock
    data class ListItem(val text: String, val marker: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Code(val text: String, val language: String) : MarkdownBlock
}

@Composable
internal fun MarkdownMessageText(
    text: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val blocks = remember(text) { parseMarkdown(text) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Paragraph -> Text(
                    text = inlineMarkdown(block.text),
                    style = MaterialTheme.typography.bodyLarge,
                )
                is MarkdownBlock.Heading -> Text(
                    text = inlineMarkdown(block.text),
                    style = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.SemiBold,
                )
                is MarkdownBlock.ListItem -> Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(block.marker, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = inlineMarkdown(block.text),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                is MarkdownBlock.Quote -> Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        modifier = Modifier.padding(vertical = 2.dp),
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(2.dp),
                    ) {
                        Spacer(
                            modifier = Modifier
                                .padding(horizontal = 1.dp)
                                .padding(vertical = 10.dp),
                        )
                    }
                    Text(
                        text = inlineMarkdown(block.text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is MarkdownBlock.Code -> CodeBlock(block, onCopy)
            }
        }
    }
}

@Composable
private fun CodeBlock(block: MarkdownBlock.Code, onCopy: (String) -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(vertical = 6.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = block.language.ifBlank { "Code" },
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { onCopy(block.text) }) { Text("Copy code") }
            }
            Text(
                text = block.text,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodyMedium,
                softWrap = false,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

internal fun parseMarkdown(text: String): List<MarkdownBlock> {
    val lines = text.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraph = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
    }

    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("```") -> {
                flushParagraph()
                val language = trimmed.removePrefix("```").trim()
                val code = mutableListOf<String>()
                index++
                while (index < lines.size && !lines[index].trimStart().startsWith("```")) {
                    code += lines[index]
                    index++
                }
                blocks += MarkdownBlock.Code(code.joinToString("\n"), language)
            }
            trimmed.isBlank() -> flushParagraph()
            trimmed.startsWith("#") -> {
                val level = trimmed.takeWhile { it == '#' }.length.coerceAtMost(3)
                val content = trimmed.dropWhile { it == '#' }.trim()
                if (level > 0 && content.isNotEmpty()) {
                    flushParagraph()
                    blocks += MarkdownBlock.Heading(content, level)
                } else {
                    paragraph += line
                }
            }
            trimmed.startsWith("> ") -> {
                flushParagraph()
                blocks += MarkdownBlock.Quote(trimmed.removePrefix("> "))
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") -> {
                flushParagraph()
                blocks += MarkdownBlock.ListItem(trimmed.drop(2), "•")
            }
            trimmed.matches(orderedListPattern) -> {
                flushParagraph()
                val marker = trimmed.substringBefore(' ')
                blocks += MarkdownBlock.ListItem(trimmed.substringAfter(' '), marker)
            }
            else -> paragraph += line
        }
        index++
    }
    flushParagraph()
    return blocks
}

/** An ordered-list line ("1. item"); hoisted so the pattern is compiled once, not per line scanned. */
private val orderedListPattern = Regex("""\d+\.\s+.*""")

private val inlinePattern = Regex("""(\*\*.+?\*\*|(?<!\*)\*[^*]+\*|`[^`]+`)""")

@Composable
private fun inlineMarkdown(text: String) = buildAnnotatedString {
    var cursor = 0
    inlinePattern.findAll(text).forEach { match ->
        append(text.substring(cursor, match.range.first))
        val value = match.value
        val content = when {
            value.startsWith("**") -> value.removeSurrounding("**")
            value.startsWith("*") -> value.removeSurrounding("*")
            else -> value.removeSurrounding("`")
        }
        val style = when {
            value.startsWith("**") -> SpanStyle(fontWeight = FontWeight.Bold)
            value.startsWith("*") -> SpanStyle(fontStyle = FontStyle.Italic)
            else -> SpanStyle(
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
                background = MaterialTheme.colorScheme.surfaceVariant,
            )
        }
        pushStyle(style)
        append(content)
        pop()
        cursor = match.range.last + 1
    }
    append(text.substring(cursor))
}
