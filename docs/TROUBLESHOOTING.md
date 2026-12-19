# Troubleshooting model downloads

This page covers the one-time downloads: the speech pack (ASR + TTS, about
434 MiB) and the optional Qwen3-0.6B LLM (about 409 MiB). Both come from
`hf-mirror.com` over HTTPS. The pinned URLs, sizes, and SHA-256 hashes live in
[`app/src/main/assets/model-manifest.json`](../app/src/main/assets/model-manifest.json).

The app runs fully offline once the models are installed. It does not use the
system TTS or ASR engines, and there is no cloud or system fallback.

## 1. Download interrupted or app backgrounded

Downloads are resumable and completed files are kept:

- Each file is written as a temporary `.part` file and only renamed to its
  final name after size and SHA-256 verification.
- On retry the downloader sends an HTTP `Range` request and continues from the
  bytes already written. If the server does not support ranges, that one file
  restarts from the beginning.
- Files that already passed verification are skipped on the next run, so a
  retry does not download them again.
- Both the first-run screen and **Settings > Optional LLM** show a **Cancel
  download** action while a transfer is running (minimum 48dp touch target).
  Tapping it stops the current task, does not delete completed model files or
  existing `.part` files, and does not start the next file. The canceled state
  offers a localized retry action that resumes from the kept `.part` files and
  skips verified files. Cancel logs contain only the pack id, the stable
  `canceled` code, and bounded file counts; no paths or raw exception text are
  logged.
- Transient failures (network exceptions and incomplete transfers) are retried
  automatically for the same file, at most twice (three attempts total), after
  waiting 1 second and then 3 seconds. The first-run and Settings download
  cards show a localized retry notice with the current retry count.
- If the download task is canceled during a retry wait, no further automatic
  retry is started and cancellation propagates without another attempt. HTTP
  errors, checksum failures, insufficient space, storage/path/manifest errors,
  and cancellations are never retried automatically. **Completed files are
  kept** after cancellation.

Recovery:

1. Reopen the app.
2. On the first-run screen, tap **Retry download** after a failure, a
   cancellation, or after automatic retries are exhausted (the button shown
   after a failure or cancellation). For the LLM, use **Settings > Optional
   LLM** and tap the retry/download action.
3. Do not clear app storage. The models are kept in the app's internal files
   directory (`filesDir/models/`), and "Clear data" deletes them along with the
   partial download.

### Clearing unfinished temporary files

If a partial download cannot continue (for example a damaged `.part` file),
both download surfaces offer an explicit **Clear unfinished download** action:

- On the first-run screen it appears after a download failure.
- In **Settings > Optional LLM** it is available whenever the LLM is not
  installed and no download is running.

Tapping it opens a confirmation dialog. Only `.part` temporary files for that
pack's manifest entries are deleted; completed/valid model files, other packs,
the install manifest, your own selected models, settings, and chat history are
kept. Paths outside the app model directory, absolute paths, symlinks, and
non-regular entries are skipped. While a download is running the action is
refused and does not interrupt the task. After clearing, a short localized
message reports how many temporary files and how much data were removed; logs
record only the pack id, status, and counts, not paths or raw errors.

## 2. Failure messages and diagnostics

The app maps download failures to a short localized message (network,
storage, checksum, server/HTTP, canceled, model list, or other). The failure
state keeps only a stable category code, and logs include only that code,
the pack id, and the manifest-relative file name. Absolute paths, server
response text, and raw exception messages are not shown in the UI or written
to download logs.

While a transient failure is waiting to retry, the download state exposes
`retryCount` and `maxRetries` (at most 2 automatic retries). Both download
surfaces use those bounded counts for the localized retry notice. Retry log
lines contain only the pack id, category code, retry number/limit, and wait
duration.

A failed download also resets the running state even if the download task is
canceled or hits an unexpected error, so the retry button becomes available
again.

## 3. Checksum verification failure

Before a file is used, the app checks its exact byte count and its SHA-256
against the manifest:

