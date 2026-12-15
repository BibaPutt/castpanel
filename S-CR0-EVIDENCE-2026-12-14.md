# S-CR0 Spike Evidence — Lane CR ("CastPanel TV" Chromecast-like target)

Date: 2026-12-15 (tablet HA2A041R, Pi 192.168.1.14, spike on Pi /tmp +
PC-side advertiser). Planner rules obeyed: self-signed cert only, no Google
certs/tokens, Pi dumb logger (no playback/resolver), phone background only.

## Setup notes (method)

- Pi spike: `_googlecast._tcp` mDNS + TLS :8009 self-signed cert
  (CN=CastPanel TV), CastV2 framing, logs LAUNCH/GET_STATUS/heartbeat;
  probe self-test passed earlier (LAUNCH→RECEIVER_STATUS).
- Testbed networking: tablet 192.168.0.111/24 and Pi 192.168.1.14/24 are on
  different subnets, so multicast mDNS from the Pi never reaches the phone.
  Discovery was therefore advertised from this PC (192.168.0.108, same subnet
  as the tablet) with the `zeroconf` library pointing SRV/A at the Pi
  (192.168.1.14:8009). Hand-rolled mDNS answers from the PC were ignored by
  Play services (queries answered, never resolved/followed up); the library
  advertiser worked immediately. In a normal single-LAN home this scaffolding
  is unnecessary — the Pi can announce directly.
- Phone→Pi TCP :8009 verified CONNECT_OK from the tablet.

## Sender matrix (results)

| Sender | Listed? | TLS :8009 self-signed | deviceauth | LAUNCH / LOAD | Verdict |
|---|---|---|---|---|---|
| Morphe YouTube (`app.morphe.android.youtube`, HA2) | YES — "CastPanel TV" in cast sheet | YES — TLSv1.3 handshake OK (×2 parallel conns + retries) | Sender sends `urn:x-cast:com.google.cast.tp.deviceauth` first (payload_binary, field1 empty sub-message). Variant A no reply → conn held ~11s → retry → CLOSE. Variant B reply with empty signature + cert DER → sender proceeded CONNECT + GET_STATUS (heartbeats OK) then CLOSE ~10s. Variant C reply with valid RSA-SHA256 self-signature (256B) + cert DER → same: CONNECT/GET_STATUS, heartbeats, CLOSE ~10s. Sender NEVER sent LAUNCH in any variant. | NO | **REJECTED at deviceauth** — Play-services Cast SDK requires the receiver's client-auth certificate chain to path-build to Google's built-in Cast trust anchors. Self-signed cannot pass. |
| VLC Android (HA2) | Cast icon appears in player only once advertiser running (absent before → discovery itself worked). Local-file playback used (pushed `cr0-t2.mp4`; http VIEW intent playback unstable, tablet "ghost" videos unusable per owner). | EOF handshakes correlate with tap attempts (02:23:11, 02:26:05, 02:26:35) — sender aborted during handshake | — | NO (sheet never opened; taps ×3 at (2863,140)/(2880,150) no-op) | **INCONCLUSIVE** — no LOAD evidence; UI tap automation never reached device selection. Not counted as a working path. Retry later via system media-route picker (owner: tackle after other tasks). |
| System Cast (Settings → Cast screen projection) | YES — "CastPanel TV / Chromecast" listed; "Cast your screen?" dialog → "Choose app to cast" reached | EOF probes only, no session messages logged | — | NO media session (screen cast is a different flow; not Lane CR media) | **INCONCLUSIVE / out of scope** for Lane CR. Discovery at OS level confirmed. |
| Google Home app | NO — device graph shows only cloud-registered "Living Room TV (Offline)"; local mDNS targets are not listed there | — | — | — | **NOT LISTED** (expected: Home graph is cloud-based). Any local Home cast session uses the same Play-services SDK auth gate as Morphe. |
| Stock YouTube | Not retested — same Play-services Cast SDK/deviceauth as Morphe (Morphe is a patched YT client; auth verification lives in Google Play services) | | | | Presumed identical to Morphe row. |
| ReVanced YouTube | Not installed on HA2 (`app.revanced.android.gms` = microG only) | | | | **ABSENT — could not test** |
| Flikora | Not installed on HA2 or realme | | | | **ABSENT — could not test** |

