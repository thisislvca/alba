# Working on Alba

Notes for coding agents and contributors. Product direction is in [VISION.md](VISION.md); how to test is in the README's "Testing" section. This file covers the working rules those two leave out.

## Layout

- `app`: the Compose UI (`ui/`), feature controllers and state holders, and the demo mode.
- `engine`: the library, sync, uploads and backup, on Room and WorkManager. The backup pipeline and what "Backed up" promises are in [docs/backup.md](docs/backup.md); read it before changing uploads or verification.
- `protocol-icloud-web`: the iCloud web protocol (auth, CloudKit, Shared Albums).
- `benchmark`: macrobenchmarks and the Baseline Profile.
- `build-logic`: the Gradle conventions every module shares, including test JVM settings and managed devices.

## Build

- Use JDK 21. Android Studio's bundled one works: `export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`.
- Before a commit: `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest testDebugUnitTest lintDebug detekt ktlintCheck`. `./gradlew ktlintFormat` fixes most ktlint findings.
- New detekt findings fail the build. Fix them; don't regenerate the baselines.

## Tests

- Put a test in the lowest layer that can show the behaviour: plain JVM, Robolectric UI from fixed state (`setAlbaContent`), screenshot goldens, and only then a device test. A device test that doesn't need a device is in the wrong layer.
- Locally, run the JVM layers before pushing. Run a device test class only when a change touches device-only behaviour, and only the classes it affects. Never run the whole device suite locally: CI runs it.
- CI runs every device test on the Pixel 9 (API 36) on every pull request and push to `main` (a bot golden commit reuses its parent's run, see below); nightly and manual runs add the `@Smoke` tests on API 30 and a compact phone. `@Smoke` is the fast subset for local runs. A test that passes only on the retry is listed as flaky in the job summary. Fix it at the root, don't add waits.
- Whole-app tests use `AlbaAppRule` (JVM and device): it loads the demo catalog into the repository before the activity starts and holds Compose until it is on screen, so never wait for the initial library. A journey with no device-only step (MediaStore, permissions, real intents, system dialogs, WorkManager, video playback, real rendering or system bars) belongs in the JVM `AlbaAppRule` tests.
- Tests must not depend on screen size or wall-clock timing. Put the UI in a known state (scroll by key, fixed state, the test clock) rather than nudging or sleeping. Local devices and CI both use a Pixel 9 profile.
- Find what a test clicks, types into, scrolls to or waits on by `testTag`; add a stable tag to the UI when one is missing. Match text only where the test checks the wording, as `LocalizationTest` does.
- Never weaken an assertion to make a test pass. When behaviour changes on purpose, change the test to check the new behaviour.

## Screenshot goldens

Goldens are recorded and compared on Linux in CI, with a zero-pixel threshold. A local run renders them but doesn't compare.

When a change alters how a screen looks on purpose, push it:

1. CI's "Screenshot tests" job fails on the differing screens. If those are its only failures, an "Update screenshot goldens" job records every golden on Linux, commits the changed images under `app/src/test/screenshots` to your branch as the repository's GitHub App (`test: update screenshot goldens`), and comments on the pull request with the changed, new and removed screens by variant. It doesn't wait for the build, the other JVM tests, lint or the device tests: they keep running in that run, and any failure of theirs still fails the pull request.
2. Open the pull request's Files changed, look at the images and check they're the differences you meant.
3. Merge once the new run is green. Merging accepts the images.

The bot's push starts a new run without cancelling the old one. Its "Plan the checks" job compares the tree it tests with the one the old run tested (each pull request run uploads it as the `tested-tree` artifact). When every difference is a golden PNG under `app/src/test/screenshots` and the old run passed "Build, JVM tests and lint" and the Android 36 device tests, the new run waits for the old one to finish, verifies the screenshots, and reuses the rest: "Android checks" passes without building or running device tests again. Anything else (another changed file, a failed, cancelled or missing run, an error) runs everything, as for any other commit. `scripts/golden_reuse.mjs` holds the rules and its tests. Pushes to `main`, nightly and manual runs always run everything.

Goldens left over from a removed screenshot test are deleted the same way. This works for branches of this repository only. For a fork, or a branch without a pull request, open Actions > CI > Run workflow, pick the branch and tick "record-screenshots": it records and pushes the same way. If the head commit is already a bot golden update and the screenshots still differ, rendering isn't deterministic: CI fails instead of committing again, so fix what varies. Re-recorded PNGs whose pixels are unchanged are dropped before the bot commits, so only real pixel changes reach a commit.

Both paths push with the App's token, because a push with the default `GITHUB_TOKEN` starts no CI. The App's ID and private key are the repository secrets `ALBA_BOT_APP_ID` and `ALBA_BOT_PRIVATE_KEY`. Without them the update fails and names the missing one; there is no fallback. To create them, register a GitHub App with Contents: read and write on this repository, install it there, and store its ID and a generated private key (the whole `.pem` file) as those two secrets.

Never commit goldens recorded on a Mac.

## Emulators

- On macOS, always boot with host GPU and acceleration (`-gpu host -accel on`) on a native arm64 image. Check `adb shell dumpsys SurfaceFlinger` reports the Apple GPU / Metal, never a software renderer.
- Run one emulator at a time, and don't run other Gradle builds while device tests run.
- Shut down emulators you started.

## Cloud sessions

Claude Code cloud sessions (claude.ai/code) build Alba and run the JVM layers: unit tests, Robolectric and screenshot rendering. They have no emulator, so device tests stay in CI, and goldens are still recorded only by CI's bot.

- `scripts/cloud/setup.sh` installs the Android SDK packages CI uses into `/opt/android-sdk`. The cloud image already has JDK 21.
- The SessionStart hook in `.claude/settings.json` runs `scripts/cloud/session-start.sh`. It installs the SDK if the setup script didn't, and exports `JAVA_HOME`, `ANDROID_HOME` and CI's no-Sentry variables. On your own machine it does nothing.
- The cloud environment ("Alba"):
  - Network access: Limited, with "Allow package managers" on.
  - Allowed domains: `dl.google.com`, `dl-ssl.google.com` and `*.gradle.org`.
  - Setup script: the contents of `scripts/cloud/setup.sh`.
  - No secrets. Leave `GH_TOKEN` unset; GitHub goes through the cloud's own proxy.
- The VM has about 4 CPUs and 16 GB of memory, so run the classes you touched plus ktlint and detekt, and let CI run the rest.

## UI

- Follow [docs/design.md](docs/design.md): native Material 3 components and Android behaviour, with iCloud's look through the theme (colour, type, shape, motion). Google Photos stays the reference for gestures, motion and small details; use Apple's names for iCloud data.
- Every user-visible string goes in `res/values/strings.xml` and `res/values-it/strings.xml`. `TranslationResourcesTest` checks they match.
- Keep `testTag`s stable. Tests and screenshots rely on them.
- Respect reduced motion wherever you add animation.

## Git

- Conventional Commits (`feat(viewer): …`, `fix(gallery): …`, `test: …`).
- Pull requests are squash-merged into `main` once CI is green.
