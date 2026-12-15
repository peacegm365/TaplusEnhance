package com.taplus.enhance.popup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import com.taplus.inject.FrameEncoder
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/** Use the portal's own Lottie player for both QQ stickers and built-in guides. */
internal object LottieHost {
    fun read(context: Context, input: InputStream): Any {
        val factory = context.classLoader.loadClass("com.airbnb.lottie.LottieCompositionFactory")
        val result = factory.getMethod("fromJsonInputStreamSync", InputStream::class.java, String::class.java)
            .invoke(null, input, null)
        return requireNotNull(result.javaClass.getMethod("getValue").invoke(result))
    }

    fun create(context: Context, composition: Any, play: Boolean): ImageView {
        val type = composition.javaClass.classLoader.loadClass("com.airbnb.lottie.LottieAnimationView")
        val view = type.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
            .newInstance(context, null) as ImageView
        view.scaleType = ImageView.ScaleType.FIT_CENTER
        type.getMethod("setComposition", composition.javaClass).invoke(view, composition)
        if (play) {
            type.getMethod("setRepeatCount", Integer.TYPE).invoke(view, -1)
            type.getMethod("playAnimation").invoke(view)
        }
        return view
    }

    fun writeAnimation(context: Context, composition: Any, output: OutputStream, format: String) {
        val type = composition.javaClass
        val bounds = type.getMethod("getBounds").invoke(composition) as Rect
        val duration = (type.getMethod("getDuration").invoke(composition) as Number).toFloat()
        val frames = (type.getMethod("getDurationFrames").invoke(composition) as Number).toFloat()
        require(!bounds.isEmpty && duration.isFinite() && duration > 0 && frames.isFinite() && frames > 0)
        // Lottie multiplies JSON w/h by the system density when it constructs the composition.
        // Undo that display scaling before encoding each frame, keeping the existing size limit.
        val density = android.content.res.Resources.getSystem().displayMetrics.density
        val scale = minOf(1f / density, 1080f / maxOf(bounds.width(), bounds.height()))
        val width = (bounds.width() * scale).roundToInt().coerceAtLeast(1)
        val height = (bounds.height() * scale).roundToInt().coerceAtLeast(1)
        val count = minOf(frames, duration * 0.03f).roundToInt().coerceIn(2, 240)
        val cls = type.classLoader.loadClass("com.airbnb.lottie.LottieDrawable")
        val drawable = cls.getConstructor().newInstance() as Drawable
        // A View callback supplies the application context needed for embedded base64 assets.
        val owner = View(context)
        drawable.callback = owner
        cls.getMethod("setComposition", type).invoke(drawable, composition)
        val progress = cls.getMethod("setProgress", java.lang.Float.TYPE)
        drawable.setBounds(0, 0, width, height)
        val encoder = FrameEncoder.create(format, output, width, height, count)
        val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(frame)
            var time = 0
            for (index in 0 until count) {
                progress.invoke(drawable, index.toFloat() / count)
                frame.eraseColor(0)
                drawable.draw(canvas)
                val next = (duration * (index + 1) / count).roundToInt()
                encoder.add(frame, next - time)
                time = next
            }
        } finally {
            drawable.callback = null
            frame.recycle()
        }
    }
}
