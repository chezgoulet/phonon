# Performance modes: visible and background

Measured 2026-10-17 on the reference Pixel 7 (`panther`, serial
`<device-serial>`), stock Android 17, no root, no kiosk (Device Owner was not
available on this phone). The visible mode was produced by keeping the activity
on screen; that is the same `top-app` cpuset kiosk pins. No reboot, no data
clear, no model change.

Model and server for every row:

- `Qwen3.5-2B-Q4_K_M.gguf`, 32,768 context, `-np 1 -fa on`, mmap
- app 0.4.0 (debug, pre-reset internal numbering), `llama-server` child of the app
- screen on, phone on USB power, no fan
- same prompt, greedy (`temperature: 0`), `max_tokens: 128`,
  `ignore_eos: true`, non-streaming, through the app's own
  `/v1/chat/completions` proxy

## 0.3.0 smoke (2026-12-19)

A single smoke pass on the released v0.3.0 build, Pixel 7, Qwen3.5-2B Q4_K_M at
32K context (not a benchmark, and not comparable to the dated measurement logs
below):

- `/health` reported `ready`.
- Non-streaming chat: **1.204 s** wall, 25 prompt / 9 completion tokens,
  **40.89 prefill / 14.82 decode tok/s**.
- **Test this node**: **31.2 s** wall, **93.8 prefill tok/s**,
  **12.7 decode tok/s**, 1983 prompt / 128 generated, persisted across relaunch.

This one smoke pass on v0.3.0 is distinct from the historical 2026-10-17
catalog/benchmark runs and the earlier 0.1.x tuning measurements below.

## Historical numbers — app 0.1.14 (measured 2026-10-19)

Re-measured 2026-10-19 on app 0.1.14, the build with runtime CPU kernel variants
and the sweep-chosen profile (2 decode threads unpinned, `-tb 4`), through the
app's own endpoint. Historical, not v0.3.0 numbers:

| Regime | Decode | Prefill |
|---|---|---|
| burst, 128 greedy tokens | **14.01 tok/s** | 91.4 tok/s |
| sustained, 38 × 192 tokens over 874 s | **10.54 tok/s** median, 8.94 floor | 58.8 tok/s |
| recovery, five idle minutes | 14.33 tok/s | 98.4 tok/s |
| one agent-shaped turn (2,251 prompt + 128 generated) | — | 84.5 tok/s, **29.0 s wall** |

Peak resident set during the agent turn: 2,667 MB. Battery 23.3 → 33.2 °C across
the sustained run. Full method and the harness's threshold caveat:
[`sustained-load.md`](sustained-load.md).

## Historical numbers — app 0.1.7

The build now targets ARMv8.2 with dot-product instructions, and prefill has its
own thread count. Pixel 7, Qwen3.5-2B Q4_K_M, 32K context, 128 greedy tokens
unless stated:

| Where | Decode | Prefill |
|---|---|---|
| through the app | **13.19 / 12.50 tok/s** | 53 tok/s (short prompt) |
| through the app, 2,415-token prompt | 10.52 tok/s | **69 tok/s — 35 s instead of 157 s** |
| raw server, `-t 2 --cpu-range 6-7` | 13.95 / 13.54 tok/s | 58 tok/s |
| raw server, adding `-tb 4` | — | **82 tok/s** |

The prefill number is the one that changes what the product is. An agent's
trimmed system prompt and tool schemas are about 2.8K tokens; at the previous
15 tok/s that was three minutes before the model read the task. It is now under
a minute.

### Why the earlier attribution was wrong

The 0.1.x build passed `GGML_CPU_REPACK=ON` but no `-march`, so the cross-compile
targeted baseline ARMv8. The dot-product kernels were therefore absent, and the
repack selector requires them: Q4_K weights were never repacked. The 50–60% gain
recorded below was real as a measurement but was credited to the wrong cause —
the rebuild also coincided with a change from a background to a visible
process, which moves the child onto the fast cores. This page previously said
repack was "the real lever". It was not; instruction selection was, and the two
effects were confounded. Both are now separated: `-march=armv8.2-a+dotprod+fp16`
is the lever, and `-tb` is the prefill lever.

