# F-Droid metadata & submission notes

Store metadata follows the fastlane layout F-Droid reads from the app repo:

```
fastlane/metadata/android/en-US/
  title.txt  short_description.txt  full_description.txt
  images/icon.png (512x512)  images/featureGraphic.png
  images/phoneScreenshots/{1,2,3}.png
  changelogs/<versionCode>.txt   # 226 = v1.1.0, 227 = v1.1.1
```

Add a `changelogs/<versionCode>.txt` for every release (versionCode is
`200 + GitHub Actions run_number`, see `.github/workflows/release.yml`).

Submission facts for the fdroiddata recipe:

- Package: `com.sky.browser`, license MIT, no anti-features known
  (no ads, no tracking, no non-free dependencies — Firebase/Coil/Retrofit/
  CameraX/Credentials catalog entries were pruned as unused).
- Build: `./gradlew assembleRelease` with `APP_VERSION_CODE` /
  `APP_VERSION_NAME` env; release signing is env/keystore.properties driven
  and fails closed when unconfigured, so the F-Droid build needs either
  their signing setup or a debug/unsigned variant decision before submission.
- Tags: `vX.Y.Z` on GitHub Releases, single APK asset
  `Sky-Browser-vX.Y.Z.apk` + `.sha256` (also Obtainium-ready).
- Screenshots: `images/phoneScreenshots/1.png` (home), `2.png` (menu),
  `3.png` (settings) — 720x1280 emulator captures, 2026-12-26.
