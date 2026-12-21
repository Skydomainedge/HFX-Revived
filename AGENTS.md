# HFX-Revived (HybridFileXfer v4+) Repository Agent Guardrails

All AI agents and automated tools operating in this repository MUST obey the following hard engineering, release, Git, and architectural constraints. Any request that contradicts these rules requires explicit human sign-off and a documented exception.

## Current PR-0 transition (2026-12-21, explicitly approved)

Stage 1 freeze is lifted; only PR-0 gate/rule changes are authorized now. PR-1 lifecycle fixes, PR-2/3/4 migrations, PR-5 compatibility cleanup and PR-6+ decoupling have not started. Preserve existing dirty tests and old evidence. P0-06 is closed at 41/44 evidence coverage; auth response, same-socket real pre-rail boolean and Android production consumption move to integration regression after the corresponding fixes merge. This is not a product correctness pass.

Use `python -B scripts/hfx_gate.py --mode full` (or the workspace `hfx_verify.py --profile lightweight --repo <this tree> --mode full`). It runs real builds, unit tests, Android Lint and deterministic static gates; every failure remains nonzero. Read-only review may classify existing failures, never convert them into a green product gate. Commit plus reproducible CLI and a one-screen handoff replace new evidence packages, manual hash lists and receipts. No devices, cloud CI execution, push, PR, merge or release are authorized by PR-0.

`scripts/gate-policy.properties` locks the current min24/target34/compile36 and core Java 8. The approved target is min34/target35/compile37 (PR-2), Java 17 (PR-3), then pure in-memory protocol plus platform transport SPI (PR-4). Each requires its own authorization and policy/build change; no early version change or permanent major-52 assumption. Security, module layering, bounded lifecycle and single-window limits remain effective. Workspace charter: `../../v5_planning/charter/PR0_GATE_TRANSITION.md`.

## 1. Release & Binary Publishing Hard Red Lines
- **NEVER run `gh release create`, `gh release upload`, `gh release edit`, or manually upload locally built APKs, JARs, EXEs, or ZIPs to GitHub Releases.**
- **NEVER bypass cloud clean-room CI verification to cut a release.**
- The **ONLY** valid release pipeline is:
  1. Implement and test changes on a feature/fix branch (`feat/*`, `fix/*`, `refactor/*`, `chore/*`).
  2. Open a Pull Request targeting `main` using a Conventional Commits PR title and completed PR checklist.
  3. Wait for all Required Status Checks (`CI / Required Gate`, `CI / Lint & Security Audit`, `PR Governance / Semantic Title`) to pass green and merge the PR into `main`.
  4. Sync local `main` with `origin/main`, create an annotated SemVer tag (`vX.Y.Z` or `vX.Y.Z-alpha.N` / `vX.Y.Z-rc.N`) on `main`, and push the tag.
  5. Hand off clean-room verification, artifact packaging, `SHA256SUMS.txt` generation, standardized Release Notes rendering (`.github/RELEASE_TEMPLATES/{RELEASE,PRERELEASE}_TEMPLATE.md` + optional `docs/releases/<tag>.md`), and Draft Release creation entirely to `github-actions[bot]` via `.github/workflows/release.yml`.
  6. A human maintainer reviews the generated **Draft Release** on GitHub (ensuring zero leftover `<!-- TODO -->` cues and consistent geek-style structure per `docs/releases/README.md`) and publishes it manually.
- Before pushing a real version tag, dry-run validation may be executed via GitHub Actions `workflow_dispatch` on `release.yml` with `dry_run=true`.

## 2. Git & Branch Protection Red Lines
- **NEVER run `git push --no-verify` or bypass commit/push hooks.**
- **NEVER run `git push --force` or `git push --force-with-lease` against `main` or published release tags (`v*.*.*`).**
- **NEVER push directly to `main`**; always work on a dedicated branch and merge via Pull Request.
- **NEVER push to `upstream`** (`upstream` is fetch-only reference to `weixiansen574/HybridFileXfer`).
- **NEVER delete, move, or re-tag published SemVer tags (`v*.*.*`).**
- **NEVER commit secrets or local/built binaries** (`*.jks`, `*.keystore`, `*.p12`, `*.pem`, `*.key`, `local.properties`, `*.apk`, `*.exe`, `*.dll`, or `*.jar` outside `gradle/wrapper/gradle-wrapper.jar`).

## 3. Module Decoupling & Architectural Invariants
- Preserve strict unidirectional module dependencies:
  - `:core` → zero project dependencies; bytecode matches the approved phase policy (currently Java 8, major = release + 44); zero `android.*`, `java.awt.*`, `javax.swing.*`, or `PrintStream`. `java.time` remains forbidden under the current Java 8 policy; Java 17 activates only in PR-3.
  - `:pc-engine` → depends only on `:core`; zero `android.*`, `java.awt.*`, `javax.swing.*`, or business `PrintStream`.
  - `:pc-shell` → thin CLI wrapper over `:pc-engine`.
  - `:android` (`engine/` package) → depends only on `:core`; zero `Activity`/`View`/`Widget`/`Toast`/`RecyclerView`/`PrintStream`; permanent ban on static `HFXServer.instance`.
  - `HybridFileXferLauncher` → Win11 `.NET 8` host; strictly 0 compiler warnings (`-warnaserror`), never use `placement="hero"` in Toast XML, and always preserve Win32 Job Object (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`) child process lifecycle management.
- Avoid silent cross-module coupling. Any change touching `:core/ipc`, `:core/protocol`, or `HybridFileXfer-Android/app/src/main/aidl/` must explicitly declare backward-compatibility impact in the PR description.

## 4. Supply-Chain & CI Red Lines
- All third-party GitHub Actions in `.github/workflows/*.yml` MUST pin an explicit major version tag (e.g., `@v7`) or full 40-char commit SHA with a version comment. References to `@main`, `@master`, or `@HEAD` are strictly forbidden.
- Mirror reference: `.antigravity/rules.md` and `CONTRIBUTING.md`.
