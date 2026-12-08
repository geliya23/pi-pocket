package io.github.geliya23.pipocket

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*

class ChatAdapter(
    imageLoader: suspend (MediaRef) -> ByteArray = { throw IllegalStateException("图片加载不可用") }
) : ListAdapter<ChatRow, ChatAdapter.Holder>(object : DiffUtil.ItemCallback<ChatRow>() {
    override fun areItemsTheSame(a: ChatRow, b: ChatRow) = a.id == b.id
    override fun areContentsTheSame(a: ChatRow, b: ChatRow) = a == b
}) {
    private val expanded = linkedSetOf<String>()
    private val thinkingExpanded = linkedSetOf<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val media = NativeMediaRenderer(imageLoader)
    private val links = NativeLinkHandler()
    private val holders = mutableSetOf<Holder>()
    private var active = true
    private var closed = false
    class Holder(val root: LinearLayout, val card: LinearLayout, val label: TextView, val thinking: TextView, val body: LinearLayout) : RecyclerView.ViewHolder(root) {
        var generation = 0L
        val jobs = mutableListOf<Job>()
        val leases = mutableListOf<NativeMediaRenderer.Lease>()
        fun clear() {
            generation++
            jobs.forEach { it.cancel() }; jobs.clear()
            // Detach drawable references BEFORE releasing/recycling their leases.
            for (i in 0 until body.childCount) (body.getChildAt(i) as? ImageView)?.setImageDrawable(null)
            body.removeAllViews()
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
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false; clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            val halfGap = context.resources.getDimensionPixelSize(R.dimen.native_panel_gap) / 2
            setPadding(0, halfGap, 0, halfGap)
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.native_panel_pad)
            setPadding(pad, pad, pad, pad)
        }
        val label = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.native_type_note))
            typeface = Typeface.create("sans-serif", Typeface.BOLD); letterSpacing = 0f
        }
        val thinking = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.native_type_note))
            typeface = Typeface.DEFAULT
            setPadding(0, dp(8), 0, dp(4)); minHeight = dp(48)
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        card.addView(label); card.addView(thinking); card.addView(body)
        root.addView(card)
        return Holder(root, card, label, thinking, body)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holders.add(holder); holder.clear()
        val row = getItem(position)
        val context = holder.itemView.context
        fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
        fun color(id: Int) = ContextCompat.getColor(context, id)
        val isUser = row.role == "user"
        val isExpanded = row.id in expanded
        val horizontalMargin = if (row.tool) 0 else dp(24)
        holder.card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (isUser) Gravity.END else Gravity.START
            marginStart = if (isUser) horizontalMargin else 0; marginEnd = if (isUser) 0 else horizontalMargin
        }
        holder.card.background = NativeTheme.glass(context,
            radius = if (row.tool) R.dimen.native_radius_tile else R.dimen.native_radius_panel)
        holder.label.text = when {
            row.tool -> "${when { row.running -> "◌"; row.isError -> "✕"; else -> "✓" }} ${row.role} · ${when { row.running -> "执行中"; row.isError -> "执行失败"; else -> "执行完成" }}${row.durationMs?.let { " · ${it}ms" }.orEmpty()} · ${if (isExpanded) "收起" else "展开"}"
            isUser -> context.getString(R.string.chat_role_user)
            row.role == "assistant" -> context.getString(R.string.chat_role_assistant)
            row.role == "system" -> context.getString(R.string.chat_role_system)
            else -> row.role
        }
        holder.label.setTextColor(color(R.color.native_ink_secondary))
        val thought = row.blocks.filter { it.type == "thinking" }.joinToString("\n") { it.text }
        holder.thinking.visibility = if (thought.isNotBlank()) View.VISIBLE else View.GONE
        holder.thinking.setTextColor(color(R.color.native_ink_secondary))
        val thoughtOpen = row.id in thinkingExpanded
        holder.thinking.text = if (thoughtOpen) "思考过程 · 点此收起\n$thought" else "思考过程 · 点此展开"
        holder.thinking.setOnClickListener {
            if (!thinkingExpanded.add(row.id)) thinkingExpanded.remove(row.id)
            while (thinkingExpanded.size > EventReducer.MAX_ROWS) thinkingExpanded.remove(thinkingExpanded.first())
            rebind(row.id)
        }
        holder.body.visibility = if (row.tool && !isExpanded) View.GONE else View.VISIBLE
        holder.card.minimumHeight = if (row.tool) dp(48) else 0
        holder.card.contentDescription = if (row.tool && !isExpanded) "${row.role}，${context.getString(R.string.chat_tool_collapsed)}" else null
        val toggle = if (row.tool) View.OnClickListener {
            if (!expanded.add(row.id)) expanded.remove(row.id)
            while (expanded.size > EventReducer.MAX_ROWS) expanded.remove(expanded.first())
            rebind(row.id)
        } else null
        holder.card.setOnClickListener(toggle); holder.label.setOnClickListener(toggle)
        // A row-level copy fallback also works across native image/text segment boundaries.
        holder.label.setOnLongClickListener {
            if (!active || closed) false else {
                val copy = buildString {
                    if (row.tool && row.args != null) append("参数\n${row.args}\n\n")
                    if (row.blocks.isEmpty()) append(row.text) else append(row.blocks.filter {
                        it.type != "thinking" || thoughtOpen
                    }.joinToString("\n") { if (it.type == "image") "【图片】" else it.text })
                }.take(EventReducer.MAX_TEXT)
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("对话文本（不含图片）", copy))
                android.widget.Toast.makeText(context, "已复制文本（不含图片）", android.widget.Toast.LENGTH_SHORT).show()
                true
            }
        }
        holder.card.isFocusable = row.tool; holder.label.isFocusable = false
        if (!active || closed || row.tool && !isExpanded) return
        val generation = holder.generation
        fun valid() = active && !closed && generation == holder.generation
        fun addText(source: String, code: Boolean = false) {
            val safeSource = source.take(EventReducer.MAX_TEXT)
            if (safeSource.isBlank()) return
            val view = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.native_type_body))
                typeface = Typeface.DEFAULT
                setLineSpacing(dp(4).toFloat(), 1f); setPadding(0, dp(8), 0, 0)
                setTextColor(color(R.color.native_ink)); text = safeSource
                setTextIsSelectable(true); movementMethod = SelectableLinkMovementMethod
            }
            holder.body.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            holder.jobs += scope.launch {
                try {
                    val document = withContext(Dispatchers.Default) {
                        if (code) MarkdownDocument(safeSource, listOf(MarkdownMark(0, safeSource.length, "codeblock"))) else MarkdownParser.parse(safeSource)
                    }
                    if (valid()) view.text = NativeMarkdownRenderer.render(document, context, links::open)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (valid()) view.text = safeSource }
            }
        }
        fun addImage(block: ContentBlock) {
            val status = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.native_type_note))
                typeface = Typeface.DEFAULT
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
        if (row.tool && row.args != null) addText("参数\n${row.args}", code = true)
        if (row.blocks.isEmpty()) addText(row.text) else {
            val batch = StringBuilder()
            fun flush() { addText(batch.toString()); batch.clear() }
            for (block in row.blocks) when (block.type) {
                "thinking" -> Unit
                "image" -> { flush(); addImage(block) }
                "toolCall" -> { flush(); addText("工具调用\n${block.text}", code = true) }
                else -> { if (batch.isNotEmpty()) batch.append('\n'); batch.append(block.text) }
            }
            flush()
        }
        row.errorMessage?.takeIf { !row.text.contains(it) }?.let { addText(it) }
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
