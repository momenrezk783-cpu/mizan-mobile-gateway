package io.github.sparkcyf.voicesipagent.agentcore.skills

import io.github.sparkcyf.voicesipagent.agentcore.task.StepOutputRef
import io.github.sparkcyf.voicesipagent.agentcore.task.StepSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskSpec
import io.github.sparkcyf.voicesipagent.agentcore.tools.RiskLevel

/**
 * Skill metadata (blueprint §D). A Skill is reusable across models: it declares its
 * contract here and builds a deterministic [TaskSpec] playbook. Models may propose
 * DAGs from registered tools, but named Skills/Playbooks are the known-task path.
 * Semantics mirror the cloud skills (`invoice-chase`, `inbox-manager`, …): drafts are
 * prepared locally, sending/paying always needs a separate approval gate.
 */
data class SkillDefinition(
    val id: String,
    val description: String,
    val requiredPermissions: Set<String>,
    val riskLevel: RiskLevel,
    val idempotent: Boolean = true,
    val capabilities: Set<String> = emptySet(),
)

class SkillRegistry {
    private val skills = LinkedHashMap<String, SkillDefinition>()

    fun register(skill: SkillDefinition) {
        require(skill.id !in skills) { "duplicate skill id: ${skill.id}" }
        skills[skill.id] = skill
    }

    fun get(id: String): SkillDefinition? = skills[id]
    fun all(): List<SkillDefinition> = skills.values.toList()
}

object Playbooks {

    /**
     * Mandatory acceptance scenario, interim local form (Phase 6; real Gmail is Phase 8):
     * list local invoices → extract → list payments (parallel) → unpaid report →
     * save record → prepare follow-ups (R1) → create drafts (R2 approval gate) →
     * send approved drafts only (R2 approval gate, non-idempotent).
     * The task pauses at WAITING_APPROVAL until the user approves the exact
     * fingerprinted actions shown in Glass Box.
     */
    fun invoiceReview(taskId: String = "invoice-review"): TaskSpec = TaskSpec(
        id = taskId,
        title = "Invoice review: unpaid report + follow-up drafts (show before sending)",
        steps = listOf(
            StepSpec("list-invoices", "business.invoices.list_local"),
            StepSpec("list-payments", "business.payments.list_local"),
            StepSpec(
                "extract", "business.invoices.extract",
                args = mapOf(
                    "invoices" to StepOutputRef("list-invoices"),
                ),
                dependsOn = setOf("list-invoices"),
            ),
            StepSpec(
                "unpaid-report", "business.report.build_unpaid",
                args = mapOf(
                    "invoices" to StepOutputRef("extract"),
                    "payments" to StepOutputRef("list-payments"),
                ),
                dependsOn = setOf("extract", "list-payments"),
            ),
            StepSpec(
                "save-report", "business.records.save",
                args = mapOf("record" to StepOutputRef("unpaid-report")),
                dependsOn = setOf("unpaid-report"),
            ),
            StepSpec(
                "prepare-followups", "business.followups.prepare",
                args = mapOf("report" to StepOutputRef("unpaid-report")),
                dependsOn = setOf("unpaid-report"),
            ),
            StepSpec(
                "create-drafts", "email.drafts.create_batch",
                args = mapOf("drafts" to StepOutputRef("prepare-followups", "drafts")),
                dependsOn = setOf("prepare-followups"),
                idempotencyKey = "$taskId:create-drafts",
            ),
            StepSpec(
                "send-approved", "email.send_batch",
                args = mapOf("draftIds" to StepOutputRef("create-drafts", "draftIds")),
                dependsOn = setOf("create-drafts"),
            ),
        ),
    )