A portable alternative is `GGML_CPU_ALL_VARIANTS=ON` with `GGML_BACKEND_DL=ON`,
which selects kernels at runtime. It is not used here because every device this
project targets has dotprod, and the single-variant build is simpler to package
and to reproduce.

## What changed

1. **Runtime profile.** The service reads `Cpus_allowed_list` from
   `/proc/self/status` and each core's `cpuinfo_max_freq`, then launches the
   child with the thread count, `--cpu-range`, `--prio 1` and `--prio-batch 2`
   shown below. A field the operator overrides stops auto-tuning for that
   field only.
2. **ADPF.** A `PerformanceHintManager` session is opened for the server's pid
   for the duration of each completion, with a target of one token at the last
   observed decode rate. Missing support is reported, never fatal.
3. **Avatar cost.** While a completion is in flight the avatar draws half the
   motes at 20 fps. Idle animation stays full. Off by default.
4. **Honest UI.** Settings has a Performance card and Serve has a mode line.

## The four cells

Two runs per cell, back to back, after one discarded warm-up. The baseline
cells use `-t 4` and no affinity (the pre-profile behaviour); the only extra
arguments are `--prio 0 --prio-batch 0`, which request normal priority and are
a no-op. Tuned cells use the profile exactly as launched by the app.

| Condition | Child cpuset | Args | Run 1 | Run 2 | Mean | Wall time | Battery |
|---|---|---|---:|---:|---:|---|---|
| background, baseline | 0–5 | `-t 4`, no range | 5.372 | 5.351 | **5.362 tok/s** | 24.1 / 24.2 s | 31.8 → 32.1 °C |
| background, tuned | 4–5 | `-t 2 --cpu-range 4-5 --prio 1 --prio-batch 2` | 5.601 | 5.508 | **5.555 tok/s** | 23.3 / 23.7 s | 32.8 °C |
| visible, baseline | 0–7 | `-t 4`, no range | 7.600 | 7.582 | **7.591 tok/s** | 17.1 / 17.3 s | 32.1 → 32.5 °C |
| visible, tuned | 6–7 | `-t 2 --cpu-range 6-7 --prio 1 --prio-batch 2` | 6.478 | 6.380 | **6.429 tok/s** | 20.1 / 20.4 s | 33.4 °C |

All runs generated 128 tokens. "Battery" is the `dumpsys battery` temperature
after the run, not junction temperature.

Controls observed for each cell: the app process was in `/foreground` (allowed
0–5) for the background rows and `/top-app` (allowed 0–7) for the visible rows;
the child inherited that set and then announced its own `Cpus_allowed_list` of
4–5 or 6–7 after `--cpu-range`. The `start` line in `/logs` shows the exact
argv. The X1 cores are present only in the visible rows.

### Variance

With two samples per cell:

| Condition | Spread | Spread / mean |
|---|---:|---:|
| background, baseline | 0.021 tok/s | 0.4% |
| background, tuned | 0.093 tok/s | 1.7% |
| visible, baseline | 0.018 tok/s | 0.2% |
| visible, tuned | 0.098 tok/s | 1.5% |

Decode is repeatable within a cell to about 1–2%. The differences between cells
are much larger than that. Battery temperature rose 0.3–0.6 °C per pair.

## Reading the numbers

- **Kiosk/visible is worth about 1.4× on sustained runs here**
  (7.59 vs 5.36 tok/s, +42%), and visible mode is worth about 1.2× over the
  best background mode (7.59 vs 5.56, +37%).
- **Background tuned is the best non-kiosk mode**, but only slightly:
  5.555 vs 5.362 tok/s, **+3.6%**. Two threads on the 2.35 GHz cluster beat
  four threads spread over 0–5; prefill got slower (7.1 vs 9.1 tok/s on the
  cached-prefix runs), because there are fewer threads to process the prompt.
