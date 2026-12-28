package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassStatus
import io.github.sparkcyf.voicesipagent.agentcore.skills.Playbooks
import io.github.sparkcyf.voicesipagent.agentcore.task.StepState
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mandatory acceptance scenario (blueprint §7), interim local form: local invoice
 * texts → extract → compare with recorded payments → unpaid report saved →
 * follow-up drafts prepared → shown to the user → explicit approval →
 * only approved drafts are sent. State survives "app closure" via the TaskStore
 * (re-execute on the same spec resumes; proven here by three separate execute calls).
 */
class InvoiceReviewE2ETest {

    @Test fun invoiceReviewWaitsForApprovalThenSendsOnlyApprovedDrafts() = runBlocking {
        val h = harness()
        h.business.invoices += mapOf("rawText" to "INV-1001 customer=Acme total_piastres=150000")
        h.business.invoices += mapOf("rawText" to "INV-1001 customer=Acme total_piastres=150000") // duplicate
        h.business.invoices += mapOf("rawText" to "INV-1002 customer=Beta total_piastres=50000")
        h.business.invoices += mapOf("rawText" to "unparseable garbage")
        h.business.payments += mapOf("invoiceNumber" to "INV-1002", "amountPiastres" to 50_000L)

        val spec = Playbooks.invoiceReview("invoice-review-e2e")

        // Run 1: everything local runs; task stops at the draft-creation approval gate.
        val r1 = h.engine.execute(spec)
        assertEquals(TaskState.WAITING_APPROVAL, r1.state)
        assertEquals(setOf("create-drafts"), r1.pendingApprovals.map { it.stepId }.toSet())
        assertEquals(0, h.business.drafts.size)
        assertTrue(h.business.sentDraftIds.isEmpty())
        assertEquals(1, h.business.records.size) // unpaid report saved before the gate

        @Suppress("UNCHECKED_CAST")
        val report = r1.outputs["unpaid-report"] as Map<String, Any?>
        assertEquals(1, report["unpaidCount"])
        assertEquals(150_000L, report["totalUnpaidPiastres"])

        // User reviews Glass Box and approves the exact fingerprinted draft action.
        r1.pendingApprovals.forEach { h.policy.approve(it.toolId, it.fingerprint, ttlMs = 600_000) }

        // Run 2 ("app reopened"): drafts created; now stops at the send gate. Nothing sent yet.
        val r2 = h.engine.execute(spec)
        assertEquals(TaskState.WAITING_APPROVAL, r2.state)
        assertEquals(setOf("send-approved"), r2.pendingApprovals.map { it.stepId }.toSet())
        assertEquals(1, h.business.drafts.size)
        assertEquals("draft", h.business.drafts[0]["status"])
        assertTrue(h.business.sentDraftIds.isEmpty())

        r2.pendingApprovals.forEach { h.policy.approve(it.toolId, it.fingerprint, ttlMs = 600_000) }

        // Run 3: approved send executes and verifies.
        val r3 = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, r3.state)
        assertEquals(StepState.SUCCEEDED, r3.stepStates["send-approved"])
        assertEquals(1, h.business.sentDraftIds.size)
        assertEquals("sent", h.business.drafts[0]["status"])

        // Glass Box proves the whole story without exposing reasoning or secrets.
        val statuses = h.recorder.statuses(spec.id)
        assertTrue(statuses.contains(GlassStatus.WAITING_APPROVAL))
        assertTrue(statuses.contains(GlassStatus.VERIFIED))
        assertTrue(statuses.contains(GlassStatus.EXECUTED))
        val stored = h.taskStore.load(spec.id)
        assertEquals(TaskState.SUCCEEDED, stored?.state)
    }

    @Test fun invoiceFromOrderPlaybookCreatesInvoice() = runBlocking {
        val h = harness()
        h.business.orders += mapOf("id" to "ord-1", "customer" to "Gamma", "amountPiastres" to 75_000L)
        val report = h.engine.execute(Playbooks.invoiceFromOrder("inv-from-order", "ord-1"))
        assertEquals(TaskState.SUCCEEDED, report.state)
        assertEquals(1, h.business.invoices.size)
        assertEquals("Gamma", h.business.invoices[0]["customer"])
    }
}
