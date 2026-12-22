package com.magno.chbridge

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class VideoTrackHint(
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val artist: String = "",
    val coverFile: File? = null,
)

data class OcrLineBox(
    val text: String,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
)

data class ParsedSunoOcr(
    val title: String,
    val artist: String,
    val elapsedMs: Long?,
    val totalMs: Long?,
)

private val UI_NOISE_WORDS = setOf(
    "spin", "create again", "remix", "extend", "cover", "share",
    "like", "dislike", "queue", "lyrics", "speed up",
)

private val TIME_REGEX = Regex("""\b(\d{1,2}):([0-5]\d)\b""")

fun cleanOcrTrackTitle(raw: String): String {
    var s = raw.trim()
        .replace(Regex("""\.{2,}$"""), "")
        .replace("…", "")
        .replace(Regex("""\s+"""), " ")
        .trim()
    // Drop dangling unclosed parenthesis left by truncation e.g. "Grand Curtain Call (Polychor"
    val openIdx = s.lastIndexOf('(')
    val closeIdx = s.lastIndexOf(')')
    if (openIdx > 0 && openIdx > closeIdx) {
        val after = s.substring(openIdx + 1).trim()
        if (after.length <= 16) {
            s = s.substring(0, openIdx).trim()
        }
    }
    return s
}

fun parseSunoPlayerOcr(lines: List<OcrLineBox>, stripHeight: Int): ParsedSunoOcr {
    if (lines.isEmpty()) return ParsedSunoOcr("", "", null, null)
    val sorted = lines
        .map { it.copy(text = it.text.trim()) }
        .filter { it.text.isNotBlank() }
        .sortedWith(compareBy<OcrLineBox> { it.top }.thenBy { it.left })

    // 1. Find MM:SS timestamps in the lower half of the OCR strip
    val timeMatches = mutableListOf<Pair<Int, Long>>() // (leftX, ms)
    var earliestTimerTop = Int.MAX_VALUE
    for (ln in sorted) {
        if (ln.top < (stripHeight * 0.35f).toInt()) continue
        val m = TIME_REGEX.find(ln.text)
        if (m != null && ln.text.length <= 8) {
            val mins = m.groupValues[1].toLongOrNull() ?: continue
            val secs = m.groupValues[2].toLongOrNull() ?: continue
            val ms = (mins * 60L + secs) * 1000L
            timeMatches.add(ln.left to ms)
            earliestTimerTop = min(earliestTimerTop, ln.top)
        }
    }
    val orderedTimes = timeMatches.sortedBy { it.first }
    val elapsedMs = orderedTimes.firstOrNull()?.second
    val totalMs = if (orderedTimes.size >= 2) orderedTimes.last().second else null

    // 2. Find Title (largest/topmost non-noise line above buttons/timers)
    val textLimitTop = if (earliestTimerTop < Int.MAX_VALUE) earliestTimerTop else stripHeight
    val candidates = sorted.filter { ln ->
        ln.top < textLimitTop &&
            ln.text.length >= 2 &&
            !TIME_REGEX.matches(ln.text) &&
            UI_NOISE_WORDS.none { noise -> ln.text.lowercase().contains(noise) }
    }
    if (candidates.isEmpty()) return ParsedSunoOcr("", "", elapsedMs, totalMs)

    // Suno title sits in the upper 55% of the strip and has taller text height than artist
    val upperCandidates = candidates.filter { it.top < (stripHeight * 0.58f).toInt() }
    val titleBox = (upperCandidates.ifEmpty { candidates })
        .maxByOrNull { (it.bottom - it.top) * 1000 - it.top }
        ?: candidates.first()

    val title = cleanOcrTrackTitle(titleBox.text)
    val artistBox = candidates
        .filter { it !== titleBox && it.top >= titleBox.bottom - 6 && it.top <= titleBox.bottom + max(24, (stripHeight * 0.16f).toInt()) }
        .minByOrNull { it.top }
    val artist = artistBox?.text?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
        .let { a -> if (a.equals(title, ignoreCase = true)) "" else a }

    return ParsedSunoOcr(title = title, artist = artist, elapsedMs = elapsedMs, totalMs = totalMs)
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { res -> if (cont.isActive) cont.resume(res) }
    addOnFailureListener { exc -> if (cont.isActive) cont.resumeWithException(exc) }
    addOnCanceledListener { if (cont.isActive) cont.cancel() }
}

object VideoTrackDetector {
    private val VIDEO_EXTS = setOf("mp4", "m4v", "mov", "mkv", "webm", "avi", "3gp", "ts", "mts", "m2ts")

    fun isVideoFile(context: Context, uri: Uri, fileName: String): Boolean {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
        if (mime.startsWith("video/")) return true
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTS
    }