    /** Invoice creation from an existing order (cloud `invoice-chase` counterpart, local path). */
    fun invoiceFromOrder(taskId: String, orderId: String): TaskSpec = TaskSpec(
        id = taskId,
        title = "Create invoice from order $orderId",
        steps = listOf(
            StepSpec("read-order", "orders.read_local", args = mapOf("orderId" to orderId)),
            StepSpec(
                "create-invoice", "invoices.create_from_order",
                args = mapOf("order" to StepOutputRef("read-order")),
                dependsOn = setOf("read-order"),
                idempotencyKey = "$taskId:create-invoice:$orderId",
            ),
            StepSpec(
                "save-record", "business.records.save",
                args = mapOf("record" to StepOutputRef("create-invoice")),
                dependsOn = setOf("create-invoice"),
            ),
        ),
    )

    /** Email review + summarisation over locally stored mail (interim; Gmail is Phase 8). */
    fun emailReview(taskId: String = "email-review"): TaskSpec = TaskSpec(
        id = taskId,
        title = "Review and summarise local inbox",
        steps = listOf(
            StepSpec("read-email", "email.read_local"),
            StepSpec(
                "summarise", "email.summarize_local",
                args = mapOf("emails" to StepOutputRef("read-email")),
                dependsOn = setOf("read-email"),
            ),
            StepSpec(
                "save-summary", "business.records.save",
                args = mapOf("record" to StepOutputRef("summarise")),
                dependsOn = setOf("summarise"),
            ),
        ),
    )

    /** Customer follow-up preparation: report → prepared drafts, stopping at the email.draft R2 gate. */
    fun customerFollowup(taskId: String = "customer-followup"): TaskSpec = TaskSpec(
        id = taskId,
        title = "Prepare customer follow-ups for unpaid invoices",
        steps = listOf(
            StepSpec("list-invoices", "business.invoices.list_local"),
            StepSpec("list-payments", "business.payments.list_local"),
            StepSpec(
                "extract", "business.invoices.extract",
                args = mapOf("invoices" to StepOutputRef("list-invoices")),
                dependsOn = setOf("list-invoices"),
            ),
            StepSpec(
                "unpaid-report", "business.report.build_unpaid",
                args = mapOf(
                    "invoices" to StepOutputRef("extract"),
                    "payments" to StepOutputRef("list-payments"),
                ),
                dependsOn = setOf("extract", "list-payments"),
            ),
            StepSpec(
                "prepare-followups", "business.followups.prepare",
                args = mapOf("report" to StepOutputRef("unpaid-report")),
                dependsOn = setOf("unpaid-report"),
            ),
            StepSpec(
                "create-drafts", "email.drafts.create_batch",
                args = mapOf("drafts" to StepOutputRef("prepare-followups", "drafts")),
                dependsOn = setOf("prepare-followups"),
                idempotencyKey = "$taskId:create-drafts",
            ),
        ),
    )
}

fun defaultSkillRegistry(): SkillRegistry = SkillRegistry().apply {
    register(
        SkillDefinition(
            id = "invoice-review", description = "Review incoming invoices, compare with payments, draft follow-ups for approval",
            requiredPermissions = setOf("business.read", "business.write", "email.draft", "email.send"),
            riskLevel = RiskLevel.R2, capabilities = setOf("invoices", "payments", "email.drafts"),
        ),
    )
    register(
        SkillDefinition(
            id = "invoice-from-order", description = "Create an invoice from an existing order",
            requiredPermissions = setOf("business.read", "business.write"),
            riskLevel = RiskLevel.R1, capabilities = setOf("invoices", "orders"),
        ),
    )
    register(
        SkillDefinition(
            id = "email-review", description = "Review and summarise inbox (local interim)",
            requiredPermissions = setOf("email.read", "business.write"),
            riskLevel = RiskLevel.R1, capabilities = setOf("email.read"),
        ),
    )
    register(
        SkillDefinition(
            id = "customer-followup", description = "Prepare follow-up drafts for unpaid invoices (approval before sending)",
            requiredPermissions = setOf("business.read", "email.draft"),
            riskLevel = RiskLevel.R2, capabilities = setOf("invoices", "email.drafts"),
        ),
    )
}
