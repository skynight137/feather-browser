# Fork-era feature checklist — Sky Browser

Final verification that every feature/fix built during the feather-browser
fork era is present in Sky (`rebrand/sky`, package `com.sky.browser`).
Verified 2026-12-26 against `origin/rebrand/sky` head `0e558b6`:
every commit below is an ancestor of HEAD (`git merge-base --is-ancestor`)
and every named file exists in tree. Upstream PRs #14–#17 were never merged
by the maintainer and are historical since the fork was detached; the work
lives here.

| # | Item | Status | Evidence (commit / file) |
|---|------|--------|--------------------------|
| 1 | CI + Dependabot + auto-merge + release test gate (upstream #14) | ✓ | `5edf3c3`; `.github/workflows/{ci,dependabot_auto_merge,release}.yml`, `.github/dependabot.yml` |
| 2 | IME padding fix (upstream #15) | ✓ | `f114309`; `WindowInsets.ime` in `ui/components/AddressBar.kt:581`, `ui/BrowserScreen.kt:438` |
| 3 | User Scripts engine + GM_cookie (upstream #16, clean-room) | ✓ | `9531f4b`; `app/src/main/java/com/sky/browser/userscripts/` |
| 4 | Merged cookie-editor script, JSON\|text\|Netscape export+import | ✓ | `245f3b6`; `docs/examples/cookie-editor.user.js` (GM_cookie, Netscape + JSON + text paths) |
| 5 | Desktop Mode (upstream #17) | ✓ | `c39b761` (viewport, client hints, identity, Chrome UA) |
| 6 | Desktop toggle race fix | ✓ | `94d9e40` (viewport scripts installed before toggle reload); device PASS .16 |
| 7 | Similar-toggle sweep | ✓ | `f91b986`, `9f0658e` (Sec-GPC/DNT drop), `d67a9c6` |
| 8 | 17-area feature audit fixes (.15) | ✓ | audit batch merges + `9e20bb1`, `cdd8e1a`, `e64d525`, `ad96072` |
| 9 | MCP server, 15 tools, token auth, opt-in JS/cookies (.19) | ✓ | `0685d35`; `app/src/main/java/com/sky/browser/mcp/`; live 15/15 PASS on device via Tailscale 2026-12-26 |
| 10 | MCP audit hardening | ✓ | `2fff668` (locked-profile cookie gate, scheme/domain rules, Origin + session enforcement) |
| 11 | Audit log export-file only, no UI render (.23) | ✓ | `9dd1e34` |
| 12 | Diagnostics export (.23) | ✓ | `9dd1e34`; `app/src/main/java/com/sky/browser/diagnostics/` |
| 13 | Settings freeze rounds (.21–.23) | ✓ | `1f303ad`, `afd943a`, `9dd1e34`; FIXED confirmed on Xi device 2026-12-26 |
| 14 | MCP background support | ✓ in tree, CI gate pending | `6f8c103`, `4e448c0` (offscreen layout screenshot) — release only after CI green |
| 15 | Fork signing, cert verified in release workflow | ✓ | `.github/workflows/release.yml` "Verify APK signature matches release keystore"; v1.1.0/v1.1.1/v1.1.2 passed |
| 16 | Sky rebrand: logo option 3 + feather-reference sweep | ✓ | `d3f3d68`; remaining `feather` mentions are 3 historical MIT attribution lines |
| 17 | Obtainium-ready releases + dep prune + lint triage + F-Droid metadata | ✓ | `e1e8e5f`, `deb38fc`; `docs/LINT-TRIAGE.md`, `docs/FDROID.md`, `fastlane/metadata/` |
| 18 | Release-notes template package name renders | ✓ | `0e558b6` (escaped backticks; was rendering `new package name ()`, now `com.sky.browser`) |

## Open items (not fork-era regressions)

- Flaky unit test `viewModel_sanitizes…ReopenClosedTab` — proper fix owed.
- SSL-error proceed path: warn-and-ask vs cancel — product decision owed.
- F-Droid: phone screenshots + signing-variant decision before submission.
- `main` consolidation into product branch — awaiting Xi decision.
