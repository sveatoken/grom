# Grom — decision log

Status legend: **ACCEPTED** (normative), **REJECTED** (recorded so it is not
re-proposed), **DEFERRED** (out of F1, tracked for later).

Provenance: see `docs/RECOVERY.md`. This log is a re-derivation of the D1–D31
record named in the handoff, extended with D32–D48 as the agent runtime, the
operator surface, updates, release packaging and the public data plane were
built out. The numbering is kept so cross-references survive.

---

## D1 — Grom is an agent, never an authority for money
**ACCEPTED.** Grom may observe, relay, and execute whitelisted local operations.
It never holds balances, never signs payments, never decides that a payment is
valid. Any amount, account, or settlement concept in server code is a defect.

*Enforced by:* `tools/test-policy` (forbidden-symbol scan), review.

## D2 — One artifact, two roles
**ACCEPTED.** A single application ships two Gradle flavours:

| flavour | minSdk | role |
|---|---|---|
| `server29` | 29 | full server: binds loopback, supervises the agent |
| `peripheral26` | 26 | client/peripheral: uses the SDK, never binds a socket |

`BuildConfig.GROMSERVER` gates every server-only code path. A peripheral build
must never open a listening socket.

*Enforced by:* `tools/test-policy`, flavour matrix build in CI.

## D3 — Kotlin, zero third-party runtime dependencies
**ACCEPTED.** F1 uses only the Android framework, Kotlin stdlib and `org.json`
(part of the framework). No HTTP server library, no JSON library, no DI
framework. The APK stays small and the dependency surface stays auditable.

*Enforced by:* `tools/check-third-party`.

## D4 — Test-only keystores are committed
**ACCEPTED.** `keys/grom-test-same.jks` and `keys/grom-test-foreign.jks` are
committed so that the signature gate (C-008) is reproducible on any machine.

These keys are **public by design**. They must never sign a distributed build;
a release build must supply its own key material outside the repository.

*Enforced by:* README warning, `tools/verify-ipc-signing` refuses to run against
a release keystore path.

## D5 — Loopback bind only, fail closed
**ACCEPTED.** The listener may bind `127.0.0.1` or `::1` and nothing else.
`0.0.0.0`, `::`, any LAN address, and any hostname that resolves off-loopback
are rejected before the socket is created. Rejection is fatal to server start,
not a warning.

*Enforced by:* `BindPolicy`, `BindPolicyTest`, `tools/test-policy` (manifest has
no `INTERNET`-bound export surface).

## D6 — Bind `0.0.0.0` so desktop clients can connect directly
**REJECTED.** It turns every phone running Grom into a LAN service with one
bearer token as the only control. Conflicts with D5 and with the threat model in
S1. Remote access is a separate future design (pairing, per-device keys), not a
bind-address flag.

## D7 — HTTP/1.1 on a raw socket
**ACCEPTED.** The loopback API is HTTP/1.1 served by a small parser over
`ServerSocket`. Requests are bounded: max 8 concurrent connections, max 64 KiB
body, 5 s idle timeout. Anything larger is rejected with `413`/`431`.

## D8 — Bearer token, 256-bit, constant-time compare
**ACCEPTED.** The token is 32 random bytes, base64url without padding. It is
stored in app-private storage and compared in constant time. Tokens are never
logged; the audit log stores a short fingerprint (first 8 hex chars of
SHA-256) when it must refer to one.

## D9 — Health is unauthenticated; everything else is authenticated
**ACCEPTED.** `GET /grom/v1/health` answers on loopback without a token so a
supervisor or a local launcher can probe liveness. It exposes no secrets.
Every other endpoint requires `Authorization: Bearer <token>`.

## D10 — Append-only hash-chained audit log
**ACCEPTED.** Every authenticated mutating request appends an entry
`{seq, ts, actor, action, detail, prev, hash}` where
`hash = SHA-256(domain || seq || ts || actor || action || detail || prev)` and
`prev` is the previous entry's hash (`0…0` for genesis). Verification replays the
chain. Truncation or edit is detectable.

## D11 — Secrets reach the agent over stdin, never argv or env
**ACCEPTED.** Anything sensitive (token, future signing material) is written to
the child's stdin as a single JSON line and then the pipe is closed. `ps` on
Android does not show it; `/proc/<pid>/environ` does not contain it.

*Enforced by:* `AgentConfigTest`, `tools/test-agent`.

## D12 — Supervised agent with a health handshake
**ACCEPTED.** The agent process must emit `GROM_READY <pid>` on stdout within
`startTimeoutMs` (default 10 000). Until then the agent is `STARTING`. A process
that dies before the handshake counts as a crash.

## D13 — Quarantine after three crashes, cleared only by a human
**ACCEPTED.** Three crashes inside a rolling 10-minute window move the agent to
`QUARANTINED`. The supervisor stops restarting it. Quarantine clears only on an
explicit user action (app UI or `POST /grom/v1/agent/reset` with a token), never
on a timer.

## D14 — Boot restart is opt-in and persistent
**ACCEPTED.** `RECEIVE_BOOT_COMPLETED` is honoured only when the user enabled
"start on boot". The flag lives in app preferences. Quarantine survives reboot:
a quarantined agent does not restart at boot.

## D15 — IPC is signature-gated twice
**ACCEPTED.** Layer 1: the service is protected by
`app.grom.sdk.ipc.BIND_GROMSERVER` with `protectionLevel="signature"`.
Layer 2: `onBind` compares the caller UID's signatures with Grom's own via
`PackageManager.checkSignatures` and returns `null` on mismatch. A foreign
signature gets no Binder at all.

## D16 — No outbound network, no telemetry
**ACCEPTED.** Grom does not initiate connections to the internet. No analytics,
no crash reporting, no update check. Permissions are limited to what the local
service needs.

## D17 — Every third-party component is documented and gated
**ACCEPTED.** `third_party/THIRD_PARTY.md` lists each component, version,
licence and why it is present. `tools/check-third-party` fails when the document
and the build disagree in either direction.

## D18 — Apache-2.0, SPDX headers
**ACCEPTED.** Repository licence is Apache-2.0. Each source file carries
`SPDX-License-Identifier: Apache-2.0`.

## D19 — Per-request capability tokens (scoped grants)
**DEFERRED.** F1 has one bearer token with one scope. Scoped grants, expiry and
rotation-with-overlap belong to F2; adding them now would widen the attack
surface without a consumer.

## D20 — Keystore-wrapped token storage
**DEFERRED.** F1 stores the token in app-private storage (`0600` semantics by
directory permissions). Wrapping it with the Android Keystore is worthwhile but
buys little while the same UID can read the process memory anyway. Revisit with
the F2 threat model.

## D21 — Foreground service type `specialUse`, server role only
**ACCEPTED.** The server role runs as a foreground service with
`foregroundServiceType="specialUse"` and the required `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`
property. The peripheral role does not start it.

## D22 — Token rotation is explicit
**ACCEPTED.** The token persists across restarts so clients are not broken on
every launch. `POST /grom/v1/token/rotate` issues a new token and invalidates the
old one atomically. Rotation is itself audited.

## D23 — Fixed port, user-overridable
**ACCEPTED.** Default port `47001` on `127.0.0.1`. The user may change it in
settings; the bind policy is unchanged by a port change.

## D24 — Agent state lives in app-private storage
**ACCEPTED, revised by D34.** Expected layout:

```
<files>/node/libnode.so        the runtime (exec-only)   <- moved by D34
<files>/node/grom-agent.js     the agent entry point
```

When either file is missing the server starts in `MISSING_RUNTIME`, serves
health with `"runtime":"missing"`, and refuses agent endpoints with `503`.
That is a truthful state, not an error to hide.

**Revision (D34):** the *executable* cannot live here — Android denies
`execve()` of app-private files to apps targeting API 29+, and Grom targets 36.
The binary is now launched from `ApplicationInfo.nativeLibraryDir`; only the
script stays under `<files>/node`. The rest of D24 stands.

## D25 — Readiness is a stdout line, not a port probe
**ACCEPTED.** The agent writes `GROM_READY <pid>` when it is able to serve.
Probing a port would race with the agent's own bind and cannot distinguish
"listening" from "ready".

## D26 — Logs redact secrets
**ACCEPTED.** The token and any `Authorization` header value are replaced by
`«redacted»` before logging or auditing. A unit test asserts this.

## D27 — Audit log bounds
**ACCEPTED.** The audit file rotates at 4 MiB into `audit.log.1`, keeping one
generation. Rotation records the last hash of the previous segment so the chain
stays verifiable across files.

## D28 — Genesis and chain identity
**ACCEPTED.** `prev` of the first entry is 64 zeros. The hash domain string is
`grom.audit.v1`. Changing either is a breaking format change.

## D29 — API version is an integer, independent of app version
**ACCEPTED.** `GET /grom/v1/health` returns `api: 1`. `IGromServer.apiVersion()`
returns `1`. App version is `versionName`; they move independently.

*Amended (0.13.1):* the Binder value has **one source** —
`GromClient.API_VERSION` — and `ServerRuntime.apiVersion()` returns that
constant instead of a literal. The literal drifted twice: it answered `3` while
the contract said 5, then `7` while it said 8 (which is what `doctorJson()`
shipped as). A client gating on `>= N` cannot distinguish "the server is old"
from "the server forgot to bump", so the number must not live in two files.
`tools/test-policy` 48 pins the rule, and S4 §13 now names the API 8 value the
contract had omitted.

*Enforced by:* `tools/test-policy` 48, `GromClientContractTest`.

## D30 — Policy logic is JVM-testable, no Robolectric
**ACCEPTED.** Bind policy, token, audit chain, supervisor state machine, health
gate, redaction and agent config are plain Kotlin with no Android imports.
Android classes are confined to the service, the activity and the process
launcher, which are thin.

*Enforced by:* `app/src/test` compiles and runs on the JVM with no emulator.

## D31 — F1 ships only when the three blockers are closed
**ACCEPTED.** The walking skeleton is useful but not "working". F1 is complete
only when (a) `libnode.so` exists for arm64, (b) Grom has run on a real device
through a boot cycle and a crash cycle, and (c) Q8 (`node:sqlite` on aarch64) is
answered. Until then the README and the UI both say `MISSING_RUNTIME`.

## D32 — The agent announces a private control port on stdout
**ACCEPTED.** `GROM_READY <pid>` (S3-R011) is unchanged. Immediately after it,
the agent prints a second, additive line:

```
GROM_AGENT_READY <pid> <port>
```

The port is an ephemeral `127.0.0.1` listener owned by the agent; the `--port`
argument still belongs to the Kotlin HTTP facade and is never bound by the
agent. The `<pid>` must equal the child the supervisor spawned, exactly like
S3-R013, or the line is treated as a crash. An unknown line would otherwise be
discarded by `HealthGate`, so the extension cannot break older supervisors.

*Why not a second fixed port:* a fixed port collides with other apps and cannot
be inferred from the facade port. *Why not a unix socket:* it needs a path,
which would have to appear in argv or in the runtime directory, and the
ephemeral port needs neither.

*Enforced by:* `AgentChannelTest`, `tools/test-agent-runtime`.

## D33 — `exec` is proxied, never synthesized
**ACCEPTED.** `POST /grom/v1/agent/exec` forwards the request to the agent and
returns the agent's status and body unchanged. If the agent cannot be reached
the answer is `502 AGENT_UNAVAILABLE`; if it has not announced a control port
the answer is `503 AGENT_NOT_READY`. The server never returns `{"ok":true}` for
an op it did not execute, and a `503 STORAGE_UNAVAILABLE` from the agent reaches
the caller as `503`.

*Enforced by:* `RouterTest` (status passthrough), `AgentClientTest`,
`ServerRuntime.exec`.

## D34 — The executable lives in the APK native library dir, not in files/
**ACCEPTED.** The agent is launched as:

```
<ApplicationInfo.nativeLibraryDir>/libnode.so     executable, packaged in jniLibs
<files>/grom/node/grom-agent.js                   data, read by Node
```

with `jniLibs.useLegacyPackaging = true` in `build.gradle.kts` (AGP's
supported way to get `extractNativeLibs="true"`) and `LD_LIBRARY_PATH`
set to the same directory when the runtime is dynamically linked.

*Why:* Android denies `execve()` of files in app-private storage for apps
targeting API 29+; Grom targets 36. D24's `<files>/node/libnode.so` could
therefore never be executed on a supported device, however valid the ELF was.
JavaScript is data, so it stays in app storage. `AssetRuntime`/`RuntimeInstaller`
remain for the operator path that ships a binary under `assets/`, but the native
library dir wins whenever it holds one.

*Consequence for packaging:* dependencies must be co-located and named
`lib*.so` — Termux SONAMEs such as `libssl.so.3` are renamed and their
`DT_NEEDED`/`DT_SONAME` strings rewritten in place, which is why the runtime is
assembled by `scripts/fetch-node-android.sh` rather than copied by hand.

*Enforced by:* `AgentLauncherTest` (paths, `LD_LIBRARY_PATH`), lint,
`scripts/fetch-node-android.sh --verify`.

## D35 — The runtime is pinned, vendored and verified by execution
**ACCEPTED.** `scripts/fetch-node-android.sh` assembles the arm64 runtime from
pinned bionic packages (Node v24.23.0 LTS and its libraries), checks a SHA-256
for every archive, and treats the build as successful only after the binary
**runs** — version, a `node:sqlite` round trip (Q8), and the agent suite.

*Why not cross-compile here:* this host is aarch64 with an x86_64-only NDK and
no Docker; a full V8 build would also need RAM this environment does not have.
Not compiling is not the same as not knowing: the vendored binary is the same
bionic/arm64 target, and executing it through `/system/bin/linker64` answers the
only question that mattered — does Node, including `node:sqlite`, run where the
phone will run it.

*Why not commit it:* ~91 MB of binaries in an Apache-2.0 repository defeats
auditability, and a runtime must stay an explicit operator action (S1-R003).

*Enforced by:* `scripts/fetch-node-android.sh --verify`, `docs/RUNTIME.md`.

## D36 — The operator surface is monochrome, with an explicit light/dark choice
**ACCEPTED.** The app has two palettes: white ground / black ink and black
ground / white ink. There is no brand accent; colour is reserved for state
(green positive, red negative) so "running" and "runtime missing" are readable
without reading. Cards are near-flat surfaces with hairline borders, labels are
tracked uppercase, and the status is the largest type on the screen — the
zen.com-style minimalism the operator asked for, applied to a server console.

The mode is `Auto` (follow the system), `Light`, or `Dark`, stored with the other
non-secret preferences; the app never flips it on its own. The window, status
bar and navigation bar are painted from the same palette, and the app icon is
the same mark in both modes.

*Enforced by:* `GromTheme`, `:app:lint`, and the `values/` + `values-night/`
resource pair.

## D37 — The update check is operator-initiated and reads only the release feed
**ACCEPTED.** "Check now" performs exactly one HTTPS GET to
`https://api.github.com/repos/sveatoken/grom/releases/latest`. No account, no
identifier, no token, no background job, no analytics. The response is parsed by
Grom's own JSON reader (D3), the version is compared numerically against
`BuildConfig.VERSION_NAME` (flavour suffix stripped), and the result is one of:
newer release, current, or failure. A failure is shown as a failure.

A newer release is opened in the browser — either the flavour-matching APK asset
or the release page. Grom never downloads or installs an APK itself. This
amends S1-R003 and adds S1-R033; it is why `tools/test-policy` permits exactly
one absolute URL, in `UpdateChecker.kt`, and fails if any other source grows one.

*Enforced by:* `JsonParserTest`, `UpdateCheckerTest`, `tools/test-policy` (17).

## D38 — Release APKs bundle the runtime and are verified before publishing
**ACCEPTED.** `.github/workflows/release.yml` runs on a `v*` tag: it assembles
the pinned arm64 runtime, installs it into `jniLibs`, builds both role flavours,
and verifies each APK contains `lib/arm64-v8a/libnode.so` and
`assets/node/grom-agent.js` and passes `apksigner verify` before attaching it to
the GitHub release with a `SHA256SUMS` file. The release is the same document
the in-app update check reads, so tagging is the whole update mechanism.

Release builds use the committed test key (D4) until a production key exists;
the release notes and README say so. A public release signed with a test key is
installable and updatable, but it does not establish publisher identity.

*Enforced by:* `.github/workflows/release.yml`, `scripts/build-node-android.sh
--verify`.

## D39 — The public data plane is separate from the loopback control plane
**ACCEPTED.** The server keeps two listeners with two independent policies. The
control plane (`/grom/v1/*`) is unchanged: loopback only, bearer-token
authenticated, and fatal to start when it cannot bind (D5). The data plane
(`/v1/*`) is the super server: separately enabled, separately bound, separately
authenticated, default port `47002`, and its refusal or failure is reported in
status without stopping the control plane or the agent. The two planes share the
process, the audit chain and the supervised agent, and nothing else. Data-plane
code lives under `superserver/`; the control-plane HTTP code does not import it,
and the only wiring is in `ServerRuntime` and the app's access card.

*Why not extend the existing listener:* one listener means one bind policy and
one credential, so enabling remote access would silently widen the control plane
and its token. Two planes keep the default safe and make the risky mode a
separate, explicit decision.

*Enforced by:* `SuperServerIntegrationTest`, `tools/test-policy` (6, 22),
`ServerRuntime`.

## D40 — Super-server configuration is atomic, validated, and secret-free
**ACCEPTED.** `<files>/grom/super-server.json` is written to a temporary file,
hardened to owner-only permissions, then renamed over the previous file, so a
crash never leaves half a policy. Loading is bounded at 64 KiB; an oversized,
unreadable or non-object file falls back to the safe defaults with a reported
`lastError`, never to a listener. The file holds a PBKDF2 hash and Ed25519
public keys, so it contains no usable credential — except the backend key, which
is sealed (D44). `SuperServerConfig.validate(controlPort)` runs before a socket
exists and refuses with a stable code; the server never "starts anyway" on a
configuration it could not honour.

*Enforced by:* `SuperServerConfigStore`, `SuperServerConfig`,
`SuperServerHost.startLocked`, `tools/test-policy` (18, 21).

## D41 — A non-loopback bind requires a credential; PUBLIC requires an acknowledgement
**ACCEPTED.** The data plane has three bind modes. `LOOPBACK` is `127.0.0.1` and
the default. `LAN` resolves the current site-local IPv4 address, preferring a
private address and never selecting loopback, wildcard or link-local; no usable
address is `NO_LAN_ADDRESS`, not a fallback. `PUBLIC` is `0.0.0.0` and is
refused unless `acknowledgePublicBind` is true. Any non-loopback mode is refused
without a password hash or an enabled key (`CREDENTIAL_REQUIRED`). The hostname
is never resolved and a bind failure is reported, never retried on another
address.

*Why the acknowledgement:* the wildcard means every interface, including any the
operator did not think about. A boolean in the file that the app sets only when
the operator cycles to *all interfaces* makes the decision deliberate and
auditable.

*Enforced by:* `SuperBindPolicy`, `SuperServerConfig.validate`,
`SuperServerHost`, `tools/test-policy` (6, 18).

## D42 — Password sessions and Ed25519 request signatures are the two credentials
**ACCEPTED.** Both mechanisms are supported and the mode selects which are live:
`PASSWORD`, `KEY`, or `BOTH` (the default). A password is verified against
`pbkdf2-sha256$iterations$salt$hash` (PBKDF2-HMAC-SHA256, 16-byte salt, 150000
iterations, 32-byte key) in constant time, then exchanged for a session token of
32 random bytes, base64url, stored only as its SHA-256 digest, 12 h TTL and at
most 16 live sessions. A signed request instead carries `X-Grom-Key`,
`X-Grom-Timestamp`, `X-Grom-Nonce` and `X-Grom-Signature` over the exact
six-line `grom-ed25519-v1` canonical string; timestamps are accepted within
±300 s and a nonce is remembered only after the signature verifies, so replays
are rejected without letting an unauthenticated caller fill the cache. Failures
are uniform: the wire answer is one `401 UNAUTHORIZED`.

*Why two:* a human-run client can type a password once and keep a short-lived
session; a machine client can avoid putting any reusable secret on the wire,
which matters when the traffic crosses a proxy the operator does not control.
Neither mechanism is enough on its own for both consumers.

*Enforced by:* `Ed25519Test`, `PasswordHashTest`, `RequestSignerTest`,
`SessionStoreTest`, `RateLimiterTest`, `tools/test-policy` (19, 20).

## D43 — Lightning is an adapter, never a custody layer
**ACCEPTED.** Grom holds no wallet keys, signs no payments, computes no balance
and matches no orders. The `lightning` plugin forwards an operator-configured
backend's answer, in integer millisatoshis, and every failure is explicit: an
unimplemented capability is `501 NOT_SUPPORTED` naming it, an unconfigured
backend is `503 LIGHTNING_UNCONFIGURED`, an unreachable one is `503
LIGHTNING_UNAVAILABLE`. A balance is either measured or absent; there is no
default, no cached zero and no optimistic pending. This narrows S1-R002 for the
data plane without repealing it: money vocabulary is confined to the adapter,
and `tools/test-policy` fails if it appears elsewhere in server code.

*Why an adapter:* custody is a different product with different liabilities.
An operator who already runs a wallet should be able to reuse it; an operator
who does not should not accidentally acquire one.

*Enforced by:* `LightningBackend`, `LightningPluginTest`, `LnbitsBackendTest`,
`tools/test-policy` (10).

## D44 — The backend credential is sealed by the Android Keystore
**ACCEPTED.** The LNbits API key is the only secret Grom stores that is valuable
to an attacker off the device: it grants spend on a service Grom does not own.
It is encrypted with AES-256-GCM
under a non-exportable Android Keystore key (alias `grom-super-secrets`) and
stored only as base64 of `version || ivLength || iv || ciphertext+tag`. The
plaintext exists in memory while a backend object lives and in the `X-Api-Key`
header; it never appears in the file, the status document, the audit log, a URL
or an exception message. A keystore key that was rotated or deleted makes the
sealed value unreadable, which is reported as an unconfigured backend, not a
crash and not a plaintext fallback.

*Why not the control token (D20):* the control token is checked by the same
process that could read it anyway, so wrapping it buys little. A remote
backend credential is different — it is useful to an attacker off the device.

*Enforced by:* `SecretBox`, `AndroidKeystoreSecretBox`,
`SuperServerHost.buildBackend`, `tools/test-policy` (21).

## D45 — The agent is exposed as a plugin, not as a second raw port
**ACCEPTED.** The supervised agent stays loopback-only and token-authenticated.
The data plane reaches it through the `agent` plugin, which relays a whitelisted
op to the control-plane `exec` path and returns the agent's own status and body
unchanged. An unknown op is `400 UNKNOWN_OP`; an agent failure passes its status
and code through; an unreachable agent is `502 AGENT_UNAVAILABLE`; a non-JSON
reply is `502 AGENT_PROTOCOL_ERROR`. The plugin never synthesises `ok` and never
widens the whitelist, which remains `ping`, `echo`, `status`, `kv.get`, `kv.put`.

*Why:* a second raw port would need its own authentication, its own bounds and
its own audit, and would expose the agent's protocol instead of a stable API.

*Enforced by:* `AgentPlugin`, `ServerRuntime.exec`, `SuperServerIntegrationTest`.

## D46 — Server events use SSE, not WebSocket
**ACCEPTED.** `GET /v1/events` is a server-sent-events stream over the existing
HTTP/1.1 parser and worker pool. It opens with `retry: 5000` and a `hello`
event, emits `: ping` when no event was written for 15 s, ends with `bye`, and
lives at most 30 minutes.
Each subscriber owns a 32-frame bounded queue: a slow reader loses events, and
that loss is counted, rather than blocking the publisher or growing the heap.

*Why not WebSocket:* the traffic is one-way, and SSE needs no upgrade handshake,
no framing library and no second authentication path. It also passes unchanged
through the TLS terminators and tunnels an operator is told to use (D47).

*Enforced by:* `EventBus`, `SuperRouter.eventStream`,
`SuperServerIntegrationTest`.

## D47 — TLS is terminated outside the process
**ACCEPTED.** Grom contains no TLS server, no certificate storage and no
certificate rotation. The data plane speaks plain HTTP on its bound address; an
operator exposing it off loopback must put a TLS terminator (Caddy, nginx) or an
encrypted tunnel (WireGuard, Tailscale, SSH) in front. The app warns when
`PUBLIC` is selected, and `docs/SUPER-SERVER.md` states what is visible on the
wire without one: password logins in clear text, request and response bodies in
clear text, and Ed25519 signatures that reveal no key and cannot be replayed.

*Why:* certificate lifecycle, renewal and hostname validation are a product of
their own, and doing them badly is worse than delegating them. It also keeps D3
true — no TLS library is added to the APK.

*Enforced by:* `SuperServerConfig` (no TLS fields), the access-card warning in
`GromActivity`, `docs/SUPER-SERVER.md`, `tools/test-policy` (16).

## D48 — Outbound connections only to an operator-configured plugin backend
**ACCEPTED.** Grom initiates no connection of its own except the update check
(D37). A Lightning backend is the second exception, and it is narrow: the URL is
supplied by the operator at runtime, never compiled in; it must start with
`https://` (`INSECURE_BACKEND_URL`); redirects are not followed; the transport
refuses every scheme except `http` and `https`, and the configuration accepts
only `https`; responses are capped at 64 KiB; timeouts are bounded;
and the API key travels only in the `X-Api-Key` header. `tools/test-policy`
permits exactly one absolute URL in server code — the update feed — and fails on
any other. This narrows S1-R003 and S1-R028 for the data plane.

*Why:* the alternative is either no Lightning integration or a compiled-in
endpoint, and a compiled endpoint cannot be audited by the operator who is
supposed to control where their money traffic goes.

*Enforced by:* `HttpJsonClient`, `LnbitsBackend`,
`SuperServerConfig.validate`, `tools/test-policy` (17).

## D49 — The download page is static, and release assets have stable names
**ACCEPTED.** Distribution gets one human address:
`https://sveatoken.github.io/grom/`. It is plain HTML, CSS and one small script
deployed by GitHub Pages from `web/`; there is no build step, no framework, no
third-party script, no cookie and no analytics. The page has exactly one
optional network call — the public releases API — used to show the current
version and to point the primary button at the exact asset. With JavaScript
off, rate-limited or offline, the button still works because it is an ordinary
link to `releases/latest/download/grom-server29.apk`.

For that link to survive version bumps, release assets are published under
**version-free names**, `grom-server29.apk` and `grom-peripheral26.apk`; the
version lives in the release tag, the release title and the app's own build.
The in-app update checker selects assets by the role substring, so the stable
names are compatible with it (D37).

*Why:* the previous names embedded the version (`grom-0.3.0-server29.apk`),
which makes any permanent download URL impossible. A stable name is the only
way to give a non-technical person one link that keeps working.

*Enforced by:* `.github/workflows/release.yml` (asset naming),
`.github/workflows/pages.yml` (deployment), `tools/check-site` (static,
dependency-free, stable links), `docs/DOWNLOAD.md`.

## D50 — Referral identity is local-only and never leaves the device
**ACCEPTED.** An invite code is a random local identifier, not an account. It
is drawn from a Crockford base32 alphabet (no `I`, `L`, `O` or `U`), generated
once with `SecureRandom`, stored in app-private preferences, and never
transmitted. Entering a friend's code stores it locally and is reported as
exactly that: Grom has no registry, so it cannot confirm that a code exists, and
the dialog says so. The copy/share counter counts actions started on this
device, not people reached.

