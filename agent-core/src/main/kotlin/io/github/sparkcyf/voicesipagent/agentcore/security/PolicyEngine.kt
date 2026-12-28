package io.github.sparkcyf.voicesipagent.agentcore.security

import io.github.sparkcyf.voicesipagent.agentcore.tools.DataClass
import io.github.sparkcyf.voicesipagent.agentcore.tools.RegisteredTool
import io.github.sparkcyf.voicesipagent.agentcore.tools.RiskLevel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Where a piece of text came from. Only USER/SYSTEM text may become instructions. */
enum class Provenance { USER, SYSTEM, TOOL_OUTPUT, EXTERNAL }

object PromptGuards {
    /**
     * Treats untrusted text strictly as data: strips control characters, bounds length.
     * Safety does not depend on this filter alone — approvals/grants additionally require
     * an explicit user actor (see [PolicyEngine.approve]), so injected text in tool output
     * or email content can never approve its own follow-up actions.
     */
    fun sanitizeUntrusted(raw: String, provenance: Provenance, maxChars: Int = 2000): String {
        val cleaned = raw.filter { it == '\n' || it == '\t' || it >= ' ' }
        return if (provenance == Provenance.USER || provenance == Provenance.SYSTEM) {
            cleaned
        } else {
            cleaned.take(maxChars)
        }
    }
}

data class Approval(
    val id: String,
    val toolId: String,
    val fingerprint: String,
    val grantedBy: String = "user",
    val grantedAtMs: Long,
    val expiresAtMs: Long,
    val stepUpVerified: Boolean = false,
    val revoked: Boolean = false,
)

interface ApprovalStore {
    fun find(toolId: String, fingerprint: String): Approval?
    fun save(approval: Approval)
    fun revoke(id: String)
}

class InMemoryApprovalStore : ApprovalStore {
    private val byId = ConcurrentHashMap<String, Approval>()

    // Prefer the most-qualified approval (step-up beats plain, then latest) so a plain
    // approval can never shadow a later step-up approval for the same fingerprint.
    // Room-backed stores must mirror this ordering.
    override fun find(toolId: String, fingerprint: String): Approval? =
        byId.values
            .filter { it.toolId == toolId && it.fingerprint == fingerprint && !it.revoked }
            .maxWithOrNull(compareBy<Approval> { it.stepUpVerified }.thenBy { it.grantedAtMs })

    override fun save(approval: Approval) {
        byId[approval.id] = approval
    }

    override fun revoke(id: String) {
        byId[id]?.let { byId[id] = it.copy(revoked = true) }
    }
}

/** Application capability grants (distinct from Android runtime permissions, checked in :agent). */
interface GrantStore {
    fun isGranted(permission: String): Boolean
    fun grant(permission: String)
}

class InMemoryGrantStore(initial: Set<String> = emptySet()) : GrantStore {
    private val granted = ConcurrentHashMap.newKeySet<String>().also { it.addAll(initial) }
    override fun isGranted(permission: String): Boolean = permission in granted
    override fun grant(permission: String) {
        granted += permission
    }
}

