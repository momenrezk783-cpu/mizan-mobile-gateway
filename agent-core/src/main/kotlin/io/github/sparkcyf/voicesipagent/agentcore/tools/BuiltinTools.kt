package io.github.sparkcyf.voicesipagent.agentcore.tools

/**
 * In-memory local stores backing the built-in tools in agent-core. These prove the
 * registry/engine/policy contracts model-free (blueprint Phase 2/3). The Android app
 * (:agent) registers Room/Intents-backed handlers under the same tool ids and schemas;
 * cloud Email/Gmail transport is deliberately NOT faked here beyond local draft storage.
 */
class LocalBusinessStore {
    val notes: MutableList<Map<String, Any?>> = mutableListOf()
    val reminders: MutableList<Map<String, Any?>> = mutableListOf()
    val contacts: MutableList<Map<String, Any?>> = mutableListOf()
    /** Structured invoice maps OR raw-text maps ({"rawText": "..."}), per interim Phase 6 design. */
    val invoices: MutableList<Map<String, Any?>> = mutableListOf()
    /** Payment maps: {"invoiceNumber": String, "amountPiastres": Long, ...}. */
    val payments: MutableList<Map<String, Any?>> = mutableListOf()
    val orders: MutableList<Map<String, Any?>> = mutableListOf()
    val emails: MutableList<Map<String, Any?>> = mutableListOf()
    val records: MutableList<Map<String, Any?>> = mutableListOf()
    val drafts: MutableList<Map<String, Any?>> = mutableListOf()
    /** Draft ids dispatched through the local (mock) transport. Android replaces this handler. */
    val sentDraftIds: MutableList<String> = mutableListOf()
}

private fun asStringList(value: Any?): List<String> =
    (value as? List<*>)?.map { it.toString() } ?: emptyList()

private fun asMapList(value: Any?): List<Map<String, Any?>> {
    val raw = value as? List<*> ?: return emptyList()
    return raw.mapNotNull { item ->
        (item as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
    }
}

private fun asLong(value: Any?): Long = when (value) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull() ?: 0L
    else -> 0L
}

