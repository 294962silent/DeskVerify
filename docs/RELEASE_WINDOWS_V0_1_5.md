# DeskVerify v0.1.5 for Windows

Download `DeskVerify-v0.1.5-windows.zip` and `SHA256SUMS.txt` from the same
official GitHub Release, then verify in PowerShell 7 before extracting:

```powershell
$expected = ((Get-Content -LiteralPath .\SHA256SUMS.txt -Raw).Trim() -split '\s+')[0]
$actual = (Get-FileHash -LiteralPath .\DeskVerify-v0.1.5-windows.zip -Algorithm SHA256).Hash
if ($actual -ne $expected) { throw 'DeskVerify ZIP checksum mismatch.' }
```

Follow the [Windows setup and safe upgrade guide](RELEASE_WINDOWS_V0_1_3.md)
using this version's ZIP and directory names. Keep a private backup of the
original `.env`, stop the old stack without `-Volumes`, and copy that `.env`
into the new directory before running `.\start.ps1`. This release retains the
loopback ports and [independent local Outbox worker](RELEASE_WINDOWS_V0_1_4.md).

## Customer Chat

- **No provider key:** Sign in with the local demo JWT. Ask for `customer-001`'s
  current subscription to read its stored plan, status, and current period end.
  That date is not a guarantee of the next charge. Mixed technical and billing
  questions run both specialists using local fallback responses.
- **Normal external model:** Configure a native provider only as described in
  the [provider guide](RELEASE_WINDOWS_V0_1_2.md#optional-native-support-model).
  Ordinary model-based chat still uses that provider. Do not use sensitive data
  that is unsuitable for the provider.
- **Verification rejection:** The rejected draft is not displayed or written
  to conversation history. An explicit verifier escalation can queue an
  authorized customer ticket. Successful creation shows the ticket ID; missing
  access or unsuccessful creation does not report success. Retrying in the
  same tenant, user, customer and conversation reuses the same ticket within
  the existing 24-hour idempotency window.

Local loopback provider fixtures are used to verify chat transport and
controlled model outcomes; they are not external provider evidence.
DeskVerify remains an MVP with simulated commerce records and a synthetic
Golden evaluation dataset, not a production deployment or benchmark.
