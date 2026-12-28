package io.github.sparkcyf.voicesipagent.agent

import android.content.Context
import io.github.sparkcyf.voicesipagent.agent.data.db.MizanDatabase
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomApprovalStore
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomGlassBoxRecorder
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomGrantStore
import io.github.sparkcyf.voicesipagent.agent.data.store.RoomTaskStore
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyEngine
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskEngine
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolRegistry

/** Wires Room-backed stores into a ready [TaskEngine] (no DI framework in this app). */
object AgentEngineFactory {

    fun create(
        context: Context,
        registry: ToolRegistry,
        policyVersion: String = "policy-v1",
    ): TaskEngine {
        val db = MizanDatabase.getInstance(context)
        return TaskEngine(
            registry = registry,
            policy = PolicyEngine(
                grants = RoomGrantStore(db.grantDao()),
                approvals = RoomApprovalStore(db.approvalDao()),
                policyVersion = policyVersion,
            ),
            store = RoomTaskStore(db.taskDao()),
            recorder = RoomGlassBoxRecorder(db.glassBoxEventDao()),
        )
    }
}

/**
 * Process-wide agent wiring holder, initialized by GatewayApp.onCreate.
 * Recovery (TaskRecoveryWorker) reads the registry from here; until tools
 * register (Phase 5 native tools), recovery stays inventory-only.
 */
object AgentRuntime {

    @Volatile
    var registry: ToolRegistry? = null
        private set

    fun initialize(registry: ToolRegistry) {
        this.registry = registry
    }
}