/** Deterministic interim extractor: "INV-1001 customer=Acme total_piastres=150000". */
private fun extractInvoice(raw: String): Map<String, Any?>? {
    val number = Regex("""INV-(\d+)""").find(raw)?.let { "INV-${it.groupValues[1]}" } ?: return null
    val total = Regex("""total_piastres=(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    val customer = Regex("""customer=([^\s]+)""").find(raw)?.groupValues?.get(1) ?: "unknown"
    return mapOf("invoiceNumber" to number, "customer" to customer, "amountPiastres" to total)
}

fun builtinTools(store: LocalBusinessStore): List<RegisteredTool> = listOf(
    RegisteredTool(
        ToolDefinition(
            id = "notes.create", description = "Create a local note",
            inputSchema = listOf(FieldSpec("text", FieldType.STRING, required = true), FieldSpec("title", FieldType.STRING)),
            outputDescription = "created note map", riskLevel = RiskLevel.R1,
            requiredPermissions = setOf("notes.write"), idempotent = true,
        ),
    ) { args, _ ->
        val note = mapOf<String, Any?>(
            "id" to "note-${store.notes.size + 1}",
            "title" to (args["title"] as? String),
            "text" to args["text"].toString(),
            "createdAtMs" to System.currentTimeMillis(),
        )
        store.notes += note
        // Verify-by-reread (cloud doctrine): only claim verified when the record reads back.
        val readBack = store.notes.lastOrNull { it["id"] == note["id"] }
        ToolOutcome.Success(note, verifiedEvidence = if (readBack != null) "local_readback" else null)
    },
    RegisteredTool(
        ToolDefinition(
            id = "notes.search", description = "Search local notes",
            inputSchema = listOf(FieldSpec("query", FieldType.STRING, required = true)),
            outputDescription = "matching note maps", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("notes.read"),
        ),
    ) { args, _ ->
        val q = args["query"].toString().lowercase()
        ToolOutcome.Success(store.notes.filter {
            (it["text"]?.toString().orEmpty() + " " + (it["title"]?.toString().orEmpty())).lowercase().contains(q)
        })
    },
    RegisteredTool(
        ToolDefinition(
            id = "reminders.create", description = "Create a local reminder",
            inputSchema = listOf(
                FieldSpec("text", FieldType.STRING, required = true),
                FieldSpec("atMs", FieldType.LONG, required = true),
            ),
            outputDescription = "created reminder map", riskLevel = RiskLevel.R1,
            requiredPermissions = setOf("reminders.write"),
        ),
    ) { args, _ ->
        val reminder = mapOf<String, Any?>(
            "id" to "rem-${store.reminders.size + 1}",
            "text" to args["text"].toString(),
            "atMs" to asLong(args["atMs"]),
        )
        store.reminders += reminder
        ToolOutcome.Success(reminder, verifiedEvidence = "local_readback")
    },
    RegisteredTool(
        ToolDefinition(
            id = "contacts.search", description = "Search contacts (local store in core; ContentResolver in :agent)",
            inputSchema = listOf(FieldSpec("query", FieldType.STRING, required = true)),
            outputDescription = "matching contact maps", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("contacts.read"), dataClass = DataClass.PERSONAL,
        ),
    ) { args, _ ->
        val q = args["query"].toString().lowercase()
        ToolOutcome.Success(store.contacts.filter { it["name"].toString().lowercase().contains(q) })
    },
    RegisteredTool(
        ToolDefinition(
            id = "business.invoices.list_local", description = "List locally recorded invoices (interim Phase 6 input; Gmail arrives Phase 8)",
            outputDescription = "invoice maps (structured or rawText)", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("business.read"),
        ),
    ) { _, _ -> ToolOutcome.Success(store.invoices.toList()) },
    RegisteredTool(
        ToolDefinition(
            id = "business.payments.list_local", description = "List locally recorded payments",
            outputDescription = "payment maps", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("business.read"),
        ),
    ) { _, _ -> ToolOutcome.Success(store.payments.toList()) },
    RegisteredTool(
        ToolDefinition(
            id = "business.invoices.extract",
            description = "Deterministically extract invoice fields. Accepts raw strings, rawText maps, or pre-structured invoice maps (passed through).",
            inputSchema = listOf(FieldSpec("invoices", FieldType.ANY, required = true)),
            outputDescription = "parsed invoice maps", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("business.read"),
        ),
    ) { args, _ ->
        val items = (args["invoices"] as? List<*>) ?: return@RegisteredTool ToolOutcome.Failure("invoices must be a list", retryable = false)
        val parsed = items.mapNotNull { item ->
            when (item) {
                is String -> extractInvoice(item)
                is Map<*, *> -> {
                    val map = item.entries.associate { it.key.toString() to it.value }
                    when {
                        map.containsKey("invoiceNumber") -> map
                        map["rawText"] is String -> extractInvoice(map["rawText"].toString())
                        else -> null
                    }
                }
                else -> null
            }
        }
        ToolOutcome.Success(parsed)
    },
    RegisteredTool(
        ToolDefinition(
            id = "business.report.build_unpaid",
            description = "Validate + dedupe invoices, subtract recorded payments, report unpaid",
            inputSchema = listOf(
                FieldSpec("invoices", FieldType.ANY, required = true),
                FieldSpec("payments", FieldType.ANY, required = true),
            ),
            outputDescription = "map with unpaid, invalid, totalUnpaidPiastres", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("business.read"),
        ),
    ) { args, _ ->
        val invoices = asMapList(args["invoices"])
        val paidNumbers = asMapList(args["payments"]).mapNotNull { it["invoiceNumber"]?.toString() }.toSet()
        val seen = mutableSetOf<String>()
        val invalid = mutableListOf<Map<String, Any?>>()
        val unpaid = mutableListOf<Map<String, Any?>>()
        for (invoice in invoices) {
            val number = invoice["invoiceNumber"]?.toString()
            val amount = asLong(invoice["amountPiastres"])
            if (number.isNullOrBlank() || amount <= 0L) {
                invalid += invoice + ("reason" to "غير متاح: missing number or non-positive amount")
                continue
            }
            if (!seen.add(number)) continue // duplicate invoice detected
            if (number !in paidNumbers) unpaid += invoice
        }
        ToolOutcome.Success(
            mapOf<String, Any?>(
                "unpaid" to unpaid,
                "invalid" to invalid,
                "totalUnpaidPiastres" to unpaid.sumOf { asLong(it["amountPiastres"]) },
                "unpaidCount" to unpaid.size,
            ),
        )
    },
    RegisteredTool(
        ToolDefinition(
            id = "business.followups.prepare",
            description = "Prepare (unsent) follow-up drafts from an unpaid report. Drafts only; sending is a separate R2 tool.",
            inputSchema = listOf(FieldSpec("report", FieldType.ANY, required = true)),
            outputDescription = "map with drafts list", riskLevel = RiskLevel.R1,
            requiredPermissions = setOf("business.read", "email.draft"),
        ),
    ) { args, _ ->
        val report = (args["report"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
            ?: return@RegisteredTool ToolOutcome.Failure("report must be a map", retryable = false)
        val drafts = asMapList(report["unpaid"]).map { invoice ->
            mapOf<String, Any?>(
                "to" to invoice["customer"].toString(),
                "subject" to "متابعة فاتورة ${invoice["invoiceNumber"]}",
                "body" to "Follow-up for invoice ${invoice["invoiceNumber"]}, amountPiastres=${invoice["amountPiastres"]}. Please arrange payment.",
                "invoiceNumber" to invoice["invoiceNumber"].toString(),
            )
        }
        ToolOutcome.Success(mapOf("drafts" to drafts))
    },
    RegisteredTool(
        ToolDefinition(
            id = "business.records.save", description = "Save a local business record (report/artifact)",
            inputSchema = listOf(FieldSpec("record", FieldType.ANY, required = true)),
            outputDescription = "saved record map", riskLevel = RiskLevel.R1,
            requiredPermissions = setOf("business.write"),
        ),
    ) { args, _ ->
        val record = mapOf<String, Any?>("id" to "rec-${store.records.size + 1}", "data" to args["record"])
        store.records += record
        val readBack = store.records.lastOrNull { it["id"] == record["id"] }
        ToolOutcome.Success(record, verifiedEvidence = if (readBack != null) "local_readback" else null)
    },
    RegisteredTool(
        ToolDefinition(
            id = "email.drafts.create_batch", description = "Create local email drafts (unsent). Sending requires separate R2 approval.",
            inputSchema = listOf(FieldSpec("drafts", FieldType.ANY, required = true)),
            outputDescription = "map with draftIds", riskLevel = RiskLevel.R2,
            requiredPermissions = setOf("email.draft"), idempotent = true,
        ),
    ) { args, ctx ->
        // Reference the step idempotency key so a retried step does not duplicate drafts.
        val key = ctx.attributes["idempotencyKey"]?.toString()
        val existing = if (key != null) store.drafts.filter { it["batchKey"] == key } else emptyList()
        if (existing.isNotEmpty()) {
            return@RegisteredTool ToolOutcome.Success(
                mapOf("draftIds" to existing.map { it["id"].toString() }),
                verifiedEvidence = "local_readback",
            )
        }
        val created = asMapList(args["drafts"]).map { draft ->
            val withId = draft + mapOf<String, Any?>("id" to "draft-${store.drafts.size + 1}", "batchKey" to key, "status" to "draft")
            store.drafts += withId
            withId
        }
        ToolOutcome.Success(mapOf<String, Any?>("draftIds" to created.map { it["id"].toString() }), verifiedEvidence = "local_readback")
    },
    RegisteredTool(
        ToolDefinition(
            id = "email.send_batch",
            description = "Send previously approved drafts. LOCAL MOCK TRANSPORT in agent-core (records ids only); :agent registers the real transport. Never idempotent.",
            inputSchema = listOf(FieldSpec("draftIds", FieldType.STRING_LIST, required = true)),
            outputDescription = "map with sent draft ids", riskLevel = RiskLevel.R2,
            requiredPermissions = setOf("email.send"), idempotent = false, maxRetries = 0,
        ),
    ) { args, _ ->
        val ids = asStringList(args["draftIds"])
        val known = store.drafts.map { it["id"].toString() }.toSet()
        val unknown = ids.filter { it !in known }
        if (unknown.isNotEmpty()) {
            return@RegisteredTool ToolOutcome.Failure("unknown draft ids: ${unknown.joinToString(",")}", retryable = false)
        }
        for (idx in store.drafts.indices) {
            val draft = store.drafts[idx]
            if (draft["id"].toString() in ids) {
                store.drafts[idx] = draft + ("status" to "sent")
            }
        }
        store.sentDraftIds += ids
        ToolOutcome.Success(mapOf<String, Any?>("sentDraftIds" to ids), verifiedEvidence = "mock_transport_accepted")
    },
    RegisteredTool(
        ToolDefinition(
            id = "email.read_local", description = "Read locally stored emails (interim; Gmail adapter is Phase 8)",
            inputSchema = listOf(FieldSpec("query", FieldType.STRING)),
            outputDescription = "email maps", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("email.read"), dataClass = DataClass.PERSONAL,
        ),
    ) { args, _ ->
        val q = (args["query"] as? String)?.lowercase()
        val all = store.emails.toList()
        ToolOutcome.Success(if (q.isNullOrBlank()) all else all.filter { it.toString().lowercase().contains(q) })
    },
    RegisteredTool(
        ToolDefinition(
            id = "email.summarize_local", description = "Deterministic local summary (counts + subjects). No cloud model, no content leaves the device.",
            inputSchema = listOf(FieldSpec("emails", FieldType.ANY, required = true)),
            outputDescription = "summary map", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("email.read"), dataClass = DataClass.PERSONAL,
        ),
    ) { args, _ ->
        val emails = asMapList(args["emails"])
        ToolOutcome.Success(
            mapOf<String, Any?>(
                "count" to emails.size,
                "subjects" to emails.map { it["subject"]?.toString().orEmpty() },
                "needsYou" to emails.filter { it["classification"] == "needs_you" }.map { it["subject"]?.toString().orEmpty() },
            ),
        )
    },
    RegisteredTool(
        ToolDefinition(
            id = "orders.read_local", description = "Read a locally stored order by id",
            inputSchema = listOf(FieldSpec("orderId", FieldType.STRING, required = true)),
            outputDescription = "order map", riskLevel = RiskLevel.R0,
            requiredPermissions = setOf("business.read"),
        ),
    ) { args, _ ->
        val order = store.orders.firstOrNull { it["id"].toString() == args["orderId"].toString() }
        if (order == null) ToolOutcome.Failure("order not found: ${args["orderId"]}", retryable = false)
        else ToolOutcome.Success(order)
    },
    RegisteredTool(
        ToolDefinition(
            id = "invoices.create_from_order", description = "Create an invoice from an existing local order",
            inputSchema = listOf(FieldSpec("order", FieldType.ANY, required = true)),
            outputDescription = "created invoice map", riskLevel = RiskLevel.R1,
            requiredPermissions = setOf("business.write"),
        ),
    ) { args, _ ->
        val order = (args["order"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
            ?: return@RegisteredTool ToolOutcome.Failure("order must be a map", retryable = false)
        val invoice = mapOf<String, Any?>(
            "invoiceNumber" to "INV-${1000 + store.invoices.size + 1}",
            "customer" to (order["customer"]?.toString() ?: "unknown"),
            "amountPiastres" to asLong(order["amountPiastres"]),
            "sourceOrderId" to order["id"].toString(),
        )
        store.invoices += invoice
        ToolOutcome.Success(invoice, verifiedEvidence = "local_readback")
    },
)
