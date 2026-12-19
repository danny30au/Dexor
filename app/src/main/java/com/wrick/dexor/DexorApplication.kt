package com.wrick.dexor

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import coil.request.CachePolicy
import com.wrick.dexor.ui.util.AppIconFetcher
import com.wrick.dexor.ui.util.AppIconKeyer

class DexorApplication : Application(), ImageLoaderFactory {

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .components {
                add(AppIconKeyer())
                add(AppIconFetcher.Factory())
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            // AppIconManager manages dedicated flash icon caching directly
            .diskCachePolicy(CachePolicy.DISABLED)
            .crossfade(false)
            .respectCacheHeaders(false)
            .build()
    }
}
