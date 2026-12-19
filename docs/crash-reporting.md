# Crash reporting and local logs

naoacrtoc is an offline Android desktop pet. It has **no third-party crash reporting
SDK, no telemetry, no analytics, and no automatic crash upload**.
The app does not write audio, transcripts, prompts, or chat text to logs. The
`INTERNET` permission is used only for user-initiated model downloads.

A crash report is assembled by hand from local Android logs and must be
redacted before sharing. The app cannot read the system log buffer itself (it
does not request `READ_LOGS`), so collecting logs is always an explicit action
on the device you control.

## What the app records in logs

- Lifecycle and stage transitions, timings, sample/byte counts, character
  counts (`len=...`), download pack ids, manifest-relative file names, and
  short localized failure categories.
- Bounded error codes (a sanitized exception class name such as
  `IOException`) instead of raw exception messages or throwable stack traces.
- Logs go to Android's in-memory logcat buffer through `AppLog` and `Log`.
  The app does not persist a log file, add a crash reporter, or upload logs.
- Debug probe log lines are reachable only through debug-only entry points.
  They follow the same rule: text is represented only by its length.

Android's own crash buffer and native tombstones may still contain process
paths, stack traces, or the message of an uncaught system exception. Treat any
raw system crash text as sensitive and redact it before sharing.

## Local uncaught-exception marker

For Java/Kotlin uncaught exceptions, the app writes one small marker to its
private files directory at `filesDir/diagnostics/last-uncaught.txt`. The marker
contains only:

- the schema version (`1`);
- a UTC timestamp in ISO-8601 form;
- the sanitized top-level exception type (exception class simple name, limited
  to letters, digits, and underscores, at most 48 characters).

It does not store the exception message, stack trace, cause, thread name, file
paths, audio, transcripts, prompts, chat text, device identifiers, or any user
content. The app never uploads the marker, and it does not add a crash
reporting SDK or telemetry. Each new uncaught exception overwrites the previous
marker.

Open **Settings > Diagnostics** to see the stored UTC time and exception type
or to clear the marker. Native crashes, ANRs, and process kills do not go
through this Java/Kotlin handler and may leave no marker. The marker is only a
local pointer, not a crash report; use the manual logcat procedure below when
you need diagnostic details.

## Before reproducing a crash

- Update to the latest 1.0.x release or note the exact commit
  (`git rev-parse HEAD`).
- Note the app variant (`lite` or `full`), ABI (`arm64-v8a` or `x86_64`),
  Android version, and device model.
- Use the shortest sequence of steps that triggers the problem. Prefer a
  synthetic test phrase rather than describing a private conversation.
- Do not paste audio, full transcripts, prompts, keys, or personal data into a
  public issue. See [SECURITY.md](../SECURITY.md) for private vulnerability
  reporting.

## Capturing a minimal local log

With USB debugging enabled, clear logcat immediately before reproducing and
save only the relevant lines:

```bash
adb logcat -c
# reproduce the crash or failure on the device
adb logcat -d -v threadtime | grep -E 'naoacrtoc|AndroidRuntime|FATAL EXCEPTION' > naoacrtoc-crash.txt
```

Notes:

- The logcat ring buffer is in memory and can wrap or clear on reboot. Capture
  soon after the problem.
- Prefer the relevant excerpt over a full `adb bugreport`. Do not post a full
  bugreport publicly; it contains broad device and account information.
- For native crashes, the `FATAL EXCEPTION` / `Fatal signal` lines and nearby
  `naoacrtoc` lines are usually enough. A maintainer may ask for a narrower
  excerpt through a private channel if needed.

## Redaction checklist

Before attaching a log or pasting it in an issue, remove or replace with
`<redacted>`:

- Audio data, recordings, speech-recognition output, chat replies, TTS
  sentences, voice-preview text, and prompts. Current logs record only lengths,
  but older builds and debug probes may contain text — always review manually.
- Keys, tokens, passwords, account names, email addresses, and other personal
  identifiers.
- Absolute filesystem paths, usernames, device serial numbers, and notification
  contents.
- Server response bodies and full URLs with query parameters.
- Raw exception messages, stack traces, and unrelated apps' log lines unless a
  maintainer asks for a specific line and it has been checked for personal data.

For checksum failures, include only the manifest-relative file path and the
expected SHA-256 from `app/src/main/assets/model-manifest.json`. Never attach a
model file or audio clip to a public issue without an explicit request and a
consented private channel.

## Crash report template

```text
App version / commit:
Variant (lite/full) and ABI:
Device model and Android version:
Install source (release APK / local build):
Speech pack installed? Optional LLM installed?
Minimal steps to reproduce:
Expected behavior:
Actual behavior / crash time:
Crash type (Java exception / native crash / ANR / other):
Minimal redacted log excerpt:
Privacy checklist: no audio, transcripts, prompts, keys, absolute paths, or
personal data; checked and redacted
```

## What we do not do

- No crash-reporting SDK, telemetry, advertising ID, or background upload.
- No new storage, network, or `READ_LOGS` permission for logging.
- No automatic crash report file on the device; only the minimal local
  uncaught-exception marker described above (schema, UTC time, and exception
  type, clearable in **Settings > Diagnostics**).

See [TROUBLESHOOTING.md](TROUBLESHOOTING.md) for model-download failures and
[CONTRIBUTING.md](../CONTRIBUTING.md#reporting-bugs) for the general bug report
checklist.