- **Pinning two X1 threads in visible mode shows no clear gain over leaving
  four threads unpinned over all eight cores.** The matrix gave 6.43 vs 7.59,
  but two later single runs of the same tuned cell reached 7.20 and 7.70 tok/s
  (33.3 °C), so the difference is within the drift seen between sessions. The
  model is bandwidth-bound; two threads do not saturate it, and the unpinned
  scheduler can still place work on 4–7. This is why the Performance card
  reports the running values rather than promising a speed-up.
- **The 14.4 tok/s figure in earlier notes is a short-completion number, not a
  128-token number.** The same device returned 14.03 tok/s on a three-token
  "say hello" completion (`design/renders/README.md`); the older 14.36 figure
  came from a 1.19 s "Hello!" completion (`docs/lan.md`). A raw 8-thread run
  over 0–7 on this phone, with no app UI, reached 7.30 / 7.08 tok/s on the same
  128-token prompt, so ~7 tok/s is the sustained ceiling observed here, not 14.
  Two later single runs of the tuned visible cell reached 7.20 and 7.70 tok/s,
  which is why the UI quotes a 6.4–7.7 range for that cell. The UI says both
  things explicitly instead of choosing the flattering one.
- `--prio 1` and `--prio-batch 2` were **passed but refused by the kernel**:
  `warn: failed to set thread priority 1 : Operation not permitted (1)`.
  Raising nice/priority needs `CAP_SYS_NICE`, which an unprivileged app does
  not have. They are harmless and become effective only on a privileged
  build; the measured rows above did not get a priority boost.

### Guidance

- Use kiosk / keep the activity visible when throughput matters: it buys the
  X1 cores and ~1.4× on sustained generation.
- If the phone must stay locked in the background, the tuned profile is the
  best non-kiosk configuration: it keeps the whole generation on the 2.35 GHz
  cores and avoids spreading four threads across the little cores.
- Do not quote 14 tok/s as a sustained rate for this device and model.

## ADPF evidence

During a proxied completion, `/health` reported:

```json
{"requests_in_flight":1,"perf_hint_active":true,
 "perf_hint_target_ms":141.591787,"perf_hint_detail":"active"}
```

and logcat showed the session lifetime:

```
ADPF hint session open: tid=14927 target=200ms      # first request, no rate yet
ADPF hint session closed after 1 session(s)
ADPF hint session open: tid=14515 target=141ms      # 1 / 7.06 tok/s
ADPF hint session closed after 6 session(s)
```

`tid` is the `llama-server` pid. The target is derived from
`last_decode_tps` (200 ms until the first response is recorded), and the
session is closed in `requestFinished`, including on proxy failure. If
`createHintSession` is refused (some vendors restrict sessions to the calling
process), `/health` reports `perf_hint_active: false` and the reason in
`perf_hint_detail`; serving continues.

## Avatar cost

The swarm ran 320 particles at the display rate (90 Hz on this device). Nothing
about a diffuse particle body needs 90 frames a second, so the clock is now
33 ms (30 fps) and the mote count is 160; reduced mode keeps its 20 fps and
inherits the smaller count. The category table also dropped from twenty
families to six — one per substance, plus the default.

**App-process CPU** (`utime+stime` over 10 s, excluding the `llama-server`
child): idle-with-full-animation fell from **66.9%** to **34.1%**.

### Decode cost (paired)

Throughput, measured the same way before and after the change: app on the
**Serve** tab (avatar composed) against the **Settings** tab (avatar not
composed), alternating within one app session, six pairs each.

| Session | Before | After |
|---|---:|---:|
| reduced (default) | -2.9% | **-1.5%** (8.47 vs 8.58 tok/s) |
| full animation | -9.2% | **-2.4%** (7.05 vs 7.34 tok/s) |

Absolute rates differ between runs because the device was cooler in the second
run (23-26 C against 34-35 C); the paired differences are the usable result.
One pair in the full-animation session contains an outlier (a 2.29 tok/s drop
that hit both arms as a step change); the median is quoted rather than the mean.

Full animation now costs about two and a half percent of decode, which is small
enough to be a real choice rather than a toy. The setting stays off by default
and its label now states the price.