    private fun computeRegionSignature(bmp: Bitmap): FloatArray {
        // 12x12 grid strictly over the Cover Art square (y: 16%..49%, x: 16%..84%)
        // Focusing on the artwork avoids dark-theme UI padding diluting the visual diff.
        val gw = 12
        val gh = 12
        val sig = FloatArray(gw * gh * 3)
        val x0 = (bmp.width * 0.16f).toInt().coerceIn(0, bmp.width - 1)
        val x1 = (bmp.width * 0.84f).toInt().coerceIn(x0 + 1, bmp.width)
        val y0 = (bmp.height * 0.16f).toInt().coerceIn(0, bmp.height - 1)
        val y1 = (bmp.height * 0.49f).toInt().coerceIn(y0 + 1, bmp.height)
        val stepX = max(1, (x1 - x0) / gw)
        val stepY = max(1, (y1 - y0) / gh)
        var k = 0
        for (gy in 0 until gh) {
            val py = (y0 + gy * stepY + stepY / 2).coerceIn(0, bmp.height - 1)
            for (gx in 0 until gw) {
                val px = (x0 + gx * stepX + stepX / 2).coerceIn(0, bmp.width - 1)
                val c = bmp.getPixel(px, py)
                sig[k++] = ((c shr 16) and 0xFF) / 255f
                sig[k++] = ((c shr 8) and 0xFF) / 255f
                sig[k++] = (c and 0xFF) / 255f
            }
        }
        return sig
    }

