package io.github.geliya23.pipocket

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json

/** Reading-first native transcript. Only authored user text gets a bubble; answers are not cards. */
class ChatAdapter(
    imageLoader: suspend (MediaRef) -> ByteArray = { throw IllegalStateException("图片加载不可用") }
) : ListAdapter<ChatRow, ChatAdapter.Holder>(object : DiffUtil.ItemCallback<ChatRow>() {
    override fun areItemsTheSame(a: ChatRow, b: ChatRow) = a.id == b.id
    override fun areContentsTheSame(a: ChatRow, b: ChatRow) = a == b
}) {
    // Local UI geometry; palette and semantic colours remain the shared native resources.
    private object Geometry {
        const val TOUCH = 48
        const val USER_RADIUS = 24
        const val WELL_RADIUS = 12
        const val USER_INSET = 32
        const val BODY_SP = 17f
        const val USER_SP = 16f
        const val CODE_SP = 15f
        const val NOTE_SP = 12f
    }
    private val expanded = linkedSetOf<String>()
    private val thinkingExpanded = linkedSetOf<String>()
    private val resultExpanded = linkedSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val media = NativeMediaRenderer(imageLoader)
    private val links = NativeLinkHandler()
    private val holders = mutableSetOf<Holder>()
    private val json = Json { prettyPrint = true }
    private var active = true
    private var closed = false

    // Keep the existing named views available to the Activity/tests; card is now an unstyled
    // content container (or the user's well), not a glass surface around every message.
    class Holder(
        val root: LinearLayout,
        val card: LinearLayout,
        val label: TextView,
        val thinking: TextView,
        val body: LinearLayout,
        val header: LinearLayout,
        val copy: TextView,
        val thoughtBody: TextView
    ) : RecyclerView.ViewHolder(root) {
        var generation = 0L
        val jobs = mutableListOf<Job>()
        val leases = mutableListOf<NativeMediaRenderer.Lease>()
        fun clear() {
            generation++
            jobs.forEach { it.cancel() }; jobs.clear()
            // Detach drawable references BEFORE releasing/recycling their leases.
            for (i in 0 until body.childCount) (body.getChildAt(i) as? ImageView)?.setImageDrawable(null)
            body.removeAllViews()
            thoughtBody.text = ""
            leases.forEach { it.release() }; leases.clear()
        }
    }
    fun pause() {
        active = false; links.enabled = false; links.dismiss()
        holders.forEach { it.clear() }; media.clear()
    }
    fun resume() {
        if (closed) return
        if (!active) { active = true; links.enabled = true; notifyDataSetChanged() }
    }
    fun close() {
        if (closed) return
        pause(); closed = true; scope.cancel(); media.close(); holders.clear()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val context = parent.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
        fun note() = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Geometry.NOTE_SP)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(ContextCompat.getColor(context, R.color.native_ink_secondary))
            includeFontPadding = false
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, dp(4), 0, dp(12))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Geometry.TOUCH)
        }
        val label = note().apply {
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val copy = note().apply {
            text = "复制"; gravity = Gravity.CENTER
            minWidth = dp(Geometry.TOUCH); minHeight = dp(Geometry.TOUCH)
            setPadding(dp(8), 0, dp(8), 0)
            isFocusable = true
        }
        header.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(copy, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val card = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val thinking = note().apply {
            minHeight = dp(Geometry.TOUCH); gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
        }
        val thoughtBody = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Geometry.USER_SP)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(ContextCompat.getColor(context, R.color.native_ink_secondary))
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, 0, 0, dp(12))
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        card.addView(thinking); card.addView(thoughtBody); card.addView(body)
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(card)
        return Holder(root, card, label, thinking, body, header, copy, thoughtBody)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holders.add(holder); holder.clear()
        val row = getItem(position)
        val context = holder.itemView.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
        fun color(id: Int) = ContextCompat.getColor(context, id)
        fun well(radius: Int) = GradientDrawable().apply {
            setColor(color(R.color.native_well)); cornerRadius = dp(radius).toFloat()
        }
        val isUser = row.role == "user" && !row.tool
        val isExpanded = row.id in expanded
        val thoughtOpen = row.id in thinkingExpanded
        holder.card.layoutParams = LinearLayout.LayoutParams(
            if (isUser) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = if (isUser) Gravity.END else Gravity.START
            marginStart = if (isUser) dp(Geometry.USER_INSET) else 0
        }
        holder.card.background = if (isUser) well(Geometry.USER_RADIUS) else null
        holder.card.setPadding(if (isUser) dp(16) else 0, if (isUser) dp(10) else 0,
            if (isUser) dp(16) else 0, if (isUser) dp(14) else 0)
        holder.card.minimumHeight = 0
        holder.card.setOnClickListener(null)
        holder.card.isFocusable = false
        holder.header.background = if (row.tool) well(Geometry.WELL_RADIUS) else null
        holder.header.setPadding(if (row.tool) dp(12) else 0, 0, 0, 0)
        holder.header.gravity = Gravity.CENTER_VERTICAL or if (isUser) Gravity.END else Gravity.START
        holder.label.layoutParams = LinearLayout.LayoutParams(
            if (isUser) ViewGroup.LayoutParams.WRAP_CONTENT else 0,
            ViewGroup.LayoutParams.WRAP_CONTENT, if (isUser) 0f else 1f
        )
        holder.label.text = when {
            row.tool -> "${if (isExpanded) "▾" else "▸"} ${row.role} · ${when { row.running -> "执行中"; row.isError -> "执行失败"; else -> "执行完成" }}${row.durationMs?.let { " · ${it}ms" }.orEmpty()}"
            isUser -> context.getString(R.string.chat_role_user)
            row.role == "assistant" -> context.getString(R.string.chat_role_assistant)
            row.role == "system" -> context.getString(R.string.chat_role_system)
            else -> row.role
        }
        holder.label.setTextColor(color(if (row.isError) R.color.native_error else R.color.native_ink_secondary))
        holder.label.minHeight = if (row.tool) dp(Geometry.TOUCH) else 0
        val toolToggle = if (row.tool) View.OnClickListener {
            if (active && !closed) { toggle(expanded, row.id); rebind(row.id) }
        } else null
        holder.header.setOnClickListener(toolToggle); holder.label.setOnClickListener(toolToggle)
        holder.header.isFocusable = row.tool
        holder.label.isFocusable = false
        holder.header.contentDescription = if (row.tool) {
            "${row.role}，${when { row.running -> "执行中"; row.isError -> "执行失败"; else -> "执行完成" }}，${if (isExpanded) "收起参数和结果" else context.getString(R.string.chat_tool_collapsed)}"
        } else null
        holder.copy.contentDescription = if (row.tool) "复制 ${row.role} 参数和结果文本（不含图片）" else "复制消息文本（不含图片）"
        holder.copy.isEnabled = active && !closed
        val copyText = View.OnClickListener {
            if (active && !closed) {
                val copy = buildString {
                    if (row.tool && row.args != null) append("参数\n${pretty(row.args)}\n\n")
                    if (row.blocks.isEmpty()) append(row.text) else append(row.blocks.filter {
                        it.type != "thinking" || thoughtOpen
                    }.joinToString("\n") { if (it.type == "image") "【图片】" else it.text })
                    row.errorMessage?.takeIf { !contains(it) }?.let { append("\n$it") }
                    // Raw results are already bounded/sanitized at the protocol boundary. Keep
                    // their complete retained metadata inspectable/copyable, not only a preview.
                    if (row.tool && row.result != null) append("\n\n结果 JSON\n${pretty(row.result)}")
                }
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("对话文本（不含图片）", copy))
                android.widget.Toast.makeText(context, "已复制文本（不含图片）", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        holder.copy.setOnClickListener(copyText)
        // Preserve the existing label long-press shortcut as well as the discoverable action.
        holder.label.setOnLongClickListener {
            if (!active || closed) false else { copyText.onClick(it); true }
        }
        val thought = row.blocks.filter { it.type == "thinking" }.joinToString("\n") { it.text }
        val showThought = thought.isNotBlank() && (!row.tool || isExpanded)
        holder.thinking.visibility = if (showThought) View.VISIBLE else View.GONE
        holder.thinking.text = if (thoughtOpen) "思考过程 · 收起 ▾" else "思考过程 · 展开 ▸"
        holder.thinking.contentDescription = if (thoughtOpen) "收起思考过程" else "展开思考过程"
        holder.thinking.setOnClickListener {
            if (active && !closed) { toggle(thinkingExpanded, row.id); rebind(row.id) }
        }
        holder.thoughtBody.visibility = if (showThought && thoughtOpen && active && !closed) View.VISIBLE else View.GONE
        if (showThought && thoughtOpen && active && !closed) holder.thoughtBody.text = thought
        holder.body.visibility = if (row.tool && !isExpanded) View.GONE else View.VISIBLE
        holder.card.visibility = if (row.tool && !isExpanded) View.GONE else View.VISIBLE
        if (!active || closed || row.tool && !isExpanded) return
        val generation = holder.generation
        fun valid() = active && !closed && generation == holder.generation
        fun textView(source: CharSequence, code: Boolean = false, error: Boolean = false) = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (code) Geometry.CODE_SP else if (isUser) Geometry.USER_SP else Geometry.BODY_SP)
            typeface = if (code) Typeface.MONOSPACE else Typeface.create("sans-serif", Typeface.NORMAL)
            setLineSpacing(dp(if (code) 3 else 4).toFloat(), 1f)
            setTextColor(color(if (error) R.color.native_error else R.color.native_ink))
            includeFontPadding = false
            text = source
            setTextIsSelectable(true); movementMethod = SelectableLinkMovementMethod
        }
        fun codeView(document: MarkdownDocument): View {
            val code = textView(NativeMarkdownRenderer.render(document, context, links::open), code = true).apply {
                setPadding(dp(12), dp(12), dp(12), dp(12))
                // Do not reflow indentation/long lines to the narrow phone viewport.
                setHorizontallyScrolling(true)
            }
            return HorizontalScrollView(context).apply {
                background = well(Geometry.WELL_RADIUS)
                isFillViewport = true
                isHorizontalScrollBarEnabled = true
                addView(code, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                contentDescription = "代码，可横向滚动、选择和复制"
            }
        }
        fun addCaption(title: String) {
            holder.body.addView(TextView(context).apply {
                text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, Geometry.NOTE_SP)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(color(R.color.native_ink_secondary)); setPadding(0, dp(12), 0, dp(8))
            })
        }
        fun addText(source: String, code: Boolean = false, error: Boolean = false) {
            if (source.isBlank()) return
            val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val placeholder = textView(source, code, error)
            container.addView(placeholder)
            holder.body.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
            holder.jobs += scope.launch {
                try {
                    val document = withContext(Dispatchers.Default) {
                        if (code) MarkdownDocument(source, listOf(MarkdownMark(0, source.length, "codeblock"))) else MarkdownParser.parse(source)
                    }
                    if (valid()) {
                        container.removeAllViews()
                        for ((section, isCode) in sections(document)) {
                            val view = if (isCode) codeView(section) else textView(NativeMarkdownRenderer.render(section, context, links::open), error = error)
                            container.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                if (container.childCount > 0) topMargin = dp(10)
                            })
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (valid()) {
                        container.removeAllViews()
                        placeholder.text = source
                        container.addView(placeholder)
                    }
                }
            }
        }
        fun addImage(block: ContentBlock) {
            val status = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, Geometry.NOTE_SP)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(color(R.color.native_ink_secondary)); setPadding(0, dp(8), 0, dp(4))
            }
            holder.body.addView(status)
            val ref = block.image
            if (ref == null) {
                status.text = when (block.mediaUnavailable) {
                    "expired" -> "图片已过期"
                    "image_too_large" -> "图片过大，无法显示"
                    "unsupported_mime" -> "不支持的图片格式"
                    "record_image_limit", "media_quota" -> "图片超出显示额度"
                    else -> "图片不可用"
                }
                return
            }
            status.text = "图片加载中…"
            val image = ImageView(context).apply {
                adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
                maxHeight = dp(360); contentDescription = "对话图片"; visibility = View.GONE
            }
            holder.body.addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (!holder.itemView.isAttachedToWindow) return // onViewAttached rebinds; no prefetch in background.
            holder.jobs += scope.launch {
                var lease: NativeMediaRenderer.Lease? = null
                try {
                    val loaded = media.acquire(ref)
                    lease = loaded
                    if (valid()) {
                        holder.leases += loaded
                        image.setImageBitmap(loaded.bitmap); image.visibility = View.VISIBLE
                        status.text = "图片 · ${(ref.size + 1023) / 1024} KB"
                        lease = null // Holder owns the lease now.
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (valid()) status.text = "图片暂时无法加载" }
                catch (_: OutOfMemoryError) { if (valid()) status.text = "图片超出可用内存" }
                finally { lease?.release() }
            }
        }
        if (row.tool && row.args != null) { addCaption("参数"); addText(pretty(row.args), code = true) }
        if (row.tool && (row.text.isNotBlank() || row.blocks.isNotEmpty())) addCaption("结果")
        if (row.blocks.isEmpty()) addText(row.text) else {
            val batch = StringBuilder()
            fun flush() { addText(batch.toString()); batch.clear() }
            for (block in row.blocks) when (block.type) {
                "thinking" -> Unit
                "image" -> { flush(); addImage(block) }
                "toolCall" -> { flush(); addCaption("工具调用"); addText(block.text, code = true) }
                else -> { if (batch.isNotEmpty()) batch.append('\n'); batch.append(block.text) }
            }
            flush()
        }
        row.errorMessage?.takeIf { !row.text.contains(it) }?.let { addText(it, error = true) }
        if (row.tool && row.result != null) {
            val resultOpen = row.id in resultExpanded
            holder.body.addView(TextView(context).apply {
                text = if (resultOpen) "结果 JSON · 收起 ▾" else "结果 JSON · 展开 ▸"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, Geometry.NOTE_SP)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(color(R.color.native_ink_secondary))
                minHeight = dp(Geometry.TOUCH); gravity = Gravity.CENTER_VERTICAL; isFocusable = true
                setOnClickListener {
                    if (active && !closed) { toggle(resultExpanded, row.id); rebind(row.id) }
                }
            })
            if (resultOpen) addText(pretty(row.result), code = true)
        }
    }
    /** Separate fenced blocks so their complete lines can scroll without shrinking prose. */
    private fun sections(document: MarkdownDocument): List<Pair<MarkdownDocument, Boolean>> {
        val parts = mutableListOf<Pair<MarkdownDocument, Boolean>>()
        fun add(start: Int, end: Int, code: Boolean) {
            if (end <= start) return
            val source = document.text.substring(start, end)
            if (source.isBlank() && !code) return
            val marks = document.marks.mapNotNull { mark ->
                val from = maxOf(start, mark.start); val to = minOf(end, mark.end)
                if (to > from) mark.copy(start = from - start, end = to - start) else null
            }
            parts += MarkdownDocument(source, marks) to code
        }
        var at = 0
        for (mark in document.marks.filter { it.kind == "codeblock" }.sortedBy { it.start }) {
            if (mark.start < at) continue
            // Parser paragraph separators are layout spacing, not blank lines around a code well.
            var end = mark.start
            while (end > at && document.text[end - 1] == '\n') end--
            add(at, end, false)
            add(mark.start, mark.end, true)
            at = mark.end
            while (at < document.text.length && document.text[at] == '\n') at++
        }
        add(at, document.text.length, false)
        return parts
    }
    private fun pretty(value: kotlinx.serialization.json.JsonObject) = json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), value)
    private fun toggle(set: LinkedHashSet<String>, id: String) {
        if (!set.add(id)) set.remove(id)
        while (set.size > EventReducer.MAX_ROWS) set.remove(set.first())
    }
    private fun rebind(id: String) { val index = currentList.indexOfFirst { it.id == id }; if (index >= 0) notifyItemChanged(index) }
    override fun onViewAttachedToWindow(holder: Holder) {
        super.onViewAttachedToWindow(holder)
        val position = holder.bindingAdapterPosition
        if (position != RecyclerView.NO_POSITION) onBindViewHolder(holder, position)
    }
    override fun onViewDetachedFromWindow(holder: Holder) { holder.clear(); holders.remove(holder); super.onViewDetachedFromWindow(holder) }
    override fun onViewRecycled(holder: Holder) { holder.clear(); holders.remove(holder); super.onViewRecycled(holder) }
    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        holders.forEach { it.clear() }; holders.clear(); media.clear(); links.dismiss()
        super.onDetachedFromRecyclerView(recyclerView)
    }
}
