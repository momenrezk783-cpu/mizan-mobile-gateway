package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.task.DagValidator
import io.github.sparkcyf.voicesipagent.agentcore.task.StepOutputRef
import io.github.sparkcyf.voicesipagent.agentcore.task.StepSpec
import io.github.sparkcyf.voicesipagent.agentcore.task.TaskSpec
import org.junit.Assert.assertTrue
import org.junit.Test

class DagValidatorTest {

    private fun spec(vararg steps: StepSpec) = TaskSpec("t", "test", steps.toList())

    @Test fun validDagPasses() {
        val h = harness()
        val errors = DagValidator.validate(
            spec(
                StepSpec("a", "business.invoices.list_local"),
                StepSpec("b", "business.invoices.extract", args = mapOf("invoices" to StepOutputRef("a")), dependsOn = setOf("a")),
            ),
            h.registry,
        )
        assertTrue(errors.isEmpty())
    }

    @Test fun cycleIsDetected() {
        val errors = DagValidator.validate(
            spec(
                StepSpec("a", "notes.search", dependsOn = setOf("b")),
                StepSpec("b", "notes.search", dependsOn = setOf("a")),
            ),
        )
        assertTrue(errors.any { it.contains("cycle") })
    }

    @Test fun unknownDependencyIsDetected() {
        val errors = DagValidator.validate(spec(StepSpec("a", "notes.search", dependsOn = setOf("ghost"))))
        assertTrue(errors.any { it.contains("unknown step") })
    }

    @Test fun selfDependencyIsDetected() {
        val errors = DagValidator.validate(spec(StepSpec("a", "notes.search", dependsOn = setOf("a"))))
        assertTrue(errors.any { it.contains("depends on itself") })
    }

    @Test fun duplicateStepIdIsDetected() {
        val errors = DagValidator.validate(spec(StepSpec("a", "notes.search"), StepSpec("a", "notes.search")))
        assertTrue(errors.any { it.contains("duplicate step id") })
    }

    @Test fun unknownToolIsDetected() {
        val h = harness()
        val errors = DagValidator.validate(spec(StepSpec("a", "no.such.tool")), h.registry)
        assertTrue(errors.any { it.contains("unknown tool") })
    }

    @Test fun missingRequiredLiteralArgIsDetected() {
        val h = harness()
        val errors = DagValidator.validate(spec(StepSpec("a", "notes.create")), h.registry)
        assertTrue(errors.any { it.contains("missing required field: text") })
    }

    @Test fun referenceArgCountsAsPresent() {
        val h = harness()
        val errors = DagValidator.validate(
            spec(
                StepSpec("a", "notes.search", args = mapOf("query" to "x")),
                StepSpec("b", "notes.create", args = mapOf("text" to StepOutputRef("a")), dependsOn = setOf("a")),
            ),
            h.registry,
        )
        assertTrue(errors.isEmpty())
    }
}
