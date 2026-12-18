package com.hirocut.app.media.export

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.hirocut.app.domain.editor.EditProject
import com.hirocut.app.domain.export.*
import com.hirocut.app.domain.model.SourceVideo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class ExportStage { Initializing, Idle, Preparing, Review, Rendering, Verifying, Ready, Saving, Cancelling, Completed, Cancelled, Failed }
data class ExportUiState(val stage: ExportStage = ExportStage.Initializing, val progress: Int? = null,
    val plan: ExportPlan? = null, val result: RenderedVideo? = null, val problem: ExportProblem? = null,
    val problemDetail: String? = null,
    val savedUri: String? = null, val recovered: Boolean = false, val incompleteDestination: Boolean = false,
    val interruptedJob: Boolean = false,
    val clipProgress: Map<String, Int> = emptyMap(), val completedClipIds: Set<String> = emptySet(), val merging: Boolean = false,
    // Separate-files export: which clip of the queue is being rendered/saved.
    val clipIndex: Int = 0, val clipCount: Int = 1,
    val timings: ExportTimings = ExportTimings()) {
    val locked get() = stage !in listOf(ExportStage.Idle, ExportStage.Initializing, ExportStage.Completed, ExportStage.Cancelled, ExportStage.Failed)
    val working get() = stage in listOf(ExportStage.Preparing, ExportStage.Rendering, ExportStage.Verifying, ExportStage.Saving, ExportStage.Cancelling)
}

