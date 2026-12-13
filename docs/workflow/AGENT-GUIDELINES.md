# Agent guidelines

General working rules for Leaf development. Start from the root [AGENTS.md](../../AGENTS.md) for project boundaries and the [documentation map](../README.md) for task context.

## Workflow hierarchy

- These guidelines apply throughout development, including setup, delegation, and verification.
- The [small-feature workflow](SMALL-FEATURE-WORKFLOW.md) orders implementation, automated checks, and owner preview/approval.
- The [documentation policy](DOCUMENTATION-POLICY.md) applies alongside the work; the [release workflow](RELEASE-WORKFLOW.md) covers integration and publication after approval.
- Explicit owner instructions govern the task. Specialized architecture-recovery and spike-validation workflows under `.codex/skills/` apply only when deliberately invoked.

## Working Style

Own the task end-to-end. Understand the relevant existing code and requirements before making substantial changes.

For non-trivial work, briefly determine an implementation approach and identify independent workstreams before editing.

Prefer simple solutions that fit the existing architecture. Do not introduce abstractions, dependencies, or architectural changes unless they are justified by the task.

## Delegation and Subagents

Use subagents when they materially improve the quality or speed of the work.

Decide dynamically which subagents are useful for the current task. Do not assume a fixed set of roles must be used.

Create/delegate roles based on the actual work required, for example investigation, implementation of an isolated component, test analysis, documentation research, or review.

When delegating:

* Give each subagent a narrow and explicit objective.
* Give it the relevant context, constraints, files, and expected output.
* Prefer independent workstreams that can safely run in parallel.
* Avoid having multiple agents modify the same files or tightly coupled code simultaneously.
* Use read-only/investigation subagents freely when useful.
* Do not delegate trivial work merely for the sake of using subagents.

The main agent remains responsible for architectural decisions, interfaces between workstreams, integration, resolving conflicting recommendations, and the final result.

Do not blindly accept subagent output. Review it before integrating it.

## Implementation

Follow existing project conventions and patterns unless there is a concrete reason not to.

Keep changes scoped to the requested task. Avoid unrelated refactors.

Fix root causes rather than adding workarounds where reasonably possible.

Before changing an interface used by multiple parts of the system, inspect its callers and understand the consequences.

## Verification

After implementation, verify the integrated result rather than considering individual subagent tasks sufficient.

Run the relevant tests, type checking, and build commands for the affected area. Use the current package scripts below; there is no separate lint script at present.

Review the final diff for:

* correctness
* regressions
* incomplete integration
* unnecessary complexity
* missing error handling
* violations of project conventions

If verification reveals a problem, fix it before considering the task complete.

## Project Context

Before substantial implementation work, read the relevant project documentation and existing implementation.

Use repository documentation as the source of truth for product requirements, architecture, and implementation decisions where applicable.

## Model and delegation policy

- **Build with a free worker.** Use an available free OpenCode model suited to routine implementation, exploration, testing, and documentation. Give it a focused scope and the checks it should run. When independent review identifies substantial changes, return the findings to the builder and have it rerun the affected checks.
- **Replace a builder that hits quota.** Give another suitable free OpenCode model the same task and partial work. Include the relevant files, decisions, reviewer findings, checks already run, and the next step. If no suitable free OpenCode builder is available, use an available Antigravity subscription model with enough capability for the task. Prefer a lighter model for routine builds and fixes, and reserve stronger models for independent review or difficult work. If neither source has a suitable builder, record the blocker and preserve the work for resumption.
- **Keep independent review focused.** Use an independent reviewer for changes that warrant it. When the owner authorizes a stronger review model, such as Antigravity Claude, spend its quota on review and verification of selected slices. Ask for actionable findings, an explicit verdict, and evidence from the exact code or build tested. Send substantial fixes back to a builder and re-review the affected scope.
- **Escalate difficult work deliberately.** Reserve the configured mid-tier Codex instance with medium reasoning for difficult or high-impact work when authorized, such as subtle correctness issues, risky changes, focused debugging that free workers could not resolve, or complex integration. Split large tasks into manageable OpenCode work first.

### When the orchestrator is an Antigravity model

> **Temporary owner directive (2026-12-09, active until lifted by the owner):** Do **not** spawn any Antigravity subagents (neither workers nor reviewers). Use **only free OpenCode models** for all subagents until the owner explicitly instructs that Antigravity subagents may be used again.

When the orchestrator runs on an Antigravity model, apply these subagent and quota-order rules (overriding the general Codex escalation rule above unless the owner explicitly authorizes OpenAI/Codex for that session):

- **Do not spawn OpenAI/Codex subagents.** Never delegate workers or reviewers to OpenAI/Codex subscription models.
- **Parallelize independent work.** Handle small fixes, integration, and straightforward verification directly. When multiple workstreams have non-overlapping file scopes and can proceed independently, delegate them in parallel with explicit objectives, file scopes, acceptance criteria, and verification commands.
- **Follow a strict worker fallback order.** Exhaust each tier before moving to the next, preserving partial work and handing off exact state, files, decisions, reviewer findings, completed checks, and remaining steps:
  1. Available **free OpenCode** models suited to routine/substantial implementation, exploration, testing, and documentation.
  2. **Antigravity Claude** subscription models once free OpenCode workers are unavailable or out of quota.
  3. The **configured Antigravity worker model** indicated in runtime settings once both free OpenCode and Antigravity Claude worker quotas are exhausted.
