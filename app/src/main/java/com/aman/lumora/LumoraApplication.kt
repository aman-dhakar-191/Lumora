package com.aman.lumora

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder

class LumoraApplication : Application(), ImageLoaderFactory {
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(MediaThumbnailFetcher.Factory())
                add(LocalTileFetcher.Factory())
                add(VideoFrameDecoder.Factory())
            }
            .build()
}
