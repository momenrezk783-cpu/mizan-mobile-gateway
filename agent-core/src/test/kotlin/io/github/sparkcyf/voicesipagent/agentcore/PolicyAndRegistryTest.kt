package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.model.CloudModelAdapter
import io.github.sparkcyf.voicesipagent.agentcore.model.FunctionGemmaModelAdapter
import io.github.sparkcyf.voicesipagent.agentcore.model.MockModelAdapter
import io.github.sparkcyf.voicesipagent.agentcore.model.ModelGateway
import io.github.sparkcyf.voicesipagent.agentcore.model.RouteProposal
import io.github.sparkcyf.voicesipagent.agentcore.model.RouteRequest
import io.github.sparkcyf.voicesipagent.agentcore.security.InMemoryApprovalStore
import io.github.sparkcyf.voicesipagent.agentcore.security.InMemoryGrantStore
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyDecision
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyEngine
import io.github.sparkcyf.voicesipagent.agentcore.tools.DataClass
import io.github.sparkcyf.voicesipagent.agentcore.tools.FieldSpec
import io.github.sparkcyf.voicesipagent.agentcore.tools.FieldType
import io.github.sparkcyf.voicesipagent.agentcore.tools.RegisteredTool
import io.github.sparkcyf.voicesipagent.agentcore.tools.RiskLevel
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolRegistry
import io.github.sparkcyf.voicesipagent.agentcore.tools.validateArgs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PolicyAndRegistryTest {

    private fun tool(id: String, risk: RiskLevel, vararg perms: String) = RegisteredTool(
        io.github.sparkcyf.voicesipagent.agentcore.tools.ToolDefinition(
            id = id, description = "t", riskLevel = risk, requiredPermissions = perms.toSet(),
        ),
    ) { _, _ -> io.github.sparkcyf.voicesipagent.agentcore.tools.ToolOutcome.Success("ok") }

    @Test fun r0AndR1AllowedWithGrants() {
        val policy = PolicyEngine(InMemoryGrantStore(setOf("p")), InMemoryApprovalStore())
        assertEquals(PolicyDecision.Type.ALLOW, policy.evaluate(tool("t.r0", RiskLevel.R0, "p"), emptyMap()).type)
        assertEquals(PolicyDecision.Type.ALLOW, policy.evaluate(tool("t.r1", RiskLevel.R1, "p"), emptyMap()).type)
    }

    @Test fun missingPermissionIsDenied() {
        val policy = PolicyEngine(InMemoryGrantStore(), InMemoryApprovalStore())
        val decision = policy.evaluate(tool("t.r0", RiskLevel.R0, "absent.perm"), emptyMap())
        assertEquals(PolicyDecision.Type.DENY, decision.type)
    }

    @Test fun r2RequiresApprovalThenExactApprovalAllows() {
        val policy = PolicyEngine(InMemoryGrantStore(setOf("email.send")), InMemoryApprovalStore())
        val send = tool("email.send_batch", RiskLevel.R2, "email.send")
        val args = mapOf<String, Any?>("draftIds" to listOf("draft-1"))
        assertEquals(PolicyDecision.Type.REQUIRE_APPROVAL, policy.evaluate(send, args).type)
        val fp = policy.fingerprint("email.send_batch", args)
        policy.approve("email.send_batch", fp, ttlMs = 600_000)
        assertEquals(PolicyDecision.Type.ALLOW, policy.evaluate(send, args).type)
    }

    @Test fun changedParametersInvalidateApproval() {
        val policy = PolicyEngine(InMemoryGrantStore(setOf("email.send")), InMemoryApprovalStore())
        val send = tool("email.send_batch", RiskLevel.R2, "email.send")
        val args = mapOf<String, Any?>("draftIds" to listOf("draft-1"))
        policy.approve("email.send_batch", policy.fingerprint("email.send_batch", args), ttlMs = 600_000)
        val tampered = mapOf<String, Any?>("draftIds" to listOf("draft-2"))
        assertEquals(PolicyDecision.Type.REQUIRE_APPROVAL, policy.evaluate(send, tampered).type)
    }

    @Test fun expiredApprovalIsDenied() {
        var now = 1_000_000L
        val policy = PolicyEngine(
            InMemoryGrantStore(setOf("email.send")), InMemoryApprovalStore(),
            clockMs = { now },
        )
        val send = tool("email.send_batch", RiskLevel.R2, "email.send")
        val args = mapOf<String, Any?>("draftIds" to listOf("draft-1"))
        policy.approve("email.send_batch", policy.fingerprint("email.send_batch", args), ttlMs = 500)
        assertEquals(PolicyDecision.Type.ALLOW, policy.evaluate(send, args).type)
        now += 600
        assertEquals(PolicyDecision.Type.REQUIRE_APPROVAL, policy.evaluate(send, args).type)
    }

    @Test fun r3NeedsStepUpVerifiedApproval() {
        val policy = PolicyEngine(InMemoryGrantStore(setOf("pay")), InMemoryApprovalStore())
        val pay = tool("finance.transfer", RiskLevel.R3, "pay")
        val args = mapOf<String, Any?>("to" to "acct-1", "amountPiastres" to 1000L)
        val fp = policy.fingerprint("finance.transfer", args)
        assertEquals(PolicyDecision.Type.REQUIRE_APPROVAL, policy.evaluate(pay, args).type)
        policy.approve("finance.transfer", fp, ttlMs = 600_000, stepUpVerified = false)
        val afterPlain = policy.evaluate(pay, args)
        assertEquals(PolicyDecision.Type.REQUIRE_APPROVAL, afterPlain.type)
        assertEquals("r3_requires_step_up", afterPlain.reason)
        policy.approve("finance.transfer", fp, ttlMs = 600_000, stepUpVerified = true)
        assertEquals(PolicyDecision.Type.ALLOW, policy.evaluate(pay, args).type)
    }

    @Test fun modelCannotApproveItsOwnActions() {
        val policy = PolicyEngine(InMemoryGrantStore(), InMemoryApprovalStore())
        try {
            policy.approve("email.send_batch", "fp", ttlMs = 1_000, grantedBy = "model")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("only the device owner"))
        }
    }

    @Test fun fingerprintIsDeterministicAndOrderInsensitive() {
        fun fp(args: Map<String, Any?>) =
            io.github.sparkcyf.voicesipagent.agentcore.security.Fingerprinter.fingerprint("t", args, "policy-v1")
        val a = fp(mapOf("b" to 2, "a" to 1))
        val b = fp(mapOf("a" to 1, "b" to 2))
        val c = fp(mapOf("a" to 1, "b" to 3))
        assertEquals(a, b)
        assertFalse(a == c)
    }

    @Test fun cloudDataMinimisationMatrix() {
        val policy = PolicyEngine(InMemoryGrantStore(), InMemoryApprovalStore())
        assertFalse(policy.cloudAllowed(DataClass.SENSITIVE, cloudApproved = false))
        assertTrue(policy.cloudAllowed(DataClass.SENSITIVE, cloudApproved = true))
        assertTrue(policy.cloudAllowed(DataClass.PERSONAL, cloudApproved = false))
        assertTrue(policy.cloudAllowed(DataClass.PUBLIC, cloudApproved = false))
    }

    @Test fun registryRejectsDuplicatesAndUnknown() {
        val registry = ToolRegistry()
        registry.register(tool("t.a", RiskLevel.R0))
        try {
            registry.register(tool("t.a", RiskLevel.R0))
            fail("expected duplicate rejection")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("duplicate tool id"))
        }
        assertEquals(null, registry.get("nope"))
        try {
            registry.require("nope")
            fail("expected unknown tool")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("unknown tool"))
        }
    }

    @Test fun argValidationChecksRequiredAndTypes() {
        val def = io.github.sparkcyf.voicesipagent.agentcore.tools.ToolDefinition(
            id = "t.v", description = "t",
            inputSchema = listOf(
                FieldSpec("text", FieldType.STRING, required = true),
                FieldSpec("count", FieldType.INT),
                FieldSpec("tags", FieldType.STRING_LIST),
            ),
        )
        assertTrue(validateArgs(def, emptyMap()).any { it.contains("missing required field: text") })
        assertTrue(validateArgs(def, mapOf("text" to 42)).any { it.contains("expected STRING") })
        assertTrue(validateArgs(def, mapOf("text" to "x", "count" to "no")).any { it.contains("expected INT") })
        assertTrue(validateArgs(def, mapOf("text" to "x", "tags" to listOf(1, 2))).any { it.contains("expected STRING_LIST") })
        assertTrue(validateArgs(def, mapOf("text" to "x", "count" to 3, "tags" to listOf("a"))).isEmpty())
    }

    @Test fun mockModelRoutesNoteRequest() = runBlocking {
        val gateway = ModelGateway(listOf(MockModelAdapter()))
        val proposal = gateway.route(RouteRequest("create a note: buy milk", setOf("notes.create")))
        assertTrue(proposal is RouteProposal.ToolCall)
        proposal as RouteProposal.ToolCall
        assertEquals("notes.create", proposal.toolId)
        assertTrue((proposal.args["text"] as String).contains("buy milk"))
    }

    @Test fun cloudAdapterRefusesSensitiveDataWithoutApproval() = runBlocking {
        var invoked = false
        val cloud = CloudModelAdapter(policy = PolicyEngine(InMemoryGrantStore(), InMemoryApprovalStore())) {
            invoked = true
            RouteProposal.Clarify("should not happen")
        }
        val blocked = cloud.propose(RouteRequest("secret", setOf("notes.create"), dataClass = DataClass.SENSITIVE, cloudApproved = false))
        assertTrue(blocked is RouteProposal.Clarify)
        assertFalse(invoked)
        val allowed = cloud.propose(RouteRequest("hello", setOf("notes.create"), dataClass = DataClass.INTERNAL))
        assertTrue(allowed is RouteProposal.Clarify)
        assertTrue(invoked)
    }

    @Test fun functionGemmaAdapterHonestlyReportsUnavailable() = runBlocking {
        val proposal = FunctionGemmaModelAdapter().propose(RouteRequest("anything", setOf("notes.create")))
        assertTrue(proposal is RouteProposal.NoMatch)
        assertTrue((proposal as RouteProposal.NoMatch).reason.contains("functiongemma_not_available"))
    }

    @Test fun gatewayFallsThroughToNextAdapter() = runBlocking {
        val gateway = ModelGateway(listOf(FunctionGemmaModelAdapter(), MockModelAdapter()))
        val proposal = gateway.route(RouteRequest("note: hi", setOf("notes.create")))
        assertTrue(proposal is RouteProposal.ToolCall)
    }
}

