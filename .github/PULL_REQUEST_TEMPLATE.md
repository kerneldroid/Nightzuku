<!--
Target the `dev` branch (not `main`). Keep PRs focused on a single fix or feature.
Low-effort, untested, or unexplained PRs may be closed.
-->

### Summary
<!-- What does this PR change and why? Link related issues (e.g. `Fixes #123`). -->

### Technical Details
<!-- Briefly explain the implementation, Android API/version nuances, and any security or compatibility trade-offs. -->

### Attribution (if applicable)
<!-- If you adapted code, algorithms, or ideas from another project, list the source repository/author and confirm license compatibility. Write "N/A" if original. -->

### Verification
<!-- List what was actually run and on which environment. Do not check items you did not run. -->
- [ ] Debug APK builds (`./gradlew :manager:assembleDebug`)
- [ ] Unit tests pass (`./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :nightdog:testDebugUnitTest :server:testDebugUnitTest :manager:testDebugUnitTest`)
- [ ] Rust tests pass (`cargo test --manifest-path rust/Cargo.toml -p starter -p adb_pairing --locked`) — *if `rust/` was modified*
- [ ] Tested on emulator or physical device (specify model & Android version below) — *recommended for major UI, boot, ADB, or server changes*

Device / emulator notes:

### Checklist
- [ ] Targets the `dev` branch (not `main`).
- [ ] Scoped to one logical change with clean, squashed commits.
- [ ] New or changed UI strings are updated across `manager/src/main/res/values*/strings.xml` (no stale strings, no duplicate buttons/headers).
- [ ] External code or ideas are credited in code comments and/or `README.md`.
- [ ] Documentation (`docs/` / `README.md`) updated if public behavior, settings, or protocols changed.
- [ ] No unnecessary dependencies or unrelated formatting churn.

### Screenshots / Logs (if applicable)
<!-- Attach before/after screenshots for UI changes, or relevant text logs for behavioral fixes. Write "N/A" if not applicable. -->
