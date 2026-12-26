# F-Droid variant, metadata & submission

## Signing variant (done)

`./gradlew :app:assembleFdroid` builds the **fdroid** build type:
release optimizations (minify/shrink), deliberately **unsigned** —
F-Droid builds from source and signs with its own key. The fail-closed
release-signing gate does not list `assembleFdroid`, so no keystore or
signing env is needed (CI proves this on every PR: unsigned APK name
asserted, permissions checked).

Differences from the GitHub build, all compiled in:

- `BuildConfig.FDROID=true`; `UpdateManager` entry points are no-ops.
- `app/src/fdroid/AndroidManifest.xml` removes
  `REQUEST_INSTALL_PACKAGES`, `RECEIVE_BOOT_COMPLETED`, and the
  update-check receiver. Updates come from F-Droid only — no
  self-update side channel, no anti-feature.
- Settings > Updates says updates are delivered by F-Droid.
- Version is deterministic: `-PAPP_VERSION_CODE=<int>
  -PAPP_VERSION_NAME=<x.y.z>` (system-property fallback in
  `app/build.gradle.kts`, since the fdroiddata recipe cannot set env).
  F-Droid versionCodes are plain sequential integers (239 = v1.1.39);
  the GitHub epoch versionCode is a different channel. Consequence:
  F-Droid and GitHub APKs have different signatures and cannot
  cross-update each other — expected, same as other F-Droid apps.

## Store metadata (done, in-repo)

```
fastlane/metadata/android/en-US/
  title.txt  short_description.txt (<=80 chars)  full_description.txt
  images/icon.png (512x512)  images/featureGraphic.png
  images/phoneScreenshots/{1,2,3}.png   (720x1280, 2026-12-26)
  changelogs/<fdroidVersionCode>.txt    (226, 227, 239 present)
```

Per official release: add `changelogs/<nextSequentialCode>.txt`
(<=500 chars) before tagging, so the F-Droid build of that tag
carries its changelog.

## Submission (remaining, needs Xi)

Recipe draft: `docs/fdroid/com.sky.browser.yml`. Facts: package
`com.sky.browser`, MIT, no ads/tracking/non-free dependencies
(Firebase/Coil/Retrofit/CameraX/Credentials catalog entries pruned as
unused), no anti-features known.

Blocker before submitting: **v1.1.39 predates the fdroid build type**,
so the recipe's first build must point at the first official tag cut
after this variant landed. Latest releases are Xi-gated (L-017) —
submit after Xi cuts that release, updating
versionName/versionCode/commit/CurrentVersion in the recipe to match.

Then: fork fdroiddata, add `metadata/com.sky.browser.yml`, run
`fdroid lint` + `fdroid build com.sky.browser`, open the MR.
