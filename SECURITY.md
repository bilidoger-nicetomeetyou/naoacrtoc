# Security Policy

naoacrtoc is a local, offline Android desktop pet. It handles microphone
audio, speech recognition, local model files, a local llama.cpp model, and
neural speech output. Security and privacy bugs are treated seriously.

## Supported versions

| Version | Supported |
|---|---|
| 1.0.x | Yes |
| < 1.0 | No |

Only the latest 1.0.x release receives security fixes. If you are testing an
older commit, reproduce on the latest `main` when possible.

## Reporting a vulnerability

**Do not open a public issue with exploit details, audio, transcripts, model
files, keys, or personal data.**

Preferred path: if the repository's Security tab shows a **Report a
vulnerability** button, use GitHub's private vulnerability reporting:

<https://github.com/bilidoger-nicetomeetyou/naoacrtoc/security/advisories/new>

If that page is unavailable, open an issue titled `Security: private contact
request` with no technical details. A maintainer will reply with a private
channel. If the report concerns the maintainer, use GitHub's report abuse flow.

Include, when possible:

- App version (`versionName`) or commit (`git rev-parse HEAD`).
- Device model, Android version, ABI, and app variant (`full` or `lite`).
- Affected component: overlay/foreground service, microphone capture, ASR,
  llama.cpp JNI, TTS, model download/verification, exported chat, packaging, or
  build scripts.
- Impact and attack preconditions.
- Minimal reproduction steps or a proof of concept that does not include real
  user audio, transcripts, or secrets.
- Redacted logs. Remove audio, transcripts, prompts, keys, and absolute paths.

## Response targets

- Acknowledge receipt within 7 days.
- Initial triage within 14 days.
- Agree on a disclosure timeline with the reporter. The default target is
  90 days from triage, shorter for actively exploited issues.
- Credit the reporter in the advisory unless they prefer to remain anonymous.

These are targets, not a paid support contract. This is a single-maintainer
project; if a deadline cannot be met, the maintainer will say so.

## Scope

In scope:

- Memory-safety or logic bugs in the Kotlin and C++ code, including the JNI
  bridge and native llama.cpp integration.
- Overlay, foreground-service, and permission handling, including ways to
  start the microphone service without the documented user action.
- Model download and installation: path traversal, symlink handling, checksum
  bypass, truncated-file acceptance, or manifest tampering.
- Privacy leaks: audio, transcripts, prompts, or keys written to logs, exported
  files, or crash reports.
- Chat export and file-provider behavior that writes outside the documented
  user-selected location.
- Packaging and update behavior that could install or load an unintended
  binary.
- Third-party dependency vulnerabilities that the app can mitigate.

Out of scope:

- Vulnerabilities in third-party model weights or upstream dependencies.
  Report those upstream, and tell us if naoacrtoc needs a mitigation.
- Speech recognition or synthesis accuracy, model quality, or hallucinations.
- Physical access attacks, malicious same-UID processes, or a compromised
  Android system. The trust boundary is the logged-in device user.
- Denial of service caused by a local user or by intentionally oversized local
  input outside the documented limits.
- Social engineering and issues that require disabling documented security
  controls.

## Safe harbor

Good-faith security research is welcome. We will not pursue legal action for
research that:

- Stays within your own test devices and accounts.
- Avoids real user data, audio, transcripts, and third-party systems.
- Does not degrade availability, destroy data, or use social engineering.
- Gives the maintainer a reasonable opportunity to fix the issue before public
  disclosure.

If you are unsure whether a test is in scope, ask first through the private
reporting path.

## No bug bounty

There is no bug bounty program at this time. We can credit reporters in the
advisory and release notes. Do not assume a payment is available.
