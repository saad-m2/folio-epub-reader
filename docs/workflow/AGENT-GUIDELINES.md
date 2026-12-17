# Agent guidelines

General working rules for Leaf development. Start from the root [AGENTS.md](../../AGENTS.md) for project boundaries and the [documentation map](../README.md) for task context.

## Workflow hierarchy

- These guidelines apply throughout development, including setup, delegation, and verification.
- The [small-feature workflow](SMALL-FEATURE-WORKFLOW.md) orders incremental commits on `main`, tiered checks, and direct release when finished.
- The [documentation policy](DOCUMENTATION-POLICY.md) applies alongside the work; the [release workflow](RELEASE-WORKFLOW.md) covers versioning, packaging, and publication.
- Explicit owner instructions govern the task. Specialized architecture-recovery and spike-validation workflows under `.codex/skills/` apply only when deliberately invoked.

## Working Style

Own the task end-to-end. Understand the relevant existing code and requirements before making substantial changes.

For non-trivial work, briefly determine an implementation approach and identify independent workstreams before editing.

Prefer simple solutions that fit the existing architecture. Do not introduce abstractions, dependencies, or architectural changes unless they are justified by the task.

## Delegation and model policy

Default to working with a **single agent** and avoid multi-agent build/review/fix loops that multiply usage. You are free to decide whether, when, and what kind of subagents to use—delegation is never required, and no fixed roles or provider ladders are prescribed.

- **No ChatGPT / OpenAI (Codex) subscription subagents.** Do not spawn subagents through the ChatGPT / OpenAI subscription.
- **Balance remaining quota against task reliability.** Decide whether to work directly or delegate—and which allowed provider or model to use—based on remaining usage limits and whether the chosen subagent can complete the task reliably without repeated supervision or rework.
- **Use lighter or free models when they suffice.** If a free or lower-cost model (such as an available free OpenCode model) can handle a task cleanly on its own, prefer it to conserve higher-tier quota.
- **Pause cleanly rather than forcing a weak fit.** If remaining quota for a capable model is too low and lighter/free options cannot complete the task reliably, pause instead of producing poor work: preserve all edits and verification results, and record the exact resumption state and next steps in the relevant workstream doc. Do not put the machine to sleep or hibernate unless explicitly requested.
- **Keep delegation clean.** Give any subagent a clear scope, constraints, and verification expectations, and avoid concurrent edits to overlapping files. Check model availability through runtime controls and keep exact model IDs out of repository docs. You remain responsible for architectural decisions, reviewing subagent output, integration, and final verification.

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

Work directly on `main` by default for non-breaking changes. **Commit and push frequently**—break work into small, self-contained, working logical steps (rather than batching a whole feature into one large commit), run fast targeted checks for each step, and push promptly to `origin/main`. Use a separate branch or worktree only for risky or experimental changes that would leave `main` broken mid-way, and merge or fast-forward without squashing so individual commits stay on `main`. Keep related edits together with clear commit messages, and exclude generated evidence and private data before pushing.

## Choose checks for the change

Use **tiered verification** to avoid repeatedly running slow suites during intermediate edits:

- **Per commit (fast):** Run `pnpm check` and only the specific unit test file(s) affected by the change. Documentation-only changes need only link/path validation and a diff review.
- **Once when a feature is finished:** Run `pnpm check`, `pnpm test`, and `pnpm build` once. Run `pnpm proof` or the development runtime corpus only when reader, publication, lifecycle, Electron, or epub.js behavior changed, and inspect changed UI screens/keyboard focus as needed.
- **Only when cutting a release:** Run `pnpm package:release` under the [release workflow](RELEASE-WORKFLOW.md).

`tests/` contains contracts/security, library/regressions/view, reader-adapter/location/lifecycle, publication validation, font, translation, offline, and update tests. `scripts/` contains fixture generation, proof/corpus runners, supply-chain tools, and opt-in real Ollama checks. Runtime qualification also uses `src/main/release-tests.ts` and `src/renderer/release-tests.ts`.

## Profiles, evidence, and privacy

Normal app data is `%LOCALAPPDATA%/Windows EPUB Reader/Data` with separate `Session` data. For UI qualification use an isolated absolute `E06_TEST_ROOT` together with `E06_UI_TEST=1`; the packaged/development corpus runner sets its own test root and `E06_RELEASE_TEST=1`. See [path configuration](../../src/main/paths.ts) before composing a manual launch. Unlike the corpus runner, `scripts/run-proof.cjs` does not create its own isolated profile: set `E06_UI_TEST=1` and an absolute temporary `E06_TEST_ROOT` before running `pnpm proof`. The separate `pnpm proof:runtime` command starts the ordinary app unless its proof flag is set; it is not a substitute for `pnpm proof`. Scope test variables to the launched process. Do not run destructive fixtures or qualification against the user's real library.

Generated reports under `release-artifacts/`, spike evidence, EPUB fixtures, outputs under `out/` and `dist/`, databases, local environment values, and diagnostic dumps are ignored intentionally. Some old documents link to local evidence that is unavailable in a clone. Review and sanitize evidence before publishing; do not include local paths or book/selection/translation text. Keep font licenses beside the assets.

The [qualification guide](../release/QUALIFICATION.md) distinguishes owner-approved personal-use scope, deferred checks, and future distribution testing. A successful unit run, development corpus, or installer build does not establish every installed-app gate.
