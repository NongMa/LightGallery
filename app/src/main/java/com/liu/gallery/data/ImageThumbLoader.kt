package com.liu.gallery.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 图片缩略图加载器：系统取缩略图 + 内存 LRU 缓存。
 *
 * 和 [VideoThumbLoader] 同一思路：网格里图片缩略图也走“同步 LRU + 异步取图”两条路——
 * UI 首帧用 [peek] 直接同步命中已解码的位图，没命中才在 IO 线程取一次。
 * 这样滚回已经看过的位置时，位图当场显示，不会经过图片库的异步往返、
 * 也就不会出现“先空一帧再出图”的重新加载观感。
 *
 * 缓存键 = 条目 id + 修改时间 + 目标尺寸；条目被删除/改名时用 [evict] 精确清理。
 */
object ImageThumbLoader {

    // 用最大内存的 1/6 做图片缩略图缓存（图片数量远多于视频），单位 KB
    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6 / 1024).toInt().coerceAtLeast(8192)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1) / 1024
    }

    private fun keyOf(item: MediaItem, targetPx: Int): String =
        "${item.id}_${item.dateModifiedMillis}_$targetPx"

    /** 同步查内存 LRU（命中即返回，不触发解码）：供 UI 首帧直接出图 */
    fun peek(item: MediaItem, targetPx: Int): Bitmap? = cache.get(keyOf(item, targetPx))

    suspend fun load(context: Context, item: MediaItem, targetPx: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val key = keyOf(item, targetPx)
            cache.get(key) ?: fetch(context, item, targetPx)?.also { cache.put(key, it) }
        }

    private fun fetch(context: Context, item: MediaItem, targetPx: Int): Bitmap? {
        if (targetPx <= 0) return null
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                context.contentResolver.loadThumbnail(
                    item.uri, Size(targetPx, targetPx), null
                )
            } else {
                @Suppress("DEPRECATION")
                MediaStore.Images.Thumbnails.getThumbnail(
                    context.contentResolver,
                    item.id,
                    MediaStore.Images.Thumbnails.MINI_KIND,
                    null
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 条目被删除/改名后调用，避免脏缓存 */
    fun evict(item: MediaItem) {
        val prefix = "${item.id}_${item.dateModifiedMillis}_"
        val snapshot = cache.snapshot()
        if (snapshot.isNullOrEmpty()) return
        for (key in snapshot.keys) {
            if (key.startsWith(prefix)) cache.remove(key)
        }
    }

    /** 设置页“清理缓存”：整体清空内存缩略图缓存 */
    fun clear() = cache.evictAll()
}