    private fun signatureDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size.toFloat()
    }

    private fun fetchSampleFrame(
        mmr: MediaMetadataRetriever,
        timeMs: Long,
        targetW: Int,
        targetH: Int,
        exact: Boolean = false,
    ): Bitmap? {
        val opt = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                mmr.getScaledFrameAtTime(timeMs * 1000L, opt, targetW, targetH)
            } else {
                mmr.getFrameAtTime(timeMs * 1000L, opt)
            }
        }.getOrNull()
    }

    private fun cropSquareCover(frame: Bitmap, outFile: File): File? {
        return runCatching {
            val w = frame.width
            val h = frame.height
            val side = min((w * 0.76f).toInt(), (h * 0.39f).toInt()).coerceAtLeast(64)
            val left = ((w - side) / 2).coerceIn(0, max(0, w - side))
            val top = (h * 0.145f).toInt().coerceIn(0, max(0, h - side))
            val crop = Bitmap.createBitmap(frame, left, top, side, side)
            val scaled = Bitmap.createScaledBitmap(crop, 360, 360, true)
            if (crop !== scaled) crop.recycle()
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, fos)
            }
            scaled.recycle()
            if (outFile.isFile && outFile.length() > 1000L) outFile else null
        }.getOrNull()
    }

    suspend fun detectTracks(
        context: Context,
        uri: Uri,
        fileName: String,
    ): List<VideoTrackHint> = withContext(Dispatchers.Default) {
        if (!isVideoFile(context, uri, fileName)) return@withContext emptyList()
        val mmr = MediaMetadataRetriever()
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            mmr.setDataSource(context, uri)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durationMs < 12_000L) return@withContext emptyList()

            // 1. Fast visual scene scan over cover art (2.5s cadence using fast keyframe sync)
            val stepMs = 2500L
            val cuts = mutableListOf(0L)
            var prevSig: FloatArray? = null
            var lastCutMs = 0L
            var t = 0L
            while (t < durationMs - 2000L) {
                val thumb = fetchSampleFrame(mmr, t, 120, 214, exact = false)
                if (thumb != null) {
                    val sig = computeRegionSignature(thumb)
                    thumb.recycle()
                    val prev = prevSig
                    if (prev != null && (t - lastCutMs) >= 10_000L) {
                        val diff = signatureDiff(prev, sig)
                        if (diff >= 0.060f) {
                            // Bisect [t - stepMs, t] 3 times with exact frames to pinpoint cut (~300ms)
                            var lo = max(lastCutMs + 10_000L, t - stepMs)
                            var hi = t
                            repeat(3) {
                                if (hi - lo > 400L) {
                                    val mid = (lo + hi) / 2L
                                    val mb = fetchSampleFrame(mmr, mid, 120, 214, exact = true)
                                    if (mb != null) {
                                        val msig = computeRegionSignature(mb)
                                        mb.recycle()
                                        if (signatureDiff(prev, msig) >= 0.060f) hi = mid else lo = mid
                                    }
                                }
                            }
                            cuts.add(hi)
                            lastCutMs = hi
                        }
                    }
                    prevSig = sig
                }
                t += stepMs
            }
            Log.i("VideoTrackDetector", "Visual scan found ${cuts.size} candidate cut(s) across ${durationMs}ms")
            if (durationMs - cuts.last() < 8_000L && cuts.size > 1) {
                cuts.removeAt(cuts.lastIndex)
            }

            // Helper to OCR a single frame at targetMs and compute exact timer-backed bounds
            val cachePrefix = "vsplit_${System.currentTimeMillis()}"
            var covCounter = 0
            suspend fun inspectFrameAt(targetMs: Long, fallbackStart: Long, fallbackEnd: Long, segIdx: Int): VideoTrackHint? {
                val frame = fetchSampleFrame(mmr, targetMs, 720, 1280, exact = true)
                    ?: fetchSampleFrame(mmr, targetMs, 720, 1280, exact = false)
                    ?: return null
                try {
                    val stripTop = (frame.height * 0.50f).toInt().coerceIn(0, frame.height - 2)
                    val stripH = (frame.height * 0.28f).toInt().coerceIn(1, frame.height - stripTop)
                    val strip = Bitmap.createBitmap(frame, 0, stripTop, frame.width, stripH)
                    val ocrRes = runCatching {
                        recognizer.process(InputImage.fromBitmap(strip, 0)).awaitResult()
                    }.getOrNull()
                    strip.recycle()

                    val boxes = mutableListOf<OcrLineBox>()
                    ocrRes?.textBlocks?.forEach { blk ->
                        blk.lines.forEach { ln ->
                            val b = ln.boundingBox ?: return@forEach
                            boxes.add(OcrLineBox(ln.text, b.top, b.bottom, b.left, b.right))
                        }
                    }
                    val parsed = parseSunoPlayerOcr(boxes, stripH)
                    var refinedStart = fallbackStart
                    var refinedEnd = fallbackEnd
                    if (parsed.elapsedMs != null && parsed.totalMs != null &&
                        parsed.totalMs in 15_000L..900_000L &&
                        parsed.elapsedMs <= parsed.totalMs + 2000L
                    ) {
                        // Trust the player's own MM:SS / MM:SS clock mathematically!
                        refinedStart = (targetMs - parsed.elapsedMs).coerceIn(0L, max(0L, durationMs - 10_000L))
                        refinedEnd = (refinedStart + parsed.totalMs).coerceIn(refinedStart + 10_000L, durationMs)
                    }

                    val coverFile = cropSquareCover(frame, File(context.cacheDir, "${cachePrefix}_${covCounter++}.jpg"))
                    return VideoTrackHint(
                        startMs = refinedStart,
                        endMs = max(refinedStart + 5_000L, refinedEnd),
                        title = parsed.title.ifBlank { "Track ${segIdx + 1}" },
                        artist = parsed.artist,
                        coverFile = coverFile,
                    )
                } finally {
                    frame.recycle()
                }
            }

            // 2. OCR Title/Artist/Timer + Cover Art extraction on 1 settled frame per segment
            val rawHints = mutableListOf<VideoTrackHint>()
            for (i in cuts.indices) {
                val sMs = cuts[i]
                val eMs = if (i + 1 < cuts.size) cuts[i + 1] else durationMs
                val midMs = (sMs + eMs) / 2L
                inspectFrameAt(midMs, sMs, eMs, i)?.let { rawHints.add(it) }
            }

            // 3. Merge consecutive segments with the same OCR title (e.g. pause/scroll blips)
            val merged = mutableListOf<VideoTrackHint>()
            for (h in rawHints) {
                val prev = merged.lastOrNull()
                val sameTitle = prev != null &&
                    !h.title.startsWith("Track ") &&
                    prev.title.equals(h.title, ignoreCase = true)
                if (sameTitle && prev != null) {
                    merged[merged.lastIndex] = prev.copy(
                        startMs = min(prev.startMs, h.startMs),
                        endMs = max(prev.endMs, h.endMs),
                    )
                    h.coverFile?.delete()
                } else {
                    merged.add(h)
                }
            }

            // 4. Gap recovery: if timer math revealed an uncovered >25s gap between tracks, probe it with OCR!
            val withRecovered = mutableListOf<VideoTrackHint>()
            for (i in merged.indices) {
                val cur = merged[i]
                val prev = withRecovered.lastOrNull()
                if (prev != null && cur.startMs - prev.endMs > 25_000L) {
                    val gapMid = (prev.endMs + cur.startMs) / 2L
                    val extra = inspectFrameAt(gapMid, prev.endMs, cur.startMs, withRecovered.size)
                    if (extra != null && !extra.title.equals(prev.title, ignoreCase = true) && !extra.title.equals(cur.title, ignoreCase = true)) {
                        withRecovered.add(extra)
                    } else {
                        extra?.coverFile?.delete()
                    }
                }
                withRecovered.add(cur)
            }

            if (withRecovered.isNotEmpty()) {
                withRecovered[0] = withRecovered[0].copy(startMs = 0L)
                withRecovered[withRecovered.lastIndex] = withRecovered.last().copy(endMs = durationMs)
                for (i in 0 until withRecovered.size - 1) {
                    val midBound = ((withRecovered[i].endMs + withRecovered[i + 1].startMs) / 2L)
                        .coerceIn(withRecovered[i].startMs + 5_000L, withRecovered[i + 1].endMs - 5_000L)
                    withRecovered[i] = withRecovered[i].copy(endMs = midBound)
                    withRecovered[i + 1] = withRecovered[i + 1].copy(startMs = midBound)
                }
            }
            Log.i("VideoTrackDetector", "Returning ${withRecovered.size} OCR track hint(s): ${withRecovered.joinToString { "${it.title} (${it.startMs}..${it.endMs})" }}")
            withRecovered
        } catch (exc: Exception) {
            Log.w("VideoTrackDetector", "Video track detection failed, falling back to audio cuts", exc)
            emptyList()
        } finally {
            runCatching { mmr.release() }
            runCatching { recognizer.close() }
        }
    }
}