object Fingerprinter {
    /**
     * Action fingerprint over tool id + canonicalised resolved args + policy version.
     * Any parameter change produces a different fingerprint, invalidating old approvals
     * (blueprint §E). Args are canonicalised recursively (maps sorted by key) — this is a
     * local integrity hash, never a secret and never sent anywhere.
     */
    fun fingerprint(toolId: String, args: Map<String, Any?>, policyVersion: String): String {
        val canonical = buildString {
            append(policyVersion).append('|').append(toolId)
            for ((key, value) in args.toSortedMap()) {
                append('|').append(key).append('=').append(encode(value))
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun encode(value: Any?): String = when (value) {
        null -> "null"
        is String -> "s:$value"
        is Number, is Boolean -> "n:$value"
        is List<*> -> value.joinToString(prefix = "[", postfix = "]") { encode(it) }
        is Map<*, *> -> value.entries
            .sortedBy { it.key.toString() }
            .joinToString(prefix = "{", postfix = "}") { "${it.key}=${encode(it.value)}" }
        else -> "o:${value::class.simpleName}:$value"
    }
}

data class PolicyDecision(
    val type: Type,
    val reason: String,
    val riskLevel: RiskLevel,
    val fingerprint: String,
) {
    enum class Type { ALLOW, REQUIRE_APPROVAL, DENY }
}

/**
 * Separate Policy Engine (blueprint §E). Models never call [approve] — it rejects any
 * actor other than the device owner ("user"). R0/R1 (local, reversible) run under grants;
 * R2 (external, e.g. sending) needs a matching unexpired approval; R3 additionally needs
 * step-up verification recorded on the approval.
 */
class PolicyEngine(
    private val grants: GrantStore,
    private val approvals: ApprovalStore,
    val policyVersion: String = "policy-v1",
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    fun fingerprint(toolId: String, args: Map<String, Any?>): String =
        Fingerprinter.fingerprint(toolId, args, policyVersion)

    private fun validApproval(toolId: String, fingerprint: String): Approval? =
        approvals.find(toolId, fingerprint)?.takeIf { it.expiresAtMs > clockMs() && !it.revoked }

    fun evaluate(tool: RegisteredTool, args: Map<String, Any?>): PolicyDecision {
        val def = tool.definition
        val fp = fingerprint(def.id, args)
        val missing = def.requiredPermissions.firstOrNull { !grants.isGranted(it) }
        if (missing != null) {
            return PolicyDecision(PolicyDecision.Type.DENY, "missing permission: $missing", def.riskLevel, fp)
        }
        return when (def.riskLevel) {
            RiskLevel.R0, RiskLevel.R1 ->
                PolicyDecision(PolicyDecision.Type.ALLOW, "local ${def.riskLevel} allowed", def.riskLevel, fp)
            RiskLevel.R2 -> {
                val ok = validApproval(def.id, fp) != null
                PolicyDecision(
                    if (ok) PolicyDecision.Type.ALLOW else PolicyDecision.Type.REQUIRE_APPROVAL,
                    if (ok) "approved" else "r2_requires_approval", def.riskLevel, fp,
                )
            }
            RiskLevel.R3 -> {
                val approval = validApproval(def.id, fp)
                when {
                    approval == null ->
                        PolicyDecision(PolicyDecision.Type.REQUIRE_APPROVAL, "r3_requires_approval", def.riskLevel, fp)
                    !approval.stepUpVerified ->
                        PolicyDecision(PolicyDecision.Type.REQUIRE_APPROVAL, "r3_requires_step_up", def.riskLevel, fp)
                    else ->
                        PolicyDecision(PolicyDecision.Type.ALLOW, "approved_with_step_up", def.riskLevel, fp)
                }
            }
        }
    }

    /** Cloud data-minimisation: SENSITIVE content leaves the device only with explicit approval. */
    fun cloudAllowed(dataClass: DataClass, cloudApproved: Boolean): Boolean =
        dataClass != DataClass.SENSITIVE || cloudApproved

    private val approvalSeq = java.util.concurrent.atomic.AtomicLong(0)

    fun approve(
        toolId: String,
        fingerprint: String,
        ttlMs: Long,
        stepUpVerified: Boolean = false,
        grantedBy: String = "user",
    ): Approval {
        require(grantedBy == "user") {
            "only the device owner can approve; models must never grant their own permissions"
        }
        val now = clockMs()
        val approval = Approval(
            id = "appr_${toolId}_${now}_${approvalSeq.incrementAndGet()}_${fingerprint.take(8)}",
            toolId = toolId,
            fingerprint = fingerprint,
            grantedBy = grantedBy,
            grantedAtMs = now,
            expiresAtMs = now + ttlMs,
            stepUpVerified = stepUpVerified,
        )
        approvals.save(approval)
        return approval
    }

    fun revoke(approvalId: String) = approvals.revoke(approvalId)
}