Where the record is visible: the loopback control plane (`/grom/v1/status`,
`IGromServer.statusJson`) and the **authenticated** `GET /v1/status` of the
super server, under `referral`. The unauthenticated `GET /v1/health` never
carries it — that endpoint is reachable by anyone who can reach the bound
address, and D39 keeps device facts on the control plane.

The share link itself is a `res/values/strings.xml` template
(`invite_link`), not a compiled-in URL in Kotlin, so the "one absolute URL in
server code" rule of D48 and `tools/test-policy` (17) is unchanged.

*Why:* a referral program that reports installs would give Grom its first
device identifier and its first mandatory outbound call. Both contradict S1,
D37 and D48. A local code still lets people share a link and paste a code
without turning the app into a tracking client.

*Enforced by:* `InviteCode`, `ReferralStore`, `GromActivity` (Invite & Earn),
`SuperServerHost.status`, `SuperRouter` (`/v1/health` has no referral block),
`tools/test-policy` (17) and `tools/check-site`.

## D51 — Rewards are "coming soon", never implied and never simulated
**ACCEPTED.** The app shows a fixed badge, **"Crypto rewards — coming soon"**,
and one sentence stating that nothing is paid today. There is no balance, no
pending amount, no estimate, no leaderboard, no count of "people you invited"
(which Grom cannot know) and no placeholder transaction. The rewards state is
the literal string `coming_soon` in the status payload.

*Why:* the moment a UI renders an amount that no system owes, the app is lying.
This project's rule is that a status is either measured or absent (D31, D33).

*Enforced by:* `ReferralStore.REWARDS_COMING_SOON`, the Invite card in
`GromActivity`, the rewards block on the download page, `tools/check-site`.

## D52 — npub and relays are reference configuration; Grom dials no relay
**ACCEPTED.** `SuperServerConfig` gains `npub`, `relays` and `remoteBridge`.
They exist so an external VPS bridge (for example a Mostro fork) can read the
operator's Nostr public key and relay list from the authenticated
`GET /v1/status` (and from the app's *Copy config* action) while Grom stays the
local control point.

The boundary is absolute: none of these fields causes a network connection,
a signature or a tunnel. `npub` is validated as a NIP-19 bech32 key with a
32-byte payload (or a 64-character hex key normalised to bech32); an `nsec1…`
secret is rejected because Grom never holds a Nostr private key. `relays` is a
list of at most 8 `ws://`/`wss://` URLs; a plaintext `ws://` is accepted only
because it may be a local relay, and the UI says so. `remoteBridge` is a
label/description (80/240 chars) and cannot contain a key, password, API key or
bearer token.

Per Q1/verified operation: the tunnel is the operator's (SSH, WireGuard,
Tailscale) and is initiated from the device. Grom does not start it. Per Q4:
LNbits stays the only Lightning adapter inside Grom; LND/CLN/NWC stay on the
VPS. `peripheral26` is unchanged.

*Why:* the alternative — a relay client and a tunnel supervisor inside the app —
would add an outbound network surface and a second set of credentials to a
server whose whole value is that it does one thing honestly. A reference list
gives the bridge what it needs without any of that.

*Enforced by:* `Nip19`, `RelayUrl`, `RemoteBridgeHint`, `SuperServerConfig.
validate` (`BAD_NPUB`, `BAD_RELAY`, `TOO_MANY_RELAYS`, `BAD_REMOTE_BRIDGE`),
`tools/test-policy` (23).

## D53 — status and "Copy config" are allow-lists, never a serialised config
**ACCEPTED.** The reference block in status is built by `SuperStatusDocument`,
and the hand-off document by `ConfigExport`. Both name every field they emit;
neither serialises `SuperServerConfig`. The export carries `npub`, `relays`,
`remoteBridge`, the data-plane shape and the Lightning backend's location and
measured health. It never carries `passwordHash`, public key material, the
sealed backend key, session tokens or audit records.

`lightningHealth.reachable` is `null` until the adapter has actually been
probed. `status()` does not call the backend, so a poll cannot turn "configured"
into "healthy", and an unreachable backend cannot make the status call slow.

*Why:* a "copy my config" button that serialises the object is one field away
from pasting a password hash into a chat window. An allow-list makes a future
field safe by default.

*Enforced by:* `ConfigExportTest` (sentinel secrets), `SuperStatusDocumentTest`,
`LightningPluginTest`, `tools/test-policy` (24).

## D54 — a reference-only change does not restart the listener
**ACCEPTED.** `SuperServerHost.reload()` compares the loaded config with the
running one via `sameRuntimePolicy`, which nulls only `npub`, `relays` and
`remoteBridge`. When nothing else changed, it updates the in-memory config and
appends `super.reload.reference`; sessions and SSE streams survive. Any other
change rebuilds the whole plane, as before, and invalidates sessions.

The `agent` plugin's `status` reads the reference block through a callback at
call time, so it sees the new values without a registry rebuild.

*Why:* editing a relay URL should not log out a paired client or drop an event
stream. The distinction is safe because those three fields are read by no
listener, no authenticator and no rate limiter.

*Enforced by:* `SuperServerConfigTest.sameRuntimePolicyIgnoresOnlyReferenceFields`,
`AgentPluginTest`, `SuperServerHost.reload`.


## D55 — the server engine is an embeddable library; `app` is a host
**ACCEPTED.** Every server package moved from `app/` to a new `:engine` Android
library (`app.grom.engine`): supervisor, control plane, data plane, audit chain,
secret store, project registry and SSH bridge. `:sdk` (AIDL + `GromClient`) is
its `api` dependency. `app/` keeps only the operator surface, the two role
flavours and the Node runtime binaries.

The engine manifest declares `GromService` with `exported="false"` and no IPC
permission: an embedded server is private to its host. The standalone
`server29` flavour replaces that declaration (`tools:node="replace"`) with the
public, `signature`-gated one. The per-transaction signature check is unchanged
and applies in both cases.

A host uses `GromEmbed`:
`recordConsent` → `start(options)` → `newClient` (Target.EMBEDDED). The engine
never starts itself: a persistent server is a visible operator decision, and
`start` refuses without recorded consent. `start` reports that the launch was
*requested*, never that the agent is ready.

*Why:* "install my app and the phone becomes a server" cannot be built by adding
an SDK to a separate app. It requires the engine in the host's own UID, where
`requireSameSigner()` is satisfied by construction and no second installation
exists. Extracting the library is mechanical; the security boundary is not
weakened because the host is the server.

*Cost, stated plainly:* the host's UID can read every Grom file (token, audit,
sealed SSH credentials). Embedding is for hosts that are the same trust domain
as the server. Anything else must use the standalone app.

*Enforced by:* merged manifests (`EmbeddedManifest` policy check 25/26),
`GromEmbed` consent gate, `tools/test-policy` 25–26, `docs/EMBEDDING.md`.

## D56 — the dashboard shows measured lamps; everything else is collapsible
**ACCEPTED.** The screen is a header, a hero status with the single Start/Stop
action, a "Now serving" card with four lamps (control plane, data plane, bridge,
project) and collapsible sections for runtime, external servers,
Nostr & Lightning, local projects, public access, update and invite.

The lamp rule is absolute:

| Lamp | Meaning |
|---|---|
| green | a measured positive value (`running`, `reachable`, `alive`, `connected`) |
| red | a measured negative value, or an explicit error |
| grey | not configured / never measured |

`enabled = true` is configuration and can never produce green. Every lamp is
paired with text, and the mapping is a pure function in `DashboardModel`, tested
on the JVM. Section open/closed state is presentation-only, stored in
`GromPrefs`.

> **Amended by D68 and D69:** the collapsible cards and the stored open/closed
> state are gone. Sections now open from a header menu, so there is nothing to
> remember; `GromPrefs.sectionOpen`/`setSectionOpen` were removed with the last
> two cards. The lamp rule above is unchanged and is what still matters here.

*Why:* a dashboard that turns green because a flag is set is worse than no
dashboard. The projection being pure means the rule has tests instead of
screenshots.

*Enforced by:* `DashboardModelTest` (every lamp mapping), `SshTunnelManagerTest`
(measured bridge state), `LightningPluginTest` (no green before a probe).

## D57 — projects register themselves and liveness is derived
**ACCEPTED.** An embedded host may register a project
(`id`, `title`, `version`, `package`, `capabilities`). The record lives in
`files/grom/projects.json` and is written atomically, owner-only, with a size
cap. A project is `alive` only while its last heartbeat is at most 90 seconds
old; afterwards it is `stale`.

The caller supplies no `state`: `state` is computed at read time and is not
persisted as a claim. Registration is not evidence that a process is running.
At most 8 projects are kept; ids follow the plugin-id shape, titles are at most
64 characters and capabilities at most 12 short names. The file contains no
secret.

*Why:* a registry that trusts a `"running": true` field would be trivial to
fake and would make the dashboard lie. A heartbeat has a cost — the host must
keep announcing — which is exactly the property we want to measure.

*Enforced by:* `ProjectRegistryTest`, `ProjectRegistry`, `tools/test-policy`.

## D58 — the SSH bridge is a client that can only forward one port
**ACCEPTED.** Grom opens a reverse SSH session to an operator-saved target and
requests one `tcpip-forward` from that host to the local data plane. It is the
only outbound TCP client in the engine besides the loopback agent client and
the Lightning adapter.

Hard rules:

* **TOFU pinning.** A target with no pin is refused; the attempt reports the
  observed `SHA256:` fingerprint. The operator confirms; the pin is stored. A
  changed key is `HOST_KEY_MISMATCH`, never "accept anyway". A caller-supplied
  trust value cannot override an existing pin. Changing host or port drops the
  pin.
* **No shell.** No shell, exec, subsystem, agent or X11 channel is ever opened.
  `SshForwardingPolicy` additionally accepts a `forwarded-tcpip` channel only
  for loopback on the data-plane port, so even a hostile server cannot reach
  another service on the phone.
* **Sealed secrets.** Password or private key is stored only as
  `AndroidKeystoreSecretBox` ciphertext. Plaintext exists only for the duration
  of a connect and never reaches a log, audit record or status document.
* **Measured state.** `connected` only after the server acknowledged the
  forward. A stopped data plane is `DATA_PLANE_NOT_RUNNING`. At most 2 active
  tunnels, 8 saved targets, 15 s connect/auth timeouts.
* **Explicit action only.** A tunnel is opened by an operator tap in the UI;
  there is no auto-connect and no background retry.

This amends S1-R003: outbound connections are still limited to the update feed,
the operator-configured Lightning backend and now the operator-saved SSH
targets.

*Why:* a phone behind CGNAT can serve a VPS only if it dials out. Doing that
with a real SSH implementation, a pinned host key and a one-destination filter
is narrower than any VPN or tunnel daemon, and it removes the need for a
second process.

*Enforced by:* `SshTunnelManagerTest` (real MINA server, real forward, bytes
through the tunnel, cap, mismatch), `SshForwardingPolicyTest`,
`SshTargetStoreTest`, `SshKeysTest`, `tools/test-policy` 27–29,
`docs/SSH-BRIDGE.md`.

## D59 — status gains the bridge and projects, but not the operator's addresses
**ACCEPTED.** The authenticated `/v1/status` and the `agent` plugin's `status`
op gain:

* `projects`: id, title, version, capabilities and derived state;
* `bridge`: `configured`, `connected`, `active` and per-tunnel
  `{id, label, state, sinceMs, lastError}`.

`/v1/health` is unchanged and still carries none of this (D39). The SSH host,
username, port and fingerprint are **not** in the server-facing status: they are
configuration of the phone, not information a remote bridge needs. The on-screen
`statusForUi()` includes them because the operator is looking at their own
device.

`ConfigExport` gains `bridge` and `projects` using the same allow-list
discipline as D53. The Lightning lamp can only become green after a real
`health` op; `lightningProbeJson()` is that explicit probe, and it audits the
result.

*Why:* the VPS should know whether the bridge is up and which projects are
alive, not where the phone dials from. Splitting the two views keeps the
outbound credential surface on the device.

*Enforced by:* `ConfigExportTest` (address sentinel), `SshTunnelManagerTest`
(status has no host/user), `SuperStatusDocumentTest`, `DashboardModelTest`.

## D60 — SSH key material is generated on the device and sealed
**ACCEPTED.** Key authentication prefers an Ed25519 pair generated inside the
app. The engine uses the CC0 EdDSA provider, writes the private half as an
unencrypted OpenSSH key blob (`PROTOCOL.key`, cipher `none`) only long enough to
hand it to `SecretBox`, and exposes the public line for
`~/.ssh/authorized_keys`. An operator may instead paste an existing
OpenSSH/PEM key; it is validated by parsing it and then sealed the same way.

Both generated and imported keys travel through one loader
(`SshKeys.keyPairFromPrivateText`), so there is one failure mode and one test
surface. The OpenSSH blob is never written to disk unsealed and never appears in
a status or export document. Because MINA SSHD's exception peeler references
`javax.management.ReflectionException`, which Android does not ship, the engine
provides a minimal stand-in and narrows lint's `InvalidPackage` suppression to
that reference.

*Why:* requiring a laptop to generate a key is the difference between a feature
an operator uses and one they skip. Generating on-device and sealing immediately
keeps the private key out of every file, backup and bug report.

*Enforced by:* `SshKeysTest` (round-trip through MINA's loader), `SshTargetStoreTest`
(no plaintext on disk), `tools/test-policy` 28.

## D61 — Project key/value access is namespaced by the engine, per project
**ACCEPTED.** Every key written on behalf of a project is stored as
`p:<projectId>:<key>`. The prefix is computed in `ProjectNamespace`, never taken
from the request, and a key that already carries a foreign `p:` prefix is
refused with `PROJECT_KEY_INVALID`. The new API 4 method
`projectExec(projectId, op, argsJson)` is the only project-facing data path: it
accepts `kv.get`/`kv.put` only, requires the project to be registered
(`PROJECT_NOT_REGISTERED`), caps a value at 32 KiB (`VALUE_TOO_LARGE`) and
routes the call through the normal agent whitelist.

Scope, stated plainly in `docs/EMBEDDING.md`: this is an ownership gate on the
API surface, not a sandbox. Applications inside the **same UID** are one trust
domain; a deliberately malicious one could announce another project's id.
Isolation between applications needs separate UIDs or signatures, which is what
the standalone + `signature` model provides (D15, D55).

The SDK was also given what it was missing: `GromProject` (typed registration,
heartbeat, `put`/`get`, `configExport`, `probeLightning`) and a real heartbeat
in `GromEmbed.start`. Before this decision the documentation recommended a
30-second heartbeat that no code implemented.

*Why:* a documented boundary that only a convention does not protect anything,
and hand-built JSON in every host app is both a bug farm and a way to silently
bypass the namespace.

*Enforced by:* `ProjectNamespaceTest`, `GromProjectTest`, `tools/test-policy` 30,
`DashboardModelTest`.

## D62 — "How Grom works" is static, last, and closed by default
**ACCEPTED.** A fourth section at the bottom of the screen explains, in plain
language: what Grom does, why most people need no rented server, and when an
external SSH server helps. The content lives in `HelpModel` + `strings.xml`, is
fixed at three blocks, and reports no state.

> **Amended by D68:** the section has seven blocks. **Amended by D69:** it is
> no longer a card on the page — it opens from the header menu as the last
> entry. The static-content rule and the test below are unchanged.

The test asserts the block count and order, that every string exists, and that
the text contains no URL, no currency, no `balance`, no `payout`, and no uptime
promise. The only honesty claim it is allowed to make is that a down link is
shown as down.

*Why:* an explanation that reads state would be one more place to lie. Keeping
it static lets the gate prove what it promises.

*Enforced by:* `HelpModelTest`.

## D63 — An external Lightning node is a reference, never a client
**ACCEPTED.** `LightningSettings.externalNode` describes a node on the
operator's own server: `kind` (`lnd`/`cln`/`nwc`), a label, and an endpoint hint
of the form `host` or `host:port`. Grom opens no gRPC channel, no NWC
connection and no socket to it; LND, CLN and NWC stay on the VPS (the operator's
Q4 answer).

Validation refuses a kind-less record (`BAD_EXTERNAL_NODE`), a URL-shaped
endpoint, oversized fields, and anything that looks like a secret — the same
anti-secret rule as the bridge hint (`nsec1`, PEM, `password=`, `token=`,
`api_key=`, `secret=`).

`endpointHint` never leaves the device: `/v1/status` and `ConfigExport` carry
`kind`, `label` and `configured` only. Changing the reference does not restart
the listener (`sameRuntimePolicy` ignores it, extending D54).

*Why:* the address of the operator's infrastructure is exactly the kind of
detail D59 already keeps off the data plane. Storing a description is useful;
dialling it from a phone would be neither safe nor honest.

*Enforced by:* `ExternalNodeRefTest`, `SuperServerConfigTest`,
`SuperStatusDocumentTest`, `ConfigExportTest` (endpoint sentinel),
`tools/test-policy` 31.

## D64 — Saved SSH servers are unlimited; only live tunnels are capped
**ACCEPTED.** The saved-target count cap was removed. The only bound is the
store's 512 KiB file limit, enforced **at write time** with `SSH_STORE_FULL`:
an over-size write would otherwise make every record unreadable on the next
start, which is silent data loss. `MAX_ACTIVE = 2` stayed until D107, when the
cap was raised to four for an operator with several hosts; the cost it names — a
thread, a socket, an SSH session and a MINA transport per live tunnel — did not
change.

The UI and `sshStatusJson()` show an advisory once more servers are saved than
can be connected (`ssh_advisory`, `EXTRA_SERVERS_IDLE`; four since D107): extra
servers stay idle until the operator connects them, and the screen says so
rather than pretending the limit is storage.

*Why:* the operator asked to stop being told "no" for saving a server, while the
phone still must not be over-committed. Two different limits deserve two
different messages.

*Enforced by:* `SshTargetStoreTest` (no count cap; full store refuses the write
and stays readable), `tools/test-policy`.

## D65 — Telegram alerts are the fourth, and last, compiled host
**ACCEPTED.** Grom may post a short state message to the operator's own chat
through the Telegram Bot API. This amends `S1-R003` with a fourth explicit
outbound case (S1-R038).

The host `https://api.telegram.org` is compiled in because it cannot be
otherwise: the Bot API is one host, not a URL the operator supplies. Every other
property that made D48 acceptable is preserved: the feature is off unless the
operator enables it, the bot token is entered at runtime and never compiled in,
the message body is a fixed string from a table, and delivery is bounded.

`tools/test-policy` check 17 is rewritten to allow exactly two compiled hosts —
the update feed (`UpdateChecker.kt`) and the Bot API (`notify/TelegramNotifier.kt`)
— and to fail if either host appears anywhere else.

*Why not route it through the SSH bridge:* the bridge is a **reverse** tunnel
(`tcpip-forward`); it lets the VPS reach the phone. It does not proxy the
phone's outbound traffic. Using it for alerts would mean adding a SOCKS/proxy
client plus a relay on the VPS — more moving parts, a weaker audit trail, and a
new failure mode. A direct HTTPS POST with a fixed body is smaller and easier to
prove.

*Enforced by:* `tools/test-policy` 17/32, `TelegramNotifierTest`.

## D66 — Delivery is bounded; there is no scheduler and no disk queue
**ACCEPTED.** One message = at most **two** attempts (immediately, then once
after 4 s), an 8 s timeout, a 16-message in-memory queue that drops the oldest,
coalescing of the same event within 10 s, and a hard ceiling of 20 messages per
minute. There is no `Timer`, no `ScheduledExecutorService`, no
`scheduleAtFixedRate`, and no persisted queue to replay after a restart.

A failed delivery is recorded as failed with a stable code and reported as such.
`Send test message` is synchronous and bypasses the queue and the rate limit,
because the operator asked at that moment; it still requires `{"ok":true}`.

*Why:* an alert system that silently retries forever becomes an unbounded
outbound client — exactly what `S1-R003` exists to prevent. Two attempts absorb
a single Wi-Fi hiccup; anything more is a monitoring service, which Grom is not.

*Enforced by:* `TelegramNotifierTest`, `tools/test-policy` 33 (no scheduler
symbol in the notify package).

## D67 — Notification state is measured, sanitised, and never leaves the device whole
**ACCEPTED.** The bot token is stored only as `SecretBox` ciphertext. The chat ID
is not a secret but it identifies the device's owner, so it stays on the phone:
`/v1/status`, the sanitised export and the audit log carry
`{enabled, configured, lastDelivery:{ok, atMs}}` and nothing else.

The lamp follows the same rule as every other lamp (D56): it is green only after
a delivery the provider accepted, red after a rejection, grey before the first
attempt. `configured=true` never turns it green.

The message contains the event text plus an optional stable code and project id.
It never contains the token, the chat ID, an SSH host or user, a fingerprint, a
Lightning URL, an `npub`, a relay, a balance or free-form exception text.

*Why:* one leaking alert would undo the care taken everywhere else — the chat
ID is the identifier an attacker needs to spam the operator, and the SSH host is
the address of their infrastructure.

*Enforced by:* `NotifySettingsStoreTest` (no plaintext on disk),
`NotifyRulesTest` (no `detail` passthrough), `TelegramNotifierTest` (no token in
an error), `ConfigExportTest` (chat-ID sentinel), `tools/test-policy` 24/33.

## D68 — The dashboard keeps only state, Start/Stop and the serving lamps; everything else opens from a header menu
**ACCEPTED.** The page is now: header (wordmark, **Menu**, theme switch), the
status hero with Start/Stop, the "Now serving" card with its four measured
lamps, then — at the very bottom — the invite card and, immediately after it,
the "How Grom works" explanation. Runtime, external servers, Nostr & Lightning,
local projects, Telegram alerts, public access and updates are no longer cards
on the page: they open from a menu in the top-right corner, in that order,
because that is the order in which ignoring them breaks something.

The menu order is data, not layout: `MenuModel.entries(serverRole)` returns the
list and `MenuModelTest` pins it. A build without a server (`peripheral26`)
gets the update entry only, because it has no tunnel, no projects and no
alerts, and listing them would open empty dialogs.

Every section panel is still built once, exactly as before, and kept detached;
opening one reparents it into a dialog. That keeps every `render*` pointing at a
live view, so an opened section is never stale, no card is rebuilt twice, and
the periodic refresh keeps updating an open panel.

The explanation was extended from three blocks to seven (what Grom does, no
rented server, the external SSH booster, Nostr/Lightning, local projects,
Telegram alerts, and the honest limits), and it is open by default on first run
because it now sits below everything else and cannot push the dashboard down.
D62's static-content rule is unchanged: no block reads state.

*Why:* the operator opens the app to see whether the server is up and to start
or stop it. Six collapsed cards between the hero and the invite code made the
things that matter compete with the things that are configured once. Nothing is
removed — only moved behind one tap — and no lamp, secret or gate changes.

*Enforced by:* `MenuModelTest` (order, uniqueness, role split, strings exist),
`HelpModelTest` (block count and order, no address/price/uptime claim),
`tools/run-gates` (lint stays at 0/0, all three JVM suites).

> **Amended by D69:** the invite card and the explanation also moved into the
> menu. The page is now the header, the hero and "Now serving" — nothing else.

## D69 — the page holds nothing but the server; the invite card and the explanation are menu entries
**ACCEPTED.** The invite card and the "How Grom works" explanation are no longer
cards on the page. They are the last two entries of the header menu, in that
order: `MenuModel.KEY_INVITE` then `MenuModel.KEY_HELP`. The page is the header
(wordmark, Menu, theme switch), the status hero with Start/Stop, the "Now
serving" card and the footer version line.

`peripheral26` gets update, invite and help — the invite card and the text exist
in that build, so listing them is not an empty promise.

The collapsible card helper (`sectionCard`/`toggleSection`), the chevron header
(`Views.sectionHeader`) and their presentation preference
(`GromPrefs.sectionOpen`/`setSectionOpen`) are deleted rather than left unused:
every section is now a menu dialog, so "is this card open" has no meaning.

*Why:* the previous increment already moved the configuration into the menu, but
left the invite card and a scroll-length explanation underneath the dashboard.
An operator opening the app still had to scroll past two informational cards to
confirm that the footer — and therefore the screen — had ended. The instruction
was explicit: the main page shows only what matters, and the explanation belongs
in the menu like everything else.

*Cost, stated plainly:* the import from D62's "open on first run" is gone.
Nothing is lost — the explanation is one tap away and is the last entry of the
menu — but a first-time user no longer sees it without opening the menu. The
section cards were also the only place that remembered UI state; that state is
now simply absent.

*Enforced by:* `MenuModelTest` (order ends with `invite`, `help`; both roles;
titles and subtitles exist), `HelpModelTest` (unchanged content rules),
`tools/run-gates` (9/9, lint 0/0).


## D70 — multi-device is a pairing graph, not an account
**ACCEPTED.** There is no cloud account, no directory service, no shared
private key and no escrow. Every device has its **own** Ed25519 identity; the
"one operator" is the set of devices the operator has explicitly paired, held in
a local file on each of them.

A pairing is a mutual relationship, not a login: nothing is registered anywhere,
nothing is recovered from a server, and losing a device does not revoke it
remotely. That cost is the point — Grom stays usable with no account (S1-R004)
and there is no provider that can observe the fleet.

*Why:* an account would make the fleet depend on a service Grom does not own,
and one shared key across ten phones would mean one stolen phone compromises
all of them.

*Enforced by:* `NodeIdentity`/`NodeIdentityStore` (one key per device),
`PeerStore` (the local graph), `FleetServiceTest`, `NodeIdentityStoreTest`.

## D71 — pairing is mutual and explicit, never automatic
**ACCEPTED.** A pairing succeeds only when all of the following hold:

1. the device that shows the code has an **open session** (operator action,
   5-minute TTL, one at a time);
2. the joining device proves possession of its key by signing the
   `grom-pair-hello-v1` transcript, which binds the code hash to its node id;
3. the code hash matches — compared with `MessageDigest.isEqual`, with at most
   5 attempts before the session closes;
4. the operator on the showing device approves **and** chooses a non-empty
   subset of the requested scopes;
5. the joining operator compares the fingerprint on both screens and confirms;
6. the acceptance is signed (`grom-pair-accept-v1`) and verified with the
   showing device's key.

Knowing a code, or a node id, is never sufficient. Nothing is stored before both
confirmations; a rejection or an expiry stores nothing.

*Why:* the alternative — "first device to claim wins" — would let anyone on the
same LAN pair silently with a device whose public API is on.

*Enforced by:* `PairingTest` (signature, code binding, attempts, expiry, self,
forged hello, scope subset), `ClusterRouterTest` (pre-auth route, closed
session), `tools/test-policy` #36.

## D72 — the identity seed is sealed and cannot be recovered
**ACCEPTED.** The 32-byte seed exists only inside `NodeIdentityStore` and only
as Android Keystore ciphertext on disk (`seedSealed`). It is never returned by
any API, never written to status/export/audit and never logged. There is no
escrow and no backup.

A file that fails verification (`nodeId` must equal `Ed25519.keyId(publicKey)`,
and the seed must derive that same public key) is reported as
`IDENTITY_CORRUPT` and is **not** replaced. Recovery is the explicit
`nodeResetIdentityJson("RESET")` action, which mints a new key and forgets every
pairing.

*Why:* silently minting a new identity would break every pairing on every other
device without the operator noticing.

*Enforced by:* `NodeIdentityStoreTest` (tamper, resealed seed, over-size,
reset), `tools/test-policy` #35.

## D73 — peer access is scoped; grants are symmetric in this phase
**ACCEPTED.** Two scopes exist: `status.read` (`GET /v1/status`) and
`config.read` (`GET /v1/config`, the sanitised export). A paired device is a
`Principal.Peer` with exactly the scopes granted during pairing; everything else
— the operator's session, the operator's keys, an unpaired key — is
`Principal.Operator` and keeps the previous behaviour.

In this phase the grant is symmetric: each side grants the other the same set,
and both operators see it before ordering. Revocation is deleting the row and
takes effect on the next request, because the key lookup reads the store live
(no listener restart).

*Why:* an all-or-nothing peer would hand another phone the whole configuration
just to check whether it is alive.

*Enforced by:* `SuperAuthPrincipalTest`, `ClusterRouterTest`
(`status.read` passes, `config.read`/plugins return `403 SCOPE_REQUIRED`),
`tools/test-policy` #37.

## D74 — peer state is measured on request, never scheduled
**ACCEPTED.** A peer row starts at `unknown`. A successful signed
`GET /v1/status` within 90 s of the probe is `alive`; an older success is
`stale`; a failed probe is `unreachable` with a stable code. Pairing itself
never makes a lamp green.

Probes run only when the operator opens the Devices section or taps Refresh
(at most 16 peers per run). The engine schedules no background polling, so a
sleeping phone does not pretend to watch the fleet.

*Why:* "configured" is not "reachable", and a background poll would drain a
battery to produce a status the operator is not looking at.

*Enforced by:* `FleetServiceTest`, `PeerClientTest`, `PeerStoreTest`,
`FleetModelTest`, `tools/test-policy` #34/#37.

## D75 — the peer client is the fifth outbound case
**ACCEPTED.** `S1-R003` gains a fifth case: a signed request to a **paired
device**, at an address the operator typed during pairing and that is stored in
`PeerStore`. No host is compiled in; the client uses the shared `JsonTransport`
and holds no socket symbol of its own. It is never started by Grom — only by an
explicit `peerJoinJson` or `peerRefreshJson`.

This amends the outbound list in S1-R003 and the socket allow-list in
`tools/test-policy` #27 (now `cluster/` would be refused, and #34 asserts it
contains no socket instead). Pairing itself is a short-lived pre-auth surface on
the existing listener, reachable only while a session is open.

