package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.task.StepOutputRef
import io.github.sparkcyf.voicesipagent.agentcore.task.StepSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskState
import io.github.sparkcyf.voicesipagent.agentcore.tools.FieldSpec
import io.github.sparkcyf.voicesipagent.agentcore.tools.FieldType
import io.github.sparkcyf.voicesipagent.agentcore.tools.RegisteredTool
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolDefinition
import io.github.sparkcyf.voicesipagent.agentcore.tools.ToolOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TaskEngineTest {

    private fun okTool(id: String, handler: suspend (Map<String, Any?>) -> ToolOutcome = { ToolOutcome.Success("ok") }) =
        RegisteredTool(ToolDefinition(id = id, description = "test tool")) { args, _ -> handler(args) }

    @Test fun sequentialDepsPassResults() = runBlocking {
        val seen = mutableListOf<Any?>()
        val tools = listOf(
            okTool("test.produce") { ToolOutcome.Success(mapOf("value" to 42)) },
            RegisteredTool(
                ToolDefinition(id = "test.consume", description = "t", inputSchema = listOf(FieldSpec("x", FieldType.INT, required = true))),
            ) { args, _ -> seen += args["x"]; ToolOutcome.Success("consumed") },
        )
        val h = harness(extraTools = tools)
        val spec = TaskSpec("t1", "t", listOf(
            StepSpec("s1", "test.produce"),
            StepSpec("s2", "test.consume", args = mapOf("x" to StepOutputRef("s1", "value")), dependsOn = setOf("s1")),
        ))
        val report = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, report.state)
        assertEquals(listOf(42), seen)
    }

    @Test fun invalidSpecFailsValidationWithoutExecuting() = runBlocking {
        val calls = AtomicInteger(0)
        val h = harness(extraTools = listOf(okTool("test.count") { calls.incrementAndGet(); ToolOutcome.Success("ok") }))
        val spec = TaskSpec("t2", "t", listOf(StepSpec("a", "test.count", dependsOn = setOf("b")), StepSpec("b", "test.count", dependsOn = setOf("a"))))
        val report = h.engine.execute(spec)
        assertEquals(TaskState.FAILED, report.state)
        assertTrue(report.errors.any { it.contains("cycle") })
        assertEquals(0, calls.get())
    }

    @Test fun missingRequiredArgFailsBeforeHandlerRuns() = runBlocking {
        val calls = AtomicInteger(0)
        val tool = RegisteredTool(
            ToolDefinition(id = "test.need", description = "t", inputSchema = listOf(FieldSpec("text", FieldType.STRING, required = true))),
        ) { _, _ -> calls.incrementAndGet(); ToolOutcome.Success("ok") }
        val h = harness(extraTools = listOf(tool))
        val report = h.engine.execute(TaskSpec("t3", "t", listOf(StepSpec("a", "test.need"))))
        assertEquals(TaskState.FAILED, report.state)
        assertEquals(0, calls.get())
    }

    @Test fun retryableFailureIsRetriedUntilSuccess() = runBlocking {
        val attempts = AtomicInteger(0)
        val tool = okTool("test.flaky") {
            if (attempts.incrementAndGet() < 3) ToolOutcome.Failure("try again", retryable = true) else ToolOutcome.Success("finally")
        }
        val h = harness(extraTools = listOf(tool))
        val report = h.engine.execute(TaskSpec("t4", "t", listOf(StepSpec("a", "test.flaky", maxAttempts = 3))))
        assertEquals(TaskState.SUCCEEDED, report.state)
        assertEquals(3, attempts.get())
    }

    @Test fun nonIdleFailureIsNotRetried() = runBlocking {
        val attempts = AtomicInteger(0)
        val tool = okTool("test.fatal") { attempts.incrementAndGet(); ToolOutcome.Failure("fatal", retryable = false) }
        val h = harness(extraTools = listOf(tool))
        val report = h.engine.execute(TaskSpec("t5", "t", listOf(StepSpec("a", "test.fatal", maxAttempts = 5))))
        assertEquals(TaskState.FAILED, report.state)
        assertEquals(1, attempts.get())
    }

    @Test fun nonIdempotentToolIsCappedAtOneAttempt() = runBlocking {
        val attempts = AtomicInteger(0)
        val tool = RegisteredTool(
            ToolDefinition(id = "test.send", description = "t", idempotent = false, maxRetries = 9),
        ) { _, _ -> attempts.incrementAndGet(); ToolOutcome.Failure("maybe sent?", retryable = true) }
        val h = harness(extraTools = listOf(tool))
        val report = h.engine.execute(TaskSpec("t6", "t", listOf(StepSpec("a", "test.send", maxAttempts = 9))))
        assertEquals(1, attempts.get())
        assertEquals(TaskState.FAILED, report.state)
    }

    @Test fun outcomeUnknownIsNeverRetriedAndSkipsDependents() = runBlocking {
        val calls = AtomicInteger(0)
        val unknown = okTool("test.unknown") { calls.incrementAndGet(); ToolOutcome.OutcomeUnknown("provider timeout after dispatch") }
        val after = okTool("test.after") { ToolOutcome.Success("should not run") }
        val h = harness(extraTools = listOf(unknown, after))
        val spec = TaskSpec("t7", "t", listOf(
            StepSpec("a", "test.unknown", maxAttempts = 3),
            StepSpec("b", "test.after", dependsOn = setOf("a")),
        ))
        val report = h.engine.execute(spec)
        assertEquals(TaskState.OUTCOME_UNKNOWN, report.state)
        assertEquals(1, calls.get())
        assertEquals("SKIPPED", report.stepStates["b"].toString())
    }

    @Test fun parallelExecutionIsBounded() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val tool = okTool("test.slow") {
            val now = active.incrementAndGet()
            peak.updateAndGet { p -> maxOf(p, now) }
            delay(40)
            active.decrementAndGet()
            ToolOutcome.Success("ok")
        }
        val h = harness(extraTools = listOf(tool), maxParallel = 2)
        val spec = TaskSpec("t8", "t", (1..6).map { StepSpec("s$it", "test.slow") })
        val report = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, report.state)
        assertTrue("peak ${peak.get()} must be <= 2", peak.get() <= 2)
    }

    @Test fun hundredIndependentStepsComplete() = runBlocking {
        val tool = RegisteredTool(
            ToolDefinition(id = "test.echo", description = "t", inputSchema = listOf(FieldSpec("n", FieldType.INT, required = true))),
        ) { args, _ -> ToolOutcome.Success(args["n"]) }
        val h = harness(extraTools = listOf(tool), maxParallel = 4)
        val spec = TaskSpec("t9", "t", (0 until 100).map { StepSpec("s$it", "test.echo", args = mapOf("n" to it)) })
        val report = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, report.state)
        assertEquals(100, report.outputs.size)
        assertEquals(99, report.outputs["s99"])
    }

    @Test fun pauseThenResumeCompletesWithoutLosingProgress() = runBlocking {
        val started = CountDownLatch(1)
        val slow = AtomicBoolean(true)
        val tool = okTool("test.pausable") {
            started.countDown()
            if (slow.get()) delay(30_000)
            ToolOutcome.Success("done")
        }
        val h = harness(extraTools = listOf(tool))
        val spec = TaskSpec("t10", "t", listOf(StepSpec("a", "test.pausable")))
        // Default dispatcher: the latch below is awaited by blocking this thread.
        val job = async(Dispatchers.Default) { h.engine.execute(spec) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        h.engine.pause("t10")
        val pausedReport = job.await()
        assertEquals(TaskState.PAUSED, pausedReport.state)
        slow.set(false)
        val resumed = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, resumed.state)
        assertEquals("done", resumed.outputs["a"])
    }

    @Test fun cancelMarksTaskCancelled() = runBlocking {
        val started = CountDownLatch(1)
        val tool = okTool("test.cancellable") { started.countDown(); delay(30_000); ToolOutcome.Success("late") }
        val h = harness(extraTools = listOf(tool))
        val spec = TaskSpec("t11", "t", listOf(
            StepSpec("a", "test.cancellable"),
            StepSpec("b", "test.cancellable", dependsOn = setOf("a")),
        ))
        val job = async(Dispatchers.Default) { h.engine.execute(spec) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        h.engine.cancel("t11")
        val report = job.await()
        assertEquals(TaskState.CANCELLED, report.state)
    }

    @Test fun stepResultsArePersistedToStore() = runBlocking {
        val h = harness()
        val spec = TaskSpec("t12", "t", listOf(StepSpec("note", "notes.create", args = mapOf("text" to "hello"))))
        val report = h.engine.execute(spec)
        assertEquals(TaskState.SUCCEEDED, report.state)
        val stored = h.taskStore.load("t12")
        assertEquals(TaskState.SUCCEEDED, stored?.state)
        assertEquals(1, h.business.notes.size)
    }
}
