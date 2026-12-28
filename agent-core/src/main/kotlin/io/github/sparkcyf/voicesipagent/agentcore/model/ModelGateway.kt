package io.github.sparkcyf.voicesipagent.agentcore.model

import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyEngine
import io.github.sparkcyf.voicesipagent.agentcore.security.Provenance
import io.github.sparkcyf.voicesipagent.agentcore.task.StepSpec
import io.github.sparkcyf.voicesipagent.agentcore.tools.DataClass

data class RouteRequest(
    val userText: String,
    val availableTools: Set<String>,
    val dataClass: DataClass = DataClass.INTERNAL,
    /** True only after explicit user approval to share this data class with a cloud model. */
    val cloudApproved: Boolean = false,
    val provenance: Provenance = Provenance.USER,
)

/** A model may only *propose*. Execution happens exclusively via TaskEngine + PolicyEngine. */
sealed interface RouteProposal {
    data class ToolCall(val toolId: String, val args: Map<String, Any?> = emptyMap(), val confidence: Double = 1.0) : RouteProposal
    data class Plan(val steps: List<StepSpec>, val confidence: Double = 1.0) : RouteProposal
    data class Clarify(val question: String) : RouteProposal
    data class NoMatch(val reason: String) : RouteProposal
}

interface ModelAdapter {
    val id: String
    suspend fun propose(request: RouteRequest): RouteProposal
}

/** Deterministic offline rules for tests and the no-model path. Never executes anything. */
class MockModelAdapter(
    override val id: String = "mock",
    private val custom: (suspend (RouteRequest) -> RouteProposal)? = null,
) : ModelAdapter {
    override suspend fun propose(request: RouteRequest): RouteProposal {
        custom?.let { return it(request) }
        val text = request.userText
        return when {
            "note" in text.lowercase() && "notes.create" in request.availableTools -> {
                val body = text.substringAfter(":", text).trim().ifBlank { text }
                RouteProposal.ToolCall("notes.create", mapOf("text" to body))
            }
            "flashlight" in text.lowercase() && "device.flashlight" in request.availableTools ->
                RouteProposal.ToolCall("device.flashlight", mapOf("on" to true))
            text.isBlank() -> RouteProposal.Clarify("What would you like me to do?")
            else -> RouteProposal.Clarify("I need a bit more detail before I can plan that.")
        }
    }
}

/**
 * Optional cloud reasoning (blueprint §4). The transport is injected by the Android layer
 * (signed call to the existing Mizan cloud / Hub inference API) — this core stays
 * network-free and testable. SENSITIVE data is refused before the transport is invoked.
 */
class CloudModelAdapter(
    override val id: String = "cloud",
    private val policy: PolicyEngine? = null,
    private val transport: suspend (RouteRequest) -> RouteProposal,
) : ModelAdapter {
    override suspend fun propose(request: RouteRequest): RouteProposal {
        val allowed = policy?.cloudAllowed(request.dataClass, request.cloudApproved)
            ?: (request.dataClass != DataClass.SENSITIVE || request.cloudApproved)
        if (!allowed) {
            return RouteProposal.Clarify("Sensitive data cannot be sent to a cloud model without explicit approval.")
        }
        return runCatching { transport(request) }
            .getOrElse { RouteProposal.NoMatch("cloud_unavailable: ${it.message}") }
    }
}

/**
 * Phase 7 placeholder. No local inference exists in any Mizan repo yet (verified in
 * Phase 0); this adapter honestly reports unavailability until a LiteRT/FunctionGemma
 * build is benchmarked on target hardware. The rest of the app must not depend on it.
 */
class FunctionGemmaModelAdapter(override val id: String = "functiongemma-local") : ModelAdapter {
    override suspend fun propose(request: RouteRequest): RouteProposal =
        RouteProposal.NoMatch("functiongemma_not_available: phase 7 device benchmark pending")
}

/** Tries adapters in order; the first non-NoMatch proposal wins. Proposals are never executed here. */
class ModelGateway(private val adapters: List<ModelAdapter>) {
    suspend fun route(request: RouteRequest): RouteProposal {
        var lastNoMatch: RouteProposal.NoMatch? = null
        for (adapter in adapters) {
            when (val proposal = adapter.propose(request)) {
                is RouteProposal.NoMatch -> lastNoMatch = proposal
                else -> return proposal
            }
        }
        return lastNoMatch ?: RouteProposal.Clarify("No model adapter available.")
    }
}