*Why:* a fleet that cannot ask another phone whether it is alive is a list, not
a fleet. Restricting the target to the paired, operator-entered address keeps
the "no host compiled in" property that makes the outbound list auditable.

*Enforced by:* `PeerClientTest`, `ClusterRouterTest`, `tools/test-policy`
#17/#27/#34, and `docs/CLUSTER.md` §5.

## D76 — the VPS hub is an operator-run tool, not a Grom service
**ACCEPTED.** Phase C is a small program in `tools/grom-hub`, run by the
operator on their own VPS. It is not shipped in the APK, Grom does not call it,
and no phone function depends on it: if the hub is down, the phones keep
working and only the roster is missing. It polls the documented data plane
through the reverse SSH tunnel the operator already opens, so a phone behind
CGNAT is reachable without a LAN bind and without a public port.

The hub's key is a mode-0600 file owned by a dedicated user, because a VPS has
no Android Keystore. That limitation is stated plainly rather than papered over.

*Why:* a service would need onboarding, updates, an account and a trust decision
about who runs it. A tool is something the operator starts, reads and stops.

*Enforced by:* `docs/HUB.md`, `tools/test-hub`, `tools/test-policy` #41.

## D77 — a one-way scoped grant, not a second pairing
**ACCEPTED.** A reader that only calls in (the hub) is admitted by pasting its
Ed25519 public key under Devices → Trust a key and choosing scopes. The key id is
derived from the key, at least one scope is required, and the stored record has
**no address**: the phone never dials it, and `refresh` skips it rather than
recording a false failure. The caller is a `Principal.Peer` with exactly those
scopes and can never become an operator key.

There is no handshake, no code and no auto-approval: the operator still supplies
the key and picks the scopes by hand. The grant is revocable by removing the row,
which takes effect on the next request.

*Why:* mutual pairing needs a Grom engine on both sides; a hub is not one.
Deriving the id prevents a pasted key from claiming an identity it does not have.

*Enforced by:* `PeerGrantTest`, `PeerClientTest` (no dial for an empty address),
`SuperAuthPrincipalTest`, `tools/test-policy` #40.

## D78 — one forward port per phone; a refused forward is its own failure
**ACCEPTED.** Each SSH target on one host MUST use a distinct
`remoteForwardPort` (one per phone, 41001–41099 by convention). The store
refuses a duplicate with `BAD_FORWARD_PORT_CONFLICT` before writing, and the
tunnel manager reports a server that refuses the forward as
`SSH_FORWARD_REFUSED` rather than `SSH_FAILED`, because the two send the
operator to different places. The hub roster listens on loopback only and
carries no port, address or key.

*Why:* with every target defaulting to 47002, the second phone on a VPS failed
in a way that looked like a network problem — the exact confusion a hub must
not create.

*Enforced by:* `SshTargetStoreTest`, `SshTunnelManagerTest`, `tools/test-hub`,
`tools/test-policy` #38/#39.

## D79 — provisioning is an operator tool outside the APK, and it destroys nothing
**ACCEPTED.** Preparing several phones runs through `tools/grom-provision`,
which drives `adb` from the computer. It is never bundled into the APK, the app
never depends on it, and `adb` is never a runtime requirement of Grom. The tool
may only read a phone, install the APK the operator names, and ask for a battery
exemption; it MUST NOT remove packages, wipe data, restart a phone or terminate
a process, and it MUST talk to adb through an argument list rather than a shell
string. Anything that fails must be reported with a stable code and a hint,
never assumed to have worked.

*Why:* the fastest way to make "install Grom on ten phones" pleasant is also the
fastest way to add a remote wipe primitive to a project that promises it has
none. Installing and exempting are setup; deleting and wiping are the operator's
actions, taken on the phone, with the phone in hand. The tool also keeps the
project's promise that the security model is unchanged by convenience tooling:
it uses the same signed APK and the same public data plane.

*Scope kept out on purpose:* it does not configure the app (no `Public access`,
no SSH targets, no pairing), because those are per-device decisions with their
own UI confirmations, and it emits only `hub.json` — a `fleet.json` needs a LAN
address the computer cannot know.

*Amendment (phase b, D81):* the tool also has a `doctor` command, which reads the
settings an app cannot read — the Doze whitelist, `cmd appops get … 
RUN_ANY_IN_BACKGROUND`, `device_config … max_phantom_processes`,
`settings_enable_monitor_phantom_procs` and `wifi_sleep_policy` — and prints them
with stable finding codes. `--fix` is the only mutating path and is limited to
**two** changes: adding the package to the Doze whitelist, and setting the legacy
`wifi_sleep_policy` **only on API 28 and older**, where it actually has an effect.
It never changes an app-op, never removes a package and never restarts a phone.
Both changes are re-read afterwards, so the report states what the phone now says
rather than what the tool asked for. The self-test enforces this structurally:
every command the tool issues must match a fixed allow-list, so a verb nobody
thought of fails the test instead of passing silently.

*Enforced by:* `tools/test-provision` (96 cases incl. a recorded-invocation
allow-list, the doctor read/fix paths and `VERIFY_FAILED` for an unconfirmed
install), `tools/test-policy` #42.

## D80 — the Doctor is local, on-demand and read-only
**ACCEPTED.** "Why does my phone keep stopping the server?" is answered by a
Doctor section that measures, explains and opens system settings. It MUST NOT
change a system setting, run a shell, ask for root, start a timer or poll in the
background. It measures when the operator opens the section or taps "Measure
again", and at no other time.

Every row is exactly one of three things, and they are never blurred:
*measured* (green or red, from a value Android returned), *notice* (a measured
thing that is neither healthy nor a fault, grey), and *unknown* (this Android did
not answer — grey, and the row says so in words). The verdict MAY be green only
when every check measured `OK`; a report with an unknown row is "partly unknown"
even if nothing is wrong, because a green headline that hides an unmeasured line
is the lie this screen exists to prevent.

*Why:* the app cannot know whether doze, a vendor killer or a flat battery ended
the process, and guessing would make the screen useless exactly when it is
needed. Reporting only what was measured keeps it trustworthy; refusing to be
green while anything is unknown keeps it honest.

*Enforced by:* `DoctorRulesTest` (a "nothing measured is not a pass" case and a
"unknown keeps the verdict from turning green" case), `DoctorModelTest`,
`tools/test-policy` #43/#44/#45.

## D81 — the deeper system facts are read by the operator, over adb
**ACCEPTED.** The Doze whitelist, `device_config max_phantom_processes`,
`settings_enable_monitor_phantom_procs`, app-ops and vendor auto-start lists are
not readable by an ordinary app. The Doctor MUST show the exact commands, offer
to copy them, and MUST NOT run them. `tools/grom-provision doctor` MAY read them
from a computer, because there the operator is already the one holding the cable.

*Why:* the alternative is a permission the platform does not offer, or a shell
that would make Grom a privilege-escalation surface. Showing the command teaches
the operator what the setting does; running it silently would leave them without
that knowledge and with a tool that can change anything.

*Enforced by:* `tools/test-policy` #44 (no shell symbol in `engine/doctor/`),
`tools/test-provision` (the `doctor` command's allow-list).

## D82 — the Doctor permission budget is two normal permissions
**ACCEPTED.** The Doctor MAY declare `ACCESS_NETWORK_STATE` (to name the
transport) and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (to offer Android's own
one-tap exemption dialog). It MUST NOT declare `QUERY_ALL_PACKAGES`,
`PACKAGE_USAGE_STATS`, `SYSTEM_ALERT_WINDOW`, and MUST NOT ask for root. Where a
probe would need one of those, the field stays null and the row is `unknown`.

*Why:* every extra permission widens what a compromised build could reach, and
none of them is needed to answer the question. Grom is installed by hand rather
than through Play, which is why the battery permission is acceptable at all; that
fact is documented rather than assumed.

*Enforced by:* `tools/test-policy` #46, `AndroidDoctorProbe` (every call is
guarded and returns null).

## D83 — an unexpected stop is a fact; its cause is reported only when the OS says it
**ACCEPTED.** `GromService` writes a run marker on `onCreate` (`cleanStop=false`)
and on `onDestroy` (`cleanStop=true`). If the next start reads `false`, the
previous process ended without `onDestroy` — a fact. The *reason* is reported only
from `ApplicationExitInfo` (API 30+); below that the row is `unknown` and says the
version does not record exit reasons. `lastUnexpectedStopMs` is the **detection**
time, never a fabricated death time, because the marker cannot know the moment.

*Why:* "it died" and "Android killed it for memory" are different facts with
different fixes. Conflating them would put a plausible-sounding cause on screen
with nothing behind it.

*Enforced by:* `RunMarkerStoreTest` (detection time, corrupt file, clamping),
`DoctorRulesTest` (every `REASON_*`, API 29 vs 30), `tools/test-policy` #45.

## D84 — `/v1/status` may carry three Doctor booleans, and nothing else
**ACCEPTED.** The authenticated status document MAY include
`doctor {batteryExempt, backgroundRestricted, lastUnexpectedStopMs}` so a hub can
say *why* a phone is unreachable rather than only that it is. Nothing else from
the Doctor leaves the device: no exit history, no free text, no memory, thermal or
network detail. `/v1/health` stays unchanged and stays public. The block is read
at request time from a cheap two-call probe, never cached at start.

*Why:* a roster that says "unreachable" is less useful than one that says
"unreachable, and this phone is not exempt from Doze". Three booleans answer that
without turning the status document into a device fingerprint.

*Enforced by:* `tools/test-policy` #47, `DoctorFacadeTest`, `DoctorDocumentTest`.

## D85 — the control port belongs to the host, and a conflict is named
**ACCEPTED.** One phone may hold more than one Grom: the standalone server and a
host application that embeds `:engine` are separate packages, so they have
separate data, separate tokens and separate node identities. They do not have
separate default ports. `GromEmbed.Options.controlPort` (and
`GromEmbed.setControlPort`) lets the host choose the loopback control port before
the service starts, and the start is refused with the stable code `PORT_IN_USE`
when something already holds it. The runtime also maps a bind conflict to the same
code, so the trace is never "signature rejected" or "network failure".

**No silent fallback.** A server that moved itself to another port would break
every client that knows the old one — the hub's tunnel target, a paired device,
`tools/grom-fleet`. The standalone app therefore keeps 47001 and reports the
conflict honestly instead of hiding it.

The probe (`core/ControlPort`) is advisory: the authoritative answer is still the
bind. It exists so the failure arrives before the process starts, with a name.

*Why not one shared server for both apps:* sharing requires a second trust
relation — an IPC permission that is not "same signature" — which is exactly the
gate S4-R007 and D15 exist to keep closed. Two servers, two ports, is the smaller
and safer change.

*Enforced by:* `ControlPortTest` (probe agrees with a real bind; two listeners
cannot share a port; two distinct ports coexist), `tools/test-policy` #49.

## D86 — a host configures the data plane through the screen's own contract
**ACCEPTED.** `IGromServer.superSaveConfig(String)` (API 9) accepts the
`SuperServerConfig.toJson()` document, validates it through
`SuperServerConfigInput.parse` — which runs `SuperServerConfig.validate`, the
screen's exact contract, plus the same 64 KiB cap as the store — persists it
atomically and applies it if the plane is started. A refusal is a `400` with the
same stable code the screen would show (`PORT_CONFLICT`, `CREDENTIAL_REQUIRED`,
`INSECURE_BACKEND_URL`, …) and **nothing is written**.

A plaintext password is not accepted: the document carries `passwordHash`, and a
host that wants password auth hashes with `PasswordHash.hash` first. The returned
status is the sanitised one — `passwordSet` and key ids, never the hash.

`SuperServerHost` now tracks whether it was started, so saving a document can
never bind a listener the runtime has not started. Before this, `reload()` on a
stopped plane would have started one.

*Why not a `GromEmbed` option with a typed builder:* the screen would need the
same change or the two paths would diverge again. One document type, one
validation function, two callers.

