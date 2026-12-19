package org.phononai.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.phononai.app.ui.AgentTurnSmoke
import org.phononai.app.ui.SmokeOutcome
import org.phononai.app.ui.SmokeResult
import org.phononai.app.ui.SmokeRun

/** Same-process handle from the activity to the running service. */
object AppState {
    @Volatile var service: PhononService? = null

    /** Idle shape, mirrored here so the Serve and Settings screens agree. */
    var presenceShape by mutableStateOf("aura")

    /**
     * "Test this node" is a blocking request with a 900 s read timeout. Its
     * state lives at process scope, not in a composition remember, so a rotation
     * cannot drop the running flag while the request continues. A process death
     * ends both the request and this state, so they stay consistent.
     */
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeSmoke: SmokeRun? = null

    var smokeRunning by mutableStateOf(false)
    var smokeResult by mutableStateOf<SmokeResult?>(null)
    var smokeDialog by mutableStateOf<String?>(null)

    /** Load the last stored result once per process for the Serve card. */
    fun loadStoredSmoke(settings: Settings) {
        if (smokeResult == null) {
            smokeResult = AgentTurnSmoke.parseStored(
                settings.nodeSmokeHistory.firstOrNull()?.toString(),
            )
        }
    }

    fun startSmoke(settings: Settings) {
        if (smokeRunning) return
        val run = SmokeRun()
        activeSmoke = run
        smokeRunning = true
        smokeDialog = null
        processScope.launch {
            val outcome = try {
                withContext(Dispatchers.IO) { AgentTurnSmoke.run(settings, run) }
            } catch (t: Throwable) {
                if (run.isCancelled) {
                    SmokeOutcome.Cancelled
                } else {
                    SmokeOutcome.Failed(
                        "Test request failed: ${t.javaClass.simpleName}: ${t.message}",
                    )
                }
            }
            if (activeSmoke === run) {
                activeSmoke = null
                smokeRunning = false
            }
            when (outcome) {
                is SmokeOutcome.Success -> smokeResult = outcome.result
                is SmokeOutcome.Refused -> smokeDialog = outcome.message
                is SmokeOutcome.Failed -> smokeDialog = outcome.message
                SmokeOutcome.Cancelled -> Unit
            }
        }
    }

    /** Disconnect the active request; the running state clears when it returns. */
    fun cancelSmoke() {
        activeSmoke?.cancel()
    }
}
