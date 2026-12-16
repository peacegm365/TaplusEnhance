package com.taplus.enhance.popup

import android.content.Context
import android.widget.ImageView
import java.io.InputStream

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

}
