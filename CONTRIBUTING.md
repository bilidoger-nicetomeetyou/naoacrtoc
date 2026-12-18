# Contributing to naoacrtoc

naoacrtoc is a fully offline Android desktop pet: microphone input, on-device
speech recognition, a local llama.cpp model, and neural speech output. It does
not use the system TTS or ASR engines. After the one-time model download, audio
and chat content stay on the device.

Thanks for helping. This is a single-maintainer project, so reviews and replies
are best effort. Small, focused changes with clear verification are the fastest
to merge.

## Before you start

- Read the [README](README.md) and [AGENTS.md](AGENTS.md). `AGENTS.md` is the
  binding project rulebook; it wins over this guide when they differ.
- Read the architecture baseline in
  [`framework/docs/PROJECT-000/`](framework/docs/PROJECT-000/) and the ADRs in
  [`framework/docs/adr/`](framework/docs/adr/).
- For a bug, use the bug report template. For a usage question or an idea, use
  [Discussions](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/discussions).
- For anything larger than a typo or a one-line fix, open an issue first and
  describe the problem and the proposed change.
- Never paste audio, full transcripts, prompts, secrets, tokens, personal data,
  or absolute home-directory paths into an issue, PR, or log.

## Ways to contribute

You do not need to write Kotlin or C++ to help.

- **Bug reports.** Include the device model, Android version, app variant
  (`full` or `lite`), commit or version, and redacted logs.
- **Device testing.** Reports from real arm64 devices are valuable. State what
  was tested and what was not. The automated checks run on an emulator; a
  real-device result is not a substitute for a reproducible test.
- **Documentation.** Fix unclear setup steps, add troubleshooting notes, or
  improve the English and Chinese READMEs.
- **Translations.** The UI has English and Simplified Chinese resources. Keep
  `app/src/main/res/values/strings.xml` and
  `app/src/main/res/values-zh/strings.xml` in sync.
- **Code.** Start with an issue labelled `good first issue`, or ask on an issue
  before taking a larger task.
- **Models and packaging.** Model manifest, download verification, and APK size
  work are useful, but do not commit weights or build outputs. See
  [`docs/model-manifest.md`](docs/model-manifest.md) for the manifest schema,
  validation rules, and how to regenerate the manifest.

## Development environment

Reference environment:

| Item | Value |
|---|---|
| JDK | 26 |
| Android SDK | 36 |
| NDK | 29.x |
| CMake | 3.31.6 |
| Gradle / AGP | 9.6.0 / 9.4.1 |

The build is designed to run without `sudo`. The first setup installs the SDK
components, fetches the pinned llama.cpp source, and downloads the sherpa-onnx
AAR used by the app:

```bash
git clone https://github.com/bilidoger-nicetomeetyou/naoacrtoc.git
cd naoacrtoc
bash tools/bootstrap.sh
bash tools/fetch-models.sh runtime
```

Model weights are **not** needed to compile the normal APK; they are downloaded
on first run. `bash tools/fetch-models.sh all` is only for local probes, offline
testing, or the optional bundled-model build.

Build the model-free Lite APK:

```bash
bash tools/gradlew.sh :app:assembleLiteDebug
```

The Full variant (`:app:assembleFullDebug`) also builds `x86_64`.

## Checks before opening a pull request

Run the checks that match your change:

```bash
# JVM unit tests
bash tools/gradlew.sh :core:test
bash tools/gradlew.sh :app:testLiteDebugUnitTest

# Frozen-constraint static scan and asset check.
# Without the optional local model set, run ``--static-only`` to check the
# static scan; the "冻结约束静态扫描" section must still be clean.
bash tools/verify-models.sh --static-only

# Module-isolation gate: new cross-module coupling pairs must be zero.
bash tools/check-isolation.sh check-new tools/isolation-baseline.txt
```

If you changed native code, also build the affected variant and run the
relevant probe on an emulator or device. Record what you ran and what you could
not run. `NOT_RUN` is acceptable when it is explicit; a false `PASS` is not.

