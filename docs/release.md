# Release

This file tells how the owner makes a release of Zirmeto for Android. Only the owner of the repository makes a release. A contributor does not push tags, does not edit GitHub releases and does not change the secrets of the repository.

## Version and tag

`app/build.gradle.kts` sets `versionName` and `versionCode`. The release tag is `v` and the `versionName`, for example `v0.2.0`. `scripts/package-apk.py` stops the release job if the tag and the `versionName` are different. A tag with a hyphen, for example `v0.3.0-beta`, makes a pre-release on GitHub.

Each release must have a `versionCode` that is more than the `versionCode` of the previous release. Android does not install an update with a lower `versionCode`.

## Release notes

[`CHANGELOG.md`](../CHANGELOG.md) uses the Keep a Changelog format. The changes for the next version collect in the "Unreleased" section.

Stable releases require curated user notes in `release-notes/VERSION.md`, at most 500 UTF-16 units. The tag build writes these notes into the English Play changelog. GitHub shows them above a folded developer changelog from the tag’s section in `CHANGELOG.md`. For `v0.4.2`, these are `release-notes/0.4.2.md` and `## [0.4.2]`. See [Release notes people read](release-notes.md).

`scripts/changelog-section.py` extracts the developer section and changes relative links into links to the file at the tag. A missing or empty section, or missing or invalid stable user notes, fails the `checks` job and prevents publication. The build job does not wait for `checks`; the emulator jobs do.

To see the notes before you make the tag, run `python3 scripts/changelog-section.py v0.2.0`. With no argument, the script shows the "Unreleased" section.

## Make a release

The owner does these steps:

