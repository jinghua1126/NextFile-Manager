package com.nextfile.manager.util

import android.os.Build
import coil.ImageLoader

/**
 * Registers the animated-picture decoders on a Coil loader.
 *
 * Coil's core artifact deliberately leaves GIF and animated WebP out; without
 * a decoder the loader reads the first frame and draws it, so every animated
 * picture in the gallery looked like a still photo. The decoders live in
 * `coil-gif` (a ~100 KB dependency) and have to be registered explicitly on
 * every loader the app builds — the singleton one behind `AsyncImage` and the
 * two network loaders in [com.nextfile.manager.net.NetImageLoader].
 *
 * `ImageDecoderDecoder` (API 28+) covers GIF and animated WebP in a single
 * code path; older devices get the GIF-only decoder.
 */
object AnimatedImages {

    fun configure(builder: ImageLoader.Builder): ImageLoader.Builder = builder.components {
        if (Build.VERSION.SDK_INT >= 28) {
            add(coil.decode.ImageDecoderDecoder.Factory())
        } else {
            add(coil.decode.GifDecoder.Factory())
        }
    }

    /** The process-wide loader, used by every plain `AsyncImage` call. */
    fun defaultLoader(context: android.content.Context): ImageLoader =
        configure(ImageLoader.Builder(context.applicationContext)).build()
}
