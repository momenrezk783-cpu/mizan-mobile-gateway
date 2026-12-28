package io.github.sparkcyf.voicesipagent.app

import android.app.Application
import io.github.sparkcyf.voicesipagent.agent.AgentRuntime
import io.github.sparkcyf.voicesipagent.agent.background.TaskRecoveryScheduler
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolRegistry

class GatewayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Agent runtime: tools register here as Phase 5 native tools land; recovery
        // resumes persisted non-terminal tasks whose tools are all registered.
        AgentRuntime.initialize(ToolRegistry())
        TaskRecoveryScheduler.enqueue(this)
        // Telecom may start our process just to bind the InCallService, so the runtime (and with
        // it the CellularEndpoint) must exist before any activity or service runs.
        GatewayRuntime.get(this).start()
        GatewayService.start(this)
    }
}