1. Do the pre-release gate in [`development.md`](development.md#pre-release-gate).
2. In `CHANGELOG.md`, rename "Unreleased" to the new version and the date. Add a new empty "Unreleased" section and update the compare links.
3. At the start of the section of the new version, add a short paragraph about the installation. Give the name of the APK file (`zirmeto-android-VERSION.apk`) and the requirements (Android 8.0 or later, 64-bit Android). Tell the users to install the APK over the earlier version, so that the notes and the downloaded models stay. Tell them that the release has the native sources and the notices, and that the models download separately.
4. Write the curated user notes. Check both texts with `python3 -I scripts/release_notes.py vVERSION --check` and `python3 -I scripts/release_notes.py vVERSION`.
5. Set `versionName` and increase `versionCode` in `app/build.gradle.kts`. Check all reservations in the `android-play-internal-test` deployment ledger, including failed builds, and use a code above them. Check again before tagging if a scheduled build has run since preparation.
6. Compare the [Play listing and four screenshot galleries per locale](../metadata/artwork/README.md) with the release build. Verify the privacy page and backup options before publishing.
7. Commit the changes on `main` and push them.
8. Wait until CI passes on that commit.
9. Make an annotated tag on that commit with `git tag -a v0.2.0 -m "Zirmeto 0.2.0"`.
10. Push the tag with `git push origin v0.2.0`.
11. Wait for the release job. It publishes the GitHub release after the checks, the build and the emulator tests pass.
12. Download the APK and its checksum from the release. Examine them with the steps in [`SECURITY.md`](../SECURITY.md).

The release job attaches these files from `dist/`:

- The signed APK and the R8 mapping.
- A SHA-256 checksum file for each of the two.
- The notices.
- `zirmeto-native-sources.tar` and its SHA-256 checksum file.

Before that, `scripts/package-apk.py` makes sure that the APK is not debuggable, contains no bundled model weights, retired Whistle libraries, or keystores, and has the certificate digest in `scripts/release-signing-cert.sha256`. The bundle for Google Play must have the same certificate. It also makes sure that no `assets/licenses/*.md` file in the APK contains the text `TODO(`, because the Licenses screen shows these files.

CAUTION: Do not move or delete a published tag. Do not replace a file of a published release. People, checksums and F-Droid refer to the tag. A moved tag gives two different builds the same name. If a release has a problem, publish a new version with a higher `versionCode`.

## Signing

One release key signs the APK of the GitHub release and the bundle (`.aab`) for Google Play. Play App Signing holds the same key, so Google Play signs its installs with it too. Thus an APK from GitHub installs over an installation from Google Play, and the reverse.

The build makes the release signing configuration only when the environment has `ZIRMETO_RELEASE_KEYSTORE_FILE`. Gradle then reads the other values from these environment variables:

| Variable | Content |
|---|---|
| `ZIRMETO_RELEASE_KEYSTORE_FILE` | The path of the keystore |
| `ZIRMETO_RELEASE_STORE_PASSWORD` | The password of the keystore |
| `ZIRMETO_RELEASE_KEY_ALIAS` | The alias of the key |
| `ZIRMETO_RELEASE_KEY_PASSWORD` | The password of the key |

If the keystore variable is set and one of the other variables is not set, Gradle stops with an error. The Gradle files contain no passwords.

To make a signed release build on your computer, do these steps:

1. Export the four variables.
2. Run `./gradlew :app:assembleRelease :app:bundleRelease`.

CI uses these repository secrets on tags. If one of them is not set, the tag build fails.

- `ZIRMETO_RELEASE_KEYSTORE`: the keystore, encoded as base64.
- `ZIRMETO_RELEASE_STORE_PASSWORD`, `ZIRMETO_RELEASE_KEY_ALIAS` and `ZIRMETO_RELEASE_KEY_PASSWORD`.

`scripts/release-signing-cert.sha256` holds the SHA-256 digest of the certificate of the release key.

### The release key

The release key exists. Do not make a new key. The owner made it one time, when the app was Cassini, and the same key signs Zirmeto. Its file and alias keep their names:

- Keystore file: `cassini-release.jks`
- Alias: `cassini`

The certificate digest in `scripts/release-signing-cert.sha256` did not change with the rename. A build with a different key fails the certificate check. A change of the key needs an uninstall on each phone, so keep two copies of the keystore and its passwords, for example in a password manager that the founders share.

1. Make sure that the keystore is the correct one. This command must print the digest in `scripts/release-signing-cert.sha256`:
   `keytool -list -v -keystore cassini-release.jks -alias cassini | sed -n 's/^\s*SHA256: //p' | tr -d ':' | tr 'A-F' 'a-f'`
2. Set the four repository secrets. `ZIRMETO_RELEASE_KEYSTORE` is the output of `base64 -w0 cassini-release.jks`, and `ZIRMETO_RELEASE_KEY_ALIAS` is `cassini`.
3. In Play Console, when you make the app, select Play App Signing with "Use a key from Java keystore". Play Console gives the PEPK tool and its command. The tool encrypts the key for Google.

### The old beta key

Versions 0.0.1-beta to 0.1.0 have the beta key: the Android debug keystore of the owner, with the certificate digest `06b2a95b3a6e6e7cdef618999d37631a18216307def007102980db71cf2387ec`. Google Play does not accept a key with the name "Android Debug". Thus the first release with the release key does not install over these versions. Users must save their notes as Zirmeto documents (`.opus`), uninstall the old version and then install the new version. The uninstall erases the notes and the downloaded models. The release notes must tell this to the users.

`scripts/device-smoke.sh` still signs a local `releaseTest` build with the debug keystore when `ZIRMETO_RELEASE_KEYSTORE_FILE` is not set, so that it installs over a debug build.

Never commit a keystore or a password.

## Google Play

The package name on Google Play is `io.codemyriad.zirmeto`. Before the rename, the app was Cassini and had three other package names:

| Versions | Package name |
|---|---|
| 0.3.0 and earlier | `org.cassini.android` |
| 0.4.0 to 0.4.2-beta.1 | `io.codemyriad.cassini` (coordination D62) |
| 0.4.2-beta.2 and later, until the rename | `io.codemyriad.cassini.talk` |
| Zirmeto | `io.codemyriad.zirmeto` |

Each is a different app for Google Play and for Android: the new app does not update the old one, and nothing moves from one to the other (D51). The code namespace is also `io.codemyriad.zirmeto`, so an `adb shell am start -n` component is `io.codemyriad.zirmeto/io.codemyriad.zirmeto.MainActivity`.

The privacy policy of the Play listing is https://zirmeto.talk/privacy/android/ (overview of all the Zirmeto apps: https://zirmeto.talk/privacy/). It is the public version of [`PRIVACY.md`](../PRIVACY.md). Use the same URL in "App content › Privacy policy" and in the store description (`metadata/en-US/full_description.txt`).

The testers get Zirmeto from the internal testing track of Google Play. Each tag build makes a bundle in the CI artifact `zirmeto-android-play`, with the R8 mapping and the release notes. Play takes the release notes from `metadata/en-US/changelogs/VERSIONCODE.txt`. The tag build fails if this file is not there or has more than 500 characters.

The `play` job uploads the bundle to the internal track when the repository secret `PLAY_SERVICE_ACCOUNT_JSON` is set. This secret is the JSON key of a Google Cloud service account that has the permission "Release to testing tracks" in Play Console ([Google Play Developer API](https://developers.google.com/android-publisher/getting_started)). Without the secret, the job only shows a notice.

The first bundle of a new app must be uploaded by hand: download `zirmeto-android-play` from the run of the tag and upload the `.aab` in Play Console (Testing, Internal testing, Create new release). Until the app has a release that is rolled out, Play accepts only draft releases from the API. In this time, set the repository variable `PLAY_RELEASE_STATUS` to `draft`. Then remove it.

### Making the Play app for `io.codemyriad.zirmeto`

The owner does these steps in Play Console once, before the first tag that the `play` job should upload. CI never creates a Play app.

1. Create the app: name "Zirmeto", default language English (United Kingdom), app, free. Play Console asks for the package name when you make the app, and it cannot change later: enter `io.codemyriad.zirmeto`. Fill in the default store listing from `metadata/en-GB/`, the privacy policy URL above, content rating, data safety, target audience and ads ("no ads"), and add the testers to the internal testing track.
2. Set up Play App Signing with the existing release key: choose "Use a key from Java keystore", download PEPK and run the command that Play Console shows on `cassini-release.jks` (alias `cassini`), then upload the encrypted key (section [The release key](#the-release-key), step 3). Do not make a new key and do not let Google generate one: the GitHub APK and the Play installs must keep the certificate in `scripts/release-signing-cert.sha256`.
3. In Users and permissions, give the CI service account of `PLAY_SERVICE_ACCOUNT_JSON` the permission "Release to testing tracks" on the new app. A permission on an old Cassini app does not carry over.
4. Set the repository variable `PLAY_RELEASE_STATUS` to `draft`, push the tag, and upload the `.aab` of `zirmeto-android-play` by hand (Testing, Internal testing, Create new release), as above. After the first rollout, remove the variable.

The old apps `org.cassini.android` and `io.codemyriad.cassini.talk` stay in Play Console. Tell their testers to save their notes as Cassini documents (`.opus`), uninstall the old app and install the new app.

Each upload needs a `versionCode` that is more than the `versionCode` of each earlier upload. A tag that failed before the upload does not use a `versionCode`.

## Unattended internal test releases

`daily-test-release.yml` runs at 09:00, 14:00 and 20:00 **Europe/Berlin**, including daylight-saving changes,
and offers `workflow_dispatch` on main. GitHub added [IANA schedule timezones](https://github.blog/changelog/2026-03-19-github-actions-late-march-2026-updates/).
It admits the current `main` commit at slot start, waits up to 45 minutes if that commit's latest Android CI run is
still in progress, and skips with an Actions notice and summary when `main` moved before planning, its latest Android
CI finishes non-green (or exceeds the 45-minute wait), or its commit has already reached the internal track. Once a
`main` commit is admitted at slot start, advancing `main` while waiting for its CI or collecting notes does not discard
that admitted commit. A manual test-tag upload counts too.

The job reserves the next `beta.N` and a higher `versionCode` in the repository's
`android-play-internal-test` deployment ledger. Failed reservations consume their number. A bare stable source version or an existing stable tag advances
tests to the next patch beta; tagged manual releases also raise the versionCode floor. The source stays on
main: only the runner's workspace version and English Play changelog change. Complete merged-PR titles are in
`internal-test-release-plan`; Play gets plain text with angle brackets replaced and at most 500 UTF-16 units (without splitting supplementary characters). Job outputs carry only reserved metadata
and a notes hash: arbitrary PR titles stay in the artifact so GitHub secret masking cannot discard the plan. Before a manual tagged release, choose a
versionCode higher than all ledger reservations as well as the earlier Play uploads.

The normal signed build, certificate checks, unit/conformance/screenshot/lint checks and four emulator jobs run
through the same `android.yml`. Its daily signing job always uses GitHub-hosted runners, including when
`CM_RUNNER=hetzner`, and its Gradle cache stays read-only like a tag build. Upload goes only to the existing Play internal track. Daily builds require the existing
signing/Play secrets and `PLAY_RELEASE_STATUS=completed` (or unset, which defaults to completed).
After a successful Play upload, the workflow creates a **public GitHub prerelease** with signed APKs and
[release notes](release-notes.md). Its `android-internal-<versionCode>` tag points to the exact main commit
used for that build. The workflow leaves the source, production track, tester list and signing setup unchanged.

The outcome records whether the actual upload succeeded, even if a later job post-step failed. Closed failures
never require expired workflow logs; only unacknowledged attempts are reconciled, and an expired HTTP 404 is not success.
CI eligibility accepts only same-repository push, dispatch and scheduled runs for the exact SHA on main.
The latest matching run decides: a red nightly blocks release, and a green nightly can clear an older
failed push. PR/fork runs at the same SHA are ignored.
Full-history and outcome checkouts pin the scheduled SHA. A lost deployment acknowledgement is reconciled against the
actual upload step before deciding whether main is unchanged. Failure emits
`[Android] daily test release failed: <cause>` as an Actions error and job summary, the coordinator's selected
reporting channel. There is no new retry loop. API calls and subprocesses have outer hang guards.

## releaseTest

`releaseTest` is a build type for the device tests of a release. It is the release build without R8, with the same signing, and it is not debuggable. R8 removes the members that only the tests call, so the instrumentation cannot operate on the minified `release` APK.

On a tag, CI does these steps:

1. It builds `release`, `releaseTest` and the test APK of `releaseTest` with `-PdeviceTestBuildType=releaseTest`.
2. It runs the device tests against `releaseTest` on the emulators.
3. It installs the minified `release` APK over `releaseTest` and makes sure that the app starts.

To do step 3 by hand, run `scripts/launch-check.sh APK`. To run the device tests against a `releaseTest` APK from CI, read [`development.md`](development.md#device-smokesh).

## F-Droid (draft)

Zirmeto has no F-Droid listing at this time. The fastlane texts are in [`metadata/en-US/`](../metadata/en-US/). The app has no proprietary SDKs, no Google Play services, no analytics and no advertising. The open problems that follow stop an F-Droid build at this time.

### Open problems

- The sherpa-onnx Android build scripts download a prebuilt ONNX Runtime 1.27.1 library from `csukuangfj/onnxruntime-libs`. F-Droid builds native code from source. A recipe must first build ONNX Runtime from source and give it to the sherpa-onnx build. Nobody did this yet.
- The `zstd-jni` AAR (1.5.7-26) contains prebuilt `.so` files. F-Droid must build them from source, or its scanner refuses the build.
- A build of the AAR from source is not byte-for-byte equal to the pinned release build ([`native-runtime.md`](native-runtime.md)). Thus the F-Droid build is not reproducible against the GitHub APK at this time.
- F-Droid signs with its own key if the build is not reproducible. An F-Droid APK then cannot update a GitHub APK, and a GitHub APK cannot update an F-Droid APK.
- After consent, the app downloads the models from dist.gocassini.com, the model host of Zirmeto, which publishes their notices in `NOTICE.txt`. The licenses are CC-BY-4.0 (Parakeet Ultra), MIT (Silero VAD), OpenMDW-1.1 (Nemotron-3-Diarization) and Apache-2.0 (CAM++). The F-Droid reviewers decide if the listing needs an anti-feature label for these downloads.

### Draft recipe

Nobody tested this recipe. It shows the build from source with `scripts/setup.sh --from-source`. It does not solve the open problems.

```yaml
# fdroiddata: metadata/io.codemyriad.zirmeto.yml (draft, not tested)
Categories:
  - Multimedia
License: GPL-3.0-only  # TODO(owner): GPL-3.0-only or GPL-3.0-or-later
SourceCode: https://github.com/codemyriad/zirmeto-android
IssueTracker: https://github.com/codemyriad/zirmeto-android/issues
Changelog: https://github.com/codemyriad/zirmeto-android/blob/main/CHANGELOG.md

RepoType: git
Repo: https://github.com/codemyriad/zirmeto-android.git

Builds:
  - versionName: 0.2.0
    versionCode: 12
    commit: v0.2.0
    subdir: app
    submodules: true
    ndk: r28c
    prebuild: ../scripts/setup.sh --from-source
    gradle:
      - yes

AutoUpdateMode: Version
UpdateCheckMode: Tags ^v[0-9.]+$
```

### ABI APKs

The build emits `arm64-v8a`, `x86_64` and universal APKs. `scripts/package-apk.py`
validates and stages all three with checksums. The existing APK name is the
universal APK; the ABI APK names append `-arm64-v8a` or `-x86_64` before `.apk`.
Use the ABI APK for a smaller download. Neither ABI bundles speech model
weights; models are downloaded once after explicit user consent and reused
across app updates. The Play bundle explicitly enables ABI
splitting. The bundle's ZIP size does not measure a Play-delivered download.

Build ABI APKs and the AAB in separate Gradle invocations. Use
`./gradlew :app:assembleRelease` for APKs, then
`./gradlew -PzirmetoBundle=true :app:bundleRelease` for the bundle.
AGP's R8 resource shrinker rejects multi-APK outputs in a bundle configuration
(Google issue 402800800). Bundle mode disables APK splits and keeps the same
two native ABIs; bundle ABI splitting remains enabled. CI uses these two modes.

## Zirmeto registration gate (D-1317)

Register a fresh Play application for `io.codemyriad.zirmeto`. The debug variant uses
`io.codemyriad.zirmeto.debug`. Export development recordings before removing an older install.
The Play job targets the release ID literally. Both that job and scheduled reservations
stay disabled until Chris completes registration, configures the upload credentials
and puts the existing release key (`cassini-release.jks`) in the signing secrets, checks the certificate pin and sets the repository variable
`ZIRMETO_PLAY_PACKAGE` to `io.codemyriad.zirmeto`. Never reuse a previous listing.
Verify the first bundle manually before enabling scheduled uploads.
