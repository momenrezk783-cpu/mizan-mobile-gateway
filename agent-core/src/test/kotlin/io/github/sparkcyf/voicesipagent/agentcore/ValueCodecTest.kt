package io.github.sparkcyf.voicesipagent.agentcore

import io.github.sparkcyf.voicesipagent.agentcore.task.StepOutputRef
import io.github.sparkcyf.voicesipagent.agentcore.task.ValueCodec
import org.junit.Assert.assertEquals
import org.junit.Test

class ValueCodecTest {

    @Test fun roundTripsNestedValues() {
        val value = mapOf<String, Any?>(
            "name" to "Acme: corp\nline2",
            "amount" to 150_000L,
            "count" to 3,
            "ratio" to 1.5,
            "paid" to false,
            "note" to null,
            "tags" to listOf("a:b", "12:34", ""),
            "nested" to mapOf("ref" to StepOutputRef("step-a", "field")),
            "emptyList" to emptyList<Any?>(),
            "emptyMap" to emptyMap<String, Any?>(),
            "refNoField" to StepOutputRef("step-b"),
        )
        assertEquals(value, ValueCodec.decode(ValueCodec.encode(value)))
    }

    @Test fun roundTripsTopLevelScalarsAndRefs() {
        assertEquals(null, ValueCodec.decode(ValueCodec.encode(null)))
        assertEquals("x:y:z", ValueCodec.decode(ValueCodec.encode("x:y:z")))
        assertEquals(42, ValueCodec.decode(ValueCodec.encode(42)))
        assertEquals(42L, ValueCodec.decode(ValueCodec.encode(42L)))
        assertEquals(StepOutputRef("s1", "f"), ValueCodec.decode(ValueCodec.encode(StepOutputRef("s1", "f"))))
        assertEquals(StepOutputRef("s1"), ValueCodec.decode(ValueCodec.encode(StepOutputRef("s1"))))
    }
}
