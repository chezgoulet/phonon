# Releasing Phonon

Current release process for **v0.3.0** (versionCode **23**, versionName
**0.3.0**). The published release is
<https://github.com/chezgoulet/phonon/releases/tag/v0.3.0>, carrying
`phonon-0.3.0-23-arm64-v8a.apk` (39,216,403 bytes, SHA-256
`5f4cfd12268179e6ba48223c5b2f609d46c7ce04f4cd34f10a30a0cd1728daeb`) and its
`SHA256SUMS`.

## What this is

Phonon turns an Android phone into an OpenAI-compatible inference node on your
own network. The phone owns the model and the server; a gateway on any machine
routes to one or more phones; an agent runs on a host and cannot tell the
difference from any other OpenAI endpoint.

## What v0.3.0 does

The 0.3.0 changelog (`fastlane/metadata/android/en-US/changelogs/23.txt`)
summarises the release:

- Moves the Android build to Kotlin 2.5, AGP 9.5, Gradle 9.9 and Compose BOM
  2026.12, pins the llama.cpp engine to `e9be3d8` with `-fit off`, and builds
  with stable NDK r30.
- The node advertises model capabilities (including a derived
  `supports_tools`), exposes Prometheus metrics at `/metrics`, and reports queue
  depth with `Retry-After` when busy.
- Adds **Test this node** to the Serve screen.
- Adds a debug-only mark-cost A/B setting for the CORE mark.
- Shows a one-time update banner after an upgrade.

Release assets are built by `.github/workflows/release.yml`: it builds llama.cpp
from the pinned submodule, enforces `tag == versionName` and a monotonically
increasing `versionCode`, signs the APK with the project keystore, verifies the
signature, and attaches the APK plus `SHA256SUMS` to the **published** (not
draft) GitHub release. A best-effort `repository_dispatch` then asks the site to
rebuild.

## Requirements

- arm64-v8a Android **10 or newer** (API 29); 8 GB of RAM for the 2B tier
- a model downloaded on first run (1.3–2.9 GB depending on family)
- a network you trust: the app's API is the only listener and requires a key

## Install

Sideload the APK, or add the GitHub releases URL to Obtainium. F-Droid metadata
for 0.3.0/23 is written and lint-clean, but it has **not yet been submitted**
(the listing is 404) and the first F-Droid buildserver run is unproven.

## Known limits

- Kiosk mode needs a device with no accounts configured; on a normal phone the
  app reports that Device Owner cannot be set rather than pretending otherwise.
- One model per phone at a time, one request in flight per phone.
- Pixel 7 is the only device with published measurements. Other devices are
  invited as pull requests with their own numbers.
- Known non-functional 0.3.x bugs: model-download progress JSON misreports the
  mmproj sidecar; Settings can show a red "will not fit" warning while the node
  is ready; fresh-worktree builds need native `jniLibs`. These are not fixed in
  0.3.0.

## Licence

Apache License 2.0. The bundled inference engine is llama.cpp (MIT); model
weights are downloaded by the user and carry their own licences.

## Cutting a release

1. Open the promote `testing` → `main` pull request and merge it. `main` carries
   releases only; tag the merge commit on `main`, not a branch tip.
2. Confirm `versionCode` in `app/app/build.gradle.kts` is greater than the
   highest tagged release's and that `versionName` matches the tag without the
   leading `v`. For v0.3.0 these were `versionCode = 23` and
   `versionName = "0.3.0"`. The workflow rejects a tag that does not match
   `versionName` and a `versionCode` that is not greater than the highest
   previous one.
3. Confirm the repository secrets exist (names are the workflow's, and they are
   prefixed): `PHONON_KEYSTORE_BASE64`, `PHONON_KEYSTORE_PASSWORD`,
   `PHONON_KEY_ALIAS`, `PHONON_KEY_PASSWORD`. CI fails loudly if the keystore is
   missing, and verifies the signature before attaching the APK.
4. Add or update the user-facing notes in
   `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt`; the release
   workflow uses that file as the release body.
5. Tag the commit on `main`:

       git tag -a v0.3.0 -m "Phonon 0.3.0"
       git push origin v0.3.0

6. The workflow checks out the submodule, installs the pinned NDK, builds
   llama.cpp from the pinned submodule (`./app/build-native.sh`), runs Gradle,
   enforces `tag == versionName` and monotonic `versionCode`, signs the release
   APK, verifies it with `apksigner`, and attaches
   `phonon-<versionName>-<versionCode>-arm64-v8a.apk` plus a `SHA256SUMS` file
   covering it to the published GitHub release (the action creates a non-draft
   release).
7. Verify after the run: `apksigner verify --print-certs` on the attached APK,
   `sha256sum -c SHA256SUMS` against the downloaded APK, then install it on a
   clean device and confirm `/health` reports `ready` and a completion returns
   content.
8. The last workflow step sends a `repository_dispatch` to
   `chezgoulet/phononai.org` so the site regenerates against this tag. Nothing
   to do by hand — unless the step warns that the token is missing, in which
   case see below. The dispatch is best-effort: the release is already
   published, and the site has a daily rebuild as backstop.

## Repository secrets

Five secrets, and only the first four are required.

| Secret | Needed for | If absent |
|---|---|---|
| `PHONON_KEYSTORE_BASE64` | signing the release APK | the build fails |
| `PHONON_KEYSTORE_PASSWORD` | unlocking the keystore | the build fails |
| `PHONON_KEY_ALIAS` | selecting the signing key | the build fails |
| `PHONON_KEY_PASSWORD` | unlocking the signing key | the build fails |
| `SITE_DISPATCH_TOKEN` | telling phononai.org to rebuild | the release still publishes; the step warns |

### SITE_DISPATCH_TOKEN

The last workflow step POSTs a `repository_dispatch` to the site repository with
`{"event_type": "app-release", "client_payload": {"tag": "<tag>"}}`. The site
workflow then checks out this repository at `<tag>` and generates the page from
it. `GITHUB_TOKEN` cannot do this: it belongs to the repository the workflow runs
in and has no rights on another one.

Create a **fine-grained personal access token** for the site repository only:

- Resource owner: `chezgoulet`.
- Repository access: **only** `chezgoulet/phononai.org`.
- Permissions: **Contents: Read and write**. Nothing else — the dispatch endpoint
  is the only thing it is used for, and this is why it is fine-grained rather
  than a classic token: a classic token scoped to one repo still carries every
  scope the account has.
- Expiry: set one. When it lapses, the release step starts warning and the site
  falls back to its daily schedule — a quiet degradation, which is why the
  warning is in the step rather than silence.

Store it as the secret `SITE_DISPATCH_TOKEN` on `chezgoulet/phonon`.

**Both failure modes are warnings, on purpose.** An absent token, or a dispatch
the site refuses, leaves the release published and exits zero. The release has
already shipped at that point; failing the workflow afterwards would mark a good
release broken, and the site has a scheduled rebuild as a backstop. The warning
in the run summary is the signal to look.
