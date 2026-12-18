# Small-feature workflow

Use this workflow for small application changes, such as a new reader color, a small setting, or a focused UI improvement. Because Leaf is a personal-use app, there is no mandatory preview or owner-approval gate—once work is finished and verified, release directly. Documentation-only tasks do not require an app release.

## 1. Scope and branch strategy

- Read the [documentation map](../README.md), relevant guides, and current implementation. Define the intended behavior and a few concrete acceptance checks; a small change does not need a separate planning document.
- Fetch latest `origin/main` and work **directly on `main` by default** so small commits land on `main` continuously.

## 2. Implement with frequent pushes and end-of-task checks

- Preserve the boundaries in [AGENTS.md](../../AGENTS.md), update the affected guides, and keep roadmap status accurate under the [documentation policy](DOCUMENTATION-POLICY.md).
- Follow the [commit and push cadence](AGENT-GUIDELINES.md#commit-and-push-cadence-main): check today's commit count first; below `50` commits today, push very aggressively with very small commit messages without running `pnpm check` or tests before every push; at `50+` commits today, push at every small working logical step.
- Once the feature is complete, run the **final verification pass once**: `pnpm check`, `pnpm test`, and `pnpm build`, plus `pnpm proof` / development corpus checks if reader, publication, lifecycle, Electron, or epub.js behavior changed. Trigger GitHub CI on demand (`gh workflow run ci-release.yml`) on major milestones when runner verification is warranted.

## 3. Release directly (preview only on request)

- After final verification passes for a user-facing app change, proceed directly through the [release workflow](RELEASE-WORKFLOW.md) to version, package, tag, and publish the update.
- If the owner explicitly asks for a local preview before releasing, launch the development app (or candidate executable) with an isolated temporary profile (`E06_UI_TEST=1` and an absolute `E06_TEST_ROOT`) so the owner's real library is never touched.
