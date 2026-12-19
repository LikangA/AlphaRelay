package com.alpharelay.camera

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 视频拉取缓存：把相机里的视频完整下载到手机，点开就能在 App 里播放。
 * 导出到相册仍然走 ImportService；这里只是给「预览播放」用。
 */
object VideoCache {

    private fun dir(context: Context): File =
        File(context.externalCacheDir ?: context.cacheDir, "videos").apply { mkdirs() }

    private fun fileFor(context: Context, f: CameraFile): File {
        val ext = f.name.substringAfterLast('.', "mp4").ifBlank { "mp4" }
        return File(dir(context), Thumbs.hashName(Thumbs.keyOf(f)) + "." + ext)
    }

    fun has(context: Context, f: CameraFile): Boolean {
        val file = fileFor(context, f)
        return file.exists() && file.length() > 0
    }

    /** 本地已有就直接返回；没有就从相机整份拉下来。失败返回 null。 */
    suspend fun ensure(context: Context, f: CameraFile): File? = withContext(Dispatchers.IO) {
        val target = fileFor(context, f)
        if (target.exists() && target.length() > 0) return@withContext target

        val parent = target.parentFile ?: context.cacheDir
        if (!parent.exists()) parent.mkdirs()
        val temp = File(parent, "tmp_${f.handle}.bin")

        if (!CameraHub.download(f, temp)) {
            runCatching { temp.delete() }
            return@withContext null
        }
        var ok = false
        try {
            if (target.exists()) target.delete()
            ok = temp.renameTo(target)
        } catch (e: Exception) {
            Diag.error("video", "保存视频缓存失败 ${f.name}", e)
        }
        runCatching { temp.delete() }
        if (ok && target.exists() && target.length() > 0) target else null
    }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { runCatching { it.delete() } }
    }
}
