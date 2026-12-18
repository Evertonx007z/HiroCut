package com.hirocut.app.domain.export

import com.hirocut.app.domain.editor.ClipRange
import com.hirocut.app.domain.editor.EditProject
import com.hirocut.app.domain.model.SourceVideo

enum class ExportMode { Fast, Smart, Hybrid, Precise }
enum class ExportProblem { Unsupported, HdrUnsupported, FastUnavailable, EmptyRange, InsufficientSpace, SourceUnreadable, Processing, UnexpectedFallback, NotStreamCopy, Verification, Destination, Interrupted }
class ExportFailure(val problem: ExportProblem, val detail: String? = null) : Exception(detail)
data class SyncPoint(val timeUs: Long, val isIdr: Boolean)
data class MediaSpec(val videoMime: String, val audioMime: String?, val durationUs: Long,
    val width: Int, val height: Int, val rotation: Int, val videoBitrate: Int, val audioBitrate: Int,
    val sampleRate: Int, val channels: Int, val syncPoints: List<SyncPoint> = emptyList(),
    val colorStandard: Int = 0, val colorTransfer: Int = 0, val colorRange: Int = 0,
    // Source video profile (MediaCodecInfo.CodecProfileLevel value, 0 when unknown).
    val videoProfile: Int = 0,
    // True when the source must never be decoded/re-encoded by this build
    // (HEVC Main 10 / HDR): every segment is stream-copied at IDR boundaries
    // so the 10-bit stream and its color metadata are preserved as-is.
    val streamCopyOnly: Boolean = false)
data class ExportSegment(val id: String, val requestedInMs: Long, val requestedOutMs: Long,
    val inUs: Long, val outUs: Long, val smartCopy: Boolean = false) {
    init { require(inUs >= 0 && outUs > inUs) }
    val durationUs get() = outUs - inUs
    val adjusted get() = inUs != Math.multiplyExact(requestedInMs, 1000L) || outUs != Math.multiplyExact(requestedOutMs, 1000L)
}
data class ExportPlan(val source: SourceVideo, val mode: ExportMode, val spec: MediaSpec,
    val segments: List<ExportSegment>) {
    val durationUs: Long get() = segments.fold(0L) { sum, segment -> Math.addExact(sum, segment.durationUs) }
    val adjusted: Boolean get() = segments.any { it.adjusted }
}

object ExportPlanner {
    fun build(source: SourceVideo, project: EditProject, mode: ExportMode, spec: MediaSpec): ExportPlan {
        require(source.durationMs == project.durationMs)
        // Defense in depth: SourceProbe already rejects Precise for these
        // sources, but the planner must never schedule a re-encode of them.
        if (spec.streamCopyOnly && mode == ExportMode.Precise) {
            throw ExportFailure(ExportProblem.HdrUnsupported,
                "10-bit/HDR source is stream-copy only; precise re-encoding is not offered")
        }
        val endOfVideo = minOf(Math.multiplyExact(source.durationMs, 1000L), spec.durationUs)
        val keys = spec.syncPoints.filter { it.isIdr && it.timeUs in 0..endOfVideo }.map { it.timeUs }.distinct().sorted()
        val segments = project.clips.map { clip ->
            val requestedStart = Math.multiplyExact(clip.inMs, 1000L)
            val requestedEnd = minOf(Math.multiplyExact(clip.outMs, 1000L), endOfVideo)
            val inwardStart = keys.firstOrNull { it >= requestedStart }
            val inwardEnd = (keys + endOfVideo).lastOrNull { it <= requestedEnd }
            val inwardOk = inwardStart != null && inwardEnd != null && inwardEnd > inwardStart
            val mustCopy = mode == ExportMode.Fast || spec.streamCopyOnly
            // Inward snapping keeps the output inside the selection, but a
            // short clip in a long-GOP source may contain fewer than two
            // IDRs and form no range at all. Stream-copy modes then expand
            // outward to the surrounding IDRs instead of failing; the
            // requested vs actual ranges are shown for confirmation.
            val candidateStart = if (inwardOk || !mustCopy) inwardStart
                else keys.lastOrNull { it <= requestedStart } ?: keys.firstOrNull()
            val candidateEnd = if (inwardOk || !mustCopy) inwardEnd
                else keys.firstOrNull { it >= requestedEnd } ?: endOfVideo
            if (mustCopy && (candidateStart == null || candidateEnd == null || candidateEnd <= candidateStart)) {
                throw ExportFailure(ExportProblem.FastUnavailable)
            }
            val copy = (mode == ExportMode.Smart || mode == ExportMode.Hybrid || spec.streamCopyOnly) &&
                candidateStart != null && candidateEnd != null && candidateEnd > candidateStart &&
                (inwardOk || mustCopy)
            if ((mode == ExportMode.Smart || mode == ExportMode.Hybrid) && !copy && !spec.streamCopyOnly) {
                ExportSegment(clip.id, clip.inMs, clip.outMs, requestedStart, requestedEnd, smartCopy = false)
            } else {
                val start = if (mode == ExportMode.Precise) requestedStart else requireNotNull(candidateStart)
                val end = if (mode == ExportMode.Precise) requestedEnd else requireNotNull(candidateEnd)
                if (end <= start) throw ExportFailure(if (mode == ExportMode.Fast) ExportProblem.FastUnavailable else ExportProblem.EmptyRange)
                ExportSegment(clip.id, clip.inMs, clip.outMs, start, end, smartCopy = copy)
            }
        }
        return ExportPlan(source, mode, spec, segments).also { it.durationUs }
    }
}