*Enforced by:* `SuperServerConfigInputTest` (every refusal is the screen's code),
`tools/test-policy` #50, `GromClientContractTest` (API 9).

## D87 — the peripheral role ships no runtime it never executes
**ACCEPTED.** `peripheral26` has no listener, starts no agent and never executes
`libnode.so`, yet it carried the whole ~91 MB arm64 runtime because the files live
in `src/main/jniLibs`. The variant now excludes `jniLibs` and the debug APK drops
from ~39 MB to ~2.2 MB. The files stay where
`scripts/build-node-android.sh --install` documents them, so the server role and
an embedding host keep the runtime they execute.

*Why not move the files to `src/server29/jniLibs`:* every documented command,
script and doc points at the current path, and moving them would break the
operator's flow to save one build-configuration line. The exclusion is per
variant, which is the narrowest place for the decision.

*Enforced by:* `tools/check-flavours` (the built APKs, not the build script),
`tools/test-policy` #51. The repository ships no binaries (D35), so a clean CI
checkout builds both APKs without the runtime: `check-flavours` reports that
explicitly instead of pretending to have checked the server half, and the
release workflow — which installs the runtime — asserts that `server29` contains
`libnode.so` and `peripheral26` contains no `lib/` entry at all.

## D88 — consent is about a notice, not a flag
**ACCEPTED.** `GromEmbed.recordConsent` used to store a boolean. A host could
record "yes" once, then change what it starts — a data plane, another project, a
rewritten dialog — and the old answer would silently authorise the new
behaviour. The record is now `(noticeVersion, grantedAtMs)`, and `start` refuses
with `CONSENT_OUTDATED` when the host declares a version the operator never saw.
A `false` answer clears any previous consent, so "no" cannot be overwritten by an
older "yes".

The engine still owns no wording (D55): the host writes and localizes the notice
and picks the version string; the engine stores the pair in the host's private
preferences and compares it. A host that declares no version keeps the pre-D88
behaviour, and is asked once more the day it starts versioning — which is the
point of versioning it.

*Why not a hash of the notice text:* a hash would have to be recomputed by the
engine, which does not have the text, and would break on every
translation change for a reason the operator cannot see.

*Enforced by:* `EmbedConsentTest`, `tools/test-policy` #53.

## D89 — an automatic control port is resolved, persisted and returned
**ACCEPTED (extends D85).** D85 made the port the host's choice and forbade a
silent fallback, because a server that relocates itself breaks the hub's tunnel
target, a paired device and any CLI holding the old port. That rule stands. What
was missing for a host that does not want to think about ports at all is an
*explicit* automatic choice: `GromEmbed.AUTO_PORT` (`0`).

`ControlPort.resolve` handles the whole matrix before the service starts, with
the probe injected so every branch is a JVM test: a free `47100..47199` port is
picked when nothing is stored, a previously chosen port is **reused while it is
still free** (stability matters more than freshness), the standalone default
`47001` is never reused for an automatic choice, a running listener is never
relocated (`PORT_CHANGE_RESTART_REQUIRED`), and an exhausted range is
`PORT_IN_USE`. The chosen port is persisted and returned in `StartResult.port`.

*Why not silently retry in the service:* that is exactly the fallback D85
forbids. The difference here is that the host asked for a choice and is told
which one it got.

*Enforced by:* `ControlPortResolveTest`, `tools/test-policy` #53.

## D90 — the engine exposes health as codes and actions, never as sentences
**ACCEPTED.** Embedding hosts were told to read `statusJson` *and* `doctorJson`
and then invent the sentence for `BATTERY_OPTIMISED` — which is how a host ends up
painting a green lamp over a report with a `BAD` row. `EmbedHealth.of(report)`
projects the Doctor into `(state, headline, advice[])`, where every code is
stable and every advice carries an `EmbedAction`. The projection is built from
`DoctorRules`' own output, so it cannot disagree with the Doctor screen, and the
mapping is pure Kotlin with no `android.*` import, so it is fully JVM-tested.

Three rules are absolute: `RUNNING` is produced only by a fully measured healthy
report; a `NOTICE` (the data plane deliberately off, no SSH target) never becomes
a to-do; and `GromEmbed.measureHealth` binds with `createIfMissing = false`, so a
health check can never start a server the operator did not ask for.

The engine returns no user-visible text: the host owns wording and translations
(D55). `docs/TWO-IN-ONE.md` §9 is the code table, and `tools/test-policy` #54
fails when a code exists in the code but not in the guide.

*Enforced by:* `EmbedHealthTest`, `GromEmbedStartCodeTest`, `tools/test-policy`
#52, #54.

## D91 — a client discovers Grom through one data-plane document
**ACCEPTED.** An application that wants to use Grom as a local server had to read
three endpoints and guess the rest: `/v1/health` says a server exists,
`/v1/status` needs a credential, and `/v1/plugins` needs an *operator* credential
it should never have. `GET /grom/v1/connect` is now the one document a client
reads first (S6).

The document is anonymous on the base level — schema, api, versions, auth
methods, scopes, the measured data-plane endpoint and the route map — and adds
the caller's capabilities and the service list only when a valid credential is
presented. A presented but invalid credential is refused with `401`; it is never
downgraded to the anonymous answer, because a host must not read "my key was
revoked" as "this server has no services". The anonymous document lists no
service at all: knowing that Grom exists is not knowing how it is configured.

`/v1/health` is untouched. The new route lives under the `/grom/v1/` namespace
the project already uses for its own contract, on the data plane, and the
`/v1/*` paths every existing client speaks are unchanged.

*Enforced by:* `ConnectRouterTest`, `GromConnectClientTest`, `tools/test-policy`
#56, #59.

## D92 — a connected app gets services, never an operator key
**ACCEPTED.** `status.read` and `config.read` let a client read; they did not let
it *use* a service, and the only alternative was handing it an operator key,
which would also unlock the audit surface, the event stream, logout and the
Lightning adapter. Two scopes are added: `services.read` (enumerate services,
descriptions, capabilities, `scopedOps`) and `services.call` (invoke an op the
service publishes).

The route-level scope is not enough, because a service knows its own semantics.
`Plugin.scopedOps()` is the per-service allow-list of callable operations; its
default is **empty**, so a plugin that forgets to declare it exposes nothing. The
op check runs after authentication and before `rpc`, so `services.call` can never
widen into "anything a service can do". `AgentPlugin` publishes `echo`,
`kv.get`, `kv.put`, `ping` and withholds `status` (the host's projects, bridge,
notifications and fleet block are a `status.read` surface). `LightningPlugin`
publishes nothing: it can move funds, and a money permission must never be a
side effect of a service grant.

Listing a service does not imply its status: the `status` block appears only for
a caller that also holds `status.read`. A connected app is never an operator.

*Enforced by:* `ConnectRouterTest`, `ClusterRouterTest`, `tools/test-policy` #57.

## D93 — the client SDK is thin, signer-injected and pinned to one signature
**ACCEPTED.** Integrators were told to re-derive the canonical signature string,
the nonce alphabet and the error envelope by reading S5. That is how a client and
a server drift into two incompatible formats. `app.grom.sdk.connect` now carries
the reference HTTP client (S6), with no dependency beyond `HttpURLConnection` and
a small purpose-built JSON reader/writer.

Three rules make it honest. It **never holds a private key**: a host that uses
Ed25519 supplies a `GromSigner`, so key material stays in the host's Keystore
store (D72). Its `canonicalString` is compared byte-for-byte with the server's
`RequestSigner.canonicalString` by a test, so the two cannot drift silently. And
the example (`examples/connect`) is a compiled module with its own test, not a
snippet in a document that rots.

MCP, WebSocket and dynamic plugin loading stay out: the existing HTTP/JSON RPC
already describes and calls a service, and a second protocol would be a second
thing to keep secure.

*Enforced by:* `GromConnectClientTest`, `GromJsonTest`, `ConnectExampleTest`,
`ConnectRouterTest` (parity), `tools/test-policy` #58.

## D94 — the AI gateway is a protocol router on the existing data plane
**ACCEPTED.** "One AI endpoint for every app" could be a new server, a new port
and a new credential model. It is none of those: a request arrives on the public
data plane that already exists, the operator's saved configuration selects a
provider, and one of three wire adapters speaks that provider's own dialect
(OpenAI-compatible, Anthropic, Gemini). A new vendor is a `custom` row with a
protocol and an endpoint — not an APK update, and not a new class.

Two rules make it more than a proxy. The **catalogue is the spending limit**: a
model that is not registered is refused (`AI_UNKNOWN_MODEL`) rather than forwarded
under the provider's own name, because the operator approved specific models and
specific costs. And the **requested parameters are an allow-list**: a field the
gateway does not implement (`tools`, `response_format`, image content) is refused
with its own name, because a client that receives a plain answer while asking for
tool calls would conclude the model ignored it.

The gateway is also a service (`ai`), so an app that already speaks
`/v1/plugins/{id}/rpc` needs no new transport; both surfaces call one
`AiGateway`, so there is one implementation and one set of rules.

*Enforced by:* `AiGatewayTest`, `AiRouterTest`, `AiGatewayIntegrationTest`,
`ConnectExampleTest`, `tools/test-policy` #63 and #64.

## D95 — a provider key is sealed, unprojected, and only ever sent to its endpoint
**ACCEPTED.** A provider API key is a bearer secret for a third-party account:
whoever holds it spends the operator's money. It is therefore treated like the
Lightning credential (D44): sealed with a non-exportable Android keystore key
before it is written, opened for the duration of one upstream request, and never
projected. The operator view says `keySet: true`; the data-plane view says only
that a provider is `configured`. No status, export, error, header or log carries
the key — the upstream error text is kept, truncated, after the key is removed
from what Grom composes (Grom never echoes the request, so it cannot echo the key).

The endpoint is held to the same standard. It must be `https`, or `http` only for
a loopback host so a local runtime (llama.cpp, Ollama, LM Studio) still works
while a key cannot travel in clear text off the device. Redirects are never
followed: a `Location` would move the key to a host the operator never approved.

*Enforced by:* `AiStoreTest` (the plaintext never reaches the file),
`AiGatewayTest` (no endpoint or key in a projection), `tools/test-policy` #60 and
#62.

## D96 — an AI lamp is measured, on demand, and never derived
**ACCEPTED.** A provider row that is enabled, has a key and looks correct proves
nothing: the key can be revoked, the endpoint can be wrong and the model can be
retired. The gateway therefore reports **no** health until the operator presses
**Test** (or an app makes a call), and **Test** is one tiny upstream request
(`max_tokens: 1`) whose real latency and result become the lamp. There is no
scheduler, no background probe and no cached "healthy": the same rule the Doctor
(D80) and the fleet (D74) already follow.

`available` in the catalogue is configuration, and S7-R005 says so explicitly, so
a client does not turn an enabled row into a health claim.

*Enforced by:* `AiGatewayTest` (probe measurement, no dial for a disabled or
unconfigured provider), `tools/test-policy` #64 (no scheduler in the package).

## D97 — streaming is server-sent events on the existing listener
**ACCEPTED.** Streaming needed no new protocol, port or framing: the data plane
already writes `SuperResponse.Stream` for the operator event bus, so the gateway
reuses that head/handoff path and emits the two shapes its clients already parse
(OpenAI `data:` chunks ending in `[DONE]`, Anthropic named events ending in
`message_stop`).

The ordering is the part that matters. Everything that can fail without a network
— unknown model, disabled provider, missing key, an oversized body — is decided
**before** the head is written, so a client never receives `200` and then learns
the request was rejected (S7-R015). A failure after the head becomes an error
event. The client closing the connection stops the upstream read; Grom does not
keep reading a provider for a caller that is gone.

*Enforced by:* `AiGatewayTest` (frames, early close, mid-stream failure),
`AiRouterTest` (the router hands a `Stream` through), `AiGatewayIntegrationTest`
(real SSE over a real socket).

## D98 — the agent's argv carries no engine switch, and `--verify` runs it
**ACCEPTED.** The launcher used to pass `--experimental-default-type=commonjs`
before the script. That was correct for the runtime it was written against and
wrong for the runtime this project pins: Node v24.23.0 answers `bad option`,
exits before printing `GROM_AGENT_READY`, and the server then looks installed and
dead — the worst failure shape this project has, because every other check still
passes. The agent is CommonJS and every pinned Node LTS loads it that way without
a switch, so the flag is gone.

The rule that follows is narrower than "be careful": **argv is verified by
execution, not by a string assertion.** A unit test can only confirm that the
launcher emits the argv it was written to emit; it cannot confirm that the
runtime accepts it. `scripts/build-node-android.sh --verify` therefore starts the
**packaged binary** with the **launcher's exact argv** and waits for
`GROM_AGENT_READY`, and says plainly when the host cannot execute the binary
instead of skipping silently. Policy #65 keeps `--experimental-` out of the
launcher until such a flag is proven against the pinned runtime.

*Enforced by:* `AgentLauncherTest` (six-element argv, no `--experimental-`),
`scripts/build-node-android.sh --verify` (a real launch), `tools/test-policy` #65.

## D99 — the mesh is discovery, a roster and a relay over the existing API
**ACCEPTED.** A "server network" of phones needs three things and no new server:
a way to hear that another Grom is nearby, a scored roster of what it serves, and
a way to call it. None of those require a second protocol. Every call the mesh
makes is the data plane's own `/grom/v1/connect`, `/v1/plugins/{id}/rpc` or
`/v1/ai/*`, signed with this device's Ed25519 identity and verified by the same
`RequestSigner`. A mesh call is an ordinary peer call with a different reason.

The carriers are chosen by what they can do, not by fashion. LAN (and a VPN above
it) is ordinary TCP and preferred. Wi-Fi Direct gives a group owner IP and a
DNS-SD service record. Bluetooth Classic carries HTTP/1.1 over a secure RFCOMM
stream (`bt://<MAC>`). BLE is **discovery only**: eight bytes are a name tag, and
pretending a BLE link is a data plane would be the kind of claim this project
does not make. A BLE-only sighting has no endpoint and the screen says so.

Discovery is a sixth documented outbound path (S1-R003 amendment): an opt-in UDP
beacon to one fixed link-local multicast group, a BLE advertisement, a Wi-Fi
Direct service and an RFCOMM link. It is off by default, it starts and stops with
the server, and it never dials an arbitrary host. All RPC still goes through the
shared transport.

*Enforced by:* `MeshIntegrationTest` (real sockets), `MeshRouterTest`,
`tools/test-policy` #66/#67.

## D100 — a server-to-server call uses the peer's scopes, never an operator key
**ACCEPTED.** The relay at `POST /v1/mesh/call` is gated by its own `mesh.call`
scope, which is separate from `services.call`: using a local service and
borrowing this device's federation are different decisions. The roster at
`GET /v1/mesh` needs `mesh.read`, and it carries no endpoint — not a host, not a
port, not a MAC. An address is operator state, returned only over the
signature-gated Binder, because the operator is the one who approved it.

The call itself runs under this device's identity, so the target applies exactly
the scopes and shares it granted this device. The relay checks the obvious
things first — paired server, published service, published op, held scope — so a
misconfiguration is a local, stable code and not a remote 403 storm. The peer
checks them all again; neither side trusts the other's decision.

*Enforced by:* `MeshCallerTest`, `MeshRouterTest`, `MeshIntegrationTest`
(revoked key, unlisted op), `tools/test-policy` #69.

## D101 — services are shared per peer, and the empty list is the old behaviour
**ACCEPTED.** Until now a paired device with `services.call` could use every
operation every service published. That was the right default for one trusted
app; it is too wide for a network of phones. `PeerRecord.services` adds an
operator-chosen allow-list by plugin id. An empty list keeps the pre-D101
meaning — everything the scopes already allow — so no existing pairing changes
behaviour, and the UI treats "all ticked" as the same empty list. A non-empty
list is a hard filter in the router: the service is hidden from that peer's
listing and refused with `SERVICE_NOT_SHARED`.

The list is read live with the record, so a change applies to the next request
without a restart (D54). It is validation-checked at write time: a name this
device does not serve is refused, and a malformed id cannot be stored.

*Enforced by:* `PeerSharesTest`, `MeshRouterTest` (hidden listing),
`MeshIntegrationTest` (404/403 after a share change), `tools/test-policy` #69.

## D102 — Bluetooth Classic is secure RFCOMM carrying the same HTTP request
**ACCEPTED.** Android's public Wi-Fi Direct and BLE APIs have no service payload
large enough for a request, and Classic has no advertisement Grom can filter on.
Classic therefore has one job: a byte pipe. `bt://<MAC>` opens
`createRfcommSocketToServiceRecord` — the authenticated, encrypted variant that
requires a bonded device — and the mesh writes the same HTTP/1.1 request and reads
the same response. There is no insecure variant, no automatic reconnection and no
streaming: an SSE answer has no length and would never end.

One routing transport dispatches `http(s)` to the client the peer probe already
used and `bt` to this stream carrier. The stream codec is tested on the JVM over
a real loopback socket (the "RFCOMM link" is a duplex stream), so a wrong request
line, header or body length fails in CI rather than on a phone.

*Enforced by:* `BluetoothJsonTransportTest`, `HttpWireTest` (which drives
`RoutingJsonTransport`), `MeshCallerTest` (bt path), `tools/test-policy` #70.

## D103 — discovery is untrusted, bounded and on demand
**ACCEPTED.** Every discovery carrier can be spoofed by anyone in radio range: a
signed LAN beacon only proves the sender holds the key it names (which stops it
claiming *your* node id), a BLE prefix collides, a Wi-Fi Direct service record is
whatever the group owner published. The mesh therefore never turns a sighting
into trust: the book is bounded (32 entries), expires (120 s) and is only a list
of hints. The operator pairs, compares fingerprints and chooses scopes.

Nothing polls. The roster refreshes when the section opens, when Refresh is
tapped or after an action; the only periodic work is the beacon, and only while
advertising is on. A disabled mesh answers `MESH_DISABLED` and the rest of the
server is untouched.

*Enforced by:* `DiscoveryBookTest`, `MeshSettingsTest`, `MeshServiceTest`,
`tools/test-policy` #67/#68.

## D104 — a pairing carries peer grants, and the mesh asks for them explicitly
**ACCEPTED.** Until now every pairing requested exactly `status.read` and
`config.read`. That is enough to *see* another device and nothing else, so the
server network's first real use — see what the other phone serves, then call one
of its services — could not be reached from the screens at all: the roster said
`MESH_SCOPE_NOT_GRANTED` and every call was refused. The feature existed in the
engine and in the tests, but not in the product.

The fix is not to widen the default. `Devices` keeps asking for the same two
scopes, and the server network's pairing dialog adds `services.read` and
`services.call`, unticked only if the operator says so. The accepting operator
sees the same list before approving *(the pairing is symmetric, D73)*. A pairing
now carries a subset of a **peer-grantable** set: `status.read`, `config.read`,
`services.read`, `services.call`, `ai.read`, `ai.chat`. `mesh.read` and
`mesh.call` are grants this phone gives its own applications; handing one to
another device would put a permission the other operator cannot interpret in
front of the approval screen, so both the joining request and the accepting
endpoint refuse it.

Two smaller corrections travel with it, both found while making the flow work:

- `PeerStore.grant` used to replace a record wholesale. Granting scopes to a key
  that was **already paired** therefore dropped its address and made it
  inbound-only — a paired server that could never be called again while the
  screen still listed it as paired. A grant to an existing record now replaces
  only `grantedByMe` (and the label) and keeps the endpoint, the other side's
  grants and the pairing time.
- The mesh screen requests the Bluetooth/Wi-Fi-Direct runtime permissions before
  enabling discovery or scanning. Without that, the engine could only report
  `MESH_PERMISSION_REQUIRED` and the operator had no way to grant it from the
  app.

A pairing still grants exactly what it says: a service also has to be shared
before it can be called (D101), and `services.call` with an empty share list is
the established "everything its scopes allow" default, which the share dialog
shows in words.

*Enforced by:* `PairingTest` (a hello asking for `mesh.call` is refused),
`PeerGrantTest` (a grant keeps the endpoint), `MeshModelTest` (`pairScopes`),
`tools/test-policy` #73, S8-R015.

---

## D105 — an SSH failure is diagnosed by the stage that broke, not by its class
**ACCEPTED.** Reported from use: *"I cannot connect to my VPS over the public
address and password."* The engine could not answer the question, and in two
ways it answered it wrongly.

1. `SshTunnelManager` mapped failures by exception type: `TimeoutException` →
   `SSH_TIMEOUT`, **`IOException` → `SSH_UNAVAILABLE`**, everything else →
   `SSH_FAILED`. Apache MINA SSHD raises `SshException` — which *extends*
   `IOException` — when authentication is rejected, so **a wrong password was
   reported as "connection refused / DNS / network"**. The operator was told to
   check a firewall. With `SSH_FAILED`, the message was the class name only
   ("the SSH session failed (SshException)"), which carries no information by
   design (a driver message can contain the host, the user and key fragments).
2. After the operator confirmed the first-use fingerprint, **any** later failure
   was reported as `HOST_KEY_MISMATCH`: the catch block treated "pinned is null
   and a trust value was supplied" as a mismatch, even when the observed key was
   byte-identical to the confirmed one. A wrong password on the first connect
   therefore produced *"the host key changed — the server presented a different
   key"*, with an offer to forget the pin. That describes a machine substitution
   and is the opposite of what happened.

The rule is now structural: the attempt records **which stage it is in**
(`resolve`, `connect`, `handshake`, `auth`, `forward`) immediately before the
call that can fail, and the code comes from the stage. MINA surfaces a refused
TCP connection when the *connect future* is verified — the same call that does
the key exchange — so the two are separated by the **cause chain**, where
`ConnectException`, `NoRouteToHostException` and `UnknownHostException` survive
and a handshake failure never carries one. The codes are `SSH_HOST_UNKNOWN`,
`SSH_HOST_UNREACHABLE`, `SSH_TIMEOUT`, `SSH_HANDSHAKE_FAILED`, `SSH_AUTH_FAILED`
and `SSH_FORWARD_REFUSED`; `SSH_UNAVAILABLE` remains only for "this build has no
Ed25519 provider".

Two related corrections travel with it:

- **Keyboard-interactive.** OpenSSH with `UsePAM yes` — the default on Debian and
  Ubuntu — accepts a password login as a single non-echoing
  `keyboard-interactive` prompt, not as the `password` method. With no
  `UserInteraction` the challenge is never answered and a **correct** password
  fails as "exhausted available authentication methods". `SshPasswordInteraction`
  answers exactly one non-echoing prompt and declines anything else, so a second
  factor falls through instead of being answered with the password.
- **A pasted password.** `BAD_PASSWORD` now refuses a control character
  ("a pasted line break?"). Storing one produced a secret that could never
  authenticate, and the server's answer to it is identical to its answer to a
  wrong password.

*Enforced by:* `SshTunnelManagerTest` (wrong password, closed port, unresolvable
name, keyboard-interactive-only server), `SshTargetStoreTest` (pasted line
break), `tools/test-policy` #74 and #77.

## D106 — a credential check does not need the data plane
**ACCEPTED.** `connect` requires the public data plane, because it asks the VPS
to forward a port to it. That made the failing case untestable: with the data
plane off, the operator with a fresh public address and password got
`DATA_PLANE_NOT_RUNNING` — a true sentence about Grom that says nothing about
the VPS.

`sshVerify` runs the same session and reports each stage it could actually
verify. The reverse forward is requested **only when the data plane is up**, and
the reply carries `forwardChecked` so the screen can say *"Address, host key and
password accepted. The tunnel was not tested because the public API is off."*
rather than "connected". A check closes its session, registers no tunnel and
changes nothing the operator is looking at; its only write is the host-key pin a
first connect would have made anyway.

*Enforced by:* `SshTunnelManagerTest` ("verify proves the credentials with the
data plane off", "verify reports the forward when the data plane is up"),
`tools/test-policy` #75, S4-R058.

## D107 — many saved servers, one current one, four live
**ACCEPTED.** The store already held many targets, but there was no way to say
which one is *the* server: the UI showed an unordered list and `/v1/status` gave
no hint, so an operator with three VPS hosts had to remember which was which.
And the live-tunnel cap was two, which for three hosts means "forget one to use
another".

The current server is **one id in the file** (`activeId`), not a flag on each
record: two records both claiming it is a state the store must not be able to
reach. The list shows it first and marked, `/v1/status` carries `current: true`
on that tunnel (the id is already in the projection — no address is added, D59),
and deleting it clears the selection instead of leaving a dangling id. Choosing
it is one tap, recorded as `ssh.active`, and it is a **label, not a behaviour**:
nothing auto-connects and no poll is introduced.

The cap becomes **four**. It is a phone cost — a thread, a socket, a session and
a MINA transport each — and the refusal stays named (`TOO_MANY_TUNNELS`).

*Enforced by:* `SshTargetStoreTest` (one id, survives edit, cleared by delete,
unknown id refused), `SshTunnelManagerTest` (cap boundary), `tools/test-policy`
#76.

## D108 — a green test gate must mean every test class ran
**ACCEPTED.** Found while auditing v0.19.0. `tools/run-gates` reported "JVM tests:
OK" while **43 of 838** engine tests had run, and every later inspection of
`engine/build/test-results/` agreed: five result files for 92 test classes.

The cause was not the build cache, which is what an earlier note blamed.
`tools/test-agent` narrows the *same* task —
`:engine:testDebugUnitTest --tests 'app.grom.server.agent.*'` — and Gradle keeps
**one results directory per task**, clearing it at the start of every run. The
filtered run therefore deleted the full suite's evidence and left its own five
files in its place. The gate itself had run everything; the proof had been
overwritten by a later gate. A gate that cannot show what it ran is not a gate,
and "the reports say 43" is exactly the sentence that makes a false green
credible.

Three changes, at three levels:

- **The filtered run writes elsewhere.** `engine/build.gradle.kts` honours
  `-PgromTestReportsDir`; `tools/test-agent` passes
  `test-results/agent-only`, so it can never touch the full run's reports.
- **The gate checks its own evidence.** `tools/run-gates` removes the results
  directories before running the tests (a stale file cannot be mistaken for a
  fresh one) and then calls `tools/check-test-reports`, which compares the test
  classes on disk with the XML Gradle wrote and fails on a subset. It checks
  **classes**, not test counts: `@Ignore`, a parameterised suite or a nested
  class changes the count without changing which classes ran, and a count-based
  rule would drift exactly as the hardcoded labels did.
- **CI runs the same check**, because "BUILD SUCCESSFUL" is printed whether a
  task ran 838 tests or five.

*Enforced by:* `tools/check-test-reports` (proved against a run with five of 92
result files: verdict `FAILED`), `tools/run-gates`, `.github/workflows/ci.yml`,
`tools/test-policy` #78.

## D109 — one Bluetooth switch that belongs to Grom, and one that does not
**ACCEPTED.** v0.19.0 had Bluetooth in the mesh but no way to say "not over
Bluetooth". Turning discovery on started the BLE advertiser, the BLE scanner and
the RFCOMM listener unconditionally, and an operator who wanted discovery over
the LAN alone had to turn discovery off as well — which also stopped the LAN
beacon. The screen listed the four radios but nothing let an operator choose.

Two switches are involved and they are **not** the same thing, which is the whole
of this decision:

- **The system radio** belongs to the operator. Android 13+ (`targetSdk` 33+)
  refuses `BluetoothAdapter.enable()`/`disable()` for a normal app, and Grom will
  not ask for the platform dialog either: nothing in `mesh/` calls `enable()`,
  `disable()`, `ACTION_REQUEST_ENABLE` or `createBond()`, and a policy check now
  keeps it that way. When the radio is off, the screen says so and offers
  Android's own Bluetooth settings page — as a fact to act on, not a button Grom
  pretends to own.
- **Grom's use of it** is `MeshSettings.bluetooth` (default `true`). Off means the
  LE and Classic radios are never started, never scanned and never listed as
  broken: the row says "off — Bluetooth is not used for the server network". The
  switch is persisted with the rest of the mesh settings, applied through the
  existing `meshConfigureJson` (no new AIDL method, no API bump), and turning it
  off also drops the Bluetooth sightings already in the discovery book so a
  switched-off carrier cannot keep offering a pairing that cannot be dialled.

The default is `true` on purpose: discovery has always started these radios, and
an upgrade that silently removed a carrier would break the one thing this
project keeps insisting on — that a change is stated, not hidden.

While implementing it, two defects in the same area were found and fixed rather
than documented around:

1. **The BLE advertisement did not fit.** The adapters added both the 128-bit
   service UUID list (18 bytes) and the 128-bit service data (26 bytes) on top of
   the 3 flag bytes, for 47 of the legacy 31. The stack answers that with
   `ADVERTISE_FAILED_DATA_TOO_LARGE`, and the screen — which only looked at
   `available` — still printed "ready" while nothing was ever transmitted. The
   advertisement now carries the service data only (29 bytes, the data field
   already names the UUID), the scan runs two filters so an older Grom that still
   advertises the list stays visible, and `BleAdvertisement.legacyAdvertisementBytes()`
   makes the arithmetic testable.
2. **A refusal was invisible.** `lastError` was hidden behind `available`, so
   "the adapter refused to start" could not be seen. A recorded failure now wins
   over the capability, keeps the platform's numeric code (`BLE_ADVERTISE_FAILED:1`),
   and is turned into a sentence by the pure model — an unknown code is printed
   verbatim instead of swallowed.

*Enforced by:* `MeshSettingsTest` (default, partial apply, an older file),
`MeshServiceTest` (radios left out, turned back on, measured platform switch,
sightings dropped), `DiscoveryBookTest` (`retain`), `BleAdvertisementTest` (the
31-byte budget), `MeshModelTest` (two facts stay distinct, codes become
sentences), `tools/test-policy` #79, #80.

---

## D110 — an authentication failure reports the methods the server actually offered

"Wrong password" and "this server does not accept passwords" produce the same
`SSH_MSG_USERAUTH_FAILURE` on the wire, and until now the same sentence on the
screen: *"the server rejected the username or the password"*. That is a guess
wearing the clothes of a measurement, and it is the wrong guess for the most
common real cause — Hetzner, Debian and Ubuntu cloud images ship
`PermitRootLogin prohibit-password`, and many add `PasswordAuthentication no`, so
the password is correct and login is refused anyway.

The server names the methods it will accept in its failure reply. The driver
keeps that list in a protected field and only writes it to a debug log, so the
list is captured by observing the reply: `SshAuthMethods` is the driver's own
`ssh-userauth` factory with one overridden hook, per connection. It changes no
authentication behaviour.

Rules:

- The list is a **measurement of one attempt**, filtered to `[a-z0-9-]{1,32}`
  names, de-duplicated, sorted and capped at six, so nothing the server chooses
  can become a long string in a screen, a status document or a log line.
- **Empty means "not measured"**, never "nothing is allowed". A refused TCP
  connection, a handshake failure or a closed session leaves it empty and the
  old generic diagnosis stands.
- `keyboard-interactive` counts as a password login (OpenSSH with PAM answers
  the password there, D105); only a list without both it **and** `password`
  produces `SSH_AUTH_METHOD_NOT_ALLOWED`. An empty list never does.
- The same rule applies to a key: a server that does not offer `publickey` is
  `SSH_AUTH_METHOD_NOT_ALLOWED`, not "the key was rejected".
- The new code carries `authMethods` in the reply; the screen puts the names in
  the sentence. The engine keeps writing its own advice in `message`, and the UI
  still never renders engine prose.
- If a driver upgrade stops calling the hook, the list stays empty and the
  diagnosis degrades to the previous, honest sentence. Nothing else changes.

A measured limit, stated rather than hidden: a server that offers
`keyboard-interactive` still counts as accepting passwords, because OpenSSH with
PAM answers the password there (D105). A host that disables password login but
keeps PAM keyboard-interactive therefore still reports `SSH_AUTH_FAILED` — the
list cannot separate "wrong password" from "PAM refuses this user", and guessing
would be worse than the generic sentence.

*Enforced by:* `SshAuthMethodsTest` (filtering, bound, "not measured"),
`SshTunnelManagerTest` (a keys-only server is `SSH_AUTH_METHOD_NOT_ALLOWED` with
`publickey`; a wrong password stays `SSH_AUTH_FAILED`).

---

## D111 — the forwarded channel may reach the endpoint the data plane is actually bound to

The client-side forwarding filter accepted a `forwarded-tcpip` channel only when
its destination was loopback on the data-plane port. That was written when the
data plane could only be loopback. It cannot be bound that way any more: `LAN`
binds the phone's own site-local address (it is what the mesh needs), and
`PUBLIC` binds the wildcard.

So with the data plane on the LAN address — a documented, recommended setup —
the tunnel connected, reported `CONNECTED`, and then refused **every** incoming
connection, because the destination was `192.168.x.y:47002` and the filter
wanted `127.0.0.1:47002`. The VPS port accepted TCP and immediately got nothing.
A green lamp over a dead tunnel is the exact failure this project treats as a
bug, not a limitation.

The filter now allows exactly **one** endpoint: the address and port this
connection asked to expose, taken from our own request and never from the
server. Loopback spellings (`127.0.0.1`, `localhost`, `::1`) are the same
endpoint; everything else must match the requested host exactly. Agent
forwarding, X11, local listens and `direct-tcpip` remain refused, and a
connection with no data plane has no endpoint, so it accepts nothing.

This is not a widening of trust: the destination is chosen by `localDataPlane()`
on the device, not by the peer, and the port is still the only port that can be
reached.

*Enforced by:* `SshForwardingPolicyTest` (loopback, a LAN destination, a foreign
host, a foreign port, a null endpoint), `SshTunnelManagerTest` (bytes really flow
through a tunnel whose data plane is bound to the LAN address).

## D112 — the embedding guide is a build, and the engine resolves the agent beside itself

`GromEmbed` was the documented way to ship "2 in 1", and nothing had ever built a
host from that documentation. A host project that followed it verbatim failed
twice before it produced an APK:

```
A problem was found with the configuration of task ':engine:syncAgentRuntime'
  - property 'sourceFile' specifies file '<host>/agent/grom-agent.js'
    which doesn't exist
```

`engine/build.gradle.kts` read the agent script from `rootProject`. That is Grom's
root only while Grom *is* the root project; in a host it is the host's root, and
the script is not there — it sits beside the engine module, wherever that module
lives. The path is now `layout.projectDirectory.file("../agent/grom-agent.js")`,
the same value inside this repository and correct in every other root.

The second failure came later, when the APK was packaged:

```
Execution failed for task ':app:mergeDebugJavaResource'.
> 2 files found with path 'META-INF/DEPENDENCIES' from inputs:
   - org.apache.sshd:sshd-core:2.13.1/sshd-core-2.13.1.jar
   - org.apache.sshd:sshd-common:2.13.1/sshd-common-2.13.1.jar
```

Those files are merged by the module that packages, so the engine cannot pick
them for its consumer. A `packaging { resources { pickFirsts ... } }` block was
added to `:engine` and the same failure came back unchanged — measured, not
assumed — which means a library-side "fix" would have been a silent lie. The
pickFirsts therefore live in the host build file and in the guide, next to
`jniLibs.useLegacyPackaging`, which is host-side for the same structural reason.
Policy #85 keeps a `packaging` block out of the engine, so nobody can remove the
host contract believing it is redundant.

Why neither was noticed: `:app` builds from Grom's own root (where `rootProject`
is correct), the C-008 test apps depend only on `:sdk`, and `GromEmbed` had **no
caller outside its own tests** — the reference application talks to `GromService`
directly. A guide with no build cannot be wrong in a way a gate sees.

Three things changed so that it can be:

1. **`examples/embedded`** — a compiled module that depends on `:engine` the way a
   host does, calls the documented API, and pins the sentences and the consent
   rule in JVM tests. It is built and tested by `tools/run-gates` and CI.
2. **`tools/check-embed`** — the gate. It copies `engine/`, `sdk/` and `agent/`
   into a temporary root, deliberately leaves **no** `agent/` at that root's top
   level (the layout the old line could not survive), writes the host from the
   guide, and builds its APK. It asserts the agent asset is packaged, the service
   stays `exported="false"`, and the host needed no IPC permission.
3. **The guide measures.** The engine and its dependencies add **~5.6 MB** to a
   host APK without the runtime, not the "~2–3 MB" it claimed; the merged manifest
   is listed in full, because the mesh has brought Bluetooth and Wi-Fi Direct
   entries since the paragraph that said the engine adds no such permission was
   written.

*Enforced by:* `tools/check-embed` (isolated root, host APK), `examples/embedded`
(built and tested in `tools/run-gates` and CI), `tools/test-policy` #83 (the
module-relative path and the gate's existence), #84 (the example is wired into
the gate, the test-report check and CI), #85 (no library-side packaging block).

## D113 — a phone holds two embedded servers: the data plane port, a named bind failure, and the boot recipe the host owns

D85/D89 made the **control** port choosable, and that was read as "two Groms can
now share a phone". They could not. The public data plane defaults to **47002 for
the standalone app and for every embedding host**, and there was no option to
change it: the second server bound its control port successfully, reported
`running: true`, and its data plane never listened. Worse, the Doctor then said
`DATA_PLANE_NOT_RUNNING` with the advice *restart the server* — advice that fails
identically every time, because the port is held by another application. A green
lamp that lies is the rule this project already has; this was the same lie facing
the other way, a **red** lamp pointing at a button that cannot work.

Three changes, one decision, because they are three halves of one sentence: *two
embedded servers must be able to coexist, and when they cannot, the screen must
say why.*

**1. `DataPlanePort` — the same decision as the control port, one plane over.**
`GromEmbed.Options.dataPlanePort`, with the same semantics:
`null` keeps the saved choice and **cannot refuse a start** (so every existing
host keeps its behaviour); `AUTO_PORT` (`0`) picks from a remembered or first
free port in **47003..47099**; a specific number is used exactly. The band is
deliberately *below* the control band (`47100..47199`) and *above* the standalone
default, so two automatic choices cannot collide by construction. A taken port is
`PORT_IN_USE`, a clash with the control plane is `PORT_CONFLICT`, an impossible
value is `BAD_DATA_PLANE_PORT`, and a full band is a refusal — never a fallback
to something that happens to work.

Two details are not obvious and are both tested:

* **the probe runs on the address the plane will really bind.** A LAN plane holds
  `192.168.x.y:47002`, which does *not* block a loopback bind; probing loopback
  would call that port free and hand the host a start that must fail.
* **the port travels with the service start**, not only in the configuration file.
  `startForegroundService` on a service that is already running delivers
  `onStartCommand`, so `ServerRuntime.applyDataPlanePort` moves a **live** plane
  on its own — writing the file alone would leave a listener on the old port
  while the file described the new one, which is precisely the silent divergence
  the port rules exist to prevent. This is why there is no
  `PORT_CHANGE_RESTART_REQUIRED` on this plane: the data plane is reloaded
  independently, so a real change is possible, and reporting "restart needed"
  when a change works is its own small lie.

**2. `DATA_PLANE_BIND_FAILED` — "not listening" has two causes and they need
opposite advice.** `SuperServerHost` already recorded
`BIND_FAILED: <ExceptionClass>` in `super.error`; nothing read it, so the Doctor
matched only `enabled`/`running` and produced the restart advice. The rule now
reads **the prefix and nothing else** (`DoctorRules.bindFailureDetail`), so a
refused policy (`CREDENTIAL_REQUIRED`, `PUBLIC_NOT_ACKNOWLEDGED`) can never be
mistaken for a held port. The platform token travels as
`DoctorCheck.detail`/`EmbedAdvice.detail`, sanitised to `[A-Za-z0-9_.$]` and
capped at 40 characters — a class name may reach a screen; an exception *message*
(which can carry a path or an address) may not. The action is
`EmbedAction.CHANGE_DATA_PLANE_PORT`, which has **no** platform screen:
`EmbedSettings.intentFor` returns `null` for it and the host draws its own
control. Restarting stays the advice for a plane that stopped for any other
reason, because there a restart really is the fix.

