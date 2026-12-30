// HyperHalo BuiltInRuleIcons (sednami/HyperHalo, GPL-3.0). See NOTICE.md.
// Adapted for Taplus: local RouteRule, no BigBang or transfer-station glyphs.
package com.taplus.enhance.halo

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.SystemClock

internal object HaloIcons {
    private val palettes = listOf(
        0xFF3B82F6.toInt() to 0xFF1D4ED8.toInt(),
        0xFF10B981.toInt() to 0xFF059669.toInt(),
        0xFFF59E0B.toInt() to 0xFFD97706.toInt(),
        0xFF8B5CF6.toInt() to 0xFF6D28D9.toInt(),
        0xFFEC4899.toInt() to 0xFFBE185D.toInt(),
        0xFF06B6D4.toInt() to 0xFF0284C7.toInt()
    )
    @Volatile private var browser: String? = null
    @Volatile private var browserAt = 0L

    fun defaultBrowser(ctx: Context): String {
        val now = SystemClock.uptimeMillis()
        val old = browser
        if (old != null && now - browserAt < 30_000L) return old
        val value = runCatching { UrlExtractor.resolveDefaultBrowserPackage(ctx) }.getOrNull().orEmpty()
        browser = value; browserAt = now
        return value
    }

    fun round(drawable: Drawable, size: Int): Bitmap = squircle(drawable, size, size * (11f / 46f))

    fun loadRoundedIcon(ctx: Context, rule: RouteRule, sizePx: Int): Bitmap {
        val size = sizePx.coerceAtLeast(1)
        val corner = size * (11f / 46f)
        fun app(pkg: String, vararg names: String): Drawable? {
            val list = listOf(pkg) + names.filter(String::isNotBlank)
            return list.distinct().firstNotNullOfOrNull { p ->
                runCatching { ctx.packageManager.getApplicationIcon(p) }.getOrNull()
            }
        }
        return when (rule.id) {
            "copy" -> drawCopyIcon(size, corner)
            "dial" -> {
                val drawable = runCatching {
                    ctx.packageManager.resolveActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:10086")), 0)?.loadIcon(ctx.packageManager)
                }.getOrNull() ?: app(rule.packageName)
                if (drawable != null) squircle(drawable, size, corner) else drawDial(size, corner)
            }
            "save_contact" -> drawSaveContact(size, corner)
            "browser" -> app(defaultBrowser(ctx))?.let { squircle(it, size, corner) } ?: drawBrowser(size, corner)
            "gallery" -> app(rule.packageName.ifBlank { "com.miui.gallery" }, "com.miui.gallery")
                ?.let { squircle(it, size, corner) } ?: drawGallery(size, corner)
            "calendar" -> app(rule.packageName, "com.android.calendar", "com.google.android.calendar")
                ?.let { squircle(it, size, corner) } ?: drawLetter(rule, size, corner)
            else -> app(rule.packageName)?.let { squircle(it, size, corner) } ?: drawLetter(rule, size, corner)
        }
    }

