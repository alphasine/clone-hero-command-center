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

    // 1. Find MM:SS timestamps in the lower half of the OCR strip (handles both separate & merged lines)
    val timeMatches = mutableListOf<Pair<Int, Long>>() // (leftX, ms)
    var earliestTimerTop = Int.MAX_VALUE
    for (ln in sorted) {
        if (ln.top < (stripHeight * 0.35f).toInt()) continue
        if (ln.text.length > 28) continue
        val matches = TIME_REGEX.findAll(ln.text).toList()
        if (matches.isNotEmpty()) {
            matches.forEachIndexed { mIdx, m ->
                val mins = m.groupValues[1].toLongOrNull() ?: return@forEachIndexed
                val secs = m.groupValues[2].toLongOrNull() ?: return@forEachIndexed
                val ms = (mins * 60L + secs) * 1000L
                val approxX = ln.left + mIdx * 100
                timeMatches.add(approxX to ms)
            }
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

data class TrackProbeHit(
    val hint: VideoTrackHint,
    val probeMs: Long,
    val hasTimer: Boolean,
    val totalMs: Long? = null,
)

fun isSamePlaybackInstance(prev: TrackProbeHit, cur: TrackProbeHit): Boolean {
    if (cur.hint.title.startsWith("Track ") || prev.hint.title.startsWith("Track ")) return false
    if (!prev.hint.title.equals(cur.hint.title, ignoreCase = true)) return false
    return if (prev.hasTimer && cur.hasTimer) {
        // Two versions of a Suno pair share the exact same title & cover art,
        // but version 2 resets the player clock to 00:00 so its startMs jumps forward!
        abs(cur.hint.startMs - prev.hint.startMs) <= 18_000L
    } else {
        abs(cur.probeMs - prev.probeMs) <= 25_000L
    }
}

fun finalizeTrackHints(probes: List<TrackProbeHit>, durationMs: Long): List<VideoTrackHint> {
    if (probes.isEmpty()) return emptyList()
    val deduped = mutableListOf<TrackProbeHit>()
    for (p in probes) {
        val prev = deduped.lastOrNull()
        if (prev != null && isSamePlaybackInstance(prev, p)) {
            val betterHint = prev.hint.copy(
                startMs = if (prev.hasTimer && p.hasTimer) min(prev.hint.startMs, p.hint.startMs) else prev.hint.startMs,
                endMs = max(prev.hint.endMs, p.hint.endMs),
                artist = prev.hint.artist.ifBlank { p.hint.artist },
            )
            deduped[deduped.lastIndex] = prev.copy(
                hint = betterHint,
                hasTimer = prev.hasTimer || p.hasTimer,
                totalMs = prev.totalMs ?: p.totalMs,
            )
            p.hint.coverFile?.delete()
        } else {
            deduped.add(p)
        }
    }

    val out = deduped.map { it.hint }.toMutableList()
    out[0] = out[0].copy(startMs = 0L)
    out[out.lastIndex] = out.last().copy(endMs = max(out.last().startMs + 5_000L, durationMs))

    for (i in 0 until out.size - 1) {
        val prevHit = deduped[i]
        val nextHit = deduped[i + 1]
        val rawBound = when {
            // Early skip: next song's own clock proves it started before prev's full duration ended
            nextHit.hasTimer && out[i].endMs > out[i + 1].startMs + 2_000L -> out[i + 1].startMs
            prevHit.hasTimer && !nextHit.hasTimer -> out[i].endMs
            !prevHit.hasTimer && nextHit.hasTimer -> out[i + 1].startMs
            else -> (out[i].endMs + out[i + 1].startMs) / 2L
        }
        val minBound = out[i].startMs + 5_000L
        val maxBound = max(minBound, out[i + 1].endMs - 5_000L)
        val bound = rawBound.coerceIn(minBound, maxBound)
        out[i] = out[i].copy(endMs = bound)
        out[i + 1] = out[i + 1].copy(startMs = bound)
    }

    // Absorb tiny (<15s) transition/scrub blips into their neighbor so pairs stay clean (v1, v2)
    if (out.size > 1) {
        var idx = 0
        while (idx < out.size && out.size > 1) {
            val dur = out[idx].endMs - out[idx].startMs
            if (dur < 15_000L) {
                val blip = out.removeAt(idx)
                blip.coverFile?.delete()
                if (idx == 0) {
                    out[0] = out[0].copy(startMs = blip.startMs)
                } else {
                    out[idx - 1] = out[idx - 1].copy(endMs = blip.endMs)
                }
            } else {
                idx += 1
            }
        }
    }

    // Disambiguate Suno pair versions (same title -> "(v1)", "(v2)", ...) so songs never collide
    val counts = HashMap<String, Int>()
    for (h in out) {
        val key = h.title.trim().lowercase()
        if (key.isNotBlank() && !key.startsWith("track ")) {
            counts[key] = (counts[key] ?: 0) + 1
        }
    }
    val seen = HashMap<String, Int>()
    for (i in out.indices) {
        val key = out[i].title.trim().lowercase()
        if ((counts[key] ?: 0) > 1) {
            val n = (seen[key] ?: 0) + 1
            seen[key] = n
            out[i] = out[i].copy(title = "${out[i].title.trim()} (v$n)")
        }
    }
    return out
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

            ActivityMonitor.logEvent("Scanning video player timers & titles...", pct = 6, stage = "optimizing")

            // Smart Timer-Jump Scan:
            // Instead of decoding thousands of frames, read the Suno player's MM:SS / MM:SS clock
            // and jump straight to the next track's start (+4s)! ~30-40 frames even for 90-min videos.
            val cachePrefix = "vsplit_${System.currentTimeMillis()}"
            var covCounter = 0

            suspend fun inspectFrameAt(targetMs: Long, segIdx: Int): TrackProbeHit? {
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
                    val elapsed = parsed.elapsedMs
                    val total = parsed.totalMs
                    val validTimer = elapsed != null && total != null &&
                        total in 15_000L..900_000L &&
                        elapsed <= total + 2000L
                    val exactStart = if (validTimer && elapsed != null) {
                        (targetMs - elapsed).coerceIn(0L, max(0L, durationMs - 10_000L))
                    } else {
                        targetMs
                    }
                    val exactEnd = if (validTimer && total != null) {
                        (exactStart + total).coerceIn(exactStart + 10_000L, durationMs)
                    } else {
                        min(durationMs, targetMs + 180_000L)
                    }

                    val coverFile = cropSquareCover(frame, File(context.cacheDir, "${cachePrefix}_${covCounter++}.jpg"))
                    val hint = VideoTrackHint(
                        startMs = exactStart,
                        endMs = exactEnd,
                        title = parsed.title.ifBlank { "Track ${segIdx + 1}" },
                        artist = parsed.artist,
                        coverFile = coverFile,
                    )
                    return TrackProbeHit(
                        hint = hint,
                        probeMs = targetMs,
                        hasTimer = validTimer,
                        totalMs = total,
                    )
                } finally {
                    frame.recycle()
                }
            }

            val rawProbes = mutableListOf<TrackProbeHit>()
            var t = min(6_000L, durationMs / 4L)
            var probes = 0
            while (t < durationMs - 3_000L && probes < 120) {
                probes += 1
                val hit = inspectFrameAt(t, rawProbes.size)
                if (hit == null) {
                    t += 15_000L
                    continue
                }
                rawProbes.add(hit)
                t = if (hit.hasTimer) {
                    max(t + 12_000L, hit.hint.endMs + 4_500L)
                } else {
                    t + 20_000L
                }
            }

            // Dedup only same playback instance (preserving Suno pairs with identical title!)
            val deduped = mutableListOf<TrackProbeHit>()
            for (h in rawProbes) {
                val prev = deduped.lastOrNull()
                if (prev != null && isSamePlaybackInstance(prev, h)) {
                    deduped[deduped.lastIndex] = prev.copy(
                        hint = prev.hint.copy(
                            startMs = if (prev.hasTimer && h.hasTimer) min(prev.hint.startMs, h.hint.startMs) else prev.hint.startMs,
                            endMs = max(prev.hint.endMs, h.hint.endMs),
                        ),
                    )
                    h.hint.coverFile?.delete()
                } else {
                    deduped.add(h)
                }
            }

            // Gap recovery: walk any >25s uncovered gap between tracks (including Suno pair v2!)
            val withRecovered = mutableListOf<TrackProbeHit>()
            for (i in deduped.indices) {
                val cur = deduped[i]
                var prev = withRecovered.lastOrNull()
                var guard = 0
                while (prev != null && cur.hint.startMs - prev.hint.endMs > 25_000L && guard < 12) {
                    guard += 1
                    val probeT = min(cur.hint.startMs - 8_000L, prev.hint.endMs + 10_000L)
                    val extraHit = inspectFrameAt(probeT, withRecovered.size)
                    if (extraHit != null &&
                        !isSamePlaybackInstance(prev, extraHit) &&
                        !isSamePlaybackInstance(cur, extraHit)
                    ) {
                        withRecovered.add(extraHit)
                        prev = extraHit
                    } else {
                        extraHit?.hint?.coverFile?.delete()
                        break
                    }
                }
                withRecovered.add(cur)
            }

            val finalHints = finalizeTrackHints(withRecovered, durationMs)
            ActivityMonitor.logEvent("OCR detected ${finalHints.size} track(s) in $probes frame probes", pct = 14, stage = "optimizing")
            Log.i("VideoTrackDetector", "Jump-scan ($probes probes) returning ${finalHints.size} OCR track hint(s): ${finalHints.joinToString { "${it.title} (${it.startMs}..${it.endMs})" }}")
            finalHints
        } catch (exc: Exception) {
            Log.w("VideoTrackDetector", "Video track detection failed, falling back to audio cuts", exc)
            emptyList()
        } finally {
            runCatching { mmr.release() }
            runCatching { recognizer.close() }
        }
    }
}