## Mark motion cost A/B — 2026-12-19 (#360)

The current BENCH `MarkView` was measured against itself with the new
debug-only held-static control (`Settings.debugHoldMarkWhileGenerating`, shown
under Settings → Performance only in debug builds). The shipped
`animateAvatarWhileGenerating` default was not changed.

Method: Pixel 7 (`panther`), pre-release internal app 0.2.2 debug (versionCode
22; historical internal build, not the released v0.3.0), Qwen3.5-2B
Q4_K_M, 32K context, visible/top-app, 2 threads on cores 6-7, `-tb 4`, mmap,
screen on, USB power. One 128-token greedy request through the app's own
`/v1/chat/completions` per arm (`temperature: 0`, `ignore_eos: true`,
non-streaming), read from `timings.predicted_per_second`. The same request was
alternated between the mark animating and held static for six pairs (order
flipped each pair); one warm-up per arm was discarded. Both arms had
`animate_avatar_while_generating=true`; the held arm added the debug hold flag so
the only difference was `MarkView.setHeld`. Phone temperature 24–30 °C across
the session.

| Pair | Animating tok/s | Held tok/s | Held − Animating (tok/s) | % of held |
|---:|---:|---:|---:|---:|
| 1 | 15.122 | 15.193 | +0.071 | +0.47% |
| 2 | 15.060 | 15.211 | +0.151 | +0.99% |
| 3 | 15.075 | 15.101 | +0.026 | +0.17% |
| 4 | 15.049 | 15.120 | +0.071 | +0.47% |
| 5 | 15.046 | 15.140 | +0.094 | +0.62% |
| 6 | 14.997 | 15.122 | +0.125 | +0.83% |

**Median paired difference: +0.083 tok/s (0.55% of held). Spread: +0.026 to
+0.151 tok/s (+0.17% to +0.99%).** Every pair moved the same direction, so the
held-static mark does cost a small real amount, but less than one percent of
decode.

**Recommendation: on by default.** The measured cost is under 1% of decode and
does not justify hiding the mark while serving; charger-gating adds complexity
for no measured benefit. This is a recommendation only — the shipped default
remains off until the owner decides.

Device pass on the same build (a separate debug-build pass; the released v0.3.0
smoke at the top of this page recorded `31.2 s wall`, `93.8 prefill tok/s`,
`12.7 decode tok/s`, `1983 prompt / 128 generated`):

- Serve → **Test this node** ran through the UI and showed `31.8 s wall`,
  `prefill 91.8 tok/s`, `decode 12.6 tok/s`, `1983 prompt tokens · 128
  generated`, and the UTC timestamp; the result survived relaunch.
- With a real client request in flight, the button showed the wrapping
  "A client request is in flight…" dialog with a Close button and issued no
  second request (`requests_in_flight` returned to 0 when the client finished).
- The debug hold toggle renders as a wrapping row in both dark and light; the
  Serve card and refusal dialog wrap without clipping in both themes.