    fun copyIcon(size: Int, isDark: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val s = size.toFloat()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.WHITE else 0xFF141820.toInt()
            style = Paint.Style.STROKE
            strokeWidth = (s * 0.062f).coerceAtLeast(1.6f)
        }
        val corner = s * 0.075f
        val back = RectF(s * 0.28f, s * 0.18f, s * 0.68f, s * 0.63f)
        val front = RectF(s * 0.38f, s * 0.30f, s * 0.78f, s * 0.75f)
        val clip = Path().apply { addRoundRect(front, corner, corner, Path.Direction.CW) }
        canvas.save(); canvas.clipOutPath(clip)
        canvas.drawRoundRect(back, corner, corner, stroke); canvas.restore()
        canvas.drawRoundRect(front, corner, corner, stroke)
        return bitmap
    }

    private fun squircle(drawable: Drawable, size: Int, corner: Float): Bitmap {
        val src = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val srcCanvas = Canvas(src)
        drawable.setBounds(0, 0, size, size); drawable.draw(srcCanvas)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(out).drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), corner, corner,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            })
        src.recycle(); return out
    }

    private fun gradient(size: Int, corner: Float, from: Int, to: Int): Pair<Bitmap, Canvas> {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap); val s = size.toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, s, s), corner, corner,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, s, s, from, to, Shader.TileMode.CLAMP) })
        return bitmap to canvas
    }

    private fun drawCopyIcon(size: Int, corner: Float): Bitmap {
        val (bitmap, c) = gradient(size, corner, 0xFF0284C7.toInt(), 0xFF2563EB.toInt())
        val s = size.toFloat(); val rc = s * 0.09f; val sw = (s * 0.058f).coerceAtLeast(1.5f)
        val back = RectF(s * .24f, s * .22f, s * .62f, s * .66f)
        c.drawRoundRect(back, rc, rc, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x4DFFFFFF })
        c.drawRoundRect(back, rc, rc, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6FFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = sw })
        c.drawRoundRect(RectF(s * .38f, s * .34f, s * .76f, s * .78f), rc, rc,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        return bitmap
    }

    private fun drawBrowser(size: Int, corner: Float): Bitmap {
        val (bitmap, c) = gradient(size, corner, 0xFF2563EB.toInt(), 0xFF38BDF8.toInt())
        val s = size.toFloat(); val r = s * .30f; val m = s * .5f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = (s * .056f).coerceAtLeast(1.5f) }
        c.drawCircle(m, m, r, p); c.drawOval(RectF(m - r * .48f, m - r, m + r * .48f, m + r), p); c.drawLine(m - r, m, m + r, m, p)
        c.save(); c.clipPath(Path().apply { addCircle(m, m, r, Path.Direction.CW) })
        c.drawLine(m - r, m - r * .52f, m + r, m - r * .52f, p); c.drawLine(m - r, m + r * .52f, m + r, m + r * .52f, p); c.restore()
        return bitmap
    }

    private fun drawGallery(size: Int, corner: Float): Bitmap {
        val (bitmap, c) = gradient(size, corner, 0xFFFF6B4A.toInt(), 0xFFFF9F1C.toInt())
        val s = size.toFloat(); val r = RectF(s * .21f, s * .24f, s * .79f, s * .76f); val rc = s * .095f
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = (s * .055f).coerceAtLeast(1.5f) }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.save(); c.clipPath(Path().apply { addRoundRect(r, rc, rc, Path.Direction.CW) })
        c.drawCircle(s * .63f, s * .39f, s * .072f, fill)
        c.drawPath(Path().apply { moveTo(s * .44f, s * .76f); lineTo(s * .64f, s * .51f); lineTo(s * .82f, s * .76f); close() },
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFFFFFF.toInt() })
        c.drawPath(Path().apply { moveTo(s * .18f, s * .76f); lineTo(s * .42f, s * .46f); lineTo(s * .66f, s * .76f); close() }, fill)
        c.restore(); c.drawRoundRect(r, rc, rc, stroke)
        return bitmap
    }

    private fun drawDial(size: Int, corner: Float): Bitmap {
        val (bitmap, c) = gradient(size, corner, 0xFF22C55E.toInt(), 0xFF16A34A.toInt())
        val s = size.toFloat()
        val handset = Path().apply {
            moveTo(s * .30f, s * .25f); lineTo(s * .42f, s * .25f); lineTo(s * .47f, s * .39f); lineTo(s * .39f, s * .46f)
            quadTo(s * .44f, s * .56f, s * .54f, s * .61f); lineTo(s * .61f, s * .53f); lineTo(s * .75f, s * .58f); lineTo(s * .75f, s * .70f)
            quadTo(s * .75f, s * .76f, s * .68f, s * .76f); quadTo(s * .24f, s * .72f, s * .24f, s * .32f)
            quadTo(s * .24f, s * .25f, s * .30f, s * .25f); close()
        }
        c.drawPath(handset, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }); return bitmap
    }

    private fun drawSaveContact(size: Int, corner: Float): Bitmap {
        val (bitmap, c) = gradient(size, corner, 0xFFF59E0B.toInt(), 0xFFEA580C.toInt())
        val s = size.toFloat()
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = (s * .068f).coerceAtLeast(1.8f); strokeCap = Paint.Cap.ROUND }
        c.drawCircle(s * .42f, s * .36f, s * .125f, fill)
        c.drawPath(Path().apply { moveTo(s * .20f, s * .73f); quadTo(s * .20f, s * .54f, s * .42f, s * .54f); quadTo(s * .64f, s * .54f, s * .64f, s * .73f); close() }, fill)
        val x = s * .74f; val y = s * .42f; val r = s * .105f
        c.drawLine(x - r, y, x + r, y, stroke); c.drawLine(x, y - r, x, y + r, stroke); return bitmap
    }

    private fun drawLetter(rule: RouteRule, size: Int, corner: Float): Bitmap {
        val (from, to) = palettes[(rule.id.hashCode() and Int.MAX_VALUE) % palettes.size]
        val (bitmap, c) = gradient(size, corner, from, to)
        val s = size.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = s * .46f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER }
        val fm = p.fontMetrics
        c.drawText(rule.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?", s * .5f, s * .5f - (fm.ascent + fm.descent) * .5f, p)
        return bitmap
    }
}
