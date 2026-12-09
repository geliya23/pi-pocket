package io.github.geliya23.pipocket

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat

/** Small native view vocabulary. Screen structure, not glass containers, carries hierarchy. */
class PocketUi(val context: Context) {
    fun dp(n: Int) = (n * context.resources.displayMetrics.density + .5f).toInt()
    fun color(id: Int) = ContextCompat.getColor(context, id)
    fun shape(fill: Int = R.color.native_well, radius: Int = 16) = GradientDrawable().apply {
        setColor(color(fill)); cornerRadius = dp(radius).toFloat()
    }
    fun text(value: String = "", size: Float = 16f, muted: Boolean = false, bold: Boolean = false) = TextView(context).apply {
        text = value; textSize = size
        setTextColor(color(if (muted) R.color.native_ink_secondary else R.color.native_ink))
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(), 1f)
    }
    fun column(padding: Int = 20) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(padding), dp(12), dp(padding), dp(20))
    }
    fun button(label: String, primary: Boolean = false, click: () -> Unit) = AppCompatButton(context).apply {
        text = label; textSize = 16f; isAllCaps = false; minHeight = dp(48); minimumHeight = dp(48); minWidth = 0
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        backgroundTintList = null
        background = shape(if (primary) R.color.native_glow else R.color.native_well, 24)
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(color(R.color.native_ink_tertiary), color(if (primary) R.color.native_on_glow else R.color.native_ink))))
        setPadding(dp(16), dp(10), dp(16), dp(10)); setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }
    fun field(label: String, value: String = "", secret: Boolean = false, hint: String = ""): LinearLayout {
        return column(0).apply {
            addView(text(label, 14f, muted = true, bold = true))
            addView(EditText(context).apply {
                tag = "field"; contentDescription = label; this.hint = hint; setText(value); textSize = 17f
                setTextColor(color(R.color.native_ink)); setHintTextColor(color(R.color.native_ink_secondary))
                isSingleLine = true
                inputType = if (secret) android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                background = shape(); setPadding(dp(14),dp(12),dp(14),dp(12)); minHeight = dp(54)
                if (secret) { isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS }
            }, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
        }
    }
    fun row(title: String, detail: String = "", click: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(64); setPadding(dp(4),dp(12),dp(4),dp(12))
        val words = column(0).apply { setPadding(0,0,dp(12),0); addView(text(title,17f))
            if (detail.isNotBlank()) addView(text(detail,14f,muted=true).apply { setPadding(0,dp(4),0,0) }) }
        addView(words, LinearLayout.LayoutParams(0,-2,1f)); addView(text("›",24f,muted=true))
        isClickable=true; isFocusable=true; contentDescription = listOf(title,detail).filter(String::isNotBlank).joinToString("，")
        setOnClickListener { click() }
    }
    fun scroll(content: View) = ScrollView(context).apply { isFillViewport = false; addView(content); clipToPadding=false }
    fun divider() = View(context).apply { setBackgroundColor(color(R.color.native_hairline)); layoutParams = LinearLayout.LayoutParams(-1,dp(1)) }
}
