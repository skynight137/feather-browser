# Lint triage — 2026-12-26 (CI run 51859637948)

`./gradlew :app:lintDebug`: **0 errors, 193 warnings.** CI uploads the full
report as the `lint-report` artifact on every run.

| Count | Id | Verdict |
|---:|---|---|
| 82 | UseKtx | **Fixed 2026-12-26 (lane C):** SharedPreferences.edit{}, String.toUri/toColorInt, createBitmap/Bitmap.scale. |
| 44 | RequiresFeature | WebKit feature calls (PROXY_OVERRIDE, MULTI_PROFILE, DOCUMENT_START_SCRIPT…) guarded at runtime via `WebViewFeature.isFeatureSupported`; lint can't see the guards. Verify guard coverage when touching those files; candidate for a lint baseline. |
| 21 | UnusedResources | **Fixed 2026-12-26 (lane C):** colors.xml deleted, unused strings removed (app_name kept). |
| 12+9+2 | GradleDependency / NewerVersionAvailable / AndroidGradlePluginVersion | Dependabot owns bumps (auto-merge patch/minor). Notable held: compose-bom 2024.09 → 2026.12, Kotlin 2.2.10 → 2.5.0, AGP 9.1.1 → 9.5.3 — majors, review separately. |
| 7 | ObsoleteSdkInt | **Fixed 2026-12-26 (lane C):** M/N/LOLLIPOP branches simplified (minSdk 24). |
| 5 | IconDuplicates | `ic_launcher` == `ic_launcher_round` per density (logo 3). Intentional until a distinct round variant is drawn. |
| 2 | WebViewApiAvailability | `WebView.getCurrentWebViewPackage` (Diagnostics, SettingsDialog) already API-26-guarded; switch to `WebViewCompat` when those files are next touched. |
| 2+2 | SetWorldReadable/Writable | **Fixed in this lane:** WebView cache dirs in BrowserApplication were world-readable/writable; now owner-only (`setReadable/Writable/Executable(true, true)`). |
| 2 | WebViewClientOnReceivedSslError | Same call site counted twice (WebViewContainer onReceivedSslError). Needs product decision: currently permits proceeding past SSL errors in some path — review UX (warn-and-ask vs cancel) before changing. **Highest-priority open item.** |
| 1 | OldTargetApi | targetSdk 36 vs lint's latest; bump with next SDK testing round. |
| 1 | RedundantLabel | **Fixed in this lane:** duplicate activity label removed from manifest. |
| 1 | ClickableViewAccessibility | `PersistentWebView.onTouchEvent` without `performClick`. Accessibility polish; add performClick override carefully (touch handling is load-bearing). |

Priority order: SSL-error handling review > RequiresFeature guard audit >
unused resources/obsolete SDK checks > UseKtx sweep.