**3. The boot recipe belongs to the host, and it has two halves.** The engine
cannot declare a boot receiver for its consumer: a library manifest may not add a
component the host did not ask for, and coming back after a reboot is the
operator's decision. The host declares
`app.grom.server.service.BootReceiver` for `BOOT_COMPLETED` +
`LOCKED_BOOT_COMPLETED` with `RECEIVE_BOOT_COMPLETED`, **and** calls
`GromEmbed.setStartOnBoot(context, true)`. Neither half is inferred from the
other: a receiver without the opt-in logs *"boot: start-on-boot disabled"* and
returns, and the opt-in without the receiver never runs. Quarantine is still
honoured by the service, so a reboot never clears a crash loop.
`tools/check-embed` builds this exact recipe and asserts the merged manifest
carries the receiver and the permission, because the failure mode is a server
that is silently not started after a reboot — invisible in every unit test.

*Deliberately not done:* a `dataPlanePort` that could move a **running** listener
without going through the service start (two writers, two truths); inferring the
boot opt-in from the presence of a receiver (a component in a manifest is not a
consent); and mapping `DATA_PLANE_BIND_FAILED` onto `RESTART_SERVER` as a
fallback for hosts that do not know the new action — a host that has not been
taught the new action should offer nothing, which is the honest answer.

*Enforced by:* `DataPlanePortResolveTest` (the whole matrix, the band's
disjointness, a real socket for the probe), `DoctorRulesTest` (the prefix
contract, the sanitised token, the other-cause branch), `DoctorFacadeTest`
(`super.error` reaches the facts verbatim), `EmbedHealthTest` (the action, the
detail, the priority), `EmbedSettingsTest` (no platform screen for the new
action), `examples/embedded` (a compiled caller of both new ports),
`tools/check-embed` (the boot recipe merges), `tools/test-policy` #86–#88,
`docs/TWO-IN-ONE.md` §2.2, §3.3, §3.4.1, §9.

## D114 — the data plane follows the network: a stale address is measured, named, and rebound

The plane is bound to an address that `SuperBindPolicy.resolve` chose **at
start**, and a `LAN` bind is a *specific* address (`192.168.x.y`). A phone leaves
that network constantly — Wi-Fi to cellular, a new DHCP lease, a hotspot or a VPN
switched on and off. The socket survives the change: nothing in Android tells a
bound `ServerSocket` that its address is gone. The result was a plane that
answered `running: true` with an address the device no longer had, so

* the LAN beacon advertised an unreachable endpoint,
* the SSH tunnel's forward named an endpoint nothing served (D111 pins a forward
  to exactly one endpoint, and the plane no longer listened on the one it had
  when the tunnel opened),
* the mesh roster kept the endpoint until a new sighting replaced it,

and the Doctor said **`OK`**, because `running` was the whole measurement. This
is the fourth instance of the same failure the last three releases fixed — D98 (a
runtime flag that could not work), D112 (a build that could not work in a host),
D113 (a port that could not bind) — and the first one where the lamp is green
while the server is unreachable.

**1. `BindFreshness` — the decision is pure, and "not measured" is not "gone".**
`SuperBindPolicy.isStale(bound, addresses)` answers `FRESH` / `STALE` /
`UNKNOWN`. It takes no `BindMode`, because the resolution already says which kind
of address it is: a **loopback** bind is always assigned while the stack exists,
the **wildcard** bind (`PUBLIC`) listens on whatever the device has now, and any
other address is the one `LAN` picked, assigned only while its interface is up.
`addresses` is nullable, and that is the important half: a ROM that refuses
interface enumeration yields `UNKNOWN`, never `STALE`. `localAddresses()` keeps
its old shape (a failure collapses to an empty list, right for choosing an
address at start); `localAddressesOrNull()` is the form a *question* needs.

**2. A callback, not a timer, and the callback is only a question.**
`NetworkWatcher` (one small Android file, `service/NetworkWatcher.kt`) registers
`registerDefaultNetworkCallback` on start and unregisters on stop, so nothing
wakes the process when the network is quiet and nothing outlives the service.
It calls `ServerRuntime.refreshDataPlane()`, and **that** decides:
`DataPlaneRebindPolicy.decide(serving, freshness)` returns `REBIND` in exactly
one combination — the plane is serving **and** the address is measured `STALE`.
`FRESH` needs nothing, and `UNKNOWN` must not become a reason to move a healthy
listener. The re-check is deliberately not trusted to the callback: `onAvailable`
can arrive late or not at all in Doze, so the reconcile re-reads the interfaces
when it runs.

**3. A forced reload, because the reference shortcut is right everywhere else.**
`reload()` applies a reference-only edit (`npub`, relays, `remoteBridge`) in
place without rebinding (D54). Here the document did **not** change, so
`sameRuntimePolicy` is true and that shortcut would leave the dead address in
place while reporting a reload. `reload(forceRebind = true)` skips it, and the
parameter is the whole distinction: *reference edit* versus *rebind*. The same
decision governs the operator's own **reload** button: `reloadSuperServer()`
rebinds when the address is measured gone and applies in place otherwise — a
reload that answers "done" while the plane still listens on an address that is
gone is the same lie as a green lamp, and the button an operator reaches for
when the screen says "unreachable" has to be the one that fixes it.

**4. The status says it, and the Doctor names it.**
`super.status()` and the connect document's `dataPlane` block carry
`stale: true | false | null` — a tri-state, because `null` is "not measured" and
the project does not turn that into a boolean (D80). The Doctor's `data_plane`
row becomes `BAD` with `DATA_PLANE_ADDRESS_STALE` when the plane is running and
the address is gone; a stale flag can never rename a plane that is not listening,
because the two faults are exclusive. The advice is `RESTART_SERVER` — the
opposite of D113 — because here a restart really does re-resolve the address and
bind the new one, and the port was never the problem.

*Deliberately not done:* measuring `stale` from a cached flag (it changes when
the phone moves, so it is read at request time); a `NetworkRequest` with
capabilities Grom does not use (the default network is the whole question);
rebinding on `UNKNOWN` ("could not look" is not evidence); retrying a failed
rebind on a timer (the next network change asks again, and a loop here would
rebind a plane that cannot bind forever); and turning the mesh or the tunnel
into their own watchers — one measurement, one place.

*Enforced by:* `SuperBindPolicyTest` (the whole matrix, including the two null
cases), `DataPlaneRebindPolicyTest` (every combination; exactly one rebinds),
`DataPlaneRebindIntegrationTest` (a real socket: the port is released and the new
address serves while the old one refuses), `DoctorRulesTest`,
`DoctorFacadeTest`, `EmbedHealthTest`, `tools/test-policy` #89–#91,
`docs/DOCTOR.md`, `docs/TWO-IN-ONE.md` §9.

*The honest limit:* the callback itself is Android and untestable here. It is
pinned by policy, and the decision it feeds is tested exhaustively. A rebind
drops in-flight connections — that is the cost of a plane whose address moved,
and it is strictly better than a plane that answers nothing.

## D115 — the permissions a host asks for are part of the host's product

A library manifest merges into every consumer, so `:engine` declared the server
network's radios once and every host inherited them: `BLUETOOTH`,
`BLUETOOTH_ADMIN`, `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`,
`NEARBY_WIFI_DEVICES`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`,
`ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, plus two optional features. A
project that wanted "a small server beside my app" — a wallet, a notes app, an
AI client — therefore asked its users for Bluetooth, Nearby Wi-Fi and legacy
location, and used none of them. The permission list is the first thing a person
sees about an app; it has to describe what the app does. `TWO-IN-ONE.md` had
already written the limitation down ("the module is one unit today … the optional
`core`/`mesh` split, which is not built"), which is the honest form of a defect,
not a fix.

**1. The split is a build profile, because the difference is a manifest.** `:engine`
gained a `profile` flavour dimension with two values. `core` is
`src/main/AndroidManifest.xml` — the service, `INTERNET`, the foreground-service
pair, `POST_NOTIFICATIONS`, `ACCESS_NETWORK_STATE` (the Doctor and D114's watcher
read the transport) and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (the Doctor's
one-tap button). `mesh` is that plus `src/mesh/AndroidManifest.xml` — the ten
radio permissions and the two optional features, unchanged and still with their
`maxSdkVersion` caps. The Kotlin sources are identical in both variants; only the
merged manifest differs. A host selects one with
`missingDimensionStrategy("profile", "core")`, and **there is deliberately no
default**: a host that forgets gets a build error naming the dimension, which is
better than silently shipping the larger list.

**2. Discovery does not disappear in `core`, and saying so matters.** The LAN
carrier — a signed UDP beacon and plain TCP — needs no permission at all, so a
`core` host still finds, pairs with and calls servers on the same network. Only
the two wireless radios are gone: Bluetooth LE/Classic and Wi-Fi Direct. That
distinction is what the screen now states, instead of a headline that would read
"mesh is unavailable" and send the operator looking for a switch that does not
exist.

**3. A third state, because there are two different owners.** Until now a radio
had two states: ready, or missing a permission the operator could grant. A core
build produced the second one forever — `checkSelfPermission` answers `DENIED`
for a permission the manifest never declares — so the row said *"needs
android.permission.BLUETOOTH_SCAN"* and offered a request Android refuses
instantly. `MeshProfile` (pure Kotlin, no `android.*`) takes the permissions the
*package* declares — `PackageManager.getPackageInfo(..., GET_PERMISSIONS)` — and
answers `GRANTED` / `MISSING` / `NOT_IN_BUILD` per radio, plus a headline
`core` / `mesh` / `partial` / `unknown`. `NOT_IN_BUILD` outranks everything else
in the row: our own Bluetooth switch, the system radio and a dialog are all
irrelevant to a radio that is not in the app. A partially stripped build (a host
that removes one permission) is `partial`, and the per-radio rows stay
authoritative — the headline is a summary, not the measurement.

**4. Unreadable is `UNKNOWN`, not `CORE`.** The package query can fail. `null`
then means "not measured": the mode is `unknown`, `notInBuild()` is empty, and
every radio reports as it would in a full build. The alternative — collapsing a
failed read into "no radios" — would hide a working radio behind a ROM quirk,
which is the same mistake D80 forbids the Doctor from making.

**5. One profile runs the tests.** The two variants have identical sources, so
running the suite twice would double the longest gate step to prove nothing.
Gates and CI run `:engine:testMeshDebugUnitTest`; the difference the profiles
actually have — the merged manifest — is measured where it exists:
`tools/check-embed` now builds a `core` host **and** merges a `mesh` host, then
asserts the merged manifests: core has no Bluetooth, Nearby Wi-Fi or location
permission and no radio feature; mesh still declares them; both keep what the
server needs.

*Deliberately not done:* a `GromEmbed` option for the profile (it is a manifest,
not a runtime setting, and an option would suggest a build can change it);
`tools:node="remove"` as the documented mechanism (it is ten lines a host must
remember, and getting it wrong fails silently — one `missingDimensionStrategy`
line fails loudly); disabling the unused variant's unit-test task (AGP 8.11
deprecates both `VariantBuilder.enableUnitTest` and `unitTestEnabled`, and the
task simply not being run by the gates is the simpler truth); splitting the
runtime into core/mesh modules (no behavioural difference to justify it while the
only difference is a manifest); and adding an onboarding screen, an AAR
publication or a host-controlled notification — each is a separate decision, and
none of them is needed to stop asking users for permissions the app does not use.

*Enforced by:* `MeshProfileTest` (the whole matrix, including the `null`
declaration), `MeshServiceTest` (the document carries `profile` and per-radio
`notInBuild`, and a failed read is `unknown`), `tools/check-embed` (core APK +
mesh manifest, merged-manifest assertions), `tools/test-policy` #92–#94,
`docs/TWO-IN-ONE.md` §3.1.1, `docs/EMBEDDING.md` §1.1, `docs/MESH.md` §2.1.

*The honest limit:* no physical phone has run either profile (B2). The radio
adapters are thin and not JVM-tested — what is tested is the decision they feed,
and the manifests they are merged from. A host that removes permissions by hand
instead of choosing the profile is not covered by the gate; it is covered by
`partial` at runtime, which names the radios that are gone.

## D116 — the foreground notification belongs to the host

The foreground service notification is the only part of an embedded server an
operator sees every day, and in v0.24.0 it said **"Grom is running"** on a channel
called *Grom server*, inside every host application. It was the last surface that
still spoke as Grom in somebody else's product, and it carried no way out: the
only way to stop a server a host had started was to find that host's own screen.
D115's note listed "a host-controlled notification" as a separate decision. This
is that decision.

**1. Four host fields, and `null` means "keep".** `GromEmbed.Options` gained
`notificationChannel`, `notificationTitle`, `notificationText` and
`notificationControls`. They follow the convention the port options already use:
`null` keeps what was stored (or the engine default), a value replaces it for this
and later starts, and a blank string resets the field to the default. A host that
passes nothing keeps exactly the notification it had, so this is additive for
every existing embedder and for the standalone app, which never touches
`GromEmbed` at all.

**2. The decision is pure Kotlin, and the text is cleaned before it is drawn.**
`EmbedNotification` (no `android.*`) resolves the host's request against the
engine's defaults and cleans every field: control characters — including a pasted
newline and the Unicode line separators Android breaks on — collapse to a space,
runs of whitespace collapse, the string is trimmed, and each field is capped
(channel 40, title 64, text 120 characters) without splitting a surrogate pair.
A long translated string therefore degrades in the layout instead of burying the
title. An empty result becomes the default, never an empty title.

**3. The notification can never become a leak.** It draws the host's strings and
the engine's own constants and nothing else. No token, port, path, bind address or
error message is interpolated, and there is deliberately no API that would let a
host inject runtime state: the notification is not a status surface, and the
Doctor and `statusJson` already exist for that. The wording is stored **only**
because a sticky restart arrives with no intent; the four keys live in `GromPrefs`
— the non-secret store, next to `start_on_boot` and the port — and the token
stays in `SecureStore`. The contract on the host is written down: no credential in
the notification text.

**4. `Stop` and `Restart` are same-package broadcasts, and the receiver is not
exported.** Both buttons are `PendingIntent.getBroadcast` with `FLAG_IMMUTABLE`
and an explicit component pointing at `GromNotificationActions`, which `:engine`
declares `exported="false"` with no intent filter. There is no permission and no
uid check because there is nothing to check: no other package can deliver to the
component, and a holder of the notification cannot rewrite the action.
`NotificationAction.decide` compares the action **exactly** — no prefix, no
fallback branch — so an unknown string is ignored and never becomes `Stop`, which
is the destructive one.

**5. `Restart` rebuilds the runtime in place, and that is not a shortcut.** The
obvious implementation — stop the service, start it again — cannot work: on
Android 12+ a foreground-service start from the background is refused, so a
restart from a notification would leave the operator with a stopped server and no
way to bring it back. The service therefore rebuilds `ServerRuntime` on its own
thread (`stop()` + `start()`, keeping the service, the foreground state and the
notification) and re-posts the notification when the attempt settles. If the
runtime did not come back, the content line is replaced by one engine sentence —
*Restart failed — open the app for details* — because leaving the host's "is
serving" line above a server that is not running is the same class of lie the
Doctor rules exist to prevent. It carries no exception text: the app screen has
that.

That rebuild exposed a latent defect: `ServerRuntime.stop()` shuts its supervisor
executor down — a deliberate "nothing outlives the service" — and the executor was
a `val`, so a second `start()` on the same instance scheduled onto a terminated
pool and threw `RejectedExecutionException`, *after* the control and data planes
were bound. No existing path stopped and started one runtime, so nothing had ever
reached it; the first `Restart` tap would have failed every time. The executor is
now re-created when it is found shut down, and policy #99 holds both halves.

**6. The wording is refreshed, not frozen.** The extras on the start intent are
authoritative for that start; the stored copy is the durable one. A start
delivered to an already-running service (what `startForegroundService` does) is
persisted *and* re-posted, so a host that changes its wording sees it without a
restart. Neither half is redundant: without the intent the change would only
appear after the process died, and without the store a sticky restart would fall
back to "Grom is running".

*Deliberately not done:* a notification per project (one server, one
notification); a host-supplied `PendingIntent` (a host that could aim it anywhere
could aim it at its own exported component, which is a different trust question
and not needed to stop a server); a custom small icon (the host's icon would have
to be a resource id in the library's namespace, and `setSmallIcon` falls back
badly when it is wrong); and a notification "state" line with ports or addresses —
that is `statusJson`'s job, and D59 keeps addresses out of surfaces that are read
at a glance.

*Enforced by:* `EmbedNotificationTest` (defaults, reset semantics, control
characters, caps, surrogate pairs, idempotence, field layering),
`NotificationActionTest` (the decide matrix and every lookalike string),
`EmbedExampleTest` (the host's own copy is used, and it is short), `tools/check-embed`
(merges a host that sets the wording and asserts the receiver arrives
`exported="false"` with no intent filter, and that the host did not declare it),
`tools/test-policy` #96–#99, `docs/TWO-IN-ONE.md` §3.4.2, `docs/EMBEDDING.md`.

*The honest limit:* no physical phone has shown this notification (B2). The
receiver, the `PendingIntent` and `Notification.Builder` are Android surfaces that
cannot run on the JVM, so what is tested is the decision they call and what is
built is the manifest they live in. A device that refuses the broadcast, and a
vendor ROM that draws actions differently, are unknown until someone installs it.

## D117 — WAN rendezvous is a directory of signed claims, and a punch is three signed signals
**ACCEPTED.** A phone behind CGNAT has no inbound address. The existing answer is
a reverse SSH tunnel to a VPS (D105–D111), which works but needs an SSH account
and a VPS. This decision adds the *layer above* that: a rendezvous node that maps
an identity to its current addresses, and a hole-punch that tries to remove the
relay from the data path.

The four rules that keep it honest:

**1. The rendezvous node is not trusted, and stores no content.**
`RendezvousRecord` is signed by the identity it names; `RendezvousBook` keeps the
highest `sequence` while it is fresh, and refuses a full book rather than evicting
a live entry. A relay that withholds a record causes a timeout; a relay that
invents one cannot pass `Ed25519.verify`. The record carries endpoints — never a
message, a key, or a password.

**2. A punch is signalling only.** `PunchSignal` is `OFFER → ANSWER → CONFIRM`,
each signed, inside a ±120 s replay window, with a `sessionId` fixed by the
initiator. The relay's `observed` address is deliberately **outside** the
signature and must never become an identity. No application byte crosses the
rendezvous node in a punch.

*Amendment (v0.31.0, D133):* this paragraph said "only the relay can know it".
The code does not do that: `GromRelay.java` reads `observed` from the request body
and forwards it, and has no `getRemoteAddress` call, so the field is a claim by
the sender rather than a measurement. It remains unsigned and untrusted either
way, which is the property the decision actually protects. Deriving it from the
socket is listed as open work in `docs/WAN.md` §2.2, not done.

**3. The route is chosen from measurements, and defaults to the relay.**
`Reachability.decide` claims `DIRECT` only for a public side, `HOLE_PUNCH` only
for two cone NATs or a datagram that already arrived, and falls back to `RELAY`
for a symmetric side or an unmeasured NAT. A wrong "direct" costs a timeout on
every call; a relay always works, only slower. `NONE` is a real answer, so a
caller cannot retry forever without saying so.

**4. This ships the decision, not a socket.** Like `superserver/nostr` (policy
#23), the `wan/` package opens no socket, resolves no name and runs no timer. The
transport that uses it is the operator's own relay, outside the process (D16:
Grom does not call out by itself). That keeps the whole layer pure Kotlin under
JVM tests and keeps the phone's battery and reachability policy where it already
lives.

*Deliberately not done:* a built-in STUN client (a new dependency and an outbound
call); a central Grom relay service (a trust and cost decision, not code); UDP
transport in the engine (D47 keeps TLS and the data path outside); and storing
records on disk (a fresh record is cheap; a stale stored one is a liability).

*Enforced by:* `WanEndpointTest`, `RendezvousRecordTest`, `RendezvousBookTest`,
`PunchSignalTest`, `ReachabilityTest`, `tools/test-policy` #100, `docs/WAN.md`.

## D118 — the offline mailbox holds ciphertext only, and the outbox waits for an ACK
**ACCEPTED.** A peer that is asleep cannot be reached; a message that is dropped
is lost. Store-and-forward fixes that, and the relay that stores it must not be
able to read it.

**1. The envelope has no plaintext field.** `MailboxEnvelope` is `id`, sender,
recipient, `ciphertext`, `nonce`, `createdAtMs`, `expiresAtMs` — and nothing
else. `fromJson` additionally refuses a document that carries `text`, `body`,
`content`, `message`, `plaintext`, `payload`, `data` or `secret`. Grom cannot
*verify* that the bytes are encrypted (it does not hold the key and must not), so
the guarantee is: nothing Grom writes is readable, and nothing shaped like
plaintext is accepted.

**2. Delivery deletes.** `FileMailboxStore.remove` is called by `Outbox.ack`, and
a message that expires or exhausts its retries is removed too. The mailbox is a
courier, not an archive.

**3. The outbox dedupes, orders and retries.** `Outbox` keys by message id (a
replayed batch is a no-op), preserves per-recipient order (an older message
blocks a newer one to the same peer, and does not block another peer), backs off
exponentially (15 s → 30 min, eight attempts) and removes a message only on an
ACK or on expiry. An `IN_FLIGHT` message that is never acknowledged returns to
`PENDING` on the next attempt, so a lost ACK costs one duplicate attempt, never a
lost message.

**4. Bounds are part of the format.** 256 KiB per payload, a 24-hour maximum TTL
(a stale ciphertext is worthless), 512 messages and 16 MiB per recipient. A full
mailbox refuses with a named result, never evicts a live message.

*Deliberately not done:* a server-side queue that outlives its TTL (that is an
archive, and an archive is a different privacy decision); a per-message receipt
the sender can query without the recipient's key (it would leak who is talking to
whom); and compressing or inspecting the ciphertext (both require reading it).

*Enforced by:* `MailboxEnvelopeTest`, `FileMailboxStoreTest`, `OutboxTest`,
`tools/test-policy` #101–#102, `docs/WAN.md`.

## D119 — contacts are public keys, and a merge is a total order
**ACCEPTED.** Multi-device sync needs two things Grom did not have: a way to
remember a peer's key, and a way for two devices to agree on a shared state.

**1. A contact never changes its key in place.** `ContactBook.add` refuses a
different public key under a known node id with `KEY_CONFLICT`; the operator must
remove and re-add. A node id is a hash of the key, so the alternative would let an
import silently swap the key a fingerprint was verified against. A contact has no
private-key field, and `verify` is the only thing that makes it trusted.

**2. A merge must be commutative and idempotent.** `StateSync.merge` orders by
`version`, then `updatedAtMs`, then `deviceId` — a total order, so two phones that
receive the same batches in either order agree. A tombstone wins by the same rules
and carries no value. A secret-shaped value (a private-key header, `nsec1…`,
`bearer …`, `password=`) is refused at merge time, because a state map is not a
vault and a caller that put a secret there would find it in every export.

*Deliberately not done:* automatic contact import from a rendezvous record (a
signed record proves the key, not that the operator wants it); last-writer-wins on
wall clocks alone (phones disagree); and a delete that is a plain removal (it
would resurrect on the next sync from a device that had not seen it).

*Enforced by:* `ContactBookTest`, `StateSyncTest`, `tools/test-policy` #103,
`docs/WAN.md`.

## D120 — reachability is measured, and the device window is bounded and address-free
**ACCEPTED.** "The server is running" and "a peer can reach it" are different
sentences, and the dashboard only knew the first. `ConnectionState` projects the
status document into `RELAY / LAN / LOCAL / OFFLINE / UNKNOWN` from measured
facts, with `UNKNOWN` whenever a fact was not measured — an unmeasured network is
never called `LAN`, and a bind whose address left the device (D114) is `OFFLINE`,
not `LAN`.

`TelemetryWindow` records what a real phone does — network changes, screen state,
memory, battery, restarts, relay reconnects — in a bounded, in-memory ring (256
samples, 24 hours), with a kind and one number, never an address or a message. A
status read samples at most once a minute; nothing persists. This is the device-
test surface the project has been missing, and it is deliberately not a logger.

*Enforced by:* `ConnectionStateTest`, `TelemetryWindowTest`,
`tools/test-policy` #104, `docs/WAN.md`, the `reachability` and `telemetry`
blocks in `GET /v1/status`.

## D121 — an unclean stop is a decision, and a damaged identity is a refusal
**ACCEPTED.** `START_STICKY` brings the service back and every store already writes
temp-then-rename, so the common recovery case is "nothing to do". `StoreRecovery`
decides the uncommon one from the files it is handed: a `.tmp` is quarantined, a
damaged optional store is dropped and the rest is served, and a damaged **required**
store (identity, pairing) means **refuse to start**. Recreating an identity empty
would mint a new node and orphan every peer — a red screen with a reason is the
lesser failure. The only path to `FRESH_START` is that there was nothing to serve.

*Enforced by:* `StoreRecoveryTest`, `tools/test-policy` #105.

## D122 — the client endpoint is configuration, never a code branch
**ACCEPTED.** `ServerEndpoint` turns one configuration value into the base URL a
client uses: `local:<port>` for the server on this phone, or a full `http(s)://`
URL for any other. The caller — the same `GromConnectClient`, the same calls —
does not change when the server moves. A bare `host:port` is refused, because
guessing a scheme would silently choose a security level, and an empty value
falls back to nothing rather than to a public host.

*Enforced by:* `ServerEndpointTest`, `tools/test-policy` #106, `docs/WAN.md`.

## D123 — the relay is the operator's program, not a Grom module
**ACCEPTED.** v0.26.0 decided *that* a relay is a path (`Reachability`), and said
the node itself was the operator's. This decision makes that node concrete without
turning Grom into a hosting platform: `tools/grom-relay` is a **single-file JDK 17
program** — the same shape as `tools/grom-hub` and `tools/grom-fleet` — with one
inbound listener, a filesystem store, and no Docker, PostgreSQL, systemd unit or
Gradle module. It is not embedded in the phone and the phone never starts it.

Binding is loopback by default and a non-loopback address is refused unless the
operator passes `--acknowledge-public`, because the relay would otherwise be
reachable without TLS in front of it (D47). The relay never terminates TLS.

*Deliberately not done:* a central Grom relay service (a trust and cost decision,
not code); a UDP listener for real hole-punch observation (the HTTP relay cannot
see a UDP mapping, so `observed` stays null and the peer falls back to the relay,
which is honest); an application-hosting runtime inside Grom (that is Phase 1B).

*Enforced by:* `tools/test-relay`, `tools/test-policy` #107, `docs/WAN.md` §11.

## D124 — the relay is self-certifying and ciphertext-only
**ACCEPTED.** A node id is a hash of its Ed25519 public key, so a request that
carries the public key plus a signature over the canonical string proves who is
calling without a directory. The relay therefore requires five headers on a
mailbox call — the data plane's four (`x-grom-key`, `-timestamp`, `-nonce`,
`-signature`) plus `x-grom-public-key` — and refuses unless
`keyId(publicKey) == x-grom-key` and the path's node id equals it. No registration
step and no stored key table exist.

A published rendezvous record and a punch signal are already signed by the
identity they name, so those two routes need no headers; the relay verifies the
document itself. A mailbox envelope is ciphertext by construction and the relay
refuses a document carrying a plaintext-shaped field; a message is deleted on
acknowledgement, never archived. A replayed nonce is refused, a timestamp outside
±300 s is refused, and every store is written temp-then-rename, mode 0600.

*Enforced by:* `tools/test-relay` (27 checks, over a real socket),
`WanRelayClientTest`, `tools/test-policy` #108–#109.

