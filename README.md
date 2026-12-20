# Phonon

**Old phones as inference servers for local agentic AI.**

Phonon turns spare Android phones into a private, OpenAI-compatible inference
pool on your LAN. The pool's parallelism is the number of phones. Adding a phone
adds a worker, not speed: a two-phone pool runs two tasks at once, each at one
phone's pace. [Adding a phone](docs/multi-node.md) covers provisioning, the
gateway entries and what failover does and does not do.

This is a ground-up rebuild. The previous Phonon (2026) was a broad project with
a Go coordinator, an NPU story and an e-waste framing. It is retired. What
survives is the measurement discipline and a small amount of code.

## Status: v0.3.0

The app packages `llama-server` (built from the pinned llama.cpp submodule at
compile time, engine `e9be3d8` with `-fit off`), downloads a GGUF into app
storage, supervises the server from a foreground service and serves an
OpenAI-compatible API. It runs on arm64 phones with **Android 10 (API 29) or
newer** and ships a CPU-only engine build.

v0.3.0 features include:

- **Honest numbers.** The node advertises model capabilities (including a
  derived `supports_tools`), exposes Prometheus metrics at `/metrics`, and
  reports queue depth with `Retry-After` when busy.
- **Test this node** — an on-device long-prompt smoke against the phone's own
  server, with its result persisted across relaunch.
- **Update banner** — a one-time notice after an upgrade, driven by the bundle's
  own changelog; no network update check.
- **Mark-cost A/B** — a debug-only Settings toggle to measure the avatar's cost
  while generating.
- Existing kiosk/thermal pause and resume, on-device benchmark, device-report
  export, five model families and structured `tool_calls`.

### Measured on v0.3.0 (single smoke pass)

On the reference Pixel 7 with Qwen3.5-2B Q4_K_M at 32K context, the 2026-12-19
v0.3.0 smoke pass recorded `/health` `ready`; a non-streaming chat request took
**1.204 s** for 25 prompt / 9 completion tokens (40.89 prefill / 14.82 decode
tok/s); and **Test this node** took **31.2 s** wall, 93.8 prefill tok/s,
12.7 decode tok/s, 1983 prompt tokens / 128 generated, persisted across
relaunch.

This is one smoke pass on v0.3.0, not a benchmark. It is distinct from the
historical 2026-10-17 catalog and benchmark runs, and from the earlier 0.1.x
tuning measurements. Method and dated figures live in
[`docs/performance.md`](docs/performance.md), [`docs/models.md`](docs/models.md),
[`docs/benchmark.md`](docs/benchmark.md) and
[`docs/sustained-load.md`](docs/sustained-load.md).

Five model families ship with measured rates: Qwen3.5, Gemma 4, MiniCPM5,
Granite and Nemotron. Every one returns structured `tool_calls` on device.
Kiosk, thermal pause and resume, an on-device benchmark and device-report export
are implemented; the Device Owner path needs a device with no accounts
configured and says so when it cannot be used.

Released: **[v0.3.0](https://github.com/chezgoulet/phonon/releases/tag/v0.3.0)**
(versionCode 23). The release carries
`phonon-0.3.0-23-arm64-v8a.apk` (39,216,403 bytes, SHA-256
`5f4cfd12268179e6ba48223c5b2f609d46c7ce04f4cd34f10a30a0cd1728daeb`) and its
`SHA256SUMS`. F-Droid metadata for 0.3.0/23 is written and lint-clean; it is
**not yet submitted** (submission needs a GitLab merge request and the F-Droid
listing is 404), and the first F-Droid buildserver run is unproven.

Remaining gaps: a second phone has not been measured; `watts` needs a USB power
meter; F-Droid submission and its first buildserver run remain open. The
F-Droid work and known non-functional 0.3.x issues are tracked in
[`docs/FDROID-GAPS.md`](docs/FDROID-GAPS.md) and
[`docs/scope.md`](docs/scope.md).

Nothing in this repository claims a speed that has not been measured on the
device it applies to. Device files carry `null` until someone runs the script.

## The shape

```
opencode (host)  ->  LiteLLM gateway  ->  phone-a:8080
                                      ->  phone-b:8080
```

- **Phone** — an Android app running llama.cpp as a foreground service, one
  model, one slot, an OpenAI-compatible endpoint on the LAN. It knows nothing
  about agents or sessions.
- **Gateway** — LiteLLM. One URL, one key, routing, retries, timeouts, metrics.
  This replaces the old Go coordinator entirely.
- **Worker** — opencode on a host. The harness, the session, the tools, the git
  work. It points at the gateway, never at a phone directly.

The full reasoning, including the two traps that decide whether this works, is
in [`ARCHITECTURE.md`](ARCHITECTURE.md).

## Hardware assumptions

Phones run continuously, **plugged into USB power with wired Ethernet**. They
are appliances, not handhelds: airflow, no case, no stacking. Battery health is
a safety and longevity requirement, handled primarily by the host OS (Pixel
Charging optimization, 80% limit) and by thermal-aware scheduling — see
[`docs/battery.md`](docs/battery.md).

## Supported devices

| Device | Codename | Status |
|---|---|---|
| Google Pixel 7 | `panther` | owned; v0.3.0 smoke 2026-12-19 and historical measurements in `docs/models.md` / `docs/performance.md` |

Community device support is data, not prose: one manifest per device, with
measured numbers produced by the repository's own script. See
[`devices/`](devices/) and [`CONTRIBUTING.md`](CONTRIBUTING.md).

## What this is not

- Not a donation or e-waste programme. No credits, no marketplace.
- Not distributed inference. A model runs whole on one phone; phones add slots.
- Not a training cluster.
- Not NPU-accelerated. The phone NPU is measurably not faster for LLM decode
  (it shares the memory bus); see [`docs/evidence.md`](docs/evidence.md).

## Roadmap

The app is the product. The stripped-ROM idea is on the back burner: Device Owner
kiosk mode delivers the same operational discipline through policy, without
unlocking bootloaders or breaking verified boot. See
[`docs/scope.md`](docs/scope.md) for the decision and its consequences.

1. **App (now).** Compose UI, a particle avatar as the state indicator (six
   idle shapes, chosen in Settings), hardware detection and auto-config,
   benchmark mode, Test this node, device report export.
2. **Kiosk deployment.** Device Owner, Lock Task Mode, battery exemption, plus
   provisioning docs and QR provisioning for bulk — see
   [`docs/kiosk.md`](docs/kiosk.md).
3. **Distribution.** Obtainium now; F-Droid main repo once the submission MR is
   opened and the first buildserver run is verified. One signing key for both.
4. **Sustained-load tuning.** Per-device thermal profiles (burst vs sustained).
5. **Optional, later.** A stripped GrapheneOS image as a reference
   implementation — never a prerequisite for shipping.

Hard constraints that shape the app: Mali GPUs park when the app is backgrounded
or the screen turns off, so the app holds a screen-on wake lock while serving.
The shipped engine is CPU-only.

## License

Apache License 2.0. See [`LICENSE`](LICENSE).
