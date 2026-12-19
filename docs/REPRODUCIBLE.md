# Reproducible builds

The APK must be byte-identical when rebuilt from the same commit. Without that,
nobody can check that the binary we publish matches the source — F-Droid's
upstream-binary flow is unavailable, and every release is a claim rather than a
proof.

## Status

Current pin: stable NDK r30 **`30.0.16248370`** and llama.cpp `e9be3d8`.
`.github/workflows/reproducible.yml` is green on `testing` at commit `8f89400`,
and the v0.3.0 release workflow succeeded. The current workflow proves the
**same-machine, two-path** property on CI: two clean checkouts at different
absolute paths build byte-identical unsigned release APKs and the job fails if
the digests differ. A **different-machine** comparison for v0.3.0 has not been
run; the F-Droid buildserver is the second machine that will test it. No
cross-machine v0.3.0 result is claimed here.

### Historical runs

**Same machine, two paths (historical, NDK r30-rc1)** — two builds at different
paths on a clean GitHub runner produced the same APK:

```
sha256 2503a2d9175a36e0a6ba3231a345afbe133ccc5458318f18949c90565e6c734f
commit 6a7af33, NDK 30.0.16138531
```

That run used the then-pinned r30-rc1 (`30.0.16138531`), not the current stable
r30 pin `30.0.16248370`.

**Different machines (historical, v0.1.18, 2026-10)** — the shipped `v0.1.18`
APK, built on a GitHub runner, was compared entry by entry against a rebuild of
the same tag on our own host:

```
local rebuild (unsigned)  72cfdb750aa9e46f77e559d112bd73c12bcf5700d20ca509e6b47176af5f3610
shipped v0.1.18 (signed)  d7da6c2c2334bed198b1d5aeda59ee86d25f80977b7406a3a795ca8868701a22
entries compared: 120
MATCH: every non-signature entry is identical
```

The signature (`META-INF/`) was the only difference, and only because the local
rebuild was unsigned. That historical result is the property F-Droid needs: it
can rebuild the tag and get the same code we signed. Repeating it with the
current v0.3.0 pin on F-Droid's buildserver remains open.

`.github/workflows/reproducible.yml` re-runs the two-path comparison on every
change to the app or the engine submodule, and fails the build if the bytes
differ.

## How to verify

Two clean builds at **different absolute paths**, same commit:

```sh
git clone --recurse-submodules https://github.com/chezgoulet/phonon.git /tmp/a
git clone --recurse-submodules https://github.com/chezgoulet/phonon.git /tmp/b
for d in /tmp/a /tmp/b; do
  ( cd "$d" && PHONON_NATIVE_BUILD="$d/.native" ./app/build-native.sh )
  ( cd "$d" && ./app/gradlew -p app assembleRelease )
done
sha256sum /tmp/a/app/app/build/outputs/apk/release/app-release-unsigned.apk \
         /tmp/b/app/app/build/outputs/apk/release/app-release-unsigned.apk
```

The two digests must match. `.github/workflows/reproducible.yml` does exactly
this on every change to the app or the engine submodule and fails if they differ.

## What had to be fixed

Two sources of nondeterminism, both in the native build:

1. **Absolute paths in the objects.** The NDK compiles with `-g`, so the
   checkout path was embedded and every `.so` differed between two checkouts.
   `app/build-native.sh` now passes `-ffile-prefix-map` for the build directory
   and the engine source, mapping them to `/build` and `/src`.
2. **The engine build number.** `LLAMA_BUILD_NUMBER` is normally derived from
   git, and a shallow submodule has no tags: one machine reported `b1`, another
   `b11716`, so `libllama-common.so` differed in four bytes. It is pinned in
   `build-native.sh` and bumped with the submodule revision.
3. **The linker build-id.** With the paths mapped out, the only remaining
   difference was the ELF build-id note — and it was not being disabled by
   `CMAKE_SHARED_LINKER_FLAGS`, because the NDK passes `--build-id=sha1` through
   `CMAKE_CXX_FLAGS`, which is the list the variant link lines use. The script
   appends `-Wl,--build-id=none` after it, so the last flag wins.

Nothing on Android consumes a build-id, and the app does not use it.

4. **The engine's browser UI.** llama.cpp fetches and gzips its UI during the
   build, so `llama-server-impl` differed on every build. It is off
   (`LLAMA_BUILD_UI=OFF`): the phone serves the API, and F-Droid's buildserver
   has no network anyway.

Gradle's APK packaging is already deterministic: timestamps are normalised, and
the only entries that differed between builds were the native libraries.

## Signing

The release APK is signed with the project key:

```
CN=Chez Goulet, OU=Phonon, O=ChezGoulet.Org, L=Windsor, ST=VT, C=US
SHA-256: 3ba90e38603769e78fc6fbad6cdf3b3a104527491ec4d5dff52b9ea14ce42837
```

That digest is what an F-Droid metadata entry's `AllowedAPKSigningKeys` would
carry if the upstream-binary flow is used. It is public information: it is in
every APK we ship.

## What remains outside the comparison

- The signing step itself: the workflow above compares unsigned APKs. Signing
  is deterministic for the same key and the same input, but the reproducible
  check deliberately stops before it so that keys are not needed in CI.
- A cross-machine comparison of v0.3.0 with the current NDK pin. The verified
  current result is the CI two-path workflow at `8f89400` plus the green v0.3.0
  release workflow; F-Droid's buildserver is the real second machine and that
  run is still unproven.
