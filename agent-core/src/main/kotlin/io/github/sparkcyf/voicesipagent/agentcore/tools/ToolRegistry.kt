package io.github.sparkcyf.voicesipagent.agentcore.tools

/** Risk levels (blueprint §E). An LLM can propose actions; it can never raise or waive these. */
enum class RiskLevel { R0, R1, R2, R3 }

/** Data classification driving cloud-minimisation rules (blueprint §E). */
enum class DataClass { PUBLIC, INTERNAL, PERSONAL, SENSITIVE }

enum class ExecutionLocation { LOCAL, DEVICE, CLOUD }

enum class FieldType { STRING, INT, LONG, DOUBLE, BOOL, STRING_LIST, INT_LIST, ANY }

data class FieldSpec(
    val name: String,
    val type: FieldType = FieldType.ANY,
    val required: Boolean = false,
    val sensitive: Boolean = false,
)

/**
 * Every tool must be registered with a schema and a permission/risk policy before the
 * Task Engine may run it (blueprint §2.7, Phase 2). Models only ever see tool *ids*
 * plus these definitions; they never execute handlers directly.
 */
data class ToolDefinition(
    val id: String,
    val description: String,
    val inputSchema: List<FieldSpec> = emptyList(),
    val outputDescription: String = "",
    val riskLevel: RiskLevel = RiskLevel.R0,
    val requiredPermissions: Set<String> = emptySet(),
    val dataClass: DataClass = DataClass.INTERNAL,
    /** Non-idempotent tools (e.g. send email) are capped at one attempt by the engine. */
    val idempotent: Boolean = true,
    val maxRetries: Int = 0,
    val location: ExecutionLocation = ExecutionLocation.LOCAL,
    val capabilities: Set<String> = emptySet(),
)

/**
 * Honest outcomes only. [OutcomeUnknown] means "the external result could not be
 * verified" — the engine must never retry it blindly or report it as success
 * (blueprint §G). [Success.verifiedEvidence] is set only when the handler actually
 * verified the effect (e.g. read-back); absent evidence is shown as unverified.
 */
sealed interface ToolOutcome {
    data class Success(val value: Any?, val verifiedEvidence: String? = null) : ToolOutcome
    data class Failure(val message: String, val retryable: Boolean = false) : ToolOutcome
    data class OutcomeUnknown(val message: String) : ToolOutcome
}

data class ToolContext(
    val taskId: String,
    val stepId: String,
    val attempt: Int,
    /** Carries e.g. "idempotencyKey" when the step declares one. Never put secrets here. */
    val attributes: Map<String, Any?> = emptyMap(),
)

fun interface ToolHandler {
    suspend fun execute(args: Map<String, Any?>, ctx: ToolContext): ToolOutcome
}

data class RegisteredTool(val definition: ToolDefinition, val handler: ToolHandler)

/** Structural argument validation against the registered schema. Returns error strings (empty = valid). */
fun validateArgs(def: ToolDefinition, args: Map<String, Any?>): List<String> {
    val errors = mutableListOf<String>()
    for (field in def.inputSchema) {
        val value = args[field.name]
        if (value == null) {
            if (field.required) errors += "missing required field: ${field.name}"
            continue
        }
        val typeOk = when (field.type) {
            FieldType.STRING -> value is String
            FieldType.INT -> value is Int
            FieldType.LONG -> value is Long || value is Int
            FieldType.DOUBLE -> value is Double || value is Float || value is Int || value is Long
            FieldType.BOOL -> value is Boolean
            FieldType.STRING_LIST -> value is List<*> && value.all { it is String }
            FieldType.INT_LIST -> value is List<*> && value.all { it is Number }
            FieldType.ANY -> true
        }
        if (!typeOk) errors += "field ${field.name}: expected ${field.type}, got ${value::class.simpleName}"
    }
    return errors
}

class ToolRegistry {
    private val tools = LinkedHashMap<String, RegisteredTool>()

    fun register(definition: ToolDefinition, handler: ToolHandler): RegisteredTool {
        require(definition.id.isNotBlank()) { "tool id must not be blank" }
        require(definition.id !in tools) { "duplicate tool id: ${definition.id}" }
        val tool = RegisteredTool(definition, handler)
        tools[definition.id] = tool
        return tool
    }

    fun register(tool: RegisteredTool): RegisteredTool = register(tool.definition, tool.handler)

    fun get(id: String): RegisteredTool? = tools[id]

    fun require(id: String): RegisteredTool =
        tools[id] ?: error("unknown tool: $id")

    fun all(): List<RegisteredTool> = tools.values.toList()

    fun ids(): Set<String> = tools.keys.toSet()
}
