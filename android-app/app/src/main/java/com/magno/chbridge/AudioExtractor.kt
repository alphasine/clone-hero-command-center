package com.magno.chbridge

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

private const val AUDIO_EXTRACT_TAG = "AudioExtractor"
private const val VIDEO_STRIP_MIN_BYTES = 35L * 1024L * 1024L // Keep small clips intact so PC extracts album.png frame

data class PreparedMediaUpload(
    val tempFile: File?,
    val fileName: String,
    val mimeType: String,
    val originalBytes: Long = -1L,
    val preparedBytes: Long = -1L,
)

/**
 * If [uri] points to a large video (>= 35 MB, or any Split Set recording),
 * remuxes ONLY its audio track into a compact .m4a temp file on-device using
 * MediaExtractor + MediaMuxer (no re-encoding, ~20-50x smaller upload).
 * Falls back cleanly to null tempFile if extraction isn't supported for that codec/container.
 */
fun prepareMediaForUpload(
    context: Context,
    uri: Uri,
    originalName: String,
    alwaysStripVideo: Boolean = false,
): PreparedMediaUpload {
    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
    val lowerName = originalName.lowercase()
    val looksLikeVideo = mime.startsWith("video/") ||
        listOf(".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".3gp").any { lowerName.endsWith(it) }
    val sizeBytes = runCatching {
        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    }.getOrDefault(-1L)
    if (!looksLikeVideo) {
        return PreparedMediaUpload(tempFile = null, fileName = originalName, mimeType = mime, originalBytes = sizeBytes, preparedBytes = sizeBytes)
    }

    if (!alwaysStripVideo && sizeBytes in 1L until VIDEO_STRIP_MIN_BYTES) {
        return PreparedMediaUpload(tempFile = null, fileName = originalName, mimeType = mime, originalBytes = sizeBytes, preparedBytes = sizeBytes)
    }

    val outFile = File(context.cacheDir, "stripped_${System.currentTimeMillis()}.m4a")
    var extractor: MediaExtractor? = null
    var muxer: MediaMuxer? = null
    try {
        extractor = MediaExtractor().apply {
            setDataSource(context, uri, null)
        }
        var audioTrackIdx = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val trackMime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            if (trackMime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = fmt
                break
            }
        }
        if (audioTrackIdx < 0 || audioFormat == null) {
            outFile.delete()
            return PreparedMediaUpload(tempFile = null, fileName = originalName, mimeType = mime)
        }

        extractor.selectTrack(audioTrackIdx)
        muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val muxTrackIdx = muxer.addTrack(audioFormat)
        muxer.start()

        val maxInput = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 2 * 1024 * 1024)
        } else {
            256 * 1024
        }
        val buf = ByteBuffer.allocate(maxInput)
        val info = android.media.MediaCodec.BufferInfo()

        while (true) {
            val sampleSize = extractor.readSampleData(buf, 0)
            if (sampleSize < 0) break
            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = extractor.sampleTime
            val sFlags = extractor.sampleFlags
            var cFlags = 0
            if ((sFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                cFlags = cFlags or android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
            }
            if ((sFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                cFlags = cFlags or android.media.MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            }
            info.flags = cFlags
            muxer.writeSampleData(muxTrackIdx, buf, info)
            extractor.advance()
        }

        muxer.stop()
        muxer.release()
        muxer = null
        extractor.release()
        extractor = null

        if (outFile.isFile && outFile.length() > 1024L) {
            val baseStem = originalName.substringBeforeLast('.').ifBlank { "recording" }
            Log.i(AUDIO_EXTRACT_TAG, "Stripped video -> .m4a: $sizeBytes bytes -> ${outFile.length()} bytes")
            return PreparedMediaUpload(
                tempFile = outFile,
                fileName = "$baseStem.m4a",
                mimeType = "audio/mp4",
                originalBytes = sizeBytes,
                preparedBytes = outFile.length(),
            )
        }
    } catch (e: Exception) {
        Log.w(AUDIO_EXTRACT_TAG, "On-device audio strip fallback to full file: ${e.message}")
    } finally {
        runCatching { muxer?.release() }
        runCatching { extractor?.release() }
    }
    outFile.delete()
    return PreparedMediaUpload(tempFile = null, fileName = originalName, mimeType = mime, originalBytes = sizeBytes, preparedBytes = sizeBytes)
}
