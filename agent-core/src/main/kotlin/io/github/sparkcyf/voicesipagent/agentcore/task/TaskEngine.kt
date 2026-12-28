package io.github.sparkcyf.voicesipagent.agentcore.task

import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassBoxEvent
import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassBoxRecorder
import io.github.sparkcyf.voicesipagent.agentcore.glassbox.GlassStatus
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyDecision
import io.github.sparkcyf.voicesipagent.agentcore.security.PolicyEngine
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolContext
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolOutcome
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolRegistry
import io.github.sparkcyf.voicesipagent.agentcore.tools.validateArgs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

enum class StepState { PENDING, RUNNING, WAITING_APPROVAL, SUCCEEDED, FAILED, OUTCOME_UNKNOWN, SKIPPED, CANCELLED }

enum class TaskState {
    RECEIVED, PLANNED, VALIDATED, WAITING_APPROVAL, RUNNING, PAUSED,
    SUCCEEDED, FAILED, PARTIALLY_COMPLETED, OUTCOME_UNKNOWN, CANCELLED,
}

/** Reference to another step's output, resolved by the engine at run time (result passing). */
data class StepOutputRef(val stepId: String, val field: String? = null)

data class StepSpec(
    val id: String,
    val toolId: String,
    val args: Map<String, Any?> = emptyMap(),
    val dependsOn: Set<String> = emptySet(),
    /** Null = tool default (maxRetries + 1). Non-idempotent tools are always capped at 1 attempt. */
    val maxAttempts: Int? = null,
    val idempotencyKey: String? = null,
)

data class TaskSpec(
    val id: String,
    val title: String,
    val steps: List<StepSpec>,
    val createdBy: String = "user",
)

data class StoredStepResult(
    val stepId: String,
    val state: StepState,
    val output: Any? = null,
    val error: String? = null,
    val attempts: Int = 0,
)

data class StoredTask(
    val spec: TaskSpec,
    val state: TaskState,
    val stepResults: Map<String, StoredStepResult>,
    val updatedAtMs: Long,
)

/** Persistence port. The Android implementation (Room, :agent module) must be thread-safe. */
interface TaskStore {
    suspend fun save(task: StoredTask)
    suspend fun load(taskId: String): StoredTask?
    suspend fun loadAll(): List<StoredTask>
}

class InMemoryTaskStore : TaskStore {
    private val tasks = ConcurrentHashMap<String, StoredTask>()

    override suspend fun save(task: StoredTask) {
        tasks[task.spec.id] = task.copy(stepResults = HashMap(task.stepResults))
    }

    override suspend fun load(taskId: String): StoredTask? = tasks[taskId]

    override suspend fun loadAll(): List<StoredTask> = tasks.values.toList()
}

data class PendingApproval(
    val stepId: String,
    val toolId: String,
    val riskLevel: String,
    val fingerprint: String,
    val reason: String,
)

data class ExecutionReport(
    val taskId: String,
    val state: TaskState,
    val outputs: Map<String, Any?>,
    val stepStates: Map<String, StepState>,
    val pendingApprovals: List<PendingApproval> = emptyList(),
    val errors: List<String> = emptyList(),
)

object DagValidator {
    /**
     * Static validation (blueprint §5 steps 1–6): duplicate ids, unknown/self dependencies,
     * cycles (Kahn), unknown tools, and schema checks for literal (non-reference) arguments.
     * Reference arguments can only be fully validated after resolution, at run time.
     */
    fun validate(spec: TaskSpec, registry: ToolRegistry? = null): List<String> {
        val errors = mutableListOf<String>()
        val ids = spec.steps.map { it.id }
        ids.groupingBy { it }.eachCount().filterValues { it > 1 }
            .keys.forEach { errors += "duplicate step id: $it" }
        val idSet = ids.toSet()
        for (step in spec.steps) {
            for (dep in step.dependsOn) {
                when {
                    dep == step.id -> errors += "step ${step.id} depends on itself"
                    dep !in idSet -> errors += "step ${step.id} depends on unknown step $dep"
                }
            }
            val tool = registry?.get(step.toolId)
            if (registry != null && tool == null) {
                errors += "step ${step.id} references unknown tool ${step.toolId}"
            } else if (tool != null) {
                // Literal args are fully checkable now; StepOutputRef placeholders count as present
                // and are fully validated after resolution at run time.
                for (field in tool.definition.inputSchema) {
                    if (field.required && step.args[field.name] == null) {
                        errors += "step ${step.id}: missing required field: ${field.name}"
                    }
                }
                val literalArgs = step.args.filterValues { it !is StepOutputRef && !containsRef(it) }
                errors += validateArgs(tool.definition, literalArgs)
                    .filter { !it.startsWith("missing required field") }
                    .map { "step ${step.id}: $it" }
            }
        }
        if (errors.isEmpty()) {
            // Kahn topological check for cycles.
            val remaining = idSet.toMutableSet()
            val resolved = mutableSetOf<String>()
            var progressed = true
            while (progressed && remaining.isNotEmpty()) {
                progressed = false
                val ready = remaining.filter { step ->
                    spec.steps.first { it.id == step }.dependsOn.all { it in resolved }
                }
                if (ready.isNotEmpty()) {
                    resolved += ready
                    remaining -= ready.toSet()
                    progressed = true
                }
            }
            if (remaining.isNotEmpty()) {
                errors += "dependency cycle detected involving: ${remaining.sorted().joinToString(",")}"
            }
        }
        return errors
    }

