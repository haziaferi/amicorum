# Amicorum

Android personal CRM (`com.hazia.amicorum`), started from a copy of forgetmenot. The rules
are in `SPEC.md`. Never edit forgetmenot's own checkout; reading it is fine.

### How changes land

- Every change reaches `main` through a pull request; nothing is pushed to `main` directly.
- Each PR is checked by the `test` workflow (debug build, unit tests, screenshot goldens,
  release build with R8) and by CodeQL (`codeql`, advanced setup, `security-extended`).
- The `main` ruleset enforces this: a PR is required, the checks `android`, `Analyze (java-kotlin)`,
  `Analyze (python)` and `Analyze (actions)` must pass, review threads must be resolved, CodeQL
  blocks on errors and high or critical security alerts, and `main` cannot be deleted or
  force-pushed. Nobody bypasses it. If a check is renamed, update the ruleset in the same PR.
- Only the owner merges. Merge a PR only when the owner says to, and never with `--auto`.
- No version tags for v1.