- A temporary file that fails SHA-256 is deleted, and the next attempt
  downloads it again.
- A completed file in the managed model directory that no longer matches the
  manifest (size or hash) is deleted before the retry.

Recovery:

1. Retry once with the same retry action described above.
2. If the same file fails again, report the relative path from
   `model-manifest.json` and the expected SHA-256. Do not attach audio or
   transcripts.

## 4. Manually verify installed model files

**Settings > Model integrity** provides a manual **Verify installed models
(SHA-256)** action. It reads the bundled manifest and checks every file of the
installed base speech pack (when its install record exists) and the optional
LLM (when its file entry exists) against the pinned exact byte count and
SHA-256.

- It is read-only: it never deletes, repairs, moves, or rewrites model files,
  user-selected models, or settings.
- It runs only when you tap the button. It does not run on app startup and it
  uses no network or upload.
- The result reports only six counts: checked, passed, missing, size mismatch,
  SHA-256 mismatch, and unreadable. No file paths or raw errors are shown or
  logged. While it is running you can tap **Cancel check**; canceled or failed
  runs leave the action available to try again.
- If it reports problems, use **Retry download** or **Clear unfinished
  download** where applicable, or reinstall the pack. Do not clear app data
  unless you accept losing chat history and settings.

## 5. Not enough storage

Before downloading a pack, the app checks free space for the remaining bytes
of the whole pack plus a 16 MiB margin. Files that already passed verification
count as 0 bytes, and a valid `.part` file counts only its unfinished bytes.
Each individual file is also checked against the same margin before its
transfer starts. If space is insufficient, the download fails without opening
a network connection and keeps existing completed files and resumption data.

Recovery:

1. Free space on internal storage, then retry. A resumed download needs only
   the remaining bytes, not the full pack or file size.
2. Do not move the app to adoptable storage mid-download. The partial files
   live in the app's internal directory and moving storage can interrupt or
   invalidate the download.

## 6. `hf-mirror.com` unreachable or slow

The download only works over HTTPS, and a redirect to a non-HTTPS address is
refused.

Recovery:

1. Check the network connection and DNS resolution for `hf-mirror.com`.
2. Retry if automatic retries were exhausted. Slow transfers still make
   progress and resume after interruption.
3. Only transient network or incomplete-transfer failures are retried
   automatically. HTTP errors are not retried automatically; wait and tap
   **Retry** later.

There is no cloud fallback and no system TTS/ASR fallback. Until the speech
pack is installed, speech recognition and speech output cannot work.

Do not download the weights from an unofficial mirror. The manifest pins the
HTTPS URLs and SHA-256 hashes, and files that do not match are rejected.

## 7. Optional LLM download fails

The LLM is optional. Speech recognition and speech output still work without
it; replies fall back to rule-based answers.

Recovery: open **Settings > Optional LLM** and retry the LLM download later.
If retries keep failing, use **Clear unfinished download** there to discard the
LLM pack's `.part` files and start over without clearing app data.

## 8. What to include in a report

- App version (`versionName`) or commit (`git rev-parse HEAD`).
- Device model and Android version.
- App variant (`lite` or `full`) and ABI (`arm64-v8a` or `x86_64`).
- Whether the speech pack and the LLM are installed.
- Minimal steps, the error text shown in the app, and expected vs. actual
  behavior.
- Redacted `adb logcat` output. Remove audio, transcripts, replies, TTS
  sentences, voice-preview text, prompts, keys, raw exception messages, stack
  traces, and absolute paths. Current app logs record text only as lengths
  (`len=...`) and errors as bounded codes, but review older-build and system
  lines manually.
- For checksum failures: the manifest-relative file path and expected SHA-256.
- Do not paste absolute filesystem paths, raw exception text, stack traces, or
  server response bodies; use the localized message and the stable failure
  category code shown in the app or log.
