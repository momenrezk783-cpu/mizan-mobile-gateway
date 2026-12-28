package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.glassbox.InMemoryGlassBoxRecorder
import io.github.sparkcyf.voicesipagent.agentcore.security.InMemoryApprovalStore
import io.github.sparkcyf.voicesipagent.agentcore.security.InMemoryGrantStore
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyEngine
import io.github.sparkcyf.voicesipagent.agentcore.task.InMemoryTaskStore
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskEngine
import io.github.sparkcyf.voicesipagent.agentcore.tools.LocalBusinessStore
import io.github.sparkcyf.voicesipagent.agentcore.tools.RegisteredTool
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolRegistry
import io.github.sparkcyf.voicesipagent.agentcore.tools.builtinTools

class Harness(
    val business: LocalBusinessStore = LocalBusinessStore(),
    val registry: ToolRegistry = ToolRegistry(),
    val grants: InMemoryGrantStore = InMemoryGrantStore(),
    val approvals: InMemoryApprovalStore = InMemoryApprovalStore(),
    val policy: PolicyEngine = PolicyEngine(grants, approvals),
    val taskStore: InMemoryTaskStore = InMemoryTaskStore(),
    val recorder: InMemoryGlassBoxRecorder = InMemoryGlassBoxRecorder(),
    val engine: TaskEngine,
)

/** Builds a harness with built-in tools (+ any test tools) and every tool permission granted. */
fun harness(
    business: LocalBusinessStore = LocalBusinessStore(),
    extraTools: List<RegisteredTool> = emptyList(),
    maxParallel: Int = 4,
    sleeper: suspend (Long) -> Unit = {},
): Harness {
    val registry = ToolRegistry()
    (builtinTools(business) + extraTools).forEach { registry.register(it) }
    val grants = InMemoryGrantStore(registry.all().flatMap { it.definition.requiredPermissions }.toSet())
    val approvals = InMemoryApprovalStore()
    val policy = PolicyEngine(grants, approvals)
    val taskStore = InMemoryTaskStore()
    val recorder = InMemoryGlassBoxRecorder()
    val engine = TaskEngine(registry, policy, taskStore, recorder, maxParallel = maxParallel, sleeper = sleeper)
    return Harness(business, registry, grants, approvals, policy, taskStore, recorder, engine)
}
