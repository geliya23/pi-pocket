package io.github.geliya23.pipocket

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.*
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/** Keep TextView selection handles/action-mode copy alongside explicit clickable links. */
object SelectableLinkMovementMethod : LinkMovementMethod() {
    override fun canSelectArbitrarily() = true
}

object NativeMarkdownRenderer {
    fun render(document: MarkdownDocument, context: Context, open: (Context, String) -> Unit): CharSequence {
        val text = SpannableString(document.text)
        fun span(value: Any, mark: MarkdownMark) = text.setSpan(value, mark.start, mark.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        for (mark in document.marks) {
            when (mark.kind) {
                "bold" -> span(StyleSpan(Typeface.BOLD), mark)
                "italic" -> span(StyleSpan(Typeface.ITALIC), mark)
                "heading" -> {
                    span(StyleSpan(Typeface.BOLD), mark)
                    val level = mark.value.toIntOrNull() ?: 6
                    span(RelativeSizeSpan(1f + (7 - level) * .09f), mark)
                }
                "code", "codeblock" -> {
                    // Code is authored content, not app chrome: preserve its fixed-width face
                    // for indentation/alignment. Fenced blocks also get a scrollable native well.
                    span(TypefaceSpan("monospace"), mark)
                    span(BackgroundColorSpan(ContextCompat.getColor(context, R.color.native_well)), mark)
                }
                "quote" -> span(QuoteSpan(ContextCompat.getColor(context, R.color.native_ink_secondary)), mark)
                "link" -> span(object : ClickableSpan() {
                    override fun onClick(widget: View) { open(widget.context, mark.value) }
                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = ContextCompat.getColor(context, R.color.native_ink); ds.isUnderlineText = true
                    }
                }, mark)
            }
        }
        return text
    }
}

/** No network client, auth headers, or bearer-bearing extras enter external browsing. */
class NativeLinkHandler {
    private var dialog: AlertDialog? = null
    var enabled = true
    fun dismiss() { dialog?.dismiss(); dialog = null }
    fun open(context: Context, target: String) {
        if (!enabled) return
        val safe = SafeLinks.parse(target) ?: return
        dismiss()
        dialog = AlertDialog.Builder(context).setTitle("打开外部链接？")
            .setMessage("目标主机：${safe.hostname}\n\n${safe.url}\n\n将使用外部浏览器打开，不会附带连接令牌。")
            .setNegativeButton("取消", null)
            .setPositiveButton("打开浏览器") { _, _ ->
                if (enabled) SafeLinks.parse(safe.url)?.let { confirmed ->
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(confirmed.url)).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                        })
                    } catch (_: ActivityNotFoundException) { /* Never fall back to an authenticated fetch. */ }
                    catch (_: SecurityException) { /* Browser launch denied; no fallback. */ }
                }
                dialog = null
            }.create().also { it.show() }
    }
}