- For crashes, native failures, or ANRs, follow
  [crash-reporting.md](crash-reporting.md) for minimal local log capture, the
  redaction checklist, and the crash report template. Crash and diagnostic
  logs are never uploaded automatically: the app has no crash-reporting SDK,
  no telemetry, and no background log upload.

See [CONTRIBUTING.md](../CONTRIBUTING.md#reporting-bugs) for the general bug
report checklist and [crash-reporting.md](crash-reporting.md) for crash
reports.

## 9. Microphone permission

Voice input needs `RECORD_AUDIO`. The app records only during an active
conversation, and audio never leaves the device. **Settings > Permissions >
Microphone permission** shows one of four states:

- **Granted** — voice input works.
- **Not granted** — the app has not asked yet. Tap the row to show the system
  prompt.
- **Denied** — the prompt was dismissed or denied once; Android can show it
  again. Tap the row to request it again.
- **Blocked (permanently denied)** — Android will not show the prompt again
  (for example after two denials on Android 11+, or "Don't allow" twice). Tap
  the row to open the app's system settings and allow Microphone there.

The app persists whether the prompt was ever shown, so it can tell "never
asked" apart from "blocked". When the permission is blocked, the main screen
does not re-request it automatically; use the Settings row above. Tapping the
desktop pet while the permission is missing opens the app and shows a short
recovery hint.

Clearing app data resets the remembered prompt state; the system also revokes
the permission itself in that case.

## 10. Notification permission

The ongoing pet notification is optional and does not block the desktop pet or
its foreground service. The app does not request notification permission at
startup. **Settings > Permissions > Notification permission** shows one of four
states:

- **Granted** — notifications are enabled. On Android 13 and newer,
  `POST_NOTIFICATIONS` is granted and app notifications are on.
- **Not granted** — Android 13+ has not shown the notification permission
  prompt yet. Tap the row to show the system prompt.
- **Denied** — the prompt was dismissed or denied once; Android can show it
  again. Tap the row to request it again.
- **Blocked** — notifications are blocked. This happens after a permanent
  denial on Android 13+, when app notifications are turned off in system
  settings, or when notifications are disabled on Android 12 and lower (which
  has no `POST_NOTIFICATIONS` runtime prompt). Tap the row to open the app's
  system settings and allow notifications there.

The app persists whether the notification prompt was ever requested, so it can
tell "never asked" apart from "blocked". Allowing notifications adds the
ongoing pet notification; denying or turning notifications off does not block
voice input, replies, or the foreground service. On Android 13 and newer the
notification may be hidden while permission is denied. Clearing app data resets
the remembered prompt state; the system also resets the permission in that
case.

## 11. Export chat history

The chat page can save the current conversation as a plain-text file. Audio
recordings are not included.

- **Android 10 (API 29) and newer:** the file is saved directly to
  `Documents/naoacrtoc/chat_<timestamp>.txt` through MediaStore. No storage
  permission is requested, and the app shows the saved location.
- **Android 8.0–9 (API 26–28):** the app opens the system file picker so you
  choose the destination and file name. It does not write to public storage
  directly and does not request `WRITE_EXTERNAL_STORAGE`; canceling the picker
  saves nothing.
- If writing fails, the app shows a short failure message and logs only a
  bounded error code, not the destination path or the chat text.
- Exported files live outside the app sandbox until you delete them. Clearing
  app data or uninstalling the app does not remove files you already exported.

## 12. Local uncaught-exception marker

For Java/Kotlin uncaught exceptions, the app writes a minimal marker to its
private files directory at `filesDir/diagnostics/last-uncaught.txt`. It contains
only the schema version, a UTC timestamp, and the sanitized top-level exception
type (class simple name). It does not store the exception message, stack trace,
cause, thread name, file paths, or any user content, and it is never uploaded.
The next uncaught exception overwrites the previous marker.

Open **Settings > Diagnostics** to see the stored marker or clear it. Native
crashes, ANRs, and process kills do not go through this handler and may leave
no marker. For details needed in a report, follow the manual redacted logcat
steps in [crash-reporting.md](crash-reporting.md).