- The update banner (#371, documented in `docs/app.md`) showed on a simulated
  upgrade from versionCode 21 to 22 in both dark and light, long text wrapped
  inside the dialog, and Dismiss persisted across force-stop and relaunch. No
  banner appeared on a fresh install.

## Regression checks on the final build

| Check | Result |
|---|---|
| `GET /health` | 200, `"state":"ready"` |
| `GET /settings` without key | 401 |
| `GET /settings` with key | 200 |
| `POST /settings {"bind_address":"0.0.0.0","api_key":""}` | 400, `"bind_address requires api_key"` |
| settings after the refusal | 200; key still set, bind unchanged |
| `GET /v1/models` without key / with key | 401 / 200 |
| completion through `/v1/chat/completions` | 200, 128 tokens, non-empty content |

The API key was not changed by the tests and is not printed here. No model file
was added, removed or renamed.

## Reproduce

Use the app's own proxy, with the key in a shell variable that is never echoed:

```bash
KEY=$(cat /tmp/phone_a_key)
curl -sS -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"qwen3.5-2b","messages":[{"role":"user","content":"<fixed prompt>"}],
       "max_tokens":128,"temperature":0,"ignore_eos":true,"stream":false}' \
  http://127.0.0.1:18080/v1/chat/completions
```

Read the rate from `timings.predicted_per_second`, not from the wall clock.
For the background cells press Home and restart the server so the new child
inherits `/foreground`; for the visible cells bring the activity forward and
restart it. Verify with `Cpus_allowed_list` in `/proc/<pid>/status` before
trusting a row.

Screenshots: `design/renders/app-serve-performance.png` (Serve mode line and
7.6 tok/s last rate), `design/renders/app-settings-performance.png`
(Performance card in visible mode) and
`design/renders/app-settings-performance-background.png` (the same card for a
child launched in background, including the "Apply or restart" warning).

## Repacking: the real lever (2026-10-18)

Decode on this phone is bandwidth-bound, so the optimization that matters is the
one that changes how weights are read, not how many cores read them. llama.cpp's
ARM **online repacking** rearranges quantized weights in memory for friendlier
access patterns and explicitly aims at effective bandwidth.

The earlier build (llama.cpp `c0fd786`) compiled with `GGML_CPU_REPACK=ON` but
contained repack kernels only for **Q4_0** and **Q1_0**. Qwen3.5-2B is Q4_K_M,
so it went unrepacked. Gemma 4 E2B, which measured 11–12 tok/s earlier, was
Q4_0 — it was being repacked.

Rebuilding at llama.cpp **`797de63`** with `GGML_CPU_REPACK=ON` includes Q4_K
repack (87 symbol references in `libggml-cpu.so`). Same phone, 32K context,
`-t 2 --cpu-range 6-7`, 128 greedy tokens:

| Engine | Model | Decode |
|---|---|---|
| `c0fd786` | Qwen3.5-2B Q4_K_M | 5.5–5.9 tok/s |
| `797de63` (raw server) | Qwen3.5-2B Q4_K_M | **9.20 / 8.84** tok/s |
| `797de63` (raw server) | Qwen3.5-2B Q4_0 | **9.47** tok/s |
| `797de63` (through the app) | Qwen3.5-2B Q4_K_M | **8.59 / 8.25** tok/s |

A **~50–60% improvement with no quantization change**, and Q4_0 versus Q4_K_M is
now within noise — so keep Q4_K_M and its better quality.

**Correction (0.1.7).** This section credits repacking for that gain. It should
not: the build had no `-march`, so dotprod was absent and repacking never
engaged, and the same rebuild also moved the process from background to visible.
See "Current numbers" above. Repacking remains required, but it is not what
moved the number.

## Speculative decoding: a negative result (2026-10-18)

Tried a 0.8B Qwen3.5 draft against the 2B target, same engine (`797de63`), same
prompt, `--spec-type draft-simple --spec-draft-n-max 4`:

- draft acceptance **0.361** (56 accepted / 155 generated), mean accepted run 2.44
- decode **2.51 / 2.43 tok/s** against a 9.0 tok/s baseline

The draft model's own forward passes cost more than the verification passes they
save, because every pass reads weights from the same memory bus. On this class
of device a standalone draft is a loss. Not shipped. A tiny model-native MTP
head (tens of megabytes, not hundreds) is the only version of this worth
retrying, and llama.cpp has no Qwen3.5 MTP path at this revision.

## Gemma 4 as a second family (measured)

Same engine, 2 threads on cores 6-7, 128 greedy tokens:

| Model | Context | Decode |
|---|---|---|
| Qwen3.5-2B Q4_K_M | 32K | **9.20 / 8.84 tok/s** |
| Gemma 4 E2B Q4_0 | 16K | **7.05 / 6.74 tok/s** |

Qwen is the faster default at equal tool-calling support; Gemma 4 is worth
offering for its multimodal path and its own tool format, with the measured cost
stated in the picker.

The catalog, download provenance and RAM-tier recommendations are in
[`models.md`](models.md). The device acceptance run for both families, including
the `get_weather` tool calls, is in [`models-test.md`](models-test.md).
