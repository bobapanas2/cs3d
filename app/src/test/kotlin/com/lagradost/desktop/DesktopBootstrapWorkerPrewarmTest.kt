package com.lagradost.desktop

import com.lagradost.desktop.isolate.WorkerResourceBudget
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopBootstrapWorkerPrewarmTest {

    @Test
    fun prewarmIsSkippedWhenLowEndModeIsActiveAtStartup() {
        // Low-end startup budget must skip eager worker prewarm even when isolation and online plugins are present
        assertFalse(
            DesktopBootstrap.shouldPrewarmWorker(
                isolationEnabled = true,
                hasOnlinePlugins = true,
                budget = WorkerResourceBudget.lowEnd,
            ),
        )

        // Boba: the worker is never prewarmed, in any mode; it starts when an extension is first used
        assertFalse(
            DesktopBootstrap.shouldPrewarmWorker(
                isolationEnabled = true,
                hasOnlinePlugins = true,
                budget = WorkerResourceBudget.normal,
            ),
        )

        // Disabled isolation or no online plugins never prewarm
        assertFalse(
            DesktopBootstrap.shouldPrewarmWorker(
                isolationEnabled = false,
                hasOnlinePlugins = true,
                budget = WorkerResourceBudget.normal,
            ),
        )
        assertFalse(
            DesktopBootstrap.shouldPrewarmWorker(
                isolationEnabled = true,
                hasOnlinePlugins = false,
                budget = WorkerResourceBudget.normal,
            ),
        )
    }
}