## D125 — the phone speaks the relay through the existing signed scheme
**ACCEPTED.** The phone side is `app.grom.sdk.relay.WanRelayClient`: a normal SDK
client that uses the same `GromTransport` and `GromSigner` as every other call, and
the same `canonicalString` the data plane verifies. There is no new signing
scheme and no new dependency. The client holds a public key and a signer; it never
holds a private key, and its constructor refuses a signer whose key id does not
match the public key.

Local and remote stay one configuration value (D122): the same client talks to a
relay on loopback, a VPS or a Cloudflare Tunnel. The inbox path is built from the
node id derived from the public key, and no method accepts another node's id, so
"read someone else's mailbox" is not expressible in the API.

*Deliberately not done:* an automatic announcer inside `ServerRuntime` (D16: the
phone does not call out by itself; a host or tool drives the client); a background
timer (nothing new ticks); and a persistent publisher sequence store (the engine
exposes `AnnounceSequence.next`; the host persists the value it owns).

*Enforced by:* `WanRelayClientTest`, `AnnounceSequenceTest`, `tools/test-policy`
#110, `docs/WAN.md` §12.

## D126 — Grom hosts the operator's Node programs, and only as programs
**ACCEPTED.** A hosted program is a definition, not a binary. It is a `.js`
file inside its own directory, run by the Node runtime that already ships as an
APK native library, executed from `ApplicationInfo.nativeLibraryDir` — the
mechanism D34 established for the agent, reused rather than reinvented. Nothing
is `execve`d from app-private storage, which Android denies for apps targeting
API 29+.

Every decision lives in a pure object (`AppSpecValidator`, `AppPorts`,
`AppSupervisor`, `AppLayout`, `AppLauncher`) so the JVM tests cover it;
`AndroidAppManager` only spawns, pipes and probes. One supervisor per program:
one broken program cannot quarantine its neighbours.

Isolation is not a promise, it is construction: one directory tree per program,
an environment built from scratch rather than inherited, reserved supervisor
variables that a definition cannot set, an entry that must stay inside the
program's directory, and a bounded log that redacts secrets on the way in.

*Deliberately not done:* package installation (there is no `npm` on the device
and the server does not reach the network — D16); a reverse proxy per program;
a wake lock for the whole server; dynamic code loading from an operator upload.

*Enforced by:* `AppSpecTest`, `AppPortsTest`, `AppSupervisorTest`,
`AppLogBufferTest`, `AppLayoutTest`, `AppRegistryTest`, `AppLauncherTest`,
`tools/test-policy` #111–#114, and `docs/APPS.md`.

## D127 — SQLite is the default store, PGlite is the opt-in PostgreSQL
**ACCEPTED.** Measured on the bundled runtime (not on a desktop Node):

| | SQLite (`node:sqlite`) | PGlite 0.6.1 | PostgreSQL 18.7 (Termux) |
|---|---|---|---|
| Runs inside a Grom app | yes | yes | **no** — `execve` from app storage is denied, and the Termux prefix is compiled in |
| RSS | ≈43 MB | ≈310 MB | n/a |
| Boot | ≈0 ms | ≈14 s | n/a |
| PostgreSQL SQL (JSONB, UUID, `NUMERIC(78,0)`, `RETURNING`, `ON CONFLICT`, `FOR UPDATE`, PL/pgSQL, advisory locks) | no | **verified yes** | yes |
| Wire protocol for `pg` clients | no | **verified yes** (`pglite-socket`) | yes |

SQLite is therefore the default, and PGlite is selected only when PostgreSQL
semantics are required and the memory budget allows it — the rule lives in
`AppBackendDecision`, including the downgrade when memory is tight, because a
downgrade an operator cannot see is a silent lie.

One measured trap is recorded rather than papered over: `node:sqlite` returns a
large `NUMERIC` as an IEEE-754 double (`123456789012345678901234567890` became
`1.2345678901234568e+29`). A financial program must store amounts as `TEXT` or
as integer minor units. PGlite does not have this problem; its `NUMERIC(78,0)`
round-tripped exactly.

*Deliberately not done:* bundling PGlite (29 MB of `node_modules`, dead weight
for every operator who does not need it); bundling a PostgreSQL server (not
runnable); introducing a new database runtime for a use case SQLite covers.

*Enforced by:* `AppSpecTest` (backend decision), `AppLayoutTest` (where each
backend's files live), `tools/test-policy` #115, and the measurements in
`docs/APPS.md` §3.

## D128 — A hosted program's secret is sealed at rest, and an unreadable one stops it
**ACCEPTED.** An environment entry named in `AppSpec.secretEnv` is written
through `AndroidKeystoreSecretBox` (AES-256-GCM under a non-exportable Keystore
key) exactly as the SSH credential and the AI key already are. The registry
document therefore never contains the credential, and a definition that declares
a secret with no way to seal it is **refused** rather than written in the clear:
`APP_REGISTRY_WRITE_FAILED`, nothing written.

The failure direction is the interesting half. A sealed value that cannot be
opened (key rotated, backup restored on another phone, corrupted ciphertext) is
**named** in the status document as `secretUnreadable`, and the manager refuses
to start that program with `APP_SECRET_UNREADABLE`. The alternative — starting
it without the value — fails later inside the program, where it looks like a
program bug instead of a missing key.

The definition still loads and is still listed, so the operator can see the
program and re-enter the key; dropping it from the registry would be the same
"it vanished" lie D121 forbids.

*Deliberately not done:* sealing every environment value. Sealing is a declared
choice per name, because a program's `RPC_URL` is configuration, not a secret,
and a document nobody can read is not more secure, only harder to repair.

*Enforced by:* `AppSecretsTest`, `tools/test-policy` #116, `docs/APPS.md` §5.2.

## D129 — Backup is an archive with a checksummed manifest, and restore is all-or-nothing
**ACCEPTED.** One program's state is copied into a directory holding
`manifest.json` (one `path`, `size`, `sha256` per file) plus `data/` and,
optionally, `app/`. Three rules make a restore safe:

1. **Nothing in the archive is trusted.** `..`, an absolute path, a backslash
   and an empty segment are refused (`RESTORE_UNSAFE_PATH`) before any file is
   opened; a symlink is neither followed nor recreated, because its target may
   be outside the program's directory.
2. **Every file is verified before anything is written** — size and SHA-256. A
   mismatch refuses the whole restore, so a tampered archive can never leave a
   half-replaced application.
3. **Restore is all-or-nothing**, and overwriting live data needs
   `replace=true`: unpack into a sibling temporary directory, then swap.

Backups live outside the programs' root (`files/grom/app-backups/<id>/<epoch>`),
so an archive can never collide with a program id and `uninstall` cannot take
its own backups with it.

*Deliberately not done:* a tarball format (it needs a format decision and a
library for no benefit here); automatic scheduled backups (a timer that writes
to flash is an operator's choice, not a default).

*Enforced by:* `AppBackupTest`, `tools/test-policy` #117, `docs/APPS.md` §5.5.

## D130 — The wake lock belongs to running programs, and every window is bounded
**ACCEPTED.** A partial wake lock is held **only while at least one hosted
program is running**, acquired for a bounded window (`MAX_HOLD_MS`, ten
minutes) and renewed on the supervisor tick, released when the last program
stops and on service shutdown.

This is deliberately narrower than "keep the server awake": a lock held for the
whole server drains a battery for a phone that hosts nothing, which is the
trade D126 already refused. Because the window expires on its own, a leaked
lock costs at most one window; because it is renewed only while the reason
exists, a stopped program cannot keep the phone awake.

*Deliberately not done:* per-program locks (there is nothing to differentiate —
the CPU is either awake for the runtime or not), and a lock that survives with
no programs (that is a battery bug with a permission attached).

*Enforced by:* `AppPowerPolicyTest`, `tools/test-policy` #118, `docs/APPS.md`
§7.

## D131 — The menu explains itself, and the explanation is derived from the menu
**ACCEPTED.** The header menu is the only way into every section (D68), and it
grew to fourteen rows whose names are accurate but not self-evident: "External
servers", "Server network", "Hosted apps" and "Runtime & supervision" all
describe a similar kind of thing from different angles, and a first-time
operator has no way to tell which one answers their question. A fifteenth row,
**"How each option works"**, sits last in the menu and opens one card per row:
what it does, when to use it, what you get.

The list is **derived from `MenuModel.entries()`**, never written beside it. A
legend kept as a second list drifts the first time a section is added, and the
drift is invisible — the screen still looks complete, which is worse than an
empty one. `GuideModel` maps each menu key to its three paragraphs and returns
them in menu order; `GuideModelTest` asserts set equality with the menu for
**both** roles, and the policy gate pins the same shape statically.

The heading is the menu entry's own `titleRes`. Renaming a section cannot leave
a stale title on the legend, because there is only one title.

Three paragraphs, not one, because they answer different questions: *what*
distinguishes two similarly-named rows, *when* is the only part that helps
someone decide, and *what you get* turns an abstract name into an expected
outcome. Cards are separated by a divider so a reader hunting one row is not
lost in a wall of text.

The legend explains itself too: it is a row in the same menu, and omitting it
would leave exactly the gap this screen exists to close.

The text is static and holds no status document, so it can never claim that
something is currently running — the same rule `HelpModel` follows (D62).

*Deliberately not done:* per-row "?" buttons or long-press tooltips (an
undiscoverable affordance on a list row, for a dialog that already exists);
rendering markdown or HTML (the other sections are plain `TextView`s and a
renderer would add a dependency for no benefit); linking each card to its
section (the menu is one tap away, and a second navigation path through the same
dialog is a trap); and per-role rewording of the shared entries (`update`,
`invite`, `help` mean the same thing in both builds — the *set* is what differs,
not the words).

*Enforced by:* `GuideModelTest`, `MenuModelTest`, `tools/test-policy` #121–#123.

## D132 — the menu scrolls, because a row that is clipped is a row that does not exist
**ACCEPTED.** D131 added a fifteenth row to the header menu. The menu was built
as a plain vertical `LinearLayout` inside a `WRAP_CONTENT` dialog, with no
scroll container. Fifteen rows at roughly 60dp are about 900dp, and the dialog
padding and close button add more; a phone window is commonly 700–900dp. The
window manager does not shrink that content — it clips it. The rows below the
cut line (`Update`, the invite card, "How Grom works" and the legend itself)
were still in the source, still in the APK, and could not be tapped.

That is the worst shape a UI defect can take: nothing is missing from the build,
no test fails, and the screen looks complete while a third of the menu is gone.
The operator's report — "the guide is not there, there is no update option" —
was accurate about the screen and wrong about the APK.

The menu is now wrapped in a `ScrollView`, and the window height is measured
once and capped at 86% of the screen. Below the cap the list does not scroll
and looks exactly as before; above it the bottom rows are reached by scrolling.
The cap is measured rather than fixed so a four-row `peripheral26` menu stays a
small dialog instead of becoming a full-height one.

This is a layout fact, so no JVM test can see it; the guard is policy #126,
scoped to `showMenu` on purpose. A file-wide grep for `ScrollView` would pass on
`showSection`, which has had one all along, and would miss the regression
entirely.

*Deliberately not done:* grouping rows into collapsible sections (a second
navigation model for a list that is now scrollable); a fixed row height (the
two-line rows are what make the names readable); and moving `Update` to the top
(the order is a product decision, D68/D69 — reachability, not rank, was the
defect).

*Enforced by:* `tools/test-policy` #126.

---

## D133 — The gateway is the only route to a hosted program, and it carries no credential

**Status:** accepted and built (`superserver/AppGateway.kt`,
`superserver/net/LoopbackTransport.kt`, `SuperRouter.kt`, `http/Router.kt`).
**Supersedes nothing.** Implements master-plan T-16/T-17 and S5-R066. The design
was already written down in §C.1 and §G.7 of the master plan; this record is the
decision to build it exactly that way, and the list of what it refuses.

**1. One route, and it is a bridge, not a reverse proxy.** A program binds
`127.0.0.1:<allocated>`. The world reaches it only through
`/v1/apps/{id}/proxy/<path>`, which authenticates like every other `/v1` route
(S5-R010) and then dials the program's own loopback port. The loopback plane gets
the same bridge at `/grom/v1/apps/{id}/proxy/<path>` so an operator can probe a
program without publishing anything. Both doors use one implementation: two
bridges with two rule sets is how a control-plane bypass gets built one refactor
at a time.

**2. The port comes from the server, never from the request.** The path is a
path; it is never an authority. `AppPorts` lets an operator pin a program
anywhere above 1024, which includes 47001 — so the gateway refuses any target in
the set Grom itself binds (control plane, data plane, LAN beacon, the live
data-plane port) with `502 PROXY_TARGET_REFUSED` and opens no socket for it.
Without that check the gateway would be a publicly authenticated path to the
control plane, and the mistake would be a configuration edit, not an exploit.

**3. Only a live program is dialled.** A program in `BACKOFF` or `QUARANTINED`
still remembers its port; proxying to it reports a timeout where the truth is "it
is not running". `AndroidAppManager.runningPort` therefore returns a port only
while the process `isAlive`, and everything else is `503 APP_NOT_RUNNING`.

**4. Grom's credential does not cross.** `Authorization`, `Cookie`, and every
`X-Grom-*` are stripped in both directions, and a program's `Set-Cookie` is not
relayed. The credential that authenticated the request belongs to the server; a
program that received it could replay an operator session, and a program that
returned it could hand the key back to a caller. Ordinary end-to-end headers
(`Accept`, `Content-Type`, …) still pass, so a normal program keeps working.

**5. No upgrade.** An `Upgrade` header is `501 NOT_SUPPORTED` naming
`websocket`, decided **before** the socket opens (D46). There is no frame
protocol on either plane, and a bridge that forwards one would be speaking a
language it cannot bound.

**6. Three grants, because three different decisions.** `apps.read` sees the
catalogue; `apps.call` reaches one program; `apps.control` starts and stops it.
`apps.control` is deliberately absent from `PeerScope.PEER_GRANTABLE`: a paired
device may use a program and may not decide whether it runs, and the approval
dialog must not be able to offer it. `apps.read` and `apps.call` are grantable,
because reaching one program is exactly what a paired device is paired for.

**7. A proxied body is bytes, and keeps its type.** `SuperResponse.Raw` exists so
a program's `Content-Type` and body survive; forcing `application/json` (as
`SuperResponse.Json` does) would corrupt every image and every HTML page. The
head is still built by the server, with `Connection: close`, `Cache-Control:
no-store`, `X-Content-Type-Options: nosniff`, and a header sanitiser that removes
CR, LF and NUL so a program cannot split a response.

**8. Rollback was not routed, because there was nothing to roll back to.** At
the time this decision was written, T-03 (`apps/ReleaseStore.kt`) was not built,
so `/v1/apps/{id}/rollback` answered `404` — the same answer as any other path
that does not exist, rather than a `501` that promises a feature. **Amended by
D134:** the store now exists and the route is served under `apps.control`.

*Deliberately not done:* a per-program hostname (a name in front of the gateway
is a separate decision, and the tunnel already solves reachability); connection
pooling to a program (one socket per request is the whole safety argument);
forwarding the operator's `Authorization` (see §4); and a UI to publish a program
(the section shows state, and publishing is not a one-tap action).

*Enforced by:* `GatewayTest` (15 cases over a real loopback program — the
credential, the upgrade, the Grom port, the traversal path, the body cap, the
chunked body, the dead port), `AppsRouterTest` (13 cases — the three grants, the
non-grantable control scope, releases as a read, rollback as a control), and
`tools/test-policy` #127–#132 (the gateway) with #133–#136 (releases).

## D134 — A release is a stored directory, and a rollback is a file operation

T-03 asked for "release layout, pointer files, retention, atomic staging rename".
`apps/ReleaseStore.kt` implements it as the smallest thing that can survive a
process death and be tested without a phone.

**1. The release is a directory beside a metadata file, not inside it.**
`apps/<id>/releases/<version>/` is exactly the program's code. `proven`, the
creation time and the sizes live in `releases/<version>.json` — a sibling, so
the directory that becomes `app/` on a rollback contains nothing this class
invented. `current` and `previous` stay plain text files holding one version
each, the same shape the master plan's §G.5 describes.

**2. A version is a grammar, checked before it is a path.** `VERSION_PATTERN` is
`MAJOR.MINOR.PATCH` with an optional dotted tag. `releaseDir` builds a directory
name out of the string, so `../x` is refused as a malformed version before any
`File` is constructed from it. Three entry points (`create`, `commit`,
`activate`) re-check it themselves rather than trusting a caller.

**3. Every write lands through a staging name and one `renameTo`.** A release is
copied into `releases/<version>.staging/` and renamed into place; `app/` is
copied into `app.swap/` and renamed over it. A half-copied release is never
visible under its final name, and a failed swap puts the old directory back.

**4. `previous` is written before `current`.** On a commit the order is: rename
the release, write its metadata, write `previous`, write `current`. If the
process dies anywhere before the last write, `current` still names the release
that was running. The store does not have a transaction log; it has an order.

**5. The snapshot is a copy, and the manager stops the program first.**
`create` does not move `app/`; it copies it. The manager stops a running program
for the copy and restarts it afterwards, because a snapshot of a directory being
written is a torn snapshot, and the whole point of the store is that a release is
what ran.

**6. Rollback materialises through the same staging rename.** The program is
stopped, `releases/<previous>/` is copied into `app.swap/`, `app/` is renamed
aside, the swap takes its place, the old directory is deleted, and the two
pointers are flipped. No network, no compiler, no rebuild. When the restart after
a rollback fails (a release whose entry point is missing), the rollback is still
reported as done and the start failure is attached **beside** it: the version did
change, and hiding that would hide which one is on disk.

**7. Retention protects three things by name, and reports the fourth.** `current`
and `previous` are never pruned. Among the rest, only `proven` releases are
candidates; with the default five that is current + previous + three older.
Unproven releases are left alone — retention is not the place to delete something
that never proved itself. The bytes reclaimed are returned, not assumed, because
a phone has 32 GB. A staging directory older than an hour is swept, because no
live deploy can own one that old.

**8. A symbolic link is refused, never followed.** `scan` and `copy` both stop on
a symlink and answer `RELEASE_UNSAFE_FILE`. A link inside a program's tree can
point at another program's data, and a release that copied it would put that
data under the release's name. The same reason `AppBackup` refuses links (D129).

**9. The routes split by grant, and the control scope decides.** `GET
/v1/apps/{id}/releases` is `apps.read`; `POST /v1/apps/{id}/rollback` is
`apps.control`, the one scope `PeerScope.PEER_GRANTABLE` does not contain. A
paired device may read a program's versions and may not replace the code it runs.
The loopback plane gets three routes of its own (`/grom/v1/apps/releases`,
`/grom/v1/apps/release`, `/grom/v1/apps/rollback`) so an operator does not need
the data plane to do it.

**10. The store records the verdict it is given; it does not measure one.**
`create` takes a `proven` flag and `commit` takes one. `AndroidAppManager
.createRelease` passes `true`, and that is exactly what it means there: the
operator chose to keep the code that is installed, so the store records that
choice — **not** a health probe, which it never runs. `commit(proven = false)`
stores a candidate without moving the pointers and without letting retention
delete it. The measured gate that makes a candidate `proven` is T-04, and the
deploy transaction that calls it is T-11; this class is the file layer both
need.

*Deliberately not done:* the deploy transaction (T-11), the local and HTTPS
sources (T-12/T-13), the health gate (T-04), a UI button (which needs a Binder
method, so API 14), signing a release, encrypting a release at rest, and any
per-program hostname. None of them is required for a rollback to be a file
operation, and each is a bigger decision than this one.

*Enforced by:* `ReleaseStoreTest` (23 cases when T-03 landed, 34 today — create, commit, the two pointers,
the staging rename, retention and its byte count, unproven protection, both
rollback directions, a broken pointer, a symlink, the version grammar),
`AppReleaseManagerTest` (5 cases — the manager's create/list/rollback wiring,
the missing-entry guard, and the unknown-id answer, all without spawning a
process), `AppsRouterTest` (13 cases — releases as a read, rollback as a
control, the non-grantable scope), `RouterTest`/`AppsRoutesTest` (the three
control-plane routes), and `tools/test-policy` #133–#136.

## D135 — A release is proven by its own health endpoint, and the gate is a decision

T-04 asked for the deploy health gate that §G.4 describes: "2 consecutive
successes within `graceMs`", with `FAILED`, `TIMED_OUT` and `UNSTABLE` kept
apart. `apps/HealthGate.kt` implements it as a pure object, `HealthGateRunner`
drives it, and `AndroidAppManager` connects the verdict to `ReleaseStore`'s
`proven` flag.

**1. It is not the agent's gate.** `core/HealthGate.kt` parses `GROM_READY <pid>`
from the single agent Grom owns — a stdout handshake. The deploy gate asks an
operator's program, over a socket, whether its declared `healthPath` answers.
The two files do not import each other and policy #137 pins that, because folding
them together would make "the agent said hello" and "the program serves" one
signal. The supervisor keeps its own arithmetic (`AppSupervisor`), unchanged.

**2. Four outcomes, because they have four repairs.** `PASSED` is N consecutive
successes at or before the deadline. `FAILED` is the candidate process exiting
while the gate is open — waiting out the grace would probe a corpse.
`TIMED_OUT` is the grace ending with zero successes: the program never came up.
`UNSTABLE` is the grace ending with successes but never N in a row: it came up
and then stopped. A running total of successes does not pass the gate; the streak
does, which is the whole objection §G.4 raises against a single probe.

**3. The deadline is checked before the answer is counted.** A success that
arrives after the grace did not arrive within it. A final verdict never changes:
a late observation cannot rewrite a pass or a fail.

**4. The loop is separated from the decision.** `HealthGateRunner.run` takes the
probe, the liveness check, the sleep and the clock as parameters. Production
passes `AppProbe`, the real process and `Thread.sleep`; the JVM tests pass a
queue of answers and a clock they advance themselves, so pass, flake, timeout,
never-up and death-during-the-gate are all deterministic and fast. The runner
also pins the cadence to at most `graceMs / 4`, so a short grace is not one
sample dressed up as a streak.

**5. `proven` is now measured, when measurement is asked for.**
`createRelease(requireGate = true)` runs the gate **before**
`ReleaseStore.create`. A failed gate returns its own code with `stored = false`
and stores nothing — §G.4 kills the candidate rather than keeping a version
nobody proved. The ungated `createRelease` keeps its old meaning and says so: the
operator asserts the installed code is worth returning to, which is not a
health result. A program that is not running is refused with
`APP_NOT_RUNNING`; measuring must not become a lifecycle action.

**6. The gate is an action, the verdict is a reading.** Running a gate holds a
program's health endpoint open for up to the grace window, so it lives on the
operator's loopback plane (`POST /grom/v1/apps/gate`). The data plane exposes
only `GET /v1/apps/{id}/gate` behind `apps.read`, and `status()` carries a `gate`
block per program (`null` until one ran). The manager is taken out of
`ServerRuntime`'s lock before either call, so a 30-second gate cannot stall the
server it supervises; policy #141 pins the order.

**7. It does not do the deploy.** The staged cutover — start a candidate on a
temporary port, gate it, stop the current release, rename, start, gate again,
roll back on failure (T-11) — is not built, and neither are the local/HTTPS
sources that produce a candidate (T-12/T-13). The gate is the decision that
transaction will call.

**8. It found a bug that made the gate unreachable.** `AppLayout.ensure()`
returns the directory it could **not** create and null on success
(`AppLayoutTest` asserts exactly that), but `AndroidAppManager.start` used
`ensure() ?: error("APP_DIRECTORY_FAILED")`, so every successful start answered
`APP_DIRECTORY_FAILED` and no hosted program could ever run. The end-to-end gate
test is what exposed it: a gate on a program that cannot start is a gate on
nothing. The check is now `if (layout.ensure() != null)`, and policy #142 keeps
the inversion from coming back.

*Deliberately not done:* the deploy transaction (T-11), the local and HTTPS
sources (T-12/T-13), a Binder method and UI action for the gate (API 14), a
per-program liveness/health scheduler change (the existing watchdog is unchanged),
and any measurement on a physical phone.

## D136 — A deploy is a transaction that proves the candidate before it replaces anything

T-11 asked for the staged cutover of §G.4: install a candidate, gate it, swap it
in, gate it again, roll back if the second gate fails. Two things made it more
than a copy: a program has **one** stable port and **one** `app/` directory, and
the first deploy of a program has no recorded release to go back to.

**1. The transaction is a pure decision.** `apps/DeployTransaction.kt`
(`AppDeploy`) owns the order of the steps and every rule about what a refusal at
each step means. It opens no socket, starts no process and touches no file: the
manager passes thirteen effect lambdas. `DeployTransactionTest` therefore asserts
the property the plan calls out — *the pointer is written last, so a crash before
it leaves the old release current* — as an assertion on a recorder, and policy
#143 pins that the file stays free of `java.io`, `java.net`, `Socket` and
Android imports.

**2. Promotion and publication had to be separated.** `ReleaseStore.commit`
promoted a staged tree and moved both pointers in one call. A staged deploy needs
the rename (step 5) without the pointer move (step 8), because between them the
release has to answer on the stable port. So the store now exposes `promote`
(rename + metadata, no pointer), `publish` (metadata `proven`, then `previous`,
then `current` last, then retention), `install` (materialise a stored release
into `app/`) and `restorePrevious`/`discardPrevious` for the one-generation undo.
`commit` is `promote` + `publish`, so the operator-driven release path is
unchanged; policy #144 pins that neither `promote` nor `install` can write a
pointer.

**3. The undo works even on a first deploy.** §G.4 step 7 says "restart the
release `current` still names", which assumes a recorded release. The first
deploy has none, so `install(keepPrevious = true)` parks the replaced `app/` at
`app.old` and `restorePrevious` puts it back through the same swap `rollback`
uses. A failed deploy therefore ends with the program running the code it ran
before, whatever the store knows about it.

**3b. The one crash window, stated plainly.** `install` replaces `app/` *before*
the stable gate, because that gate has to probe the code on the stable port. A
process death between `INSTALL` and `PUBLISH` (not a returned failure — the
transaction undoes those) therefore restarts the launcher on the **new** code
while `current` still names the old release and the new one stays
`proven = false`. "The pointer moves last" is true for the pointers; it is not
the claim that the old code is what runs after that crash. The operator sees the
new version unproven in `releases` and can `activate` it or roll back.

**4. The candidate runs from the staging tree, on a port that is not the stable
one.** `AppLauncher.build` gained a `codeDir` parameter (default `app/`), so the
candidate is read from `releases/<version>.staging/` while the code it will
replace stays untouched. Its port comes from `AppPorts` and is excluded from the
stable one, and it is **not** remembered in `ports`: a temporary port is not this
program's port, and §G.7 promises the stable port does not change across deploys.
The candidate is also not registered in `running`, so `status()`, the supervisor
and the gateway cannot see a program that is not live.

**5. A failed candidate costs nothing but its staging tree.** The gate runs before
`stopProgram` and before the rename; a failed candidate deletes its staging tree
and leaves the live program, the code and the pointers exactly as they were. That
is §G.4 step 3, and policy #145 pins the order.

**6. A release that failed its stable gate is kept, unproven.** It is not
deleted: retention never prunes an unproven release, the release list shows
`proven = false`, and the audit has `apps.deploy.failed`. Deleting it would erase
the evidence that this version was tried; keeping it means the version name
cannot be reused until someone removes it, which is the honest trade.

**7. It is operator-only, and it is not on the data plane.**
`POST /grom/v1/apps/deploy` is a loopback route, like the gate. `apps.control`
is already never grantable to a paired device, but a deploy is stronger than a
rollback — it takes a new candidate — so no data-plane route exists at all; policy
#146 pins both the route and the fact that `ServerRuntime` takes the manager out
of its lock before calling it (a deploy can spend two grace windows probing).

**8. What it still cannot do.** There is no source that produces a candidate:
T-12 (a local directory or ZIP through the system picker) and T-13 (an HTTPS
archive) are not built, so a deploy is refused with `DEPLOY_STAGING_MISSING`
unless something has put `releases/<version>.staging/` there. There is also no
Binder method or UI action (API 14), and nothing has been measured on a physical
phone.

*Deliberately not done:* the candidate sources (T-12/T-13), a data-plane deploy
route, staged deployment of *dependencies* (`node_modules`), a UI for the
transaction, and a hook that makes a scheduled watch repair the health of the
live release rather than report it.


## D137 — A public HTTPS URL is the same tunnel with a provider, and its address is read, never guessed

**Context.** Grom already had an in-process reverse SSH client (`SshTunnelManager`,
Apache MINA SSHD 2.13.1, D58) but only for a server the operator owns: a fixed
remote port, a loopback bind, and no address to report. A client that needs a
public HTTPS endpoint had nothing.

**Decision.** A target gains a *provider*: `vps` (the existing behaviour,
unchanged) or `pinggy` (a public-URL SSH edge). The same client, the same
forward, the same credential ordering; three things differ and each is a
measured property of the edge, not a preference:

1. **The port is requested as 0.** The edge assigns it. A VPS target with port 0
   is refused by the store, because it would ask for a port the operator cannot
   predict.
2. **The bind address is `0.0.0.0`.** The reference implementation requests the
   wildcard because the edge matches incoming channels against the address that
   was asked for; a loopback request would then receive nothing. Measured against
   the live edge (2026-12-02): a `0.0.0.0:0` request is accepted and the edge
   assigns a port.
3. **The address arrives on a session channel.** The edge prints it; a
   forward-only session never learns it. `ssh/TunnelSession.kt` is the only file
   in the tree that opens a session channel, and it is reached only when
   `target.isPublicTunnel()` — a VPS target can never ask for a shell, so D58's
   "no shell on the operator's server" still holds where it matters.

**Rules.**

1. **The client offers the edge's user-name shape.** The token (optional, sealed
   like every other secret) is the first component, then the `auth` keyword that
   makes the edge offer password authentication, then the tunnel type. The
   password is a placeholder the store supplies; the operator is not asked to
   invent one for a service that discards it.
