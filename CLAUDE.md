# Colophon — Claude Code working notes

Colophon is a free, private, **fully-local** Android audiobook player. Current version: **0.9.47**.
The deeper reference is the project doc `COLOPHON_PROJECT_HANDOFF.md` (kept in the Claude project, and alongside this file if copied in) — read it for app behavior, design tokens, and history.

## Hard invariants — do not break

- **No internet permission.** Nothing leaves the phone. Don't add a network dependency or permission.
- **Never commit or print signing keys or passwords.** Releases are signed in CI from GitHub secrets; you don't need the key locally.
- **Audio files are never modified.** All edits live in the Room database.
- **Playback order comes from the audio timeline, never chapter labels.** DRM/AA/AAX files are skipped, never bypassed.
- **Finished is sticky** — cleared only by "Mark as unfinished." No auto-loop at end; `repeatMode = OFF`.
- **Be honest about testing.** Motion, gestures, and playback-service behavior can't be verified in the test harness — only still render frames can. Say what was and wasn't checked on-device.

## Project facts

- Package `io.github.m0n0t0ne0ne.colophon`. Kotlin + Jetpack Compose (BOM 2024.12.01, Material3), Media3 ExoPlayer + MediaSessionService, Room, Coil.
- Targets: minSdk 26, targetSdk 35, `arm64-v8a` only. **Room DB version 6** — any schema change needs a `Migration` plus a case in `LibraryTest`.
- The analyzer and its Vosk speech model were removed (commit `8ded2ee`). There is no `scripts/fetch-assets.sh` and nothing to download before building; docs that mention them are out of date.

## Build & test

```bash
# JVM unit + screenshot tests
./gradlew :app:testDebugUnitTest

# Just the screenshot renders (land in app/build/screens/)
./gradlew :app:testDebugUnitTest --tests "*.ScreensTest"
```

- If Maven Central 429s: add `https://maven-central.storage-download.googleapis.com/maven2/` as a mirror in `settings.gradle.kts` before `mavenCentral()`, run with `--no-daemon --max-workers=1` and `-Probolectric.mirror=<that url>`, then **revert the mirror before committing**.
- `ScreensTest` is the fastest way to preview a layout change; add a throwaway test rendering one composable when iterating.

## Release flow (automatic)

1. Make the change. Bump **both** `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Rewrite `docs/release-notes.md` (it becomes the release description).
3. Run the tests. Commit on `main`, then run `scripts/release.sh`: it pushes, waits for the release, and installs it on the connected phone.
4. Pushing a new `versionName` triggers the **"Build and release"** GitHub Actions workflow, which builds, signs, and publishes `colophon.apk`. Confirm *that* workflow (not "pages-build-deployment") goes green and the new tag exists.
5. Transient CI flakes (Robolectric `nativeruntime`, KSP resolution): `gh run rerun <id> --failed`.

You cannot create releases, set secrets, change Pages settings, or push tags directly — the workflow does that.

## Key files

- `data/Database.kt` — entities, queries, migrations (`savePosition` keeps finished sticky; `clearFinished`).
- `playback/Playback.kt` — service + `PlayerHub`: sleep timer, resume rewind, media session; stops at `STATE_ENDED`, resumes from saved position.
- `ui/Components.kt` — `Cover()` and `drawFinishedMark()` (the finished-book bookmark ribbon).
- `ui/PlayerScreen.kt` — player, Background sheet (backdrop + ribbon color/opacity), full-screen cover zoom (GPU `graphicsLayer` transform + preloaded `ImageBitmap`).
- `ui/LibraryScreens.kt` — Library/Books/Series, `DetailsScreen` (Mark as unfinished), `SeriesRow`.
- `ui/AppViewModel.kt` — accent/ribbon color overrides, per-book opacity, `removeFinished`.

## Commit attribution

End commit messages with the two trailer lines the user uses:
```
Co-Authored-By: Claude <noreply@anthropic.com>
```
(Match whatever the latest commits on `main` already use.)
