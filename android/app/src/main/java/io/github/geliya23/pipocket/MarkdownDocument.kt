package io.github.geliya23.pipocket

import org.commonmark.node.*
import org.commonmark.parser.Parser

/** Android-free CommonMark projection, testable on the JVM. No HTML renderer is used. */
data class MarkdownMark(val start: Int, val end: Int, val kind: String, val value: String = "")
data class MarkdownDocument(val text: String, val marks: List<MarkdownMark>)

object MarkdownParser {
    private const val MAX_NODES = 8192
    private const val MAX_DEPTH = 64
    fun parse(raw: String): MarkdownDocument {
        val source = raw.take(EventReducer.MAX_TEXT)
        val root = Parser.builder().build().parse(source)
        val out = StringBuilder()
        val marks = mutableListOf<MarkdownMark>()
        var nodes = 0
        fun newline(count: Int = 1) {
            if (out.isEmpty()) return
            val trailing = out.length - out.toString().trimEnd('\n').length
            repeat((count - trailing).coerceAtLeast(0)) { out.append('\n') }
        }
        fun children(node: Node, visit: (Node) -> Unit) {
            var child = node.firstChild
            while (child != null) { val next = child.next; visit(child); child = next }
        }
        fun visit(node: Node, depth: Int, listDepth: Int) {
            check(++nodes <= MAX_NODES && depth <= MAX_DEPTH && out.length <= EventReducer.MAX_TEXT * 2)
            val start = out.length
            fun nested() = children(node) { visit(it, depth + 1, listDepth) }
            fun mark(kind: String, value: String = "") { if (out.length > start) marks += MarkdownMark(start, out.length, kind, value) }
            when (node) {
                is Text -> out.append(node.literal)
                is Code -> { out.append(node.literal); mark("code") }
                is SoftLineBreak -> out.append('\n')
                is HardLineBreak -> out.append('\n')
                is Emphasis -> { nested(); mark("italic") }
                is StrongEmphasis -> { nested(); mark("bold") }
                is Heading -> { newline(2); val from = out.length; nested(); marks += MarkdownMark(from, out.length, "heading", node.level.toString()); newline(2) }
                is Paragraph -> { nested(); newline(2) }
                is BlockQuote -> { newline(2); val from = out.length; nested(); marks += MarkdownMark(from, out.length, "quote"); newline(2) }
                is BulletList, is OrderedList -> {
                    newline()
                    var number = if (node is OrderedList) node.markerStartNumber ?: 1 else 1
                    children(node) { item ->
                        newline(); out.append("  ".repeat(listDepth))
                        out.append(if (node is OrderedList) "${number++}. " else "• ")
                        children(item) { visit(it, depth + 2, listDepth + 1) }
                    }
                    newline(2)
                }
                is FencedCodeBlock -> { newline(2); val from = out.length; out.append(node.literal.trimEnd('\n')); marks += MarkdownMark(from, out.length, "codeblock"); newline(2) }
                is IndentedCodeBlock -> { newline(2); val from = out.length; out.append(node.literal.trimEnd('\n')); marks += MarkdownMark(from, out.length, "codeblock"); newline(2) }
                is Link -> { nested(); SafeLinks.parse(node.destination)?.let { mark("link", it.url) } }
                is Image -> {
                    // Alt text only: never recurse into link spans, expose destination, or load remotely.
                    out.append("【图片：")
                    fun alt(n: Node, level: Int) {
                        check(level <= MAX_DEPTH && ++nodes <= MAX_NODES)
                        if (n is Text) out.append(n.literal) else if (n is Code) out.append(n.literal)
                        children(n) { alt(it, level + 1) }
                    }
                    alt(node, depth); out.append(" · 不加载远程图片】")
                }
                is HtmlInline -> out.append(node.literal)
                is HtmlBlock -> { out.append(node.literal); newline(2) }
                is ThematicBreak -> { newline(); out.append("────────"); newline(2) }
                else -> nested()
            }
        }
        return try {
            visit(root, 0, 0)
            val text = out.toString().trimEnd('\n')
            MarkdownDocument(text, marks.mapNotNull { it.copy(end = it.end.coerceAtMost(text.length)).takeIf { m -> m.end > m.start } })
        } catch (_: IllegalStateException) { MarkdownDocument(source, emptyList()) }
    }
}