## External corroboration (online research, per owner instruction)

- openchromecast (MIT) README/docs: "Stock Google apps (YouTube, Google
  Home) rejected — Real Chromecasts carry a certificate from Google's Cast
  CA, and the Android Cast SDK checks the chain against anchors only Google
  has, so the unmodified YouTube app and Google Home reject this receiver at
  auth time… Everything else in the protocol works with a self-signed
  certificate." https://github.com/yukarikaname/openchromecast
- Its `server.rs`/`crypto.rs` (from Chromium `cast_auth_util.cc` ground
  truth): device-auth signature covers `sender_nonce || tls_cert_der`
  (RSASSA-PKCS#1 v1.5 + SHA-256), TLS cert itself needs only validity window
  (≤4 days self-signed OK), but `client_auth_certificate` chain must
  path-build to built-in Cast trust anchors — "that is the hard wall".
  Our spike's best-effort response (sign challenge only) was also
  structurally short of this, but the chain requirement alone is decisive
  and planner rules forbid Google-issued certs regardless.
- Tristan Penman, "Chromecast Device Authentication" (2025-03-22):
  sender issues device-auth challenge immediately after connecting.
  https://tristanpenman.com/blog/posts/2025/03/22/chromecast-device-authentication/

## Conclusion (planner decision point)

- YouTube sender (Morphe, and by SDK identity stock YT/Home) **rejects the
  self-signed receiver at deviceauth**. Per planner rule ("If a sender
  rejects it, record it and move on" / E40 reject-with-evidence = pass):
  STOP the spike; do NOT build the Lane CR YouTube path.
- No sender demonstrated LOAD, so no Lane CR path (incl. CR-3 DLNA — no DLNA
  evidence appeared) is built from this spike.
- Ship Lane AF (share-link fallback) + continue Lane C per plan order.
- VLC remains the only untested-to-completion media sender; retry queued in
  OWNER-LOG.md with a different method (system picker), explicitly deferred
  behind AF/Lane C work per owner ("if not work move on… tackle the issue
  after doing all things").

## Artifacts

- Pi spike: `/tmp/cr0_spike.py` (throwaway), log `/tmp/spike-cr0.log`.
- PC advertiser: `Temp\cr0_adv.py` (zeroconf), hand-rolled reflector kept at
  `Temp\cr0_reflect.py` (failed — Play services ignored its answers).
- Screenshots: `Temp\cr0-*.png` (Morphe list/connected/auth attempts, VLC
  player + cast icon, system Cast list/dialog, Google Home).
- Log excerpts quoted above are from `/tmp/spike-cr0.log` timestamps
  02:16:03 (first deviceauth), 02:18:44 (variant B), 02:22:18 (variant C).

## Addendum 2026-12-15 02:39 — proper-format deviceauth retest (FINAL)

Per PLAN §6.6 MicroG-skip hypothesis, spike re-run with ground-truth
`DeviceAuthMessage` response (openchromecast MIT, `docs/reverse-engineering.md`
+ `src/proto.rs`): AuthResponse signature=1 over `sender_nonce || tls_cert_der`
(RSASSA-PKCS1v15+SHA256 via `openssl dgst -sha256 -sign`),
client_auth_certificate=2 (self-signed DER 787B), signature_algorithm=4 (=1),
sender_nonce echo=5, hash_algorithm=6 (=1 SHA256).

- Fresh mDNS device id `cr0spike02` (sender negative-caches `cr0spike01`
  after failed auths: sheet spinner-only + TLS probe EOFs every ~30s).
- Morphe (microG) sender: TLS OK ×2, challenge payload 2B (empty
  AuthChallenge — nonce absent, allfields logged), proper response sent
  (1058B, nonce 0B, sig 256B) → sender CONNECT + GET_STATUS req1/req2 →
  heartbeat PINGs → sender CLOSE at +10s on both connections.
  **No LAUNCH, no LOAD.** Local playback paused, cast icon unfilled
  (`cr0-morphe-auth5.png`).
- Verdict unchanged and now format-independent: Morphe/microG sender
  rejects the self-signed chain. Lane CR YouTube path DENIED per planner
  rule; ship AF-2 (share-link) + Lane C. Spike killed (pid 12746),
  advertiser killed, final log archived `/tmp/spike-cr0-final.log` (160 lines).
