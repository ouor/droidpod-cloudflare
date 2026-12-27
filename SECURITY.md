# Security Policy

DroidPod lets whoever holds a token operate a real phone, so security reports are taken seriously.

## Supported versions

| Version | Supported |
| --- | --- |
| [Latest release](https://github.com/HyunSeob/droidpod/releases/latest) | Yes |
| Anything older | No. Install the latest release to receive security fixes. |

## Reporting a vulnerability

Do not open a public issue for a vulnerability. Open a
[private security advisory](https://github.com/HyunSeob/droidpod/security/advisories/new) on GitHub instead.

Please include:

- The DroidPod version (shown in the app, or `serverInfo.version` from the MCP server).
- The Android version and device model.
- The network mode (Public Funnel or Tailnet only), if it matters.
- Steps to reproduce the problem.
- The impact: what an attacker can read, do or bypass, and what access they need first.

Before you attach logs, screenshots or requests, remove pairing codes, OAuth access and refresh tokens,
tailnet hostnames, webhook URLs and signing secrets, and private notification content.

## Security model

[docs/security.md](docs/security.md) describes what protects the endpoint: OAuth 2.0 with PKCE S256 or
Device Flow, the pairing code, the single full-access grant, managed browser handoff, Pause and Revoke All,
the sealed loopback control plane, Sensitive App Guard and notification webhook restrictions.