2. **The address is read by scheme, never by domain.** `PublicUrl` matches
   `https?`/`tcp`/`tls` URLs, drops the edge's own pages, and ranks HTTPS first.
   A hard-coded domain would silently stop matching the day the edge moves.
   The reported URL is the first **HTTPS** one; a plain address alone is
   reported as known but never as *the* URL.
3. **Nothing is invented.** If the edge prints no address, the tunnel stays up
   and the row says the address is unknown (`ssh.public.missing` in the audit).
   If the edge states no session length, `PublicTunnelSchedule` falls back to the
   documented free-plan hour **and the fallback is a constant a test can name**,
   never a number written into a report as if it were measured.
4. **Renewal is attempted before the end, not after it.** The replacement
   attempt starts `RENEW_LEAD_MS` (two minutes) before the stated end. The old
   session is closed **first**, so the address stops answering while the new
   session is being established and the reported URL changes after a gap of one
   connect attempt. Whether the edge would accept a second concurrent session
   was not measured, and the code does not assume it. A failed renewal backs off
   (5 s doubling to 60 s) and does not clear the operator's intent: a dropout is
   not a Stop.
5. **The forwarding policy is unchanged from D111, and that is measured.** This
   was written the other way round first: the filter was read as comparing the
   *remote* requested endpoint and "fixed" accordingly — after which an
   in-process MINA server refused every channel. Instrumenting the filter showed
   what MINA actually passes it: the **local destination** the client is about to
   dial (`127.0.0.1:<data plane port>`, or the LAN address when the plane is
   bound there), never the remote bind, even when the remote port was assigned.
   The original rule was correct and is restored, and the assigned port plays no
   part in the filter.
6. **The assigned port is a measurement that is reported.** `startRemotePortForwarding`
   returns the bound address; the port from that answer is what the row and the
   status document carry. Nothing derives it from the URL or guesses what the
   edge will pick.
7. **The address travels, the host does not.** `/v1/status` carries
   `publicUrl`, `expiresAtMs` and the count of live public tunnels, and offers a
   single top-level `publicUrl` **only when exactly one** tunnel is live. With
   several, Grom does not pick one and call it "the" server.
8. **The host key is still pinned.** The edge's key is TOFU like any other, and a
   changed key is `HOST_KEY_MISMATCH` with no "accept anyway" — the free plan
   fronts a domain, but weakening the check to "any key" would let an on-path
   attacker receive the traffic Grom's credentials travel in.

**What was measured against the live edge (2026-12-02, re-checked 2026-12-03).**
Using the same `sshd-core 2.13.1` client the app ships: the TCP handshake
succeeded and the server identified itself as `SSH-2.0-Pinggy.IO`;
authentication with the `auth+http` user name and the placeholder password
succeeded; a `startRemotePortForwarding(0.0.0.0:0, …)` request was accepted and
the edge assigned ports (`9`, `3`, `5`, `1`, `8`, `7` across runs — it varies);
the session channel printed the banner, including `Your tunnel will expire in 60
minutes` and two HTTPS addresses, plus `https://dashboard.pinggy.io`, which the
parser drops; the edge's key is **RSA** with SHA-256 (Base64)
`7208O3+gtzwdBVNHCUy9fy4m3EhTLmittcKYEDOnIq8=`. A request to the issued
`https://<id>.free.pinggy.net` address returned `HTTP 200` with the body of a
loopback server, and that server logged the hit — with a forwarding filter that
mirrors `SshForwardingPolicy` (only `TYPE_FORWARDED`, only `127.0.0.1:<port>`),
which logged `dest=127.0.0.1:47998 -> true`. On 2026-12-03 a request reached the
loopback server through the tunnel again — the server logged
`HIT path=/grom-policy-today` at 15:23 UTC — and the captured banner fed to the
real `PublicUrl` returned both addresses, the HTTPS one as preferred, and a
stated lifetime of 3,600,000 ms. The recorded `HTTP 200` with body
`GROM-LIVE-OK` is from 2026-12-02. Without an explicit forwarding filter the same
probe received an empty reply and no request arrived, which is what makes the
filter, not the edge, the thing that carries traffic.

**Delivery is not reproducible on demand from this environment.** Later on
2026-12-03 the same probe still completed the handshake, authentication, the
port-0 forward (assigned ports `4`, `6`, `3`) and the banner, but a request to
the issued address did not arrive: TLS to `https://<id>.run.pinggy-free.link`
was reset by the peer and `https://<id>.free.pinggy.net` did not resolve
(`NXDOMAIN`). No cause is claimed — an edge-side limit, this sandbox's egress and
a protocol detail all fit the evidence equally. What the code depends on (the
forward, the banner, the assignment) was exercised; whether a given edge session
forwards traffic must be confirmed on a real phone.

**What is still not measured.** No physical phone has run this, and a full
60-minute session was not held to its renewal moment: the schedule is a pure
function with unit tests, the *behaviour at fifty-eight minutes* is not observed.
Address stability across renewals and background survival under Doze are
therefore unmeasured. The free plan's address changes on every new session, so a
stable URL needs the edge's paid tier or the operator's own VPS. UDP is not
reachable through an SSH session channel. The data plane still has no TLS in
process (D47): the edge terminates TLS, and the hop from the edge to Grom's port
is the SSH tunnel.

*Deliberately not done:* a tunnel provider abstraction for more than one edge, a
`direct-tcpip` call to the edge's metadata services (the reference implementation
uses them; Grom does not need them and they widen the filter), a persistent
subdomain configuration, and a UI that shows a countdown beyond the minutes the
row already prints.

**The banner capture is the one object two threads write to.** `TunnelSession`
hands the same `BannerCapture` to the channel as both its stdout and its stderr,
and SSH pumps those on separate threads. Its writes therefore take the same
monitor as its reads; before this was stated, a `StringBuilder` append could be
torn across the two pumps and the address the edge printed was lost. The tear is
not probabilistic in principle and the fix is not a retry: check 157 pins the
monitor, and `BannerCaptureTest` drives two threads into one capture and asserts
that every line is a whole payload.

## D138 — A static bearer key is a scoped client, and only its digest is stored

**Context.** The data plane could authenticate two kinds of caller: a password
exchange that mints a session token, and an Ed25519 signature over a canonical
string. An ordinary third-party app can do neither. It has a field labelled
"Server URL" and a field labelled "API key", and it sends
`Authorization: Bearer <key>` on every request.

**Decision.** A new credential type: a static bearer key. The secret is 32 random
bytes in the same shape as a session token (`Token.generate()`), shown to the
operator **once** at creation, and stored only as a SHA-256 hex digest.

1. **A fast hash is the right hash.** The secret is 256 bits of machine
   randomness, so there is no dictionary to attack and a KDF would only make
   every request cost battery. The comparison is constant-time and every enabled
   key is checked without an early exit.
2. **It is not the operator.** A key authenticates as
   `Principal.Peer(nodeId = "key:<keyId>", scopes = <its scopes>)`, so every
   existing scope check in the router applies to it unchanged. The audit actor is
   `bearer:<keyId>`, never the secret.
3. **It cannot exceed what a paired device may hold.** The scopes are limited to
   `PeerScope.PEER_GRANTABLE`; a key that asks for `apps.control` is refused by
   `validate` with `BAD_BEARER_SCOPE` rather than accepted and filtered later.
4. **It is a key-style mechanism.** It is accepted when the configuration is not
   password-only, and it counts as a credential for a non-loopback bind — a
   phone on the LAN with only a bearer key is no longer a bind the policy
   refuses.
5. **The document never advertises what it cannot honour.** `/grom/v1/connect`
   lists `bearer` only when at least one enabled key exists.
6. **Nothing secret is written.** `SecretBox` is not involved: a key is random,
   not remembered, so the file holds `secretSha256` and nothing else. Revoking is
   deletion; there is no way to recover a lost key, and the UI says so.

**What it still cannot do.** There is no per-key rate limit beyond the existing
per-client request limiter, no expiry date on a key, and no scope editor (a key
is issued with the grantable set). No Binder method was added — the UI writes the
configuration through the store it already owns — so `API_VERSION` stays 13.

*Deliberately not done:* per-key quotas, key rotation with an overlap window,
scoped keys narrower than the grantable set chosen in the UI, and any use of a
bearer key for the control plane (the control plane keeps its own token and never
leaves loopback).

## D139 — The audit was worth running: nineteen real defects, and what it did not find

After `v0.35.0` shipped, the whole tree was read again rather than trusted. The
audit looked for three different things and found all three: real defects in the
freshly shipped 1AC code, real defects in the older release store that only a
failure-injection test reaches, and documentation that described behaviour the
code did not have. Nothing here is new capability; every fix makes a claim true
that was already written down.

### 1. The address parser

1. **The lifetime check ran after the multiplication.** `value * factor` wraps
   for a large stated value, and a negative product passes `> MAX_LIFETIME_MS`,
   so an absurd banner would be reported as a *measured* lifetime. The guard is
   now `value > MAX_LIFETIME_MS / factor` before the multiply.
2. **The matcher was case-insensitive and the ranking was not.**
   `Regex(..., IGNORE_CASE)` recognises `HTTPS://`, while
   `startsWith("https://")` did not, so such an address was parsed and then
   never preferred. Both now use `regionMatches(..., ignoreCase = true)`.
3. **`rank()` used `seen.indexOf` as a tie-breaker**, which is O(n²) in the
   number of addresses a banner prints. One integer key is enough;
   `sortedWith` is stable, so encounter order is still preserved.

### 2. The session resources

4. **A channel that failed to open was never closed.** `createShellChannel()`
   registers the channel on the session before `open()`, so a throw in
   `open`/`verify` leaked one channel per refused attempt. The created channel is
   closed in the `catch`.
5. **Two pump threads wrote one buffer without a monitor.** MINA delivers stdout
   and stderr on separate threads and both are pointed at one `BannerCapture`; an
   address could be lost or torn. The buffer is now written under a single
   monitor (`@Synchronized` + one `appendByte`). Check 157 pins it, and a
   `CountDownLatch` test drives both writers at once.

### 3. The tunnel manager

6. **`TunnelInfo` was dead.** Eleven fields, zero references; status is built
   directly into maps. Removed.
7. **An edge was refused on a key it never uses.** The Ed25519 availability
   preflight ran for every target with `auth = KEY`, but an edge derives its user
   name from a token and never signs. It is skipped for `isPublicTunnel()`.
8. **`SHA256:unavailable` could be pinned.** When the verifier never saw a key,
   that literal was written as the target's pin and locked the target against
   every future key. Only a key that was actually observed is pinned.
9. **A stale session's close could clear a newer tunnel.** The close callback
   removed by `target.id` alone, so the renewal's predecessor arriving late could
   delete the session that had replaced it. It now compares identity
   (`gone.session !== closed`) and removes by the specific entry.
10. **`HOST_KEY_MISMATCH` was conditional on a printed fingerprint.** The
    mismatch verdict is independent of whether a fingerprint was available, and
    is now reported either way.

### 4. The stores

11. **`token` beat `clearToken` in the same update.** Clearing a token and
    setting one in one draft silently kept the token. `clearToken` now wins.
12. **An unknown bearer scope was dropped silently.** `PeerScope.fromJson`
    discarded it, so a key quietly lost a permission instead of the
    configuration being refused. Unknown values are preserved and
    `decodedScopes()` returns `null`, which `validate` reports as
    `BAD_BEARER_SCOPE`.
13. **`publish` left a false `proven = true`.** The metadata was rewritten
    before the pointers; a failed `current` write left a version claiming it had
    passed its gate though it never became current. The previous metadata is now
    restored.
14. **A refused `rollback` left `app/` unnamed.** The swap happens before the
    pointer writes, so a failed `current` write left the launcher running code
    the store no longer names. The refusal now restores `previous` **and**
    reinstalls `app/` from `current`.
15. **A pointer write had a window with no file.** `writePointer` deleted then
    renamed; a crash between the two left no pointer at all. It now renames over
    the existing file, with a `copyTo` fallback where a rename cannot replace.

### 5. The operator screen

16. **A bearer secret was shown after a failed persist.** The dialog displayed
    the one-time secret even when the configuration write failed, so the operator
    could copy a key that was never saved. `persistSuperConfig` now returns
    `Boolean` and the secret is shown only after a successful write.
17. **An edge target looked like it had a saved password.** Edge targets have no
    password, so an empty field was accepted for a VPS and refused only after the
    dialog closed. Edge targets are no longer treated as having a stored secret.
18. **The row signature ignored the address.** `publicUrl` and `expiresAtMs`
    were absent from the signature that decides whether to repaint, so a renewal
    would not have refreshed the screen. Both are in it.
19. **`PublicTunnelSchedule`'s comment described the wrong order.** It said the
    new session starts before the old one ends; the code closes the old session
    first. The comment now says what the code does, and the decision (§3 of D137,
    rule 4) states the gap that follows.

### What the audit did not find

- **No leaked credential.** A `git grep` over tracked files finds only test
  fixtures and the two committed **test** keystores documented by D4.
- **No deleted file** in the entire history (`--diff-filter=D` is empty), and no
  untracked or stray file in the released tree.
- **No control-plane exposure.** The forward target is still
  `localDataPlane()`, and `BindPolicy` still admits only loopback.
- **No new route and no new dependency.** `API_VERSION` stays 13, and the
  dependency ledger is unchanged.

### What remains true after the audit

Delivery through the edge is still not reproducible on demand from this
environment (D137); the renewal moment of a real session is still untested; and
there is still no physical phone. The audit corrected code and documentation, not
those boundaries.

*Added by this audit:* seven test cases (1615 → 1622), so 1AC plus the audit is
66 cases since `v0.34.0` (1556 → 1622), and check 157 in `tools/test-policy`.

## D140 — The runtime pin moved to 24.23.0 because upstream deleted 24.22.3

**ACCEPTED.** `scripts/fetch-node-android.sh` pinned
`nodejs-lts_24.22.3_aarch64.deb` by URL and SHA-256 (D35). On the first
`v0.36.0` tag run the Termux pool answered **404** for that file: upstream keeps
only the current `nodejs-lts` build, so the release workflow failed at
"Assemble and verify the arm64 runtime" and **nothing was published** — no
release object existed afterwards, and `releases/latest` still answered
`v0.35.0`.

The pin therefore moved to `nodejs-lts_24.23.0_aarch64.deb`
(`28e23c835d723a70b75cfd3d530b4e4231c0e53c6d2ffa6426f77d0d9cb19b64`). The
dependencies did not move: `readelf -d` on the new `node` requires the same
sonames the already-pinned libraries provide (`libz.so.1`, `libcares.so`,
`libsqlite3.so`, `libcrypto.so.3`, `libssl.so.3`, `libicui18n.so.79`,
`libicuuc.so.79`, `libc++_shared.so`).

Re-verified by execution, not by assumption:

- `scripts/fetch-node-android.sh --all` → `--verify`: `v24.23.0`, `sqlite=7`,
  agent suite `pass 10  fail 0`, ELF aarch64/bionic, 10 co-located libraries.
- The measured versions the docs name are unchanged: V8
  `13.6.233.17-node.66`, `modules` ABI `137`, `node:sqlite` `3.54.1`.
- The rejected switch is still rejected: `--experimental-default-type=commonjs`
  → `bad option`, exit 9 (D98 stays true, with the version updated).

**The tag was moved, deliberately and once.** `v0.36.0` published nothing, so no
consumer ever saw the first tag. It now points at the commit that carries this
fix. This is not a licence to re-tag published versions: a tag whose release
exists is never moved.

## D141 — The SSH check explains itself, and EdDSA is there before the handshake

**ACCEPTED.** A report of "Test connection says *failed*" on an operator's own
VPS exposed three real defects on the same path. None of them is about that VPS;
all three are about what Grom did with the answer it got.

1. **The Ed25519 provider was registered by the key path only.** `SshKeys`
   registers the CC0 `net.i2p.crypto:eddsa` provider inside its own functions,
   so a session reached it only when the target authenticated with a key. A
   password target therefore opened an SSH client with no EdDSA provider at
   all. MINA needs that provider to check an `ssh-ed25519` host key, and
   OpenSSH 8.8+ offers exactly that key on a stock Ubuntu/Debian install — the
   handshake could fail for a reason that has nothing to do with the password,
   and it was reported as `SSH_HANDSHAKE_FAILED`.
   `SshTunnelManager.open()` now calls `SshKeys.ensureProvider()` before the
   client is built. Idempotent, and harmless where the platform already has
   EdDSA. Pinned by a test that removes the provider, proves a password check
   learns a host key and then proves the provider is back; the test fails on the
   old code (`SshTunnelManagerTest`).

2. **A thrown Binder call was reported as "SSH: failed".** `sshRun` wrapped the
   call in `runCatching { ... }.getOrNull()`, so any exception — including the
   `IllegalStateException("GROM_E_<code>: ...")` this same file raises for an API
   refusal — reached the screen as a null reply and the operator read
   "SSH: failed". The exception is kept and named (`ssh_err_call`), so the next
   report is a diagnosis.

3. **`sshConnect` and `sshVerify` were the only two SSH methods that let an
   `ApiException` escape over Binder.** Their siblings already map it to
   `GROM_E_<code>`, and an escaped exception is indistinguishable from a crash to
   the caller. Both now map it the same way.

What this does **not** claim: it is not proven on a phone, against a real
OpenSSH server, or with the operator's own VPS. The provider gap is proven on the
JVM by removing the provider; the other two are proven by reading the path, not
by a live failure. The message a device shows after this change is the evidence
that will name the next cause if one remains.

## D142 — The address a client can actually use, and the key the SDK can actually send

**ACCEPTED.** Two gaps sat either side of the same wire. On the
server, D138 made a static bearer key a first-class credential and
`/grom/v1/connect` began advertising `bearer`; the SDK had no credential type for
it, so `:sdk` could talk to Grom in two ways and the server accepted three. On
the screen, *Public access* printed `Listening on 127.0.0.1:47002` — no scheme,
no copy, no header — while *External servers* asked for a "remote forward port"
whose default is the same number. An operator reasonably read the two 47002s as
one setting and looked for it on his VPS.

**Decision.** One client-facing projection, and one credential in the SDK.

1. **`ConnectModel` is the only place that decides whether a URL exists**
   (`app/.../ui/ConnectModel.kt`, pure Kotlin). It projects the `super` block of
   `/v1/status` plus the top-level `publicUrl` of `/v1/ssh/status`. A URL is
   offered only when the chain is measured: enabled, running, not `stale`, and,
   for a tunnel, an address the tunnel actually printed. A wildcard bind
   (`0.0.0.0`) yields no URL because it names no address. A stopped, failed or
   address-lost plane yields no URL even when a tunnel is up — the tunnel would
   forward into nothing.
2. **The card shows what an app needs, and nothing secret.** The base URL, the
   header `Authorization: Bearer YOUR_APP_KEY`, the scopes the enabled keys
   share, and one `curl` line. Without a key the probe is `/v1/health`, which
   needs no credential; with one it is `/v1/status`, which does. No key, digest
   or token is ever rendered: the card is on screen on every refresh, and a
   secret shown once at creation must not be echoed by a status poll.
3. **Scopes are reported honestly.** A shared set is listed; keys that differ are
   named as differing rather than unioned; a key with no scopes says so; a scope
   list that cannot be decoded says *that* instead of printing an unknown name as
   a grant.
4. **`GromCredential.AppKey(secret)` and `GromConnectClient.appKey()`** send
   `Authorization: Bearer <secret>` on both paths the client has (`call` and
   `aiChatStream`). Nothing is signed, which is the entire point of D138.
5. **The two section names now say what they are for.** *External servers* is the
   tunnel that carries this server outward (a VPS or a hosted edge); *Public
   access* is the local API, its URL, and the key an app sends. The guide text
   says that the forward port is chosen on the server side and is not the phone's
   API port.

**What it deliberately does not do.** No new route, no new dependency, no Binder
method and no `API_VERSION` change (still 13); the wire `api` version does not
move either, because the server mechanism already existed and this is the SDK
catching up. No per-key scope editor, rotation window, expiry, QR pairing or NSD
discovery — those remain D138's open items and were judged surplus for this pass.

**Compatibility note.** `GromCredential` is a `sealed interface`; adding a
variant is source-compatible for construction, but an exhaustive `when` in a
consumer must gain a branch (an old binary would throw
`NoWhenBranchMatchedException`). No consumer in this repository performs one.
This is written in S6 §5.3 as well.

**Proven here.** `ConnectModelTest` **15** cases (loopback, LAN, tunnel, stopped,
stale, error, wildcard, key/no-key probe, differing/empty/unreadable scopes,
tunnel-URL validation, listener-address validation, fallback to the local plane,
empty status), `GromConnectClientTest` **+2** (app key on a normal call
and on a streamed chat, asserting no signing headers are sent). The module
totals go from 1623 to **1655** (`:sdk` 57 → 59, `:app` 96 → 111 per flavour).
`tools/test-policy` grows from 157 to **160**: #158 (an address only from a
measured status, and the model imports no `android.*`), #159 (Copy takes the URL
and the model holds no secret field), #160 (the app key rides the bearer header on
both SDK paths).

**What this does not prove.** No physical phone, so the card's layout, the Copy
button, the selectable text and every refresh under Doze are unmeasured. No live
Pinggy tunnel was exercised in this pass; the card's tunnel URL comes from a
`publicUrl` value the earlier phases measured, and the forwarding itself remains
as unproven here as D137 recorded it. No third-party app was pointed at the URL.

## D143 — An app key is named, scoped, and revoked one at a time

**Status:** implemented and measured on the JVM; released as `v0.39.0`. It is
**not measured on a device.**

**The problem.** D138 made a static bearer key a *scoped* client, and the model
already stored a label and a scope list. The operator surface did not use either:
every key was created as `issue("app")`, so every key was called "app" and carried
all eight grantable scopes, and the single way to take a key away was
**Remove all keys**. That made three things impossible in practice:

1. **Telling two keys apart.** Two apps each had a key named "app" with an
   identical id prefix and identical grants; a leaked key could not be identified
   from the list.
2. **Least privilege.** An app that only reads `/v1/status` was given
   `ai.chat`, `apps.call`, `services.call` and the rest, because there was no way
   to untick them.
3. **Rotation.** Replacing one client's key revoked every client's key, so the
   only safe rotation was "revoke all, re-issue everything, re-type every secret".

**The decision.** Three things, none of which needs a new route, a new dependency
or a change to the authentication path:

1. **A key is created with a label and a chosen set of permissions.** The label is
   trimmed; blank becomes `app`; a label longer than `BearerKeyConfig.MAX_LABEL`
   is **refused, not truncated** — a silently shortened name is a key the operator
   cannot recognise later, and the field is on screen to fix.
2. **The permissions come from `PeerScope.PEER_GRANTABLE`, derived, not copied.**
   `BearerKeyModel.options()` is built from the enum set, so a new grantable scope
   appears in the UI automatically and a **missing human label is a red JVM test**
   rather than a checkbox with no name. A selection that is empty, contains an
   unknown name, or contains a scope outside the grantable set is **refused**: an
   empty key reaches nothing but `/v1/health` and there is no later screen to add
   a grant.
3. **Revocation is per key.** The list names each key by `label · keyId` and
   prints the scopes it actually stores (or *unreadable* when the stored list
   cannot be decoded). "Revoke" opens a picker, then a confirmation that names the
   one key about to disappear; the revocation itself is
   `BearerKeyModel.revoke(keys, keyId)`, which removes exactly that record and
   returns `null` for an id that is not there. "Revoke all" remains inside the
   picker for a lost phone, so no capability was taken away — it is simply no
   longer the only option.

**What this deliberately does not do.** No scope editing of an existing key (issue
a new one and revoke the old: the audit trail stays honest), no expiry, no rotation
window, no per-key rate limit, no per-key "last used" timestamp. Those are
separate decisions; the last one is P4 in the roadmap analysis and needs a phone
and a real external client before it can be measured at all.

**The secret is untouched by all of this.** `BearerKeyModel` holds no secret
field, `rows()` reads only id/label/digest/scopes, the list dialog renders from
those rows, and the one place a secret is displayed is still the creation dialog,
once. `ConfigExport` and `SuperServerHost` contain no `bearerKeys` at all, so
neither an export nor a status document can carry even the digest; policy #162
pins that.

**Why the model is separate from the activity.** The rules above are the kind that
rot silently: a blank label that stays blank, a click that grants `apps.control`,
a "revoke" that empties the list. `app/.../ui/BearerKeyModel.kt` is pure Kotlin
with no `android.*` import, so all of them are JVM tests
(`BearerKeyModelTest`, 15 cases) instead of things checked by tapping.