    private fun containsRef(value: Any?): Boolean = when (value) {
        is StepOutputRef -> true
        is List<*> -> value.any { containsRef(it) }
        else -> false
    }
}

/**
 * Central Task Engine (blueprint §C). Works entirely without any AI model: plans are
 * [TaskSpec] DAGs (from Skills/Playbooks or a validated model proposal), executed with
 * bounded parallelism, per-step persistence before/after execution, retries only for
 * retryable failures, and `OUTCOME_UNKNOWN` never retried blindly.
 *
 * Pause/cancel: [pause]/[cancel] cancel the in-flight execution job cooperatively;
 * state is persisted as PAUSED/CANCELLED and [execute] on the same spec resumes
 * (succeeded steps are not re-run; interrupted steps are, protected by idempotency keys).
 */
class TaskEngine(
    private val registry: ToolRegistry,
    private val policy: PolicyEngine,
    private val store: TaskStore,
    private val recorder: GlassBoxRecorder,
    private val maxParallel: Int = 4,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val backoffMs: (attemptIndex: Int) -> Long = { minOf(100L shl it, 8_000L) },
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    init {
        require(maxParallel >= 1) { "maxParallel must be >= 1" }
    }

    private val activeJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val controlFlags = ConcurrentHashMap<String, Control>()
    private enum class Control { PAUSE, CANCEL }

    fun pause(taskId: String) {
        controlFlags[taskId] = Control.PAUSE
        activeJobs[taskId]?.cancel(CancellationException("paused by user"))
    }

    fun cancel(taskId: String) {
        controlFlags[taskId] = Control.CANCEL
        activeJobs[taskId]?.cancel(CancellationException("cancelled by user"))
    }

    private fun record(spec: TaskSpec, stepId: String?, status: GlassStatus, toolId: String? = null, detail: String = "", verified: Boolean = false) {
        recorder.record(
            GlassBoxEvent(
                taskId = spec.id, stepId = stepId, status = status, toolId = toolId,
                detail = detail, verified = verified, atMs = clockMs(),
            ),
        )
    }

    suspend fun execute(spec: TaskSpec): ExecutionReport {
        // Steps run under a dedicated control Job so pause()/cancel() can stop
        // execution without cancelling the caller's coroutine: a cancelled
        // caller Job would force execute() to complete as cancelled instead of
        // returning the persisted PAUSED/CANCELLED report.
        val controlJob = kotlinx.coroutines.SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
        activeJobs[spec.id] = controlJob
        controlFlags.remove(spec.id)
        try {
            return kotlinx.coroutines.withContext(controlJob) { executeInternal(spec) }
        } finally {
            activeJobs.remove(spec.id, controlJob)
            controlFlags.remove(spec.id)
            controlJob.cancel()
        }
    }

    private suspend fun executeInternal(spec: TaskSpec): ExecutionReport {
        val prior = store.load(spec.id)
        val terminalPrior = prior != null && prior.state in TERMINAL_STATES
        // Terminal tasks need a new task id to re-run; non-terminal state resumes.
        val states = ConcurrentHashMap<String, StoredStepResult>()
        val outputs = ConcurrentHashMap<String, Any?>()
        if (prior != null && !terminalPrior) {
            states.putAll(prior.stepResults)
            prior.stepResults.values.filter { it.state == StepState.SUCCEEDED }
                .forEach { outputs[it.stepId] = it.output }
            record(spec, null, GlassStatus.UNDERSTOOD, detail = "resumed")
        } else {
            record(spec, null, GlassStatus.RECEIVED)
            record(spec, null, GlassStatus.PLANNED, detail = "steps=${spec.steps.size}")
        }

        val validationErrors = DagValidator.validate(spec, registry)
        if (validationErrors.isNotEmpty()) {
            record(spec, null, GlassStatus.FAILED, detail = validationErrors.joinToString("; ").take(300))
            store.save(StoredTask(spec, TaskState.FAILED, states.toMap(), clockMs()))
            return ExecutionReport(spec.id, TaskState.FAILED, outputs.toMap(), states.mapValues { it.value.state }, errors = validationErrors)
        }
        if (prior == null || terminalPrior) {
            record(spec, null, GlassStatus.VALIDATED)
        }
        store.save(StoredTask(spec, TaskState.VALIDATED, states.toMap(), clockMs()))

        val semaphore = Semaphore(maxParallel)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val eligible = spec.steps.filter { step ->
                    val st = states[step.id]?.state
                    (st == null || st == StepState.PENDING || st == StepState.WAITING_APPROVAL) &&
                        step.dependsOn.all { dep -> states[dep]?.state == StepState.SUCCEEDED }
                }
                if (eligible.isEmpty()) {
                    val waiting = spec.steps.filter { states[it.id]?.state == StepState.WAITING_APPROVAL }
                    if (waiting.isNotEmpty()) {
                        val pending = waiting.map { pendingFor(it, outputs) }
                        store.save(StoredTask(spec, TaskState.WAITING_APPROVAL, states.toMap(), clockMs()))
                        record(spec, null, GlassStatus.WAITING_APPROVAL, detail = pending.joinToString(",") { it.stepId })
                        return report(spec, TaskState.WAITING_APPROVAL, states, outputs, pending)
                    }
                    spec.steps.forEach { step ->
                        val st = states[step.id]?.state
                        if (st == null || st == StepState.PENDING || st == StepState.WAITING_APPROVAL) {
                            states[step.id] = StoredStepResult(step.id, StepState.SKIPPED, error = "dependency not satisfied")
                        }
                    }
                    break
                }

                val runnable = mutableListOf<Pair<StepSpec, Map<String, Any?>>>()
                var anyWaiting = false
                for (step in eligible) {
                    val tool = registry.require(step.toolId)
                    val resolved = try {
                        resolveArgs(step.args, outputs)
                    } catch (e: IllegalStateException) {
                        failStep(spec, step, states, "unresolvable arguments: ${e.message}")
                        continue
                    }
                    val argErrors = validateArgs(tool.definition, resolved)
                    if (argErrors.isNotEmpty()) {
                        failStep(spec, step, states, argErrors.joinToString("; "))
                        continue
                    }
                    when (val decision = policy.evaluate(tool, resolved)) {
                        is PolicyDecision -> when (decision.type) {
                            PolicyDecision.Type.ALLOW -> runnable += step to resolved
                            PolicyDecision.Type.DENY -> failStep(spec, step, states, "policy denied: ${decision.reason}")
                            PolicyDecision.Type.REQUIRE_APPROVAL -> {
                                states[step.id] = StoredStepResult(step.id, StepState.WAITING_APPROVAL, error = decision.reason)
                                record(spec, step.id, GlassStatus.WAITING_APPROVAL, step.toolId, decision.reason)
                                anyWaiting = true
                            }
                        }
                    }
                }
                if (runnable.isEmpty()) {
                    if (anyWaiting) {
                        val pending = spec.steps
                            .filter { states[it.id]?.state == StepState.WAITING_APPROVAL }
                            .map { pendingFor(it, outputs) }
                        store.save(StoredTask(spec, TaskState.WAITING_APPROVAL, states.toMap(), clockMs()))
                        record(spec, null, GlassStatus.WAITING_APPROVAL, detail = pending.joinToString(",") { it.stepId })
                        return report(spec, TaskState.WAITING_APPROVAL, states, outputs, pending)
                    }
                    continue // failures recorded above; loop re-evaluates eligibility
                }
                store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
                coroutineScope {
                    runnable.map { (step, args) ->
                        async { runStep(spec, step, args, states, outputs, semaphore) }
                    }.awaitAll()
                }
                store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
            }
        } catch (e: CancellationException) {
            // Control Job was cancelled by pause()/cancel() (or the calling scope).
            // Persist honestly under NonCancellable: the control Job is cancelled,
            // so suspending persistence (e.g. Room IO) would otherwise re-throw.
            val control = controlFlags[spec.id]
            val isCancelled = control == Control.CANCEL
            // Interrupted RUNNING steps go back to PENDING so a resume re-runs them
            // (handlers must be idempotent or carry an idempotency key for external effects).
            states.entries.forEach { (id, result) ->
                if (result.state == StepState.RUNNING) {
                    states[id] = result.copy(state = StepState.PENDING, error = "interrupted")
                }
            }
            return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (isCancelled) {
                    spec.steps.forEach { step ->
                        val st = states[step.id]?.state
                        if (st == null || st == StepState.PENDING || st == StepState.WAITING_APPROVAL) {
                            states[step.id] = StoredStepResult(step.id, StepState.CANCELLED)
                        }
                    }
                    store.save(StoredTask(spec, TaskState.CANCELLED, states.toMap(), clockMs()))
                    record(spec, null, GlassStatus.CANCELLED)
                    report(spec, TaskState.CANCELLED, states, outputs)
                } else {
                    store.save(StoredTask(spec, TaskState.PAUSED, states.toMap(), clockMs()))
                    report(spec, TaskState.PAUSED, states, outputs)
                }
            }
        }

        val finalState = deriveFinalState(spec, states)
        store.save(StoredTask(spec, finalState, states.toMap(), clockMs()))
        record(spec, null, finalState.toGlass(), detail = "steps=${spec.steps.size}")
        return report(spec, finalState, states, outputs)
    }

    private fun report(
        spec: TaskSpec,
        state: TaskState,
        states: Map<String, StoredStepResult>,
        outputs: Map<String, Any?>,
        pending: List<PendingApproval> = emptyList(),
    ): ExecutionReport = ExecutionReport(
        taskId = spec.id,
        state = state,
        outputs = outputs.toMap(),
        stepStates = spec.steps.associate { it.id to (states[it.id]?.state ?: StepState.PENDING) },
        pendingApprovals = pending,
    )

    private fun pendingFor(step: StepSpec, outputs: Map<String, Any?>): PendingApproval {
        val tool = registry.require(step.toolId)
        val resolved = runCatching { resolveArgs(step.args, outputs) }.getOrDefault(emptyMap())
        val decision = policy.evaluate(tool, resolved)
        return PendingApproval(step.id, step.toolId, tool.definition.riskLevel.name, decision.fingerprint, decision.reason)
    }

    private fun failStep(spec: TaskSpec, step: StepSpec, states: MutableMap<String, StoredStepResult>, message: String) {
        states[step.id] = StoredStepResult(step.id, StepState.FAILED, error = message)
        record(spec, step.id, GlassStatus.FAILED, step.toolId, message.take(200))
    }

    private suspend fun runStep(
        spec: TaskSpec,
        step: StepSpec,
        args: Map<String, Any?>,
        states: ConcurrentHashMap<String, StoredStepResult>,
        outputs: ConcurrentHashMap<String, Any?>,
        semaphore: Semaphore,
    ) {
        val tool = registry.require(step.toolId)
        val def = tool.definition
        val requestedAttempts = step.maxAttempts ?: (def.maxRetries + 1)
        val maxAttempts = if (def.idempotent) maxOf(1, requestedAttempts) else 1
        // Persist "RUNNING attempt 1" before the first meaningful external operation.
        states[step.id] = StoredStepResult(step.id, StepState.RUNNING, attempts = 1)
        store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
        record(spec, step.id, GlassStatus.EXECUTING, step.toolId, "args=${args.keys.sorted().joinToString(",")}")

        var attempt = 1
        while (true) {
            val outcome = semaphore.withPermit {
                tool.handler.execute(
                    args,
                    ToolContext(
                        taskId = spec.id, stepId = step.id, attempt = attempt,
                        attributes = buildMap {
                            if (step.idempotencyKey != null) put("idempotencyKey", step.idempotencyKey)
                            if (step.idempotencyKey == null && def.idempotent) put("idempotencyKey", "${spec.id}:${step.id}")
                        },
                    ),
                )
            }
            when (outcome) {
                is ToolOutcome.Success -> {
                    states[step.id] = StoredStepResult(step.id, StepState.SUCCEEDED, output = outcome.value, attempts = attempt)
                    outputs[step.id] = outcome.value
                    store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
                    record(spec, step.id, GlassStatus.EXECUTED, step.toolId, "attempt=$attempt")
                    if (outcome.verifiedEvidence != null) {
                        record(spec, step.id, GlassStatus.VERIFIED, step.toolId, outcome.verifiedEvidence.take(200), verified = true)
                    }
                    return
                }
                is ToolOutcome.OutcomeUnknown -> {
                    // Never blind-retry: the external effect may already have happened.
                    states[step.id] = StoredStepResult(step.id, StepState.OUTCOME_UNKNOWN, error = outcome.message, attempts = attempt)
                    store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
                    record(spec, step.id, GlassStatus.UNKNOWN_OUTCOME, step.toolId, outcome.message.take(200))
                    return
                }
                is ToolOutcome.Failure -> {
                    if (outcome.retryable && attempt < maxAttempts) {
                        record(spec, step.id, GlassStatus.EXECUTING, step.toolId, "retry ${attempt + 1}: ${outcome.message.take(120)}")
                        sleeper(backoffMs(attempt - 1))
                        attempt++
                        continue
                    }
                    states[step.id] = StoredStepResult(step.id, StepState.FAILED, error = outcome.message, attempts = attempt)
                    store.save(StoredTask(spec, TaskState.RUNNING, states.toMap(), clockMs()))
                    record(spec, step.id, GlassStatus.FAILED, step.toolId, outcome.message.take(200))
                    return
                }
            }
        }
    }

    private fun resolveArgs(args: Map<String, Any?>, outputs: Map<String, Any?>): Map<String, Any?> =
        args.mapValues { (_, value) -> resolveValue(value, outputs) }

    private fun resolveValue(value: Any?, outputs: Map<String, Any?>): Any? = when (value) {
        is StepOutputRef -> {
            check(outputs.containsKey(value.stepId)) { "missing output of step ${value.stepId}" }
            val out = outputs[value.stepId]
            if (value.field == null) {
                out
            } else {
                val map = out as? Map<*, *> ?: error("output of step ${value.stepId} is not a map; cannot read field ${value.field}")
                check(map.containsKey(value.field)) { "step ${value.stepId} output has no field ${value.field}" }
                map[value.field]
            }
        }
        is List<*> -> value.map { resolveValue(it, outputs) }
        else -> value
    }

    private fun deriveFinalState(spec: TaskSpec, states: Map<String, StoredStepResult>): TaskState {
        val stepStates = spec.steps.map { states[it.id]?.state ?: StepState.SKIPPED }
        return when {
            stepStates.any { it == StepState.OUTCOME_UNKNOWN } -> TaskState.OUTCOME_UNKNOWN
            stepStates.all { it == StepState.SUCCEEDED } -> TaskState.SUCCEEDED
            stepStates.any { it == StepState.SUCCEEDED } -> TaskState.PARTIALLY_COMPLETED
            stepStates.any { it == StepState.CANCELLED } && stepStates.none { it == StepState.FAILED } -> TaskState.CANCELLED
            else -> TaskState.FAILED
        }
    }

    private fun TaskState.toGlass(): GlassStatus = when (this) {
        TaskState.SUCCEEDED -> GlassStatus.EXECUTED
        TaskState.FAILED -> GlassStatus.FAILED
        TaskState.PARTIALLY_COMPLETED -> GlassStatus.PARTIALLY_COMPLETED
        TaskState.OUTCOME_UNKNOWN -> GlassStatus.UNKNOWN_OUTCOME
        TaskState.CANCELLED -> GlassStatus.CANCELLED
        TaskState.WAITING_APPROVAL -> GlassStatus.WAITING_APPROVAL
        TaskState.PAUSED -> GlassStatus.EXECUTING
        else -> GlassStatus.EXECUTED
    }

    private companion object {
        val TERMINAL_STATES: Set<TaskState> = setOf(
            TaskState.SUCCEEDED, TaskState.FAILED, TaskState.PARTIALLY_COMPLETED,
            TaskState.OUTCOME_UNKNOWN, TaskState.CANCELLED,
        )
    }
}
