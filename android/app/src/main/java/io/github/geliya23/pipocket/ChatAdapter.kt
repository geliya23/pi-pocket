package io.github.geliya23.pipocket

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class ChatAdapter : ListAdapter<ChatRow, ChatAdapter.Holder>(object : DiffUtil.ItemCallback<ChatRow>() {
    override fun areItemsTheSame(a: ChatRow, b: ChatRow) = a.id == b.id
    override fun areContentsTheSame(a: ChatRow, b: ChatRow) = a == b
}) {
    private val expanded = linkedSetOf<String>()
    class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(TextView(parent.context).apply {
        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(16, 18, 16, 18); textSize = 15f; setTextIsSelectable(true)
    })
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val prefix = if (row.tool) "${if (row.running) "◌" else "✓"} ${row.role} · tap to ${if (row.id in expanded) "fold" else "expand"}" else row.role.replaceFirstChar { it.uppercase() }
        holder.text.text = Markdown.render(prefix + if (row.tool && row.id !in expanded) "" else "\n" + row.text)
        holder.text.contentDescription = if (row.tool && row.id !in expanded) "$prefix. Tool result collapsed." else null
        holder.text.setOnClickListener(if (row.tool) android.view.View.OnClickListener {
            if (!expanded.add(row.id)) expanded.remove(row.id)
            while (expanded.size > EventReducer.MAX_ROWS) expanded.remove(expanded.first())
            val index = currentList.indexOfFirst { it.id == row.id }; if (index >= 0) notifyItemChanged(index)
        } else null)
    }
}
/** Safe textual Markdown baseline: source remains readable; no remote image fetch or HTML execution. */
object Markdown {
    fun render(source: String): CharSequence {
        val text = SpannableString(source)
        Regex("(?m)^#{1,6} .+$|\\*\\*[^*\\n]+\\*\\*").findAll(source).forEach { text.setSpan(StyleSpan(Typeface.BOLD), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        Regex("```[\\s\\S]*?```|`[^`\\n]+`").findAll(source).forEach { text.setSpan(TypefaceSpan("monospace"), it.range.first, it.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        return text
    }
}
