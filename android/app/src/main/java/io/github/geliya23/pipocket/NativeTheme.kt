package io.github.geliya23.pipocket

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import androidx.core.content.ContextCompat

/** Small, allocation-bounded native materials. Geometry/colours live in native_tokens.xml.
 * No screenshot blur or offscreen bitmap: Android Views use the spec's translucent fallback.
 */
object NativeTheme {
    fun glass(context: Context, radius: Int = R.dimen.native_radius_panel, clear: Boolean = false): Drawable =
        Glass(context, radius, clear)

    fun atmosphere(context: Context): Drawable = Atmosphere(context)

    /** A dialog owns a separate window. Without compositor blur, translucent glass alone
     * exposes sharp text from the activity below, so back it with an opaque rounded canvas.
     */
    fun sheet(context: Context): Drawable = LayerDrawable(arrayOf(
        GradientDrawable().apply {
            setColor(ContextCompat.getColor(context, R.color.native_canvas))
            cornerRadius = context.resources.getDimension(R.dimen.native_radius_hero)
        },
        glass(context, R.dimen.native_radius_hero)
    ))

    fun panel(view: View, radius: Int = R.dimen.native_radius_panel, clear: Boolean = false) {
        view.background = glass(view.context, radius, clear)
        view.clipToOutline = false
    }

    private class Atmosphere(context: Context) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val canvasColor = ContextCompat.getColor(context, R.color.native_canvas)
        private val mist = ContextCompat.getColor(context, R.color.native_mist)
        private val glow = ContextCompat.getColor(context, R.color.native_atmosphere_glow)
        private val height = context.resources.getDimension(R.dimen.native_atmosphere_height)
        private val radius = context.resources.getDimension(R.dimen.native_glow_radius)
        private val glowY = context.resources.getDimension(R.dimen.native_glow_y)
        private var mistShader: Shader? = null
        private var glowShader: Shader? = null
        override fun onBoundsChange(bounds: Rect) {
            mistShader = LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.top + height,
                mist, canvasColor, Shader.TileMode.CLAMP)
            glowShader = RadialGradient(bounds.left + bounds.width() * .92f, bounds.top + glowY,
                radius, glow, glow and 0x00ffffff, Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) {
            paint.shader = null; paint.color = canvasColor
            canvas.drawRect(bounds, paint)
            paint.shader = mistShader
            canvas.drawRect(bounds, paint)
            paint.shader = glowShader
            canvas.drawRect(bounds, paint)
            paint.shader = null
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.OPAQUE
    }

    private class Glass(context: Context, radiusRes: Int, clear: Boolean) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val radius = context.resources.getDimension(radiusRes)
        private val fill = ContextCompat.getColor(context, if (clear) R.color.native_glass_clear else R.color.native_glass)
        private val rim = ContextCompat.getColor(context, R.color.native_rim)
        private val rimBottom = ContextCompat.getColor(context, R.color.native_rim_bottom)
        private val rimWidth = context.resources.getDimension(R.dimen.native_rim_width)
        private val shadow = ContextCompat.getColor(context, R.color.native_shadow)
        private val shadowRadius = context.resources.getDimension(R.dimen.native_shadow_radius)
        private val shadowY = context.resources.getDimension(R.dimen.native_shadow_y)
        private var rimShader: Shader? = null
        override fun onBoundsChange(bounds: Rect) {
            rect.set(bounds)
            rect.inset(rimWidth / 2, rimWidth / 2)
            rimShader = LinearGradient(0f, rect.top, 0f, rect.bottom, rim, rimBottom, Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) {
            val r = radius.coerceAtMost(rect.height() / 2)
            paint.style = Paint.Style.FILL; paint.shader = null; paint.color = fill
            paint.setShadowLayer(shadowRadius, 0f, shadowY, shadow)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.clearShadowLayer()
            paint.style = Paint.Style.STROKE; paint.strokeWidth = rimWidth
            paint.shader = rimShader
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null; paint.style = Paint.Style.FILL
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
