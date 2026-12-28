# PAUSED — Phase 1 resume point (2026-12-26)

Owner said "pause safely". Code below is **written but NOT compiled or tested**. Nothing committed. Pre-existing dirty files (GatewayRuntime, MainActivity, MoonshineArabicModel.kt, LocalAssistantEndpoint.kt, …) were not touched.

## Decisions locked in
- Base repo: extend `mizan-mobile-gateway` (this repo). Zoho excluded on Android; Gmail interim = local/CSV (Phase 8 later).
- Full Phase 0 report: `/workspace/Mizan-Feeder/PHASE0-DISCOVERY-REPORT.md`

## Files created (untracked, all new)
- `settings.gradle.kts` — 1 line added: `include(":agent-core")` (only modified file)
- `agent-core/build.gradle.kts` — pure JVM module mirroring `:gateway`, coroutines + junit + coroutines-test
- `agent-core/.../tools/ToolRegistry.kt` — RiskLevel R0–R3, ToolDefinition/Registry, validateArgs, ToolOutcome (Success/Failure/OutcomeUnknown)
- `agent-core/.../security/PolicyEngine.kt` — PolicyEngine (R0/R1 allow, R2/R3 approval+fingerprint+expiry, R3 step-up), Fingerprinter (SHA-256 canonical), Approval/Grant stores (in-memory), PromptGuards
- `agent-core/.../glassbox/GlassBox.kt` — GlassStatus (blueprint §I), events, in-memory recorder
- `agent-core/.../task/TaskEngine.kt` — DAG validator (dup/unknown/cycle/schema), bounded-parallel scheduler, retry (non-idempotent capped at 1), pause/resume/cancel, OUTCOME_UNKNOWN never retried, TaskStore port + in-memory impl, StepOutputRef result passing. Two fixes already applied: `security.PolicyEngine` import dot, validator missing-field simplification.
- `agent-core/.../model/ModelGateway.kt` — Mock/Cloud (injected transport, SENSITIVE blocked)/FunctionGemma (honest NoMatch stub) adapters; proposals only, never executes
- `agent-core/.../tools/BuiltinTools.kt` — LocalBusinessStore + 13 in-memory tools (notes, reminders, contacts, invoices/payments/extract/report/followups/records, email drafts/send-batch/read/summarize, orders, invoice-from-order)
- `agent-core/.../skills/Skills.kt` — SkillRegistry + Playbooks: invoiceReview (mandatory scenario), invoiceFromOrder, emailReview, customerFollowup

## KNOWN BUGS — fix these FIRST on resume (identified, not yet applied)
1. **Extract step ref broken**: `Playbooks.invoiceReview` uses `StepOutputRef("list-invoices", "rawTexts")` but list-invoices output is a List, not a map → resolve will throw. Fix: change `business.invoices.extract` to accept `invoices: ANY` (list of strings and/or rawText maps and/or pre-structured maps passed through), update playbook arg to whole `StepOutputRef("list-invoices")`. Also add the same extract step to `customerFollowup` playbook (it feeds raw lists straight to report tool).
2. `BuiltinTools` followup body string has typo `فfollow-up` — clean it.
3. `email.send_batch` handler mutates `store.drafts` via `indexOf` inside `forEach` — rewrite with an indices loop.
4. `Skills.kt` email-review registration uses clumsy `dataDescription()` helper — inline `capabilities = setOf("email.read")`, delete helper.

## Next steps on resume (in order)
1. Apply fixes 1–4 above.
2. Write host tests in `agent-core/src/test/.../` (none written yet): DagValidator (cycle/unknown/dup), TaskEngine (deps+result passing, maxParallel bound via atomic counter, retry-then-succeed, non-retryable, OUTCOME_UNKNOWN stops dependents, pause→resume, cancel, 100-step task), PolicyEngine (R2 gate, expired approval, fingerprint change invalidates, R3 step-up, model actor rejected in approve()), ToolRegistry validation, ModelGateway (mock route, cloud SENSITIVE blocked, FunctionGemma NoMatch, proposals never execute), E2E `invoiceReview` (WAITING_APPROVAL → approve exact fingerprint from report.pendingApprovals → resume → sent + VERIFIED glass events).
3. Build/test: `JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew :agent-core:test` from this repo root (network available; coroutines/Room cached).
4. Then `:agent` Android module (empty dirs already created under `agent/`): Room entities per blueprint §F, DAOs, MizanDatabase v1, TaskStore Room impl, SecretBox (Keystore AES-GCM), WorkManager workers (recovery/pending/retry/sync), Intent tools. Gotchas: compileSdk 36 (37 not installed), KSP version vs Kotlin 2.4.21 unproven (try KSP 2.3.16, Room 2.7.0), full `:app` APK blocked on SDK 37 + missing pjsua2 JNI — agent modules must not depend on those.
5. Update `/workspace/Mizan-Feeder/PHASE0-DISCOVERY-REPORT.md` §8 statuses honestly (agent-core = Implemented+Tested only after step 3 passes; device verification still pending).

## Verified already (Phase 0, before pause)
Cloud deployed (mizan-voice-gateway 2026-12-25 via CF API) · subagent audits of all repos (summarised in Phase 0 report) · HONOR NIC-LX2 Android 15 test device · Moonshine stub confirmed dead code.
