package com.lagradost.desktop.isolate

import com.lagradost.desktop.platform.HighPerformance
import com.lagradost.desktop.ui.fluent.Appearance

/**
 * Immutable resource budget for the out-of-process extension sandbox worker ([IsolatedHost] and [WorkerCds]).
 *
 * The worker only lives while an extension is actually in use: it is never prewarmed at startup (the measured idle
 * worker was 433-484 MB private, most of it paid before the user opened anything) and it is evicted after at most
 * 60 s idle in every mode. Low-end mode additionally tightens the Windows Job Object and JVM memory caps (scaled by
 * total RAM), caps concurrent plugin reloads to 2, and disables AppCDS training. The sandbox itself is unchanged:
 * the worker stays an isolated AppContainer process, it just is not kept alive for nothing.
 */
data class WorkerResourceBudget(
    val profileKey: String,
    val jobMemoryLimitBytes: Long,
    val initialHeapMb: Int,
    val maxHeapMb: Int,
    val maxMetaspaceMb: Int,
    val threadStackMb: Int,
    val maxHeapFreeRatio: Int,
    val minHeapFreeRatio: Int,
    val idleTimeoutMs: Long,
    val playbackIdleTimeoutMs: Long,
    val maxReloadConcurrency: Int,
    val allowPrewarm: Boolean,
    val allowCdsTraining: Boolean,
) {
    /** JVM memory and GC flags for launching [ExtensionWorker] under this resource budget. */
    fun jvmMemoryFlags(): List<String> = listOf(
        "-Xms${initialHeapMb}m",
        "-Xmx${maxHeapMb}m",
        "-XX:MaxMetaspaceSize=${maxMetaspaceMb}m",
        "-Xss${threadStackMb}m",
        "-XX:+UseSerialGC",
        "-XX:MaxHeapFreeRatio=$maxHeapFreeRatio",
        "-XX:MinHeapFreeRatio=$minHeapFreeRatio",
    )

    companion object {
        const val PROFILE_NORMAL = "normal"
        const val PROFILE_LOW_END = "low-end"

        const val NORMAL_JOB_MEMORY_LIMIT_BYTES = 1_024L * 1024 * 1024
        const val LOW_END_JOB_MEMORY_LIMIT_BYTES = 512L * 1024 * 1024

        const val NORMAL_IDLE_TIMEOUT_MS = 60_000L
        const val NORMAL_PLAYBACK_IDLE_TIMEOUT_MS = 30_000L
        const val LOW_END_IDLE_TIMEOUT_MS = 60_000L
        const val LOW_END_PLAYBACK_IDLE_TIMEOUT_MS = 15_000L

        /** Low-end budget scaled by total RAM: a 4 GB PC gets a smaller worker heap than an 8 GB one. */
        fun lowEndFor(memoryGb: Double): WorkerResourceBudget = WorkerResourceBudget(
            profileKey = PROFILE_LOW_END,
            jobMemoryLimitBytes = if (memoryGb <= 4.5) 448L * 1024 * 1024 else LOW_END_JOB_MEMORY_LIMIT_BYTES,
            initialHeapMb = 16,
            maxHeapMb = if (memoryGb <= 4.5) 224 else 256,
            maxMetaspaceMb = if (memoryGb <= 4.5) 128 else 160,
            threadStackMb = 1,
            maxHeapFreeRatio = 20,
            minHeapFreeRatio = 5,
            idleTimeoutMs = LOW_END_IDLE_TIMEOUT_MS,
            playbackIdleTimeoutMs = LOW_END_PLAYBACK_IDLE_TIMEOUT_MS,
            maxReloadConcurrency = 2,
            allowPrewarm = false,
            allowCdsTraining = false,
        )

        val lowEnd: WorkerResourceBudget get() = lowEndFor(com.lagradost.desktop.platform.LowEnd.memoryGb())

        fun normal(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            WorkerResourceBudget(
                profileKey = PROFILE_NORMAL,
                jobMemoryLimitBytes = NORMAL_JOB_MEMORY_LIMIT_BYTES,
                initialHeapMb = 32,
                maxHeapMb = 512,
                maxMetaspaceMb = 256,
                threadStackMb = 1,
                maxHeapFreeRatio = 20,
                minHeapFreeRatio = 10,
                idleTimeoutMs = NORMAL_IDLE_TIMEOUT_MS,
                playbackIdleTimeoutMs = NORMAL_PLAYBACK_IDLE_TIMEOUT_MS,
                maxReloadConcurrency = availableProcessors.coerceIn(2, 4),
                allowPrewarm = false,
                allowCdsTraining = true,
            )

        val normal: WorkerResourceBudget
            get() = normal(Runtime.getRuntime().availableProcessors())

        fun forMode(
            lowEnd: Boolean,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): WorkerResourceBudget = if (lowEnd) this.lowEnd else normal(availableProcessors)

        /** Resolves the live runtime budget from [Appearance.light], falling back to [HighPerformance.lightAtStart]. */
        fun current(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            forMode(
                lowEnd = runCatching { Appearance.light }.getOrElse { HighPerformance.lightAtStart },
                availableProcessors = availableProcessors,
            )

        /** Resolves the startup budget from [HighPerformance.lightAtStart] before UI preferences are loaded. */
        fun atStart(availableProcessors: Int = Runtime.getRuntime().availableProcessors()): WorkerResourceBudget =
            forMode(
                lowEnd = HighPerformance.lightAtStart,
                availableProcessors = availableProcessors,
            )
    }
}
