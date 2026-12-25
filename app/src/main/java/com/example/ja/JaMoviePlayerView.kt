package com.example.ja

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import org.xmlpull.v1.XmlPullParser

/** Keeps the centered time label attached to Media3's moving progress track. */
class JaMovieTimeLabel @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    private var progress: View? = null
    private val followProgress = ViewTreeObserver.OnPreDrawListener {
        progress?.let { track ->
            val gap = 8f * resources.displayMetrics.density
            val offset = track.bottom + track.translationY - gap - bottom
            if (translationY != offset) translationY = offset
        }
        true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        progress = (parent as? ViewGroup)?.findViewById<View>(androidx.media3.ui.R.id.exo_progress)
        viewTreeObserver.addOnPreDrawListener(followProgress)
    }

    override fun onDetachedFromWindow() {
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(followProgress)
        progress = null
        super.onDetachedFromWindow()
    }
}

/** Pass the same controller attributes to both native and diagnostic Exo views. */
internal inline fun <T> withJaMoviePlayerAttributes(
    context: Context, enabled: Boolean = true, create: (AttributeSet?) -> T
): T {
    if (!enabled) return create(null)
    val parser = context.resources.getLayout(R.layout.ja_movie_player_view)
    return try {
        while (parser.eventType != XmlPullParser.START_TAG && parser.eventType != XmlPullParser.END_DOCUMENT) {
            parser.next()
        }
        create(android.util.Xml.asAttributeSet(parser))
    } finally {
        parser.close()
    }
}
