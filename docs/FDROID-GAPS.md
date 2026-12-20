# F-Droid readiness

Current state of the repository against F-Droid main-repo acceptance, for
**v0.3.0 / versionCode 23**. This replaces the 2026-10-17 gap analysis; the
blockers recorded there are closed in the repository.

## Closed

- **Native code is built from source.** llama.cpp is a pinned submodule at
  `third_party/llama.cpp`, commit `e9be3d8f6701ee7ef1989ebaa337639817f68d2d`.
  `app/build-native.sh` builds it for `arm64-v8a` with `GGML_CPU_REPACK=ON` and
  installs the artifacts into `jniLibs`. Nothing prebuilt is committed;
  `jniLibs/` and `.native-build/` are ignored.
- **`llama-server` packaging.** `app/sync-native.sh` installs the executable as
  `libllama-server.so`, so Android extracts it and the app `exec`s it from
  `nativeLibraryDir`.
- **Gradle wrapper.** `app/gradlew` with the wrapper jar committed and the
  distribution pinned; CI invokes `./app/gradlew -p app`.
- **Version scheme.** `versionCode = 23`, `versionName = "0.3.0"`. The release
  workflow refuses a tag that does not match `versionName` and a versionCode
  that is not greater than the highest previously tagged one.
- **Release pipeline.** `.github/workflows/release.yml` checks out submodules,
  installs the pinned NDK, builds the native artifacts, derives the version,
  enforces tag/version and monotonicity, decodes the keystore, signs and
  verifies the APK, and attaches
  `phonon-<versionName>-<versionCode>-arm64-v8a.apk` plus `SHA256SUMS` to the
  published GitHub release. It succeeded for v0.3.0.
- **Default branch.** `main` and `testing` carry the release work; the metadata,
  workflow and wrapper are on the default branch.
- **Fastlane metadata.** Title, short and full description, icon, screenshots
  and a changelog for `versionCode = 23`
  (`changelogs/23.txt`) are present.
- **App icon.** Adaptive and legacy launcher icons are in the app and
  `fastlane/.../images/icon.png` is the listing icon.

## Open

1. **NDK pin on the buildserver.** Stable r30 `30.0.16248370` is pinned in
   `ndkVersion`, `ANDROID_NDK_VERSION` and the metadata. The F-Droid buildserver
   still has to fetch it; the first buildserver run is the real test. Historical
   measurements from 2026-10-17 and the 0.1.x tuning runs were produced with
   earlier engines/NDKs and stay labelled historical; the 2026-12-19 v0.3.0
   smoke is a single pass, not a benchmark. Re-run benchmarks before publishing
   figures measured with a different NDK.
2. **The metadata submission is not yet made.** The draft is at
   [`fdroiddata/com.phononai.app.yml`](fdroiddata/com.phononai.app.yml) and is
   versioned with the app at 0.3.0/23. It passes `fdroid lint` (fdroidserver
   2.4.5, against fdroiddata's own `config/categories.yml`) with no findings.
   The merge request steps and its description are in
   [`fdroiddata/SUBMITTING.md`](fdroiddata/SUBMITTING.md); opening it needs a
   GitLab account, and there is no GitLab credential on the House host. The
   F-Droid listing is still 404.
3. **First buildserver run is unproven.** Everything here was built on our own
   machines and on GitHub runners. F-Droid's buildserver is a different machine
   with a different toolchain; the first run is the real test of the recipe, not
   of the app.

## Decided

- **One signature.** Historical comparison (2026-10, v0.1.18): the shipped
  v0.1.18 APK matched a rebuild of its tag in all 120 non-signature entries
  ([`REPRODUCIBLE.md`](REPRODUCIBLE.md)). Current status: the reproducible
  workflow is green on `testing` at `8f89400` and the v0.3.0 release workflow
  succeeded; a cross-machine check of v0.3.0 has not been run and awaits the
  F-Droid buildserver. The metadata uses `Binaries:` and
  `AllowedAPKSigningKeys:` and F-Droid publishes the APK we sign. If the
  buildserver cannot reproduce it, deleting those two lines falls back to
  F-Droid's own key without changing anything else.
- **No embedded web UI.** The engine is built with `LLAMA_BUILD_UI=OFF`: the
  phone serves the API, and the buildserver has no network to fetch the UI
  assets.

## Closed since this page was written

- **Device-admin policy breadth** — `res/xml/device_admin.xml` now declares an
  empty `<uses-policies />` (0.1.4). Lock Task needs the Device Owner component,
  not the legacy policies, and the kiosk rationale is in `docs/kiosk.md`.
- **Screenshots** — refreshed for the current UI (six avatar shapes, five model
  families) and regenerated from the app on each release.
- **NOTICE** — carries the llama.cpp MIT text and the pinned revision.

## Notes

- F-Droid names changelogs by **versionCode**, so
  `fastlane/metadata/android/en-US/changelogs/23.txt` belongs to
  `versionCode = 23` (v0.3.0).
- ABI is arm64-v8a only; no split versionCodes.
- DeviceAdmin is **not** an F-Droid anti-feature; do not add the key. Explain the
  behaviour in the description and `MaintainerNotes` instead.
- Models are downloaded on user request and are data, not executables; Qwen3.5,
  Gemma 4, MiniCPM5, Granite and Nemotron are all permissively licensed.
- Known non-functional 0.3.x bugs are logged and not fixed in 0.3.0:
  model-download progress JSON misreports the mmproj sidecar; Settings can show
  a red "will not fit" warning while ready; fresh-worktree builds need native
  `jniLibs`.
