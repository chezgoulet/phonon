package org.phononai.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the llama-server argv against silent flag drift. */
class ServerArgsTest {

    private val plan = PerfPlan(
        allowed = listOf(0, 1, 2, 3, 4, 5, 6, 7),
        mode = "background",
        cluster = listOf(0, 1, 2, 3),
        cpuRange = "6-7",
        threads = 4,
        prio = -10,
        prioBatch = -10,
        threadsSet = false,
        cpuRangeSet = false,
        prioSet = false,
        prefillThreads = 4,
        allowedCount = 8,
        clusterCount = 3,
        clusterLabel = "0-3:1800, 4-6:2400, 7:2800",
    )

    private fun args(): List<String> = buildServerArgs(
        model = File("/tmp/model.gguf"),
        projector = null,
        logFile = File("/tmp/llama-server.log"),
        plan = plan,
        contextSize = 32768,
        reasoning = true,
        alias = "qwen3.5-2b",
        backendPort = 18080,
        loadMode = "mmap",
    )

    @Test
    fun serverArgsDisableFit() {
        val args = args()
        val index = args.indexOf("-fit")
        assertTrue("server argv must keep -fit off", index >= 0)
        assertEquals("off", args.getOrNull(index + 1))
    }
}