## Repository map

| Path | Responsibility |
|---|---|
| `app/` | Compose UI, foreground pet service, speech pipeline wiring |
| `core/` | Pure Kotlin logic, router, caches, sentence splitting |
| `llamacpp/` | llama.cpp JNI bridge and native build |
| `tools/` | Bootstrap, model fetch/verify, downloaders, isolation scanner |
| `framework/` | Architecture baseline, ADRs, freeze baseline, status |
| `.opencode/agent/` | Role-specific agent instructions |

## Design rules

These are project invariants, not style preferences. A change that violates one
needs an ADR and maintainer review before implementation.

1. **No system TTS or ASR.** The app must not fall back to
   `TextToSpeech` or `SpeechRecognizer`; a missing model is an explicit error.
2. **Offline after setup.** Do not add a silent cloud fallback. Network access
   is only for user-initiated model downloads.
3. **Router-only coupling.** Modules talk through the router contracts, not
   directly to each other. See `AGENTS.md` §0.5 and ADR-021.
4. **No main-thread JNI.** Inference must not block the UI or service main
   thread.
5. **Models stay out of Git.** Record identity, license, size, and SHA-256 in
   `app/src/main/assets/model-manifest.json`; never commit weights, APKs, or
   `build/` output.
6. **Privacy.** Do not log audio, full transcripts, prompts, or keys. Keep
   exported chat data user-initiated and local.
7. **Do not weaken gates.** Do not delete tests, relax thresholds, or add
   blanket suppressions to make a change pass. Fix the cause or write an ADR.

## Commit style

Use a short imperative subject with a scope. Task-card work also includes the
gate or card ID:

```text
fix(speech): reject truncated model downloads
docs: add first-run troubleshooting
feat(router): expose cache reset for probes [G-00-007]
```

Keep one logical change per commit. Do not commit build output, model files,
APKs, audio, screenshots with personal data, or logs that contain local paths.

## Developer Certificate of Origin

This project uses the [Developer Certificate of Origin 1.1](https://developercertificate.org/),
not a contributor license agreement. Sign off every commit:

```bash
git commit -s
```

The sign-off must use your real name and a reachable address. By signing off,
you certify that you have the right to submit the contribution under the
project's MIT license. Existing history predates this policy; do not rewrite
old commits only to add sign-offs.

## Pull requests

1. Fork the repository and create a branch from `main`.
2. Make the change and run the checks above.
3. Add or update tests for behavior changes.
4. Update the README, `RELEASE-NOTES.md`, or `framework/docs/` when setup or
   behavior changes.
5. Open a pull request against `main` and fill in the template.
6. Link the issue the PR closes, and list what you ran and what you could not
   run.
7. Keep the PR focused. A maintainer may ask to split unrelated changes.

Replies are best effort; expect a few days rather than an SLA. A maintainer
will run device and release gates when needed.

## Reporting bugs

For model download problems (interrupted transfer, checksum failure, storage),
see [docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md) first.

For crashes, native failures, or ANRs, follow
[docs/crash-reporting.md](docs/crash-reporting.md) for minimal local log
capture, the redaction checklist, and the crash report template. The app has no
crash-reporting SDK, no telemetry, and never uploads logs automatically.

Include:

- App version (`versionName`) or commit (`git rev-parse HEAD`).
- Device model, Android version, ABI, and app variant (`full` or `lite`).
- Whether the speech pack and optional LLM are installed.
- Minimal steps, expected behavior, and actual behavior.
- Redacted `adb logcat` output or crash excerpt. Remove audio, transcripts,
  replies, TTS sentences, prompts, keys, raw exception messages, stack traces,
  and absolute paths. Current app logs record text only as lengths (`len=...`)
  and errors as bounded codes, but review older-build and system lines
  manually before posting.

Do not attach audio recordings or full transcripts unless a maintainer
explicitly asks for a minimal, consented sample through a private channel.

## Security

See [SECURITY.md](SECURITY.md). Do not open a public issue with exploit
details, keys, or personal data.