/** Process-wide foreground coordinator. No Activity, service, or background-completion promise. */
@UnstableApi
class ExportCoordinator(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(ExportUiState())
    val state = mutableState.asStateFlow()
    private val root = File(context.filesDir, "export-jobs")
    private val writer = DestinationWriter(context)
    private var active: Job? = null
    private var directory: File? = null
    // One plan per output file. Joined export has a single plan with every
    // segment; separate-files export queues one single-segment plan per
    // clip, rendered and saved in sequence.
    private var queue: List<ExportPlan> = emptyList()
    private var queueIndex = 0
    private val startup = scope.launch {
        val recovered = withContext(Dispatchers.IO) { recoverAndClean() }
        mutableState.value = recovered
    }

    fun prepare(source: SourceVideo, project: EditProject, mode: ExportMode, separateFiles: Boolean = false) {
        if (mutableState.value.stage != ExportStage.Idle) return
        mutableState.value = ExportUiState(stage = ExportStage.Preparing)
        active = scope.launch {
            try {
                startup.join()
                val probeStart = SystemClock.elapsedRealtime()
                val spec = SourceProbe(context).inspect(source, mode)
                val probeMs = SystemClock.elapsedRealtime() - probeStart
                val plan = ExportPlanner.build(source, project.copy(clips = project.clips.toList()), mode, spec)
                queue = if (separateFiles && plan.segments.size > 1) {
                    plan.segments.map { plan.copy(segments = listOf(it)) }
                } else listOf(plan)
                queueIndex = 0
                val timings = ExportTimings(probeMs = probeMs, syncPointCount = spec.syncPoints.size)
                Log.i("HiroCutPerf", "stage=probe mode=${mode.name} clips=${plan.segments.size} separate=${queue.size > 1} syncPoints=${spec.syncPoints.size} probeMs=$probeMs")
                mutableState.value = ExportUiState(stage = ExportStage.Review, plan = plan, timings = timings,
                    clipIndex = 0, clipCount = queue.size)
            } catch (cancel: CancellationException) { mutableState.value = ExportUiState(stage = ExportStage.Cancelled); throw cancel }
            catch (known: ExportFailure) { fail(known.problem, known.detail) }
            catch (_: Exception) { fail(ExportProblem.Processing, null) }
        }
    }

    fun render() {
        if (mutableState.value.stage != ExportStage.Review) return
        queueIndex = 0
        renderCurrent()
    }

    private fun renderCurrent() {
        val plan = queue.getOrNull(queueIndex) ?: return
        mutableState.value = mutableState.value.copy(stage = ExportStage.Rendering, progress = null, plan = plan,
            result = null, problem = null, problemDetail = null,
            clipIndex = queueIndex, clipCount = queue.size,
            clipProgress = plan.segments.associate { it.id to 0 }, completedClipIds = emptySet(), merging = false)
        active = scope.launch {
            var success = false
            var createdDir: File? = null
            try {
                val jobDir = withContext(Dispatchers.IO) {
                    root.mkdirs()
                    val estimated = ((plan.source.fileSizeBytes ?: 64L * 1024 * 1024).toDouble() *
                        (plan.durationUs.toDouble() / (plan.source.durationMs * 1000.0)) * if (plan.mode == ExportMode.Fast) 1.1 else 2.0)
                        .coerceIn(0.0, Long.MAX_VALUE.toDouble()).toLong()
                    if (root.usableSpace - 16L * 1024 * 1024 < maxOf(32L * 1024 * 1024, estimated)) throw ExportFailure(ExportProblem.InsufficientSpace)
                    File(root, UUID.randomUUID().toString()).also { check(it.mkdir()) }
                }
                createdDir = jobDir
                directory = jobDir
                writeJournal(jobDir, "rendering")
                val result = Media3ExportEngine(context).render(plan, File(jobDir, "output.mp4"),
                    onProgress = { mutableState.value = mutableState.value.copy(progress = it) },
                    onVerifying = { mutableState.value = mutableState.value.copy(stage = ExportStage.Verifying, progress = null,
                        clipProgress = plan.segments.associate { it.id to 100 }, completedClipIds = plan.segments.map { it.id }.toSet(), merging = true) },
                    onClipProgress = { id, percent, done ->
                        if (mutableState.value.stage == ExportStage.Rendering) {
                            val state = mutableState.value
                            val complete = if (done) state.completedClipIds + id else state.completedClipIds
                            mutableState.value = state.copy(clipProgress = state.clipProgress + (id to percent),
                                completedClipIds = complete, merging = complete.size == plan.segments.size)
                        }
                    })
                writeJournal(jobDir, "ready", result)
                val prev = mutableState.value.timings
                val mergedTimings = result.timings.copy(probeMs = prev.probeMs, syncPointCount = prev.syncPointCount)
                mutableState.value = mutableState.value.copy(stage = ExportStage.Ready, result = result, progress = null, timings = mergedTimings)
                success = true
            } catch (cancel: CancellationException) { mutableState.value = ExportUiState(stage = ExportStage.Cancelled); throw cancel }
            catch (known: ExportFailure) { fail(known.problem, known.detail) }
            catch (_: Exception) { fail(ExportProblem.Processing, null) }
            finally {
                if (!success) {
                    val stale = createdDir
                    withContext(NonCancellable + Dispatchers.IO) { stale?.deleteRecursively() }
                    if (directory == stale) directory = null
                }
            }
        }
    }

    fun save(uri: Uri) {
        val before = mutableState.value
        val result = before.result ?: return
        val dir = directory ?: return
        if (before.stage != ExportStage.Ready) return
        if (uri.scheme != "content" || uri.toString() == before.plan?.source?.uri) {
            mutableState.value = before.copy(problem = ExportProblem.Destination); return
        }
        mutableState.value = before.copy(stage = ExportStage.Saving, progress = 0, problem = null)
        active = scope.launch {
            var acceptedEmptyTarget = false
            try {
                val bytes = result.file.length()
                val saveStart = SystemClock.elapsedRealtime()
                writer.copy(result.file, uri,
                    onAccepted = { acceptedEmptyTarget = true; writeJournal(dir, "saving", result) },
                    onProgress = { mutableState.value = mutableState.value.copy(progress = it) })
                val saveMs = SystemClock.elapsedRealtime() - saveStart
                val mbPerSec = if (saveMs > 0) (bytes / (1024.0 * 1024.0)) / (saveMs / 1000.0) else 0.0
                Log.i("HiroCutPerf", "stage=save bytes=$bytes saveMs=$saveMs mbPerSec=${String.format(java.util.Locale.US, "%.1f", mbPerSec)}")
                writeJournal(dir, "completed", result)
                withContext(Dispatchers.IO) { result.file.delete() }
                val updatedTimings = mutableState.value.timings.copy(saveMs = saveMs, outputBytes = bytes)
                if (queueIndex + 1 < queue.size) {
                    // Separate-files export: render the next clip right away;
                    // it will ask for its own destination when ready.
                    queueIndex++
                    mutableState.value = mutableState.value.copy(savedUri = uri.toString(), progress = null, timings = updatedTimings)
                    renderCurrent()
                } else {
                    mutableState.value = mutableState.value.copy(stage = ExportStage.Completed, savedUri = uri.toString(), progress = null, timings = updatedTimings)
                }
            } catch (cancel: CancellationException) {
                val deleted = if (acceptedEmptyTarget) withContext(NonCancellable) { writer.deleteIncomplete(uri) } else false
                withContext(NonCancellable) { writeJournal(dir, "ready", result) }
                mutableState.value = before.copy(problem = ExportProblem.Destination, incompleteDestination = acceptedEmptyTarget && !deleted)
                throw cancel
            } catch (_: Exception) {
                val deleted = if (acceptedEmptyTarget) writer.deleteIncomplete(uri) else false
                runCatching { writeJournal(dir, "ready", result) }
                mutableState.value = before.copy(problem = ExportProblem.Destination, incompleteDestination = acceptedEmptyTarget && !deleted)
            }
        }
    }

    fun cancel() {
        if (!mutableState.value.working || mutableState.value.stage == ExportStage.Cancelling) return
        mutableState.value = mutableState.value.copy(stage = ExportStage.Cancelling)
        active?.cancel()
    }
    fun dismiss() {
        if (mutableState.value.working) return
        queue = emptyList(); queueIndex = 0
        val old = directory
        if (mutableState.value.stage == ExportStage.Ready && old != null) {
            mutableState.value = mutableState.value.copy(stage = ExportStage.Cancelling)
            active = scope.launch {
                withContext(Dispatchers.IO) { old.deleteRecursively() }
                if (directory == old) directory = null
                mutableState.value = ExportUiState(stage = ExportStage.Idle)
            }
        } else {
            directory = null
            mutableState.value = ExportUiState(stage = ExportStage.Idle)
            scope.launch(Dispatchers.IO) { old?.deleteRecursively() }
        }
    }
    private fun fail(problem: ExportProblem, detail: String? = null) { mutableState.value = mutableState.value.copy(stage = ExportStage.Failed, problem = problem, problemDetail = detail, progress = null) }

    private suspend fun writeJournal(dir: File, stage: String, result: RenderedVideo? = null) = withContext(Dispatchers.IO) {
        val data = JSONObject().put("stage", stage)
        result?.let { data.put("duration", it.durationMs).put("width", it.width).put("height", it.height)
            .put("hasAudio", it.hasAudio).put("videoCopied", it.videoCopied).put("audioCopied", it.audioCopied).put("mode", it.mode.name).put("size", it.file.length()) }
        val file = AtomicFile(File(dir, "journal.json"))
        val stream = file.startWrite()
        try { stream.write(data.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
    }
    private fun recoverAndClean(): ExportUiState {
        root.mkdirs()
        var restored: RenderedVideo? = null
        var interrupted = false
        root.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { dir ->
            if (!dir.isDirectory || !dir.name.matches(Regex("[0-9a-f-]{36}"))) return@forEach
            try {
                val data = JSONObject(AtomicFile(File(dir, "journal.json")).openRead().bufferedReader().use { it.readText() })
                val phase = data.getString("stage")
                val file = File(dir, "output.mp4")
                if (restored == null && phase in listOf("ready", "saving") && file.isFile && file.length() == data.getLong("size") && file.length() > 0) {
                    restored = RenderedVideo(file, data.getLong("duration"), data.getInt("width"), data.getInt("height"),
                        data.getBoolean("videoCopied"), data.getBoolean("audioCopied"), ExportMode.valueOf(data.getString("mode")), data.optBoolean("hasAudio"))
                    directory = dir
                    if (phase == "saving") interrupted = true
                } else { if (phase != "completed") interrupted = true; dir.deleteRecursively() }
            } catch (_: Exception) { interrupted = true; dir.deleteRecursively() }
        }
        return if (restored != null) ExportUiState(stage = ExportStage.Ready, result = restored, recovered = true,
            incompleteDestination = interrupted, interruptedJob = interrupted)
        else ExportUiState(stage = ExportStage.Idle, interruptedJob = interrupted)
    }
}
