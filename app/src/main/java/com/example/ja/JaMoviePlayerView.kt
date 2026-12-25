package com.example.ja

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import org.xmlpull.v1.XmlPullParser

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
