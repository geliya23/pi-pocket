package io.github.geliya23.pipocket

import org.junit.Assert.*
import org.junit.Test

class MarkdownDocumentTest {
    @Test fun commonMarkRemovesSyntaxAndPreservesSemanticRanges() {
        val doc = MarkdownParser.parse("# Title\n\nA **strong** and *soft* with `x*y`.\n\n> quoted\n\n```kotlin\nval x = 1\n```\n")
        assertTrue(doc.text.startsWith("Title\n\n"))
        assertTrue(doc.text.contains("A strong and soft with x*y."))
        assertFalse(doc.text.contains("```"))
        assertEquals(setOf("heading", "bold", "italic", "code", "quote", "codeblock"), doc.marks.map { it.kind }.toSet())
        assertEquals("strong", doc.marks.single { it.kind == "bold" }.let { doc.text.substring(it.start, it.end) })
        assertEquals("x*y", doc.marks.single { it.kind == "code" }.let { doc.text.substring(it.start, it.end) })
    }
    @Test fun nativeListsHaveOrderedNumbersAndNestedBulletMarkers() {
        val doc = MarkdownParser.parse("3. three\n4. four\n   - nested\n\n- outer\n")
        assertTrue(doc.text.contains("3. three"))
        assertTrue(doc.text.contains("4. four"))
        assertTrue(doc.text.contains("  • nested"))
        assertTrue(doc.text.contains("• outer"))
    }
    @Test fun linksAreValidatedAndImagesHtmlAndCodeNeverCreateRemoteLoads() {
        val doc = MarkdownParser.parse("[good](https://example.com/path) [bad](javascript:alert)\n\n![alt](https://evil.example/image.png)\n\n`[literal](https://code.example)`\n\n<b>inert</b>")
        assertEquals(1, doc.marks.count { it.kind == "link" })
        assertEquals("https://example.com/path", doc.marks.single { it.kind == "link" }.value)
        assertTrue(doc.text.contains("不加载远程图片"))
        assertFalse(doc.text.contains("evil.example"))
        assertTrue(doc.text.contains("<b>inert</b>"))
    }
    @Test fun escapesReferencesAndUnclosedStreamingFencesAreCommonMark() {
        val doc = MarkdownParser.parse("\\*literal\\* [ref][id]\n\n[id]: https://example.com\n\n```\n**still code")
        assertTrue(doc.text.contains("*literal* ref"))
        assertTrue(doc.text.contains("**still code"))
        assertFalse(doc.marks.any { it.kind == "bold" })
        assertEquals(1, doc.marks.count { it.kind == "codeblock" })
        assertEquals(1, doc.marks.count { it.kind == "link" })
    }
    @Test fun pathologicalNestingFallsBackToBoundedSelectableSource() {
        val source = "> ".repeat(100) + "nested"
        val doc = MarkdownParser.parse(source)
        assertEquals(source, doc.text)
        assertTrue(doc.marks.isEmpty())
        assertEquals(EventReducer.MAX_TEXT, MarkdownParser.parse("x".repeat(100000)).text.length)
    }
}
