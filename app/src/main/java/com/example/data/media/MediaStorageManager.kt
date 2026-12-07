package com.example.data.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.example.core.model.MediaType
import com.example.core.util.IdGenerator
import com.example.domain.model.MediaAsset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Handles reliable local media import, URI caching, thumbnail generation, and waveform extraction.
 * Copying picked media into app-private storage avoids Android Photo Picker temporary URI expiration
 * and enables instant Coil thumbnail loading for both images and videos.
 */
class MediaStorageManager(private val context: Context) {

    private val mediaDir: File by lazy {
        File(context.filesDir, "imported_media").apply { mkdirs() }
    }

    private val thumbnailDir: File by lazy {
        File(context.filesDir, "thumbnails").apply { mkdirs() }
    }

    suspend fun importUri(uri: Uri, projectId: String, fallbackType: MediaType): MediaAsset =
        withContext(Dispatchers.IO) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Expected for Android Photo Picker URIs; we copy locally below.
            }

            val resolver = context.contentResolver
            val mimeType = resolver.getType(uri) ?: when (fallbackType) {
                MediaType.VIDEO -> "video/mp4"
                MediaType.IMAGE -> "image/jpeg"
                MediaType.AUDIO -> "audio/mpeg"
            }

            val resolvedType = when {
                mimeType.startsWith("video/") -> MediaType.VIDEO
                mimeType.startsWith("image/") -> MediaType.IMAGE
                mimeType.startsWith("audio/") -> MediaType.AUDIO
                else -> fallbackType
            }

            var displayName = "Clip_${System.currentTimeMillis() % 10000}"
            var sizeBytes = 0L
            runCatching {
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) cursor.getString(nameIdx)?.let { displayName = it }
                        if (sizeIdx >= 0) sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

            val assetId = IdGenerator.newId()
            val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                ?: displayName.substringAfterLast('.', "").ifBlank {
                    when (resolvedType) {
                        MediaType.VIDEO -> "mp4"
                        MediaType.IMAGE -> "jpg"
                        MediaType.AUDIO -> "m4a"
                    }
                }

            val localFile = File(mediaDir, "$assetId.$extension")
            val copiedUriString = copyUriToLocalFile(uri, localFile) ?: uri.toString()
            if (localFile.exists() && sizeBytes <= 0L) {
                sizeBytes = localFile.length()
            }

            var durationMs = if (resolvedType == MediaType.IMAGE) 3000L else 0L
            var width = 0
            var height = 0
            var thumbPath: String? = null

            val playableUri = Uri.parse(copiedUriString)

            when (resolvedType) {
                MediaType.VIDEO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        if (localFile.exists()) {
                            retriever.setDataSource(localFile.absolutePath)
                        } else {
                            retriever.setDataSource(context, playableUri)
                        }
                        durationMs = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_DURATION
                        )?.toLongOrNull() ?: 3000L
                        width = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                        )?.toIntOrNull() ?: 0
                        height = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                        )?.toIntOrNull() ?: 0

                        val frameTimeUs = minOf(500_000L, (durationMs * 1000L) / 3L)
                        val frame = retriever.getFrameAtTime(
                            frameTimeUs.coerceAtLeast(0L),
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        )
                        if (frame != null) {
                            thumbPath = saveThumbnailBitmap(assetId, frame)
                            frame.recycle()
                        }
                    } catch (_: Exception) {
                        // Fallback defaults
                    } finally {
                        runCatching { retriever.release() }
                    }
                }

                MediaType.IMAGE -> {
                    runCatching {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        if (localFile.exists()) {
                            BitmapFactory.decodeFile(localFile.absolutePath, bounds)
                        } else {
                            resolver.openInputStream(playableUri)?.use {
                                BitmapFactory.decodeStream(it, null, bounds)
                            }
                        }
                        width = bounds.outWidth
                        height = bounds.outHeight

                        val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, 480, 480)
                        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                        val bmp = if (localFile.exists()) {
                            BitmapFactory.decodeFile(localFile.absolutePath, decodeOpts)
                        } else {
                            resolver.openInputStream(playableUri)?.use {
                                BitmapFactory.decodeStream(it, null, decodeOpts)
                            }
                        }
                        if (bmp != null) {
                            thumbPath = saveThumbnailBitmap(assetId, bmp)
                            bmp.recycle()
                        }
                    }
                }

                MediaType.AUDIO -> {
                    val retriever = MediaMetadataRetriever()
                    var parsedDur = 0L
                    try {
                        if (localFile.exists()) {
                            retriever.setDataSource(localFile.absolutePath)
                        } else {
                            retriever.setDataSource(context, playableUri)
                        }
                        parsedDur = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_DURATION
                        )?.toLongOrNull() ?: 0L
                    } catch (_: Exception) {
                        parsedDur = 0L
                    } finally {
                        runCatching { retriever.release() }
                    }
                    if (parsedDur <= 0L) {
                        val extractor = MediaExtractor()
                        try {
                            if (localFile.exists()) {
                                extractor.setDataSource(localFile.absolutePath)
                            } else {
                                extractor.setDataSource(context, playableUri, null)
                            }
                            for (i in 0 until extractor.trackCount) {
                                val fmt = extractor.getTrackFormat(i)
                                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") &&
                                    fmt.containsKey(MediaFormat.KEY_DURATION)
                                ) {
                                    parsedDur = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                                    break
                                }
                            }
                        } catch (_: Exception) {
                            parsedDur = 0L
                        } finally {
                            runCatching { extractor.release() }
                        }
                    }
                    durationMs = if (parsedDur > 0L) parsedDur else 5000L
                }
            }

            MediaAsset(
                id = assetId,
                projectId = projectId,
                uriString = copiedUriString,
                displayName = displayName,
                mediaType = resolvedType,
                mimeType = mimeType,
                durationMillis = durationMs,
                width = width,
                height = height,
                fileSizeBytes = sizeBytes,
                thumbnailPath = thumbPath,
                addedAtMillis = System.currentTimeMillis()
            )
        }

    suspend fun extractFilmstrip(sourceUri: String, frameCount: Int = 6): List<String> =
        withContext(Dispatchers.IO) {
            val result = mutableListOf<String>()
            val uri = Uri.parse(sourceUri)
            val keyBase = sourceUri.hashCode().toString()
            val retriever = MediaMetadataRetriever()
            try {
                if (uri.scheme == "file" && uri.path != null) {
                    retriever.setDataSource(uri.path)
                } else {
                    retriever.setDataSource(context, uri)
                }
                val durationMs = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: return@withContext emptyList()
                if (durationMs <= 0L) return@withContext emptyList()

                for (i in 0 until frameCount) {
                    val file = File(thumbnailDir, "strip_${keyBase}_$i.jpg")
                    if (file.exists()) {
                        result.add(file.absolutePath)
                        continue
                    }
                    val timeUs = ((durationMs * 1000L) * (i + 0.5f) / frameCount).toLong()
                    val bmp = retriever.getFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                    if (bmp != null) {
                        val scaled = scaleBitmap(bmp, 160)
                        FileOutputStream(file).use { out ->
                            scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                        }
                        if (scaled != bmp) scaled.recycle()
                        bmp.recycle()
                        result.add(file.absolutePath)
                    }
                }
            } catch (_: Exception) {
                // Ignore unsupported frames
            } finally {
                runCatching { retriever.release() }
            }
            result
        }

    suspend fun extractAudioWaveform(sourceUri: String, bins: Int = 36): List<Float> =
        withContext(Dispatchers.IO) {
            val uri = Uri.parse(sourceUri)
            val peaks = FloatArray(bins) { 0.15f }
            val extractor = MediaExtractor()
            try {
                if (uri.scheme == "file" && uri.path != null) {
                    extractor.setDataSource(uri.path!!)
                } else {
                    extractor.setDataSource(context, uri, null)
                }
                var audioTrackIndex = -1
                var durationUs = 0L
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            durationUs = format.getLong(MediaFormat.KEY_DURATION)
                        }
                        break
                    }
                }
                if (audioTrackIndex >= 0 && durationUs > 0L) {
                    extractor.selectTrack(audioTrackIndex)
                    val buffer = ByteBuffer.allocate(8192)
                    for (bin in 0 until bins) {
                        val seekTimeUs = (durationUs * bin) / bins
                        extractor.seekTo(seekTimeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        buffer.clear()
                        val read = extractor.readSampleData(buffer, 0)
                        if (read > 0) {
                            var maxAmp = 0
                            val step = max(2, read / 64)
                            var idx = 0
                            while (idx + 1 < read) {
                                val sample = ((buffer.get(idx + 1).toInt() shl 8) or
                                    (buffer.get(idx).toInt() and 0xFF)).toShort().toInt()
                                val a = abs(sample)
                                if (a > maxAmp) maxAmp = a
                                idx += step
                            }
                            peaks[bin] = (maxAmp / 32768f).coerceIn(0.12f, 1.0f)
                        }
                    }
                }
            } catch (_: Exception) {
                // Return rhythmic fallback envelope if container metadata unreadable
            } finally {
                runCatching { extractor.release() }
            }
            peaks.toList()
        }

    private fun copyUriToLocalFile(uri: Uri, destFile: File): String? {
        if (uri.scheme == "file" && uri.path != null) {
            val src = File(uri.path!!)
            if (src.exists()) return Uri.fromFile(src).toString()
        }
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val bytesRead = input.read(buffer)
                        if (bytesRead <= 0) break
                        output.write(buffer, 0, bytesRead)
                    }
                }
            }
            if (destFile.exists() && destFile.length() > 0L) {
                Uri.fromFile(destFile).toString()
            } else {
                null
            }
        }.getOrNull()
    }

    private fun saveThumbnailBitmap(assetId: String, source: Bitmap): String? {
        return runCatching {
            val scaled = scaleBitmap(source, 480)
            val file = File(thumbnailDir, "$assetId.jpg")
            FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            if (scaled != source) scaled.recycle()
            file.absolutePath
        }.getOrNull()
    }

    private fun scaleBitmap(source: Bitmap, maxDim: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= maxDim && h <= maxDim) return source
        val ratio = maxDim.toFloat() / max(w, h).toFloat()
        val newW = (w * ratio).roundToInt().coerceAtLeast(1)
        val newH = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, newW, newH, true)
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var inSampleSize = 1
        if (height > reqH || width > reqW) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
}
