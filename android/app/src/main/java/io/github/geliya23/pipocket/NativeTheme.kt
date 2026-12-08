package io.github.geliya23.pipocket

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.content.ContextCompat

/** Small, allocation-bounded native materials. Geometry/colours live in native_tokens.xml.
 * No screenshot blur or offscreen bitmap: Android Views use the spec's translucent fallback.
 */
object NativeTheme {
    fun glass(context: Context, radius: Int = R.dimen.native_radius_panel, clear: Boolean = false): Drawable =
        Glass(context, radius, clear)

    fun atmosphere(context: Context): Drawable = Atmosphere(context)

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
        override fun draw(canvas: Canvas) {
            val b = bounds
            paint.shader = null; paint.color = canvasColor
            canvas.drawRect(b, paint)
            paint.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.top + height,
                mist, canvasColor, Shader.TileMode.CLAMP)
            canvas.drawRect(b, paint)
            paint.shader = RadialGradient(b.left + b.width() * .92f, b.top + glowY,
                radius, glow, glow and 0x00ffffff, Shader.TileMode.CLAMP)
            canvas.drawRect(b, paint)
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
        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            rect.inset(rimWidth / 2, rimWidth / 2)
            val r = radius.coerceAtMost(rect.height() / 2)
            paint.style = Paint.Style.FILL; paint.shader = null; paint.color = fill
            paint.setShadowLayer(shadowRadius, 0f, shadowY, shadow)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.clearShadowLayer()
            paint.style = Paint.Style.STROKE; paint.strokeWidth = rimWidth
            paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, rim, rimBottom, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null; paint.style = Paint.Style.FILL
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