**Proven here.** `BearerKeyModelTest` **15** cases; `BearerKeyTest` **+2**
(`revoking one key leaves the other accepted` — the revoked secret is 401 while the
other still authenticates; `each key carries only the scopes it was given` — two
keys, two different principals). Policy #161 (a label the operator typed and
permissions the operator ticked, only from the grantable set, and no secret field
in the model) and #162 (the single-key path calls `revoke` and does not clear the
list; no export or status carries `bearerKeys`). Both checks were shown to fail on
a regression and to pass again after the file was restored byte-identically.

## D144 — A candidate arrives as a ZIP, and becomes a staging tree in one rename

**Status:** implemented and measured on the JVM; released as `v0.40.0`, and
**not measured on a device**.

**The problem.** T-11 landed a deploy transaction that reads
`releases/<version>.staging/` and refuses everything else with
`DEPLOY_STAGING_MISSING`. Nothing in the tree produced that directory. The
transaction was reachable only by a test that wrote the tree by hand, or by an
operator with a shell, so `POST /grom/v1/apps/deploy` had no input it could
accept in normal use. T-12 is that input.

**The decision.** One new engine object, one manager method and one operator
route; the transaction itself is untouched.

1. **A ZIP, not a directory.** A single archive is one system-picker result
   (`ACTION_GET_CONTENT` hands back one stream), one integrity unit and one file
   to delete. A directory source needs a recursive SAF walk and
   `androidx.documentfile`, which would be the first runtime dependency Grom
   ships that is not already in the APK. `java.util.zip` is in the JDK and on
   Android, so this adds **no dependency**: engine dependencies are unchanged.
   A directory source (the other half of T-12) remains a separate decision.
2. **The operator's name is a bare file name.** The archive is read from
   `files/grom/apps/.incoming/<name>`, and the name is checked by
   `LocalSource.safeName` before a `File` is built: no separator, no `..`, no
   leading dot, no colon, no NUL. The drop-box is the **only** directory a stage
   reads from, so a caller cannot ask the server to unpack a file it happens to
   be able to open. `.incoming` is dotted because `AppSpec.ID_PATTERN` requires
   a leading letter, so no program can be named `incoming` and own the box.
3. **Every segment is checked before a path is built.** An entry that is
   absolute, contains `..` or `.`, an empty segment, a NUL or a colon is
   `STAGE_UNSAFE_ENTRY`. Names are refused rather than normalised: a name that
   needs rewriting is not a name this class understands.
4. **The ceiling is on bytes written, never on a header's claim.** A
   `ZipEntry` size is attacker-controlled; `files > maxFiles` or
   `bytes > maxBytes` is checked while copying, so a archive that lies about its
   size hits the same wall as one that tells the truth. The caps are the store's
   own (`ReleaseStore.MAX_FILES`/`MAX_BYTES`), so a source cannot produce
   something the store would refuse later, and the disk margin is the store's too.
5. **No symlink can be created.** `java.util.zip` does not expose the unix mode
   bits, so this writer only ever creates regular files and directories: a link
   entry becomes a small file holding the link's target, which `ReleaseStore.scan`
   accepts as content and which points nowhere.
6. **The tree becomes a candidate in one step.** Extraction lands in
   `releases/<version>.unpacking/`, and a single `renameTo` turns it into
   `.staging/` only after the whole archive was read and the entry point was
   found. Any refusal deletes the unpacking directory, and `retain` reclaims a
   stale one, so a crash or a refusal can never leave a half tree that a deploy
   would start. `LocalSource` and `deploy` share the manager's `deployLock`, so
   an unpack cannot land between a deploy's preflight and its rename.

**One convenience, stated exactly.** A folder is usually zipped with its own
name (`zip -r wallet.zip wallet/`). A single top-level directory is unwrapped
only when the entry point is **missing at the root** and **present as a file
inside it**; nothing else is moved. A tree that is already correct is untouched,
and a wrong guess is answered by the entry check (`APP_ENTRY_MISSING`, the code
a deploy already uses) rather than by a heuristic that relocates code.

**Why staging is refused for a version that already exists.** The archive would
be unpacked, and the deploy would then answer `RELEASE_EXISTS` only after two
health gates had run against a candidate that could never be published. The
refusal is now before the first byte.

**What this deliberately does not do.** No directory source, no HTTPS archive
(T-13), no dependency installation (there is no `npm` on the device — APPS.md
§2), no signature or hash verification of the archive, no automatic `stage` +
`deploy` in one call (they stay two operator actions so the staging tree can be
inspected), and **no UI and no Binder method** — that is API 14 and the
Hosted-apps screen, which this phase does not touch.

**Proven here.** `LocalSourceTest` **21** cases (happy path, wrapper strip and
its exact rule, traversal, absolute and backslash names, non-archive, empty
archive, file and byte ceilings, disk margin, unmeasurable filesystem, bad
version, existing version, interrupted unpack, "a refusal leaves nothing", and
directories-only archive, the drop-box name grammar); `AppStageManagerTest` **5** cases (unknown program,
a name that is a path, a missing archive, a successful stage, a refused archive
leaving no staging tree); `AppDeployManagerTest` **+1** — a candidate that
arrived as a ZIP and was then deployed, with the live `app/` holding the
archive's files; `AppsRoutesTest` **+2** — `/apps/stage` is an operator POST and
never a GET, and `/apps/deploy` (which had **no** route test before this phase)
is the same. Policy #163–#165.

**Found on the way.** `POST /grom/v1/apps/deploy` had a route entry but **no
test** that the route existed, that it required the token, or that it was
POST-only; the only coverage was that the manager method worked. It is now
covered by the same test as `stage`.

## D145 — The picker hands over a document, and the phone can finish the deploy

**Status:** implemented and measured on the JVM; **not measured on a device**.

**The problem.** D144 made a ZIP into a staging tree, but the only ways in were a
shell (drop the file into `files/grom/apps/.incoming/`) and the loopback route
(which still needs a shell to place the file). On a phone the operator has
neither. The deploy transaction, its route and its Binder-free state were all
finished; the last metre was a file chooser.

**The decision.** Three Binder methods (API 14), one app model and one screen
flow. No new route, no new dependency, no change to the transaction.

1. **The archive arrives as a stream, not a path.** `ACTION_GET_CONTENT` hands
   back one `content://` URI and a read grant for this app's uid. The service —
   the only layer with a `ContentResolver` — opens the stream and hands it to
   `LocalSource.stage`, the same object the drop-box path uses. So the picker
   path inherits every check D144 established (per-segment names, ceilings on
   bytes **written**, the disk margin, one rename) instead of re-implementing
   them. The manager's new entry point (`stageStream`) differs from `stage`
   in exactly one respect: where the bytes come from.
2. **Only a document is accepted.** `Uri.parse(raw).scheme == "content"` is the
   whole test; a `file://` URI, a bare path or a provider that refuses the read
   answers `STAGE_PICK_INVALID`. The picker never produces those, so a caller
   that does is not one.
3. **The name is a log word.** `LocalSource.label` makes it one printable line
   of at most 64 characters. It is never used to build a `File`, so a name that
   looks like a path is not a security event — only a cosmetic one — and it
   cannot start a new log line with a control character.
4. **The stream is closed on every path, and that was a bug.** `LocalSource.stage`
   used to close the caller's stream only inside the `extract` call. Every
   refusal decided before a byte was read (`BAD_RELEASE_VERSION`,
   `RELEASE_EXISTS`, `INSUFFICIENT_SPACE`, `STAGE_DIRECTORY_FAILED`) returned
   while the stream stayed open: one leaked descriptor per refused request, and
   with the drop-box path the leak existed silently since D144. The body is now
   split into `stage`/`stageChecked`, and the `finally` covers the refusals.
5. **The screen asks, then measures.** *Hosted apps → Deliver a release* opens
   the picker, then a dialog names the program and the version. The version comes
   from the operator and is checked against the store's own grammar
   (`StagePick.version` reuses `ReleaseStore.isValidVersion`, so the two cannot
   drift); the archive's own name only *suggests* a version, and only when the
   suggested value already is one. A rejected version keeps the dialog open with
   what was typed. On success the screen offers the deploy; the deploy runs the
   same transaction as the loopback route, on its own thread, because it can
   spend two health-gate windows.
6. **Two actions stay two actions.** Stage and deploy are separate calls and
   separate buttons. A staged tree that is never deployed is a candidate the
   operator may want to inspect, and a single "install" button would hide the
   measurement that decides whether the code replaces what is running.

**What this deliberately does not do.** No directory source (the other half of
T-12), no HTTPS archive (T-13), no digest or signature of the archive, no
automatic stage-then-deploy in one call, no dependency installation. The deploy
buttons for rollback, gate and the release list remain on the loopback plane and
on `appsReleasesJson`; **no menu button** was added for rollback or gate in this
phase.

**Proven here.** `StagePickTest` **10** cases (the store's grammar and its reuse,
a suggestion only when it is a version, a name without a version suggesting
nothing, a suggestion always deployable, only `content://` accepted, the label
being one line, the exact body fields, a quoted name not breaking the body, the
deploy body carrying two fields); `LocalSourceTest` **+2** (a stream is closed on
every early refusal — bad version, existing version, no space — and the label
grammar); `AppStageManagerTest` **+3** (a picked stream produces the same tree the
drop-box produces, an unknown program is refused before reading, a label that is
a path cannot leave the log line); `GromClientContractTest` updated to API 14.
Policy #166–#168.

**Found on the way.** `docs/specs/S4-ipc-and-sdk-contract.md` still said "the
current contract is API 12" although the surface had been 13 since D126, and it
had **no** section for API 13 at all. It now has §17a (API 13) and §17b (API 14).
`docs/APPS.md` §5.4 said "All twelve" control routes and did not list
`/grom/v1/apps/stage`, which exists since D144; it is listed now, with the six
Binder methods that were missing from its "no Binder method" paragraph.

## D146 — A candidate can be fetched over HTTPS, and the transport's rules are its own

**Status:** implemented and measured on the JVM; **not measured on a device**.

**The problem.** 1AH and 1AI made a ZIP into a staging tree and let the phone
hand one over, but both roads need the archive to be on the device. A release
built by CI lives at a URL. The other half of T-12 (a directory source) has a
different shape and its own work; T-13 is the URL, and it is the one the plan
named next.

**The decision.** `apps/source/HttpSource.kt` (new) is a second producer of the
same staging tree. It fetches exactly one operator-supplied URL and hands the
body to the same `LocalSource.stage`; it adds transport policy, never a second
set of archive checks.

1. **HTTPS only.** `http://` answers `STAGE_URL_INSECURE` **before** a socket is
   opened. The archive becomes code the launcher may run, and a phone that
   fetches it over cleartext can have the deploy rewritten in transit. There is
   no "allow insecure" flag.
2. **No redirects.** A `3xx` is `STAGE_HTTP_REDIRECT`; a `Location` is never
   followed. A signed query string would otherwise be replayed to a host the
   operator did not choose, and "what this deploy fetched" would stop being
   nameable.
3. **Two caps, each in its own place.** The declared `Content-Length` is
   checked first when present; the stream is then counted **as it is read**, so
   a header that claims `1` cannot smuggle a gigabyte. Over the cap the download
   stops with `STAGE_HTTP_TOO_LARGE`. The ceiling on bytes **written** stays
   `LocalSource`'s.
4. **A transport failure keeps its own code.** `LocalSource` reports a read
   failure as `STAGE_UNREADABLE`, because it cannot know where the bytes came
   from. A tracker in `HttpSource` does know, and the answer becomes
   `STAGE_HTTP_FAILED` (or `STAGE_HTTP_TOO_LARGE`) instead of blaming the
   archive.
5. **The URL is never stored or logged.** The only value derived from it that
   may reach a log line is its **host**, because a path or a query can carry a
   credential.
6. **The connection is closed on every path**, including the refusals decided
   before a byte is read; the stream is closed by `LocalSource.stage`, which
   owns it from the hand-over.

The surface is API 15: `appsStageUrlJson`, plus the loopback route
`POST /grom/v1/apps/stage-url` and *Hosted apps → Install from URL*. There is
**no data-plane route**, for the same reason a ZIP stage has none. No new
dependency: `java.net` is the platform's own.

**What this deliberately does not do.** No directory source (the other half of
T-12), no digest or signature of the archive, no mirror or fallback URL, no
proxy configuration, no automatic retry. A refused fetch is a stable code the
operator acts on.

**Proven here.** `HttpSourceTest` **14** cases: `http://` refused before the
opener is called, a missing host, a URL carrying a credential, a scheme matched
without regard to case, the label being the host and never the URL, a redirect,
a non-200 status, a declared length over the cap refused before the body is
read, a body over the cap stopped while it is read, a read failure keeping
`STAGE_HTTP_FAILED`, a connection failure, a body that is not an archive, a
valid archive becoming the staging tree, and the version being checked before
the connection is opened. Plus `AppStageManagerTest` **+2** (a URL stage becomes
the tree a deploy reads and its label is the host; an unknown program opens
nothing) and `StagePickTest` **+3** (only `https` with a host, the host shown
and the query not, and the exact body fields). Policy #169 and #171.

**Found on the way.** The AIDL and `S4` said `appsReleasesJson` returns "the
stored releases ... staged candidates included". `ReleaseStore.releases()`
filters to directories whose name is a valid version, so a `<version>.staging`
tree is **not** in that list. The claim was corrected in both places rather than
changing the code: a staged tree is not a release until a deploy promotes it.

## D147 — The phone can roll back and measure, from the same documents the routes publish

**Status:** implemented and measured on the JVM; **not measured on a device**.

**The problem.** T-03 and T-04 shipped rollback and the deploy health gate as
loopback routes. 1AI's release list was read-only on the phone, so the two
operations an operator reaches for when a deploy goes wrong still needed a
shell — exactly the gap 1AI closed for staging.

**The decision.** API 15 adds `appsRollbackJson` and `appsGateJson`; the hosted
program's dialog gains *Releases* and *Check health now*, and the Releases
dialog offers *Roll back to previous* only when the server reports a previous
release. A new pure `ui/ReleaseModel.kt` decides the screen's rules on the JVM.

1. **A rollback is offered only when there is a previous release.** The server
   would answer `NOTHING_TO_ROLL_BACK` anyway, but a button that is always
   present teaches the operator to press a refusal.
2. **A staged candidate is not drawn as a release.** It is not one until a
   deploy promotes it, and the server's document does not contain it.
3. **The confirmation names both versions**, from the same read the list used,
   so it cannot name a release the server will not restore.
4. **A gate outcome is never inferred.** `proven` and the outcome word are read
   from the measured answer; a word the model does not know is shown as
   unknown, never rounded up to "passed".
5. **Both actions are operator-only.** They are `requireSameSigner()` Binder
   calls onto the same methods the loopback routes run; there is no new route
   and no data-plane path.

**Proven here.** `ReleaseModelTest` **11** cases (a missing document is no view,
the pointers, a proven flag read rather than assumed, the rollback rule, a
broken pointer, an entry without a version skipped, the exact one-field bodies,
a measured verdict, a refusal is not a verdict, an unknown outcome word, and the
encoder the bodies use). `RouterTest` **+1** covers the new `stage-url` route:
token required, body carried, `GET` refused. `GromClientContractTest` moves to
API 15. Policy #170 and #171.

**Found on the way.** The `appsReleasesJson` KDoc in `IGromServer.aidl` and
`S4` claimed staged candidates are included; they are not (recorded under D146).

## D148 — An address is shown with the answer behind it, and the three roads are named apart

**Status:** implemented and measured on the JVM; released as `v0.42.0`; **not
measured on a device**.

**The problem.** Two things were true of the data plane and neither was
measured. First, the status said `running`, `address` and `stale`, and none of
those is "a request to this URL gets a reply": a socket can be bound to an
address the network refuses to route, a firewall can drop the packet, and the
printed address can be right while nothing answers on it. Second, the connect
card (D142) printed **one** URL and picked it by state, so a phone with a live
tunnel and a LAN plane showed the tunnel and hid the LAN road, and a `PUBLIC`
bind showed *no* URL at all even though `127.0.0.1` answers on it. A client on
the same Wi-Fi had no address to type on that screen.

A survey of Homedroid (GPL-3.0, `docs/HOMEDROID.md`) was used only as a
behavioural reference. It confirmed that the useful gap was not "another
server": Grom already had the bind policy, staleness, rebind-on-network-change,
bearer keys and a tunnel. The gap was honesty about reachability and the
separate naming of local, LAN and remote.

**The decision.**

1. **`ReachProbe`** (`engine/.../superserver/net/ReachProbe.kt`, new) measures
   one base URL: `GET /v1/health`, plain HTTP, no credential, a connect timeout,
   a read timeout and a one-line cap, the socket closed on every path. Only a
   `200` status line is `up` — a captive portal, a proxy error page or another
   service on the port is not Grom answering. A refusal, a timeout, an
   unroutable host and an unreadable reply keep distinct codes, the same rule
   D141 applied to the SSH check.
2. **What is probed is decided by the bind.** A listener bound to one address
   answers only there: loopback for `LOOPBACK`, the bound address for `LAN`. A
   wildcard bind answers on loopback *and* on the device's own address, so
   `PUBLIC` is probed on both (the LAN side only when one was measured); the
   wildcard literal itself is never dialled. Loopback is measured even when no
   LAN address exists, because the card offers that road on a wildcard bind and
   a road that can never be measured would be the same lie as an unproven one.
3. **HTTPS is `unknown`, never `down`.** A phone probing its own public URL
   leaves through the carrier and comes back; a failure there says nothing about
   the server. Reporting it as `down` would be a fabricated diagnosis.
4. **A probe is an operator action, not a status read.** `status` polls once a
   second and opens no sockets. `superProbeJson()` (API 16) measures, stores the
   answer with its timestamp, and `super.probe` republishes it. The answer is
   discarded when the listener is rebuilt, so it can never describe a listener
   that no longer exists.
5. **The status publishes two more measured values**: `lanAddress` (the device's
   current LAN IPv4) and `connections` / `maxConnections` (from the live accept
   set). Neither is a secret.
6. **The card names three roads.** `ConnectModel` now yields `Endpoint`s —
   local, LAN, remote — each with its own measured state and its own Copy. The
   primary `url` remains the widest road that exists (remote, then LAN, then
   local), so every existing caller keeps working, and `curl` still uses the
   placeholder rather than a key.
7. **A measurement belongs to one URL.** `ConnectModel` attaches a probe answer
   only when the probed URL equals the URL on screen; after a network change the
   old `up` is dropped rather than shown against a new address.
8. **The dashboard counts clients.** A fifth "Now serving" row shows
   `connections / maxConnections` while the plane is measured running, and no
   count when it is stopped or lost (the row then reads `not configured`, like
   every other row with no measured value — the point is that it never prints
   `0`, which would be the same sentence as "0 busy").

**Proven here.** `ReachProbeTest` **15** cases, including two against a real
loopback `ServerSocket` (a measured `200`, and a closed port reported
`PROBE_REFUSED`) and one slow answer inside the timeout; every refusal path is
driven through an injected exchange, so "only a `200` is up" and the four
transport codes are measured rather than asserted by reading. `ConnectModelTest`
**25** (10 new): the wildcard bind's loopback road and its measured LAN road,
the three roads side by side, three roads with a live tunnel, a measured answer
attached only to the URL it was taken against, a different address's answer
dropped, a failed probe, a tunnel that is never "measured", the LAN-literal
rules, the loopback port rules, and a stopped plane dropping every road.
`DashboardModelTest` **13** (1 new: clients counted only while measured
running). `GromClientContractTest` moves to API 16. Policy **#172–#176**.

**What this deliberately does not do.** No automatic probe on a timer, no
probing of a tunnel URL, no ICMP, no traceroute, no port scan, no new route on
the data plane, and no new dependency: `ReachProbe` uses `java.net.Socket`. The
app still cannot prove a *remote* client works; only that this process answers
where it says it does.

## D149 — The test gate could be satisfied by the build cache, and now it cannot

**Status:** fixed and measured on this tree; the gate was re-run afterwards.
The CI half of the fix was itself wrong and is corrected below; it failed on the
`v0.42.0` tag (run `47896477654`) and no release had been published.

**The problem.** `tools/run-gates` runs the six JVM test tasks with `--rerun` and
its comment claims that this "forces exactly the test tasks listed here to
execute even when the build cache holds a result for them". That claim is false.
`--rerun` drops the up-to-date check; it does not disable the build cache. This
project sets `org.gradle.caching=true`, so a task whose inputs are unchanged is
still restored **FROM-CACHE**, and the JUnit XML it writes carries the *old*
`timestamp` — i.e. evidence of an earlier execution, re-extracted with a new file
mtime. `tools/check-test-reports` only compared the number of result files with
the number of test classes, so a cached run passed.

**Measured.** A `run-gates` started at 15:46 on this tree logged
`sdk:testDebugUnitTest FROM-CACHE`; its XML said
`timestamp="2026-12-07T06:07:46.322Z"`, and `examples/connect` said `06:11`. Those
tests did not run in that gate. (The engine and app modules did run, because
1AL changed their inputs.) Any earlier "every class actually ran" claim that
rested on `--rerun` alone is therefore unreliable for modules whose inputs had
not changed; the honest statement is the one this fix makes checkable.

**The fix.**

1. `tools/run-gates` passes `--rerun --no-build-cache` to the test tasks, and
   records `SINCE_EPOCH` (now minus five seconds of clock slack) before starting
   them. `--rerun` is a *task* option, and the script places it after the task
   names, which is where Gradle accepts it.
2. `tools/check-test-reports` refuses, when `SINCE_EPOCH` is set, any result
   whose embedded `timestamp` predates it. A restored entry is rejected by the
   evidence itself, not by the flag's presence.
3. Policy **#177** pins both halves and the `org.gradle.caching=true` setting,
   so a later edit that drops the flag fails the gate rather than quietly
   weakening it.
4. CI does the same thing the local runner does, but by deleting the result
   directories rather than passing `--rerun`: prefixing the task names with
   `--rerun` is rejected ("Unknown command-line option '--rerun'"), because the
   option belongs to a task and not to the command line.

**The second defect, measured.** The first version of the CI fix passed
`gradle --no-daemon --stacktrace --rerun --no-build-cache <tasks>`. On the
`v0.42.0` tag that step died immediately with
`Unknown command-line option '--rerun'.` (CI run `47896477654`, job
`146900296714`), printing Gradle's help text. The local gate never showed it
because `run-gates` puts the flag after the tasks. A fresh checkout does not
make unchanged modules run again, so CI now removes the five `test-results`
directories — which makes each test task out of date — and passes
`--no-build-cache` so the cache cannot satisfy them. Policy #177 rejects both the
old invocation and the old assertion that pinned it.

**Proof.** With the cached sdk results from the 15:46 run still on disk,
`SINCE_EPOCH=$(date +%s) ./tools/check-test-reports` failed with
`sdk: 5 result(s) are from an earlier execution (oldest 06:07:46)` and
`examples/connect: 2 result(s) … (oldest 06:11:05)`, and exited 1. A fresh run
with the fix executes them and passes. This is the second time the gate has been
the thing that lied; the difference is that the evidence is now timestamped by
Gradle and checked, rather than asserted in a comment.

## D150 — A published address is the operator's to name, and it is never a lamp

**Status:** implemented and measured on the JVM; **not measured on a phone**.

**The problem.** Grom can print the address of a tunnel *it* runs, because the
SSH edge's banner carries it and the parser reads it (D137). It cannot print the
address of a tunnel the operator runs somewhere else — `cloudflared` with a
named tunnel, a paid Pinggy domain, Caddy on a VPS, Tailscale Funnel. Nothing
in that path talks to Grom, so the only source of the address is the operator.
Until this change, the card offered local, LAN and (Grom-run) tunnel roads and
nothing else, so a stable public URL had nowhere to live: the operator kept it
in their head or in a note, and *Copy API base URL* could not produce it.

**What was rejected, and why it was measured, not assumed.**

- **Bundling `cloudflared`.** The `2026.12.0` `cloudflared-linux-arm64` release
  asset is **37,846,263 B** (confirmed against the GitHub release API while
  writing this record; `gzip -9` of the binary measured 18,358,255 B, and the
  `.deb` asset is 18,360,284 B) and it must live in the APK's
  `nativeLibraryDir`, because Android 10+ refuses to `exec` a file the app
  wrote itself (D34). The `grom-server29.apk` is 39.7 MB, so the download would
  grow by ~45 % for everyone, for a feature that needs a Cloudflare account and
  a domain in its zone. It would also add a pinned binary to the release
  pipeline — the class of pin that broke `v0.36.0` (D140) — and, because the
  ingress mapping lives in Cloudflare's dashboard, the operator could point the
  hostname at the control plane (`127.0.0.1:47001`) and Grom could neither
  prevent nor notice it. That is a loss of the bind invariant (D5), not a
  detail.
- **Bundling Tailscale and letting its userspace proxy map the tailnet.** In
  userspace mode `tailscaled` forwards `<tailnet-IP>:port` to
  `127.0.0.1:<port>` for **every** port, which would publish the control plane
  on 47001 and replace the bind policy with tailnet ACLs.
- **Pre-filling a vendor host.** It contradicts D137, where the tunnel host is
  configuration, and it silently locks the operator in.

Both tools are permissively licensed (cloudflared Apache-2.0, Tailscale BSD-3),
so this is not a licence judgement — it is a size and architecture judgement.

**The decision.** The operator may enter one public `https` base URL. Grom
stores it, prints it, copies it and publishes it in the status and in *Copy
config*, and **never measures it**: a phone that dials its own public address
leaves through the carrier and comes back, so a failure would say nothing about
the server (D148). Every surface that prints it labels it as operator-provided.

**The rules.**

1. **`https` only.** Plain `http` would put an app key on the wire. A non-https
   value is refused with `BAD_OPERATOR_URL`, in the dialog *and* at start.
2. **A base URL**, with no path, query, fragment or credentials — the same rule
   a client's configured base URL already obeys (S6-R002).
3. **Not this phone.** `localhost`, `0.0.0.0` and `127.0.0.0/8` are refused: a
   published address that points at the device's own loopback is a typo.
4. **Never measured.** Status publishes `operatorUrl = {url, source:
   "operator", measured: false}`; the card prints *provided by you, not
   measured*; `Check reachability` is not offered when the only road is the
   published one, because the engine can only dial local/LAN.
5. **No rebind.** It is a reference value, so editing it is applied in place
   and never drops a session — the same treatment `npub`, `relays` and
   `remoteBridge` get (D54).
6. **Refused even while the plane is off.** It is a stored document value, not
   listener policy; a hand-edited file must not keep an address no client could
   use.
7. **The published road leads the card.** It is the address the operator chose
   for clients and the only one that survives a tunnel Grom does not run. The
   live tunnel road is still printed beside it, so nothing is hidden.

**Enforced by:** `superserver/net/OperatorPublicUrl.kt` (the rule),
`SuperServerConfig.operatorUrl` (storage, `BAD_OPERATOR_URL`, no-rebind),
`SuperStatusDocument` (`source`/`measured`), `ConfigExport.dataPlane.publicUrl`,
`ui/ConnectModel.kt` (`EndpointKind.PUBLISHED`, always unmeasured),
`GromActivity.showPublishedUrlDialog()` (the one writer), policy **#178–#181**,
`OperatorPublicUrlTest`, `SuperServerConfigTest`, `SuperStatusDocumentTest`,
`ConfigExportTest`, `ConnectModelTest`.