- **Keep independent reviewers read-only and spend Claude before Neon/Gemini.** Use independent read-only reviewers for changes where a mistake would be costly, asking for concrete severity-tagged findings, an explicit verdict, and exact code/build evidence. Fix small review findings directly and send substantial fixes back to a worker. Prefer suitable available free OpenCode reviewers or **Antigravity Claude** before touching Antigravity **Neon/Gemini** quota—always use the **Antigravity Claude** subscription before falling back to Antigravity Neon/Gemini models, even for reviewing.
- **Pause cleanly on quota exhaustion.** If all allowed delegation tiers are exhausted or the orchestrator's own limit is nearly reached, stop starting new work, preserve all edits and verification results, and record the exact resumption state and next concrete steps in the relevant workstream documentation. Do not put the machine to sleep or hibernate unless the owner explicitly requests it for that session.

Check model availability and settings before delegation. Choose models through the runtime controls and keep exact model IDs in runtime configuration.

The coordinating agent reviews delegated work and verifies the integrated result. Record the decision and why it was made, where the current changes live, the commands and results, open findings, and the next concrete step in the relevant workstream documentation. Mark incomplete checks explicitly so a new chat or replacement worker can resume from the repo. Use delegation when it adds value.

## Setup and commands

Use Windows x64, Node.js 24, and pnpm 12.5.1, matching project CI. The current `package.json` engine range is broader; Node 24 is the project development baseline. Exact dependencies and overrides belong to [package.json](../../package.json), [pnpm-lock.yaml](../../pnpm-lock.yaml), and `patches/`. Production work does not require the historical Foliate submodule.

Run from the repository root:

| Purpose | Command | Notes |
| --- | --- | --- |
| Install | `pnpm install --frozen-lockfile` | Uses committed versions |
| Launch development app | `pnpm start` | Generates proof fixtures, builds, starts Electron; uses normal app data unless explicitly isolated |
| Type checking | `pnpm check` | Renderer/shared and main/preload TypeScript |
| Unit/regression suite | `pnpm test` | Vitest; inspect actual output instead of relying on an old documented test count |
| Production build | `pnpm build` | TypeScript plus Vite |
| Trusted-publication Electron proof | `pnpm proof` | Builds and executes the real runtime proof; set an isolated profile first as described below |
| Development runtime corpus | `pnpm generate:release-corpus`, then `pnpm build`, then `node scripts/run-release-tests.cjs --development` | Runner does not rebuild; uses isolated temporary data and writes local evidence; this is not packaged qualification |
| Candidate installer | `pnpm package:candidate` | Generates corpus, builds, and runs Forge |
| Packaged runtime corpus | `pnpm test:packaged` | Requires the packaged executable; runner creates an isolated temporary profile |
| Full release build and evidence | `pnpm package:release` | Builds installer, inventories licenses/dependencies, verifies package, and runs packaged corpus checks |

## Milestone checkpoints

Commit each meaningful change as soon as its relevant checks pass, even for small fixes. Push each commit promptly to the working GitHub branch once it is ready to share. Keep related edits together and use commit messages that explain what changed. Before pushing, review the staged source and documentation, exclude generated evidence and private data, and verify the remote branch points to the intended commit. Record the checks and open gates in the relevant evidence ledger. Follow the release workflow and owner approval gates for merges and release publication.

## Choose checks for the change

Documentation-only changes need link/path validation and diff review. For application changes, run type checking and relevant regression tests; run the broader suite/build when shared contracts or integration warrant it. Reader, publication, lifecycle, Electron, and epub.js changes also need the real proof/corpus checks appropriate to the boundary. UI changes need inspection of affected screens and keyboard/focus behavior. Use [release workflow](RELEASE-WORKFLOW.md) for installer/update changes.

`tests/` contains contracts/security, library/regressions/view, reader-adapter/location/lifecycle, publication validation, font, translation, offline, and update tests. `scripts/` contains fixture generation, proof/corpus runners, supply-chain tools, and opt-in real Ollama checks. Runtime qualification also uses `src/main/release-tests.ts` and `src/renderer/release-tests.ts`.

## Profiles, evidence, and privacy

Normal app data is `%LOCALAPPDATA%/Windows EPUB Reader/Data` with separate `Session` data. For UI qualification use an isolated absolute `E06_TEST_ROOT` together with `E06_UI_TEST=1`; the packaged/development corpus runner sets its own test root and `E06_RELEASE_TEST=1`. See [path configuration](../../src/main/paths.ts) before composing a manual launch. Unlike the corpus runner, `scripts/run-proof.cjs` does not create its own isolated profile: set `E06_UI_TEST=1` and an absolute temporary `E06_TEST_ROOT` before running `pnpm proof`. The separate `pnpm proof:runtime` command starts the ordinary app unless its proof flag is set; it is not a substitute for `pnpm proof`. Scope test variables to the launched process. Do not run destructive fixtures or qualification against the user's real library.

Generated reports under `release-artifacts/`, spike evidence, EPUB fixtures, outputs under `out/` and `dist/`, databases, local environment values, and diagnostic dumps are ignored intentionally. Some old documents link to local evidence that is unavailable in a clone. Review and sanitize evidence before publishing; do not include local paths or book/selection/translation text. Keep font licenses beside the assets.

The [qualification guide](../release/QUALIFICATION.md) distinguishes owner-approved personal-use scope, deferred checks, and future distribution testing. A successful unit run, development corpus, or installer build does not establish every installed-app gate.
