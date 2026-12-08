package io.github.geliya23.pipocket

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class ChatAdapter : ListAdapter<ChatRow, ChatAdapter.Holder>(object : DiffUtil.ItemCallback<ChatRow>() {
    override fun areItemsTheSame(a: ChatRow, b: ChatRow) = a.id == b.id
    override fun areContentsTheSame(a: ChatRow, b: ChatRow) = a == b
}) {
    private val expanded = linkedSetOf<String>()
    private val thinkingExpanded = linkedSetOf<String>()
    class Holder(val root: LinearLayout, val card: LinearLayout, val label: TextView, val text: TextView, val thinking: TextView) : RecyclerView.ViewHolder(root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, dp(5), 0, dp(5))
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val label = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = .04f
        }
        val text = TextView(context).apply {
            textSize = 15f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
            setPadding(0, dp(5), 0, 0)
        }
        val thinking = TextView(context).apply {
            textSize = 13f; setPadding(0, dp(8), 0, dp(4)); minHeight = dp(48)
        }
        card.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(thinking, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(text, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(card)
        return Holder(root, card, label, text, thinking)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val context = holder.itemView.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
        fun color(id: Int) = ContextCompat.getColor(context, id)
        val isUser = row.role == "user"
        val isExpanded = row.id in expanded
        val horizontalMargin = if (row.tool) 0 else dp(24)
        holder.card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (isUser) Gravity.END else Gravity.START
            marginStart = if (isUser) horizontalMargin else 0
            marginEnd = if (isUser) 0 else horizontalMargin
        }
        holder.card.background = GradientDrawable().apply {
            cornerRadius = dp(if (row.tool) 12 else 18).toFloat()
            setColor(color(when { row.tool -> R.color.pocket_tool; isUser -> R.color.pocket_user; else -> R.color.pocket_surface }))
            if (!isUser && !row.tool) setStroke(dp(1), color(R.color.pocket_line))
        }
        holder.label.setTextColor(color(if (isUser) R.color.pocket_primary else R.color.pocket_muted))
        holder.text.setTextColor(color(R.color.pocket_text))
        holder.label.text = when {
            row.tool -> "${when { row.running -> "◌"; row.isError -> "✕"; else -> "✓" }} ${row.role} · ${when { row.running -> "执行中"; row.isError -> "执行失败"; else -> "执行完成" }}${row.durationMs?.let { " · ${it}ms" }.orEmpty()} · ${if (isExpanded) "收起" else "展开"}"
            isUser -> context.getString(R.string.chat_role_user)
            row.role == "assistant" -> context.getString(R.string.chat_role_assistant)
            row.role == "system" -> context.getString(R.string.chat_role_system)
            else -> row.role
        }
        holder.label.setTextColor(color(if (row.isError || row.errorMessage != null) R.color.pocket_error else if (isUser) R.color.pocket_primary else R.color.pocket_muted))
        val thought = row.blocks.filter { it.type == "thinking" }.joinToString("\n") { it.text }
        val visibleText = if (row.blocks.isNotEmpty() && !row.tool) row.blocks.filter { it.type != "thinking" }.joinToString("\n") {
            when (it.type) { "image" -> "【图片】"; "toolCall" -> "【工具调用】${it.text}"; else -> it.text }
        } else row.text
        val content = buildString {
            if (row.tool && row.args != null) append("参数\n${row.args}\n\n")
            append(visibleText)
            if (row.errorMessage != null && !visibleText.contains(row.errorMessage)) append("\n\n${row.errorMessage}")
        }
        holder.text.text = Markdown.render(content)
        holder.thinking.visibility = if (thought.isNotBlank()) View.VISIBLE else View.GONE
        holder.thinking.setTextColor(color(R.color.pocket_muted))
        val thoughtOpen = row.id in thinkingExpanded
        holder.thinking.text = if (thoughtOpen) "思考过程 · 点此收起\n$thought" else "思考过程 · 点此展开"
        holder.thinking.setOnClickListener {
            if (!thinkingExpanded.add(row.id)) thinkingExpanded.remove(row.id)
            while (thinkingExpanded.size > EventReducer.MAX_ROWS) thinkingExpanded.remove(thinkingExpanded.first())
            val index = currentList.indexOfFirst { it.id == row.id }
            if (index >= 0) notifyItemChanged(index)
        }
        holder.text.visibility = if (row.tool && !isExpanded) View.GONE else View.VISIBLE
        holder.card.minimumHeight = if (row.tool) dp(48) else 0
        holder.card.contentDescription = if (row.tool && !isExpanded) "${row.role}，${context.getString(R.string.chat_tool_collapsed)}" else null
        val toggle = if (row.tool) View.OnClickListener {
            if (!expanded.add(row.id)) expanded.remove(row.id)
            while (expanded.size > EventReducer.MAX_ROWS) expanded.remove(expanded.first())
            val index = currentList.indexOfFirst { it.id == row.id }
            if (index >= 0) notifyItemChanged(index)
        } else null
        holder.card.setOnClickListener(toggle)
        holder.label.setOnClickListener(toggle)
        holder.card.isFocusable = row.tool
        holder.label.isFocusable = false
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
