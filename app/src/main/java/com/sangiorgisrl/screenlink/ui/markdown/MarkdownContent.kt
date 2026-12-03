package com.sangiorgisrl.screenlink.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * Renders harness output as Markdown.
 *
 * The transcript stays selectable and copyable: this only changes how the same
 * characters are drawn, and the copy action beside a message still copies the
 * original Markdown rather than the rendered form. Parsing is memoised on the
 * text, so a streaming message re-renders without re-parsing every frame.
 */
@Composable
fun MarkdownContent(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest
    val linkColor = MaterialTheme.colorScheme.primary
    val blocks = remember(text) { Markdown.blocks(text) }
    SelectionContainer {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Heading -> InlineText(
                        text = block.text,
                        style = headingStyle(block.level, style),
                        color = color,
                        codeBackground = codeBackground,
                        linkColor = linkColor,
                    )

                    is MarkdownBlock.Paragraph -> InlineText(
                        text = block.text,
                        style = style,
                        color = color,
                        codeBackground = codeBackground,
                        linkColor = linkColor,
                    )

                    is MarkdownBlock.Code -> CodeBlock(block, style)

                    is MarkdownBlock.Quote -> Row {
                        Spacer(
                            Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                        )
                        Spacer(Modifier.width(10.dp))
                        InlineText(
                            text = block.text,
                            style = style,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            codeBackground = codeBackground,
                            linkColor = linkColor,
                        )
                    }

                    is MarkdownBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        block.items.forEachIndexed { index, item ->
                            Row(Modifier.padding(start = (item.depth * 14).dp)) {
                                Text(
                                    text = if (block.ordered) "${index + 1}." else "\u2022",
                                    style = style,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                                InlineText(
                                    text = item.text,
                                    style = style,
                                    color = color,
                                    codeBackground = codeBackground,
                                    linkColor = linkColor,
                                )
                            }
                        }
                    }

                    is MarkdownBlock.Table -> TableBlock(
                        block = block,
                        style = style,
                        color = color,
                        codeBackground = codeBackground,
                        linkColor = linkColor,
                    )

                    MarkdownBlock.Rule -> HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(block: MarkdownBlock.Code, style: TextStyle) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            block.language?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            Text(
                text = block.text,
                style = style.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Normal),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * A pipe table laid out as a grid.
 *
 * Columns are weighted by what they hold (see [Markdown.columnWeights]) rather
 * than split evenly, because the common agent table pairs a narrow flag column
 * with a wide path or description column; even weights wrap the wide one into
 * unreadable strips on a phone. Cell text still wraps, and the whole thing stays
 * inside the [SelectionContainer] above it, so a table can be copied like any
 * other part of the transcript.
 */
@Composable
private fun TableBlock(
    block: MarkdownBlock.Table,
    style: TextStyle,
    color: Color,
    codeBackground: Color,
    linkColor: Color,
) {
    val weights = remember(block) { Markdown.columnWeights(block.header, block.rows) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TableCellRow(
            cells = block.header,
            alignments = block.alignments,
            weights = weights,
            style = style.copy(fontWeight = FontWeight.SemiBold),
            color = color,
            codeBackground = codeBackground,
            linkColor = linkColor,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        block.rows.forEach { row ->
            TableCellRow(
                cells = row,
                alignments = block.alignments,
                weights = weights,
                style = style,
                color = color,
                codeBackground = codeBackground,
                linkColor = linkColor,
            )
        }
    }
}

@Composable
private fun TableCellRow(
    cells: List<String>,
    alignments: List<TableAlignment>,
    weights: List<Float>,
    style: TextStyle,
    color: Color,
    codeBackground: Color,
    linkColor: Color,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        cells.forEachIndexed { index, cell ->
            InlineText(
                text = cell,
                style = style,
                color = color,
                codeBackground = codeBackground,
                linkColor = linkColor,
                textAlign = when (alignments.getOrElse(index) { TableAlignment.Left }) {
                    TableAlignment.Center -> TextAlign.Center
                    TableAlignment.Right -> TextAlign.Right
                    TableAlignment.Left -> TextAlign.Start
                },
                modifier = Modifier.weight(weights.getOrElse(index) { 1f }),
            )
        }
    }
}
@Composable
private fun InlineText(
    text: String,
    style: TextStyle,
    color: Color,
    codeBackground: Color,
    linkColor: Color,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
) {
    val value = remember(text, codeBackground, linkColor) {
        annotated(text, codeBackground, linkColor)
    }
    Text(text = value, style = style, color = color, modifier = modifier, textAlign = textAlign)
}

/**
 * Maps inline segments onto spans. A link becomes a real [LinkAnnotation.Url],
 * so `Text` opens it through the ambient `UriHandler` instead of the transcript
 * swallowing the tap. Plain text keeps its bare [AnnotatedString]: no spans to
 * pay for on the common case.
 */
private fun annotated(text: String, codeBackground: Color, linkColor: Color): AnnotatedString {
    val segments = Markdown.inline(text)
    if (segments.size == 1 && segments[0] == InlineSegment(text)) return AnnotatedString(text)
    return buildAnnotatedString {
        var cursor = 0
        segments.forEach { segment ->
            val start = cursor
            var span = SpanStyle()
            if (segment.bold) span = span.copy(fontWeight = FontWeight.Bold)
            if (segment.italic) span = span.copy(fontStyle = FontStyle.Italic)
            if (segment.strike) span = span.copy(textDecoration = TextDecoration.LineThrough)
            if (segment.code) {
                span = span.copy(fontFamily = FontFamily.Monospace, background = codeBackground)
            }
            val link = segment.link
            when {
                link != null -> withLink(LinkAnnotation.Url(link)) {
                    withStyle(span.copy(color = linkColor, textDecoration = TextDecoration.Underline)) {
                        append(segment.text)
                    }
                }

                span != SpanStyle() -> withStyle(span) { append(segment.text) }

                else -> append(segment.text)
            }
            cursor = start + segment.text.length
        }
    }
}

private fun headingStyle(level: Int, base: TextStyle): TextStyle = when (level) {
    1 -> base.copy(fontWeight = FontWeight.Bold, fontSize = base.fontSize * 1.35f)
    2 -> base.copy(fontWeight = FontWeight.Bold, fontSize = base.fontSize * 1.18f)
    3 -> base.copy(fontWeight = FontWeight.SemiBold, fontSize = base.fontSize * 1.06f)
    else -> base.copy(fontWeight = FontWeight.SemiBold)
}
