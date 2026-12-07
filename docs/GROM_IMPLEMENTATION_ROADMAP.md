# Grom — implementation roadmap

The delivery order for `docs/GROM_MASTER_PLAN.md`. This file is the one that
answers "what do I do next, and what has to be green before I may".
Task ids (`T-nn`) match §U of the master plan.

---

## 1. Current position

| phase | state | evidence in the tree |
|---|---|---|
| **0 — F1 walking skeleton** | **done** | `docs/F1-implementation-plan.md` §Status, 9/9 steps |
| **1A — reference configuration** | **done** | `npub` (NIP-19), `relays` (reference only), `remoteBridge` (label/description), exposed in authenticated `/v1/status` and the sanitized Copy-config export; D52–D54 |
| **1C — embeddable engine, dashboard, SSH bridge** | **done** | `engine/` library, `GromEmbed`, API 3, `projects/`, `ssh/`, `DashboardModel`, sections UI; D55–D60 |
| **1D — integration ergonomics** | **done** | `ProjectNamespace` + API 4 `projectExec` (D61), `GromProject`, real heartbeat in `GromEmbed`, "How Grom works" section (D62), external Lightning node reference (D63), unlimited saved SSH servers (D64) |
| **1E — fleet view (Phase A)** | **done** | `tools/grom-fleet` + `tools/fleet/`, read-only over the existing public data plane; `docs/FLEET.md`; `tools/test-fleet` |
| **1F — identity, pairing, fleet (Phase B)** | **done (code)** | `engine/.../cluster/`, API 6, scoped peers, Devices section; `docs/CLUSTER.md`; D70–D75 |
| **1G — VPS hub and inbound-only trust (Phase C)** | **done** | `tools/grom-hub` + `tools/hub/`, one-way scoped grant (API 7), unique forward ports, `SSH_FORWARD_REFUSED`; `docs/HUB.md`; D76–D78 |
| **1H — provisioning from a computer** | **done** | `tools/grom-provision` + `tools/provision/`, `list`/`plan`/`apply`/`emit` over `adb`, battery exemption and one forward port per phone; `docs/PROVISION.md`; D79 |
| **1I — Doctor diagnostics** | **done** | `engine/.../doctor/` (facts, rules, report, run marker, one Android probe), API 8, Doctor section in the menu, `doctor`/`--fix` in `tools/grom-provision`, three status booleans; `docs/DOCTOR.md`; D80–D84 |
| **1J — "2 in 1": host-chosen control port, host-configured data plane, a lean peripheral** | **done** | `core/ControlPort` + `GromEmbed.Options.controlPort` (D85), `superSaveConfig` API 9 + `SuperServerConfigInput` (D86), peripheral `jniLibs` exclusion (D87), `docs/TWO-IN-ONE.md`; `tools/check-flavours` |
| **1K — "2 in 1" without complications: versioned consent, an automatic port, host-readable health** | **done** | `EmbedConsent` (D88), `ControlPort.resolve` + `GromEmbed.AUTO_PORT` (D89), `EmbedHealth` projection + `GromEmbed.health` (D90), `GromClient.bind(createIfMissing=false)` and a released registration after `onNullBinding`; `docs/TWO-IN-ONE.md` §2, §9 |
| **1L — universal client connect: discovery, scoped services, a thin SDK** | **done** | `GET /grom/v1/connect` (D91), `services.read`/`services.call` + `Plugin.scopedOps` (D92), `app.grom.sdk.connect` HTTP client + compiled `examples/connect` (D93); `docs/specs/S6-client-connect.md` |
| **1M — AI gateway: three protocols, sealed keys, a catalogue that limits spending** | **done** | `AiGateway` + `/v1/ai/*` (D94), sealed keys and endpoint policy (D95), measured not polled (D96), streaming over `SuperResponse.Stream` (D97); API **10**; `docs/AI.md`, `docs/specs/S7-ai-gateway.md` |
| **1M2 — server network: discovery, a roster and scoped server-to-server calls** | **done** | `GET /v1/mesh` + `POST /v1/mesh/call` (D99, D100), per-peer service shares (D101), LAN beacon + BLE advert + Wi-Fi Direct DNS-SD + secure RFCOMM `bt://` (D102), untrusted bounded discovery (D103); `docs/MESH.md`, `docs/specs/S8-server-mesh.md`; API **11** |
| **1N — an SSH/VPS you can actually diagnose, and more than one** | **done** | stage-based failure codes and keyboard-interactive passwords (D105), `sshVerify` without the data plane (D106), one current server and four live tunnels (D107); API **12**; `docs/SSH-BRIDGE.md` |
| **1P — the tunnel carries only what is bound, and says what the server accepts** | **done** | the forward reaches the endpoint the data plane is bound to, LAN included (D111), and an auth failure names the methods the server offered (D110); `docs/SSH-BRIDGE.md` §7a |
| **1Q — the embedding guide is executed, and builds in someone else's root** | **done** | the agent path is module-relative, the host-side `pickFirsts` contract is documented, `examples/embedded` is a compiled caller, and `tools/check-embed` builds a host APK from an unrelated root; D112 |
| **1R — two embedded servers on one phone** | **done** | a choosable/automatic **data plane** port (`47003..47099`, remembered, never a fallback), a named bind failure with a port-change action instead of a useless restart, and the host-side boot recipe with its opt-in; D113 |
| **1S — the data plane follows the network** | **done** | `BindFreshness` + `SuperBindPolicy.isStale` (only a specific address can go stale, `UNKNOWN` is not `STALE`), `NetworkWatcher` callback → `refreshDataPlane()` → `reload(forceRebind = true)` only when serving and measured stale, `stale` in the status, `DATA_PLANE_ADDRESS_STALE` with a restart advice; D114 |
| **1T — the permissions a host actually asks for** | **done** | `profile` flavour dimension on `:engine` (`core` / `mesh`), the ten radio permissions and two features moved out of `src/main` into `src/mesh`, `MeshProfile` (`GRANTED` / `MISSING` / `NOT_IN_BUILD`), `MESH_NOT_IN_BUILD` per radio, `tools/check-embed` builds and merges both profiles; D115 |
| **1U — the foreground notification belongs to the host** | **done** | `notificationChannel`/`Title`/`Text`/`Controls` on `GromEmbed.Options` (`null` keeps, blank resets), a pure `EmbedNotification` that sanitises and caps the text, same-package `Stop`/`Restart` on an `exported="false"` receiver with an immutable `PendingIntent`, and a restart that rebuilds the runtime in place because a stop/start from the background is refused on Android 12+; D116 |
| **1V — reaching a phone over the internet, and surviving a kill** | **done (pure)** | `wan/` signed rendezvous claims + `OFFER/ANSWER/CONFIRM` punch signalling + a measurement-based `DIRECT/HOLE_PUNCH/RELAY/NONE` decision (D117); `mailbox/` ciphertext-only envelopes, a deleting file store, and an outbox with dedupe, per-recipient order and ACK/backoff (D118); `sync/` contact book (no in-place key change) and a commutative `StateSync` merge (D119); `telemetry/` `ConnectionState` + a bounded device window, exposed as `reachability`/`telemetry` in `/v1/status` (D120); `store/StoreRecovery` refuses to replace a damaged identity store (D121); `ServerEndpoint` makes local-vs-remote a configuration value (D122); `docs/WAN.md` |
| **1W — the WAN relay node, and the phone side of it** | **done** | `tools/relay/GromRelay.java` — one JDK 17 program, loopback by default, `--acknowledge-public` for anything else, no Docker/PostgreSQL/systemd (D123); self-certifying mailbox auth (`x-grom-public-key`, key id = hash of the key, nonce remembered after verification, replayed/stale refused) and ciphertext-only stores that delete on ACK and refuse to start empty (D124); `sdk/.../relay/WanRelayClient` on the existing transport/signer/canonical string with an inbox path it cannot point at another node (D125); `AnnounceSequence` makes the publish counter monotone across a clock that moved backwards; `tools/test-relay` (27 checks, real loopback socket) joins `run-gates` and CI |
| **1X — the menu explains itself, and the explanation is derived from the menu** | **done** | `ui/GuideModel.kt` maps every `MenuModel` key to *what it does / when to use it / what you get*, returns them in menu order and reuses the menu's own title, so the two cannot drift; "How each option works" is the last row in both roles and explains itself; `GuideModelTest` asserts set equality with the menu; the IPC "not bound" text became plain language and its `%1$s` placeholder leak was fixed; D131 |
| **1Y — the only route to a hosted program** | **done** | `superserver/AppGateway.kt` (decisions) and `superserver/net/LoopbackTransport.kt` (the wire), reached from `SuperRouter.kt` as `/v1/apps/{id}/proxy/*` and from `http/Router.kt` as the operator-only `/grom/v1/apps/{id}/proxy/*`; three separate grants (`apps.read`, `apps.call`, `apps.control`, the last never grantable to a paired device); one loopback socket per request, `Upgrade` refused `501`, Grom's own ports refused `502 PROXY_TARGET_REFUSED`, `Authorization`/`Cookie`/`X-Grom-*` stripped both ways, body and response bounded; `SuperResponse.Raw` keeps a program's own content type; `GatewayTest` (15 cases against a real loopback program) and `AppsRouterTest` (13 cases); S5-R066; D133 |
| **1Z — releases, pointers and rollback** | **done** | `apps/ReleaseStore.kt` — `releases/<v>/` beside a `<v>.json`, `current`/`previous` pointer files, a staging rename for every write, retention that protects current + previous + proven releases and reports reclaimed bytes, and a rollback that copies `releases/<previous>/` back into `app/`; `AndroidAppManager.createRelease/releases/rollback` stop the program before the swap (gated by `AppReleaseManagerTest`); `GET /v1/apps/{id}/releases` (`apps.read`) and `POST /v1/apps/{id}/rollback` (`apps.control`, never peer-grantable) plus three loopback routes; D134, S5-R067 |
| **1AA — a release is proven before it is relied on** | **done** | `apps/HealthGate.kt` — a pure decision with the four outcomes of §G.4: `PASSED` on two consecutive successes within the grace, `FAILED` when the process exits while the gate is open, `TIMED_OUT` when the grace ends with no answer (the never-up case) and `UNSTABLE` when it answered but never twice in a row (the flake case); `HealthGateRunner` drives it from a probe with an injected clock and sleep, so the loop is tested without a socket; `apps/AppProbe.kt` is the single loopback GET that the gate and the watchdog share; `AndroidAppManager.prove()` measures a running program and records the verdict in `status()`, and `createRelease(requireGate = true)` stores a release only when the gate passed (`stored = false` plus a stable code otherwise); `GET /v1/apps/{id}/gate` (`apps.read`) and the operator's `POST /grom/v1/apps/gate`; D135, S5-R068 |
| **1AB — a deploy proves the candidate before it replaces anything** | **done** | `apps/DeployTransaction.kt` (`AppDeploy`) owns the order of §G.4's steps over thirteen injected effects, so no socket, process or file lives in the decision; `ReleaseStore` grew `promote` (rename only), `publish` (`proven`, then `previous`, then `current` last), `install` (materialise a release into `app/`) and `restorePrevious`/`discardPrevious` (the one-generation undo, which is what lets a **first** deploy roll back), with `commit` = `promote` + `publish`; `AppLauncher.build` takes a `codeDir`, so the candidate is launched from `releases/<version>.staging/` on a temporary port that is never remembered in `ports`; `AndroidAppManager.deploy()` runs the candidate gate, the swap and the stable gate without holding the manager's lock, records the stable verdict for `status()`/`GET …/gate`, and rolls the parked code back when the stable start, the stable gate or the pointer write fails; `POST /grom/v1/apps/deploy` is operator-only and there is no data-plane deploy route; D136, S5-R069 |
| **1AC — a public HTTPS address, and a key an ordinary app can send** | **done** | `ssh/SshTarget.kt` gained a provider (`vps` behaves exactly as before; `pinggy` asks for port **0** on the wildcard and derives its user name from an optional sealed token); `ssh/TunnelSession.kt` is the only file that opens a session channel and is reached only for an edge; `ssh/PublicUrl.kt` parses the address the edge prints (matched by scheme, HTTPS first, the edge's own pages excluded) and its stated lifetime; `ssh/PublicTunnelSchedule.kt` renews two minutes before the stated end with a bounded backoff; `SshTunnelManager` reports `publicUrl`/`expiresAtMs`/`assignedPort` per tunnel, and `/v1/status` offers a single top-level address only when exactly one tunnel is live. `SuperServerConfig` gained a **static bearer key** that stores only `secretSha256`, and `SuperAuth` maps it to a *scoped* principal limited to `PEER_GRANTABLE`, so `Authorization: Bearer ...` reaches the same routes a paired device may use. D137, D138, S5-R070, S5-R071 |
| **1AD — the audit that found real defects, and their fixes** | **done** | nineteen defects were found by reading the shipped tree and fixed: `PublicUrl` overflowed `value * factor` into a negative "measured" lifetime (checked before multiplying) and ranked addresses case-sensitively while the matcher was case-insensitive; `TunnelSession` leaked a registered channel when `open`/`verify` threw; `BannerCapture` wrote to one buffer from two pump threads without a monitor; `SshTunnelManager` had a dead `TunnelInfo`, refused an edge on a missing Ed25519 key it never uses, wrote `SHA256:unavailable` as a pin, cleared a **new** tunnel on a **stale** session's close callback, and reported `HOST_KEY_MISMATCH` only when a fingerprint existed; `SshTargetStore` let `token` override `clearToken`; `SuperServerConfig` silently dropped an unknown bearer scope instead of refusing it; `ReleaseStore.publish` left `proven=true` after a failed pointer write and `rollback` left `app/` unnamed after a failed `previous` write, both now undone; `GromActivity` showed a bearer secret after a **failed** persist, treated an edge target as having a saved password, and omitted `publicUrl`/`expiresAtMs` from the row signature so a renewal could not repaint. D139, S5-R072 |
| **1AE — the SSH check explains itself, and EdDSA is there before the handshake** | **done** | a report of "Test connection says *failed*" exposed three defects on the same path, none of them about the operator's VPS: `SshKeys.ensureProvider()` is now called by `SshTunnelManager.open()` before the client is built, so a **password** target can verify an `ssh-ed25519` host key (previously the CC0 provider was registered only as a side effect of the key path, and a stock OpenSSH server offers Ed25519 by default); `sshRun` keeps the thrown exception instead of discarding it through `getOrNull()`, so the screen names the reason (`ssh_err_call`) rather than reporting "SSH: failed"; and `sshConnect`/`sshVerify`, the only two SSH methods that let an `ApiException` escape over Binder, now map it to `GROM_E_<code>` like their siblings. D141, S5-R073 |
| **1AF — a client can be told how to connect, and the SDK can do what the server offers** | **done** | `app/.../ui/ConnectModel.kt` (new, pure Kotlin) is the only place that decides whether a client-facing URL exists at all: a live tunnel's measured `https` address first, then the measured `host:port` for loopback/LAN, and **no** URL over a stopped, failed or stale plane, or a wildcard bind; the *Public access* card shows that URL, the `Authorization: Bearer YOUR_APP_KEY` header, the scopes the enabled keys share, one `curl` line and a **Copy server URL** row that copies the URL and nothing else; `sdk/.../GromConnectClient.kt` gained `GromCredential.AppKey(secret)` and `appKey(secret)`, and both `call` and `aiChatStream` send the bearer header; S6's "two mechanisms" became three; the *External servers* / *Public access* subtitles and guides now say which one is the tunnel and which one is the local API. D142, S6-R037, S6-R038 |
| **1AG — an app key is named, scoped and revoked one at a time** | **done** | `app/.../ui/BearerKeyModel.kt` (new, pure Kotlin, no `android.*`) derives the grantable list from `PeerScope.PEER_GRANTABLE`, normalises the label (blank → `app`, too long refused, never truncated), validates the ticked scopes (empty, unknown or non-grantable are refused), builds the list rows (label, id, stored scopes, `unreadable` when the list cannot be decoded) and revokes exactly one key by id (`null` for an id that is not present). The create dialog takes a label and a checkbox per grantable permission; the list names every key and the revoke path is a picker plus a confirmation that names the one key, with "Revoke all" kept inside the picker. The secret is still shown once and never read back. D143, S5-R074 |
| **1AH — a candidate arrives as a ZIP, and becomes a staging tree in one rename** | **done** | `apps/source/LocalSource.kt` (new) is the first producer of the `releases/<version>.staging/` tree T-11 consumes: it unpacks a ZIP the operator dropped in `files/grom/apps/.incoming/`, refusing an unsafe entry name (absolute, `..`, `.`, empty segment, colon, NUL) rather than normalising it, counting bytes **written** against the store's own ceilings, and leaving the store's disk margin; extraction lands in `releases/<version>.unpacking/` and becomes `.staging/` with one `renameTo` only after the whole archive was read and the entry point found, so a refusal or a crash leaves nothing a deploy would start; a single wrapper directory is unwrapped only when the entry point is missing at the root and present inside it. `AndroidAppManager.stage()` resolves a bare name inside the drop-box and takes the same `deployLock` as `deploy()`; `POST /grom/v1/apps/stage` is operator-only with no data-plane route. No new dependency (`java.util.zip`), no Binder method, no UI, no `API_VERSION` change. D144, S5-R075 |
| **1AI — the picker hands over a document, and the phone finishes the deploy** | **done** | `ui/StagePick.kt` (new, pure Kotlin) decides the three rules on the JVM: the version offered is the store's own grammar (`ReleaseStore.isValidVersion`), the archive's name only *suggests* one, and only `content://` is a document the service may open. API 14 adds `appsStageJson`, `appsDeployJson` and `appsReleasesJson`, all behind `requireSameSigner()`; the service is the only layer with a `ContentResolver`, so it opens the picked stream and calls the same `stageInput` body the drop-box uses — every D144 check, one code path. *Hosted apps → Deliver a release* picks a ZIP, names the program and version, stages, then offers the real deploy transaction. The picker path exposed a descriptor leak in `LocalSource.stage` (the caller's stream stayed open on the four refusals decided before a read), now closed on every path. No new route, no new dependency, no directory or HTTPS source (T-13). D145, S4-R062 |
| **1AJ — a candidate can be fetched over HTTPS, and the transport's rules are its own** | **done** | `apps/source/HttpSource.kt` (new, pure Kotlin) is the second producer of the staging tree: one operator URL, **HTTPS only** (`http://` is refused before a socket is opened), **no redirect** (a `3xx` is a refusal, not a second host), and a **cap on the download** checked against the declared length first and against the bytes actually read second; the body is then handed to the same `LocalSource.stage`, so the archive checks are not re-implemented. A read failure keeps a transport code (`STAGE_HTTP_FAILED`/`STAGE_HTTP_TOO_LARGE`) instead of becoming `STAGE_UNREADABLE`; the URL is never stored or logged, only its host is a label. `AndroidAppManager.stageUrl()` takes the same `deployLock`; `POST /grom/v1/apps/stage-url` is loopback-only and API 15 adds `appsStageUrlJson`; *Hosted apps → Install from URL* is the screen. No new dependency. D146, S4-R063, S5-R077 |
| **1AK — the phone can roll back and measure, from the same documents the routes publish** | **done** | `ui/ReleaseModel.kt` (new, pure Kotlin) is the only place that decides the three screen rules: a rollback is offered only when the server reports a `previous` release, a staged candidate is not drawn as a release (it is not one until a deploy promotes it), and a gate outcome is read from the measured answer — an unknown word is unknown, never "passed". The hosted program's dialog gains *Releases* and *Check health now*, and the Releases dialog offers *Roll back to previous* only when the server reports a previous release, naming both versions in the confirmation. API 15 adds `appsRollbackJson` and `appsGateJson`, `requireSameSigner()` methods onto the same engine methods the loopback routes run. No new route, no data-plane path. D147, S4-R064, S5-R078 |
| **1AL — an address is shown with the answer behind it, and the three roads are named apart** | **done** | `superserver/net/ReachProbe.kt` (new, pure Kotlin + one socket) measures one base URL: `GET /v1/health` over plain HTTP, no credential, a connect timeout, a read timeout and a one-line cap, with stable codes for a refusal, a timeout, an unroutable host and an unreadable reply, and only a `200` status line is `up`. What is dialled follows the bind (loopback for `LOOPBACK`, the bound LAN address for `LAN`, and loopback plus the measured LAN address for `PUBLIC`); an `https` tunnel address is `unknown`, because a phone cannot honestly probe its own public URL. `SuperServerHost` publishes `lanAddress`, `connections`/`maxConnections` and the last timestamped `probe`, and discards it when the listener is rebuilt; API 16 adds `superProbeJson`, which records the answer for status. `ui/ConnectModel.kt` yields up to three `Endpoint`s — local, LAN, remote — each with its own measured state and its own Copy, while the primary `url` stays the widest road. The dashboard's *Now serving* strip gains a `clients` row. The Homedroid survey is recorded in `docs/HOMEDROID.md` as behaviour only, with the GPL boundary stated. No new route, no new dependency. D148, S4-R065, S5-R079 |
| **1AM — a published address the operator names, and a lamp that is never lit** | **done** | `superserver/net/OperatorPublicUrl.kt` (new, pure Kotlin) is the rule for one value: an `https` **base** URL with a host and an optional port, no path, query, fragment or credentials, and not a loopback host (`localhost`, `0.0.0.0`, `127.0.0.0/8`). `SuperServerConfig.operatorUrl` stores it (refused as `BAD_OPERATOR_URL`, even while the plane is off, because it is a document value and not listener policy) and `runtimePolicy()` nulls it, so editing it is applied **in place** and never drops a session. `SuperStatusDocument` publishes `operatorUrl = {url, source: "operator", measured: false}` and `ConfigExport.dataPlane` carries `publicUrl` + `publicUrlSource`; the value is **never** handed to `ReachProbe`. `ui/ConnectModel.kt` gains `EndpointKind.PUBLISHED`: it leads the card (it is the address the operator chose for clients and the only one that survives a tunnel Grom does not run), it is always `reachable = null`, and the live tunnel road is printed beside it. *Public access → Set published address* is the only writer, validated by the same engine rule. Nothing is bundled: no binary, no account, no new dependency, no route, no Binder method (`API_VERSION` stays 16). D150, S5-R080 |
| **1B — core hardening** | **done (runtime half)** | the manifest became `apps/AppSpec.kt` + `AppSpecValidator` (stable refusal codes), the allocator `apps/AppPorts.kt`, the health arithmetic `apps/AppSupervisor.kt`, and the release store `apps/ReleaseStore.kt` (T-03, D134); beside them `apps/AppLayout.kt`, `apps/AppRegistry.kt` (atomic, sealed secrets), `apps/AppLauncher.kt`, `apps/AppLogBuffer.kt` (D126, D128). `proc/ChildProcess.kt`, `adapters/` and `auth/Scope.kt` do not exist yet |
| **2 — Application Manager MVP** | **code-complete (runtime half), not closed** | `apps/AndroidAppManager.kt`, `apps/AppBackup.kt` (D129), `apps/AppPowerPolicy.kt` + `service/AppWakeLock.kt` (D130), the fourteen `/grom/v1/apps/*` control routes, Binder API 15, `Meni → Hosted apps` (D126). The **gateway** (T-16/T-17) landed as phase 1Y, so a program is now reachable through the authenticated data plane. The deploy transaction (T-11) is phase 1AB, the candidate sources are 1AH/1AJ, and 1AK adds rollback and the gate to the phone. Still missing: dependency installation, the **directory** source (the last half of T-12), and any *name* in front of the gateway — a program is servable to a caller holding `apps.call`, but not publishable to the world |
| **3 — runtimes and adapters** | blocked by 2 | `apps/runtime/`, `adapters/`, LND |
| **4 — multi-device** | blocked by 3 | `cluster/` — identity/pairing delivered as 1F and the hub as 1G; placement, discovery and a phone-side roster remain |
| **5 — backup, CLI, advanced** | blocked by 4 | `backup/`, `cli/` |
| **6 — production** | blocked by 5 | signing key, soak, review |

Current version: `0.43.0` (versionCode 45). **Phase 1AJ** (a deploy candidate
fetched over HTTPS, T-13, D146) and **phase 1AK** (rollback and the health gate
on the phone, API 15, D147) are released as `v0.41.0` and are described in §22
and §23. 1AJ adds one loopback route and no dependency; 1AK adds two Binder
methods and no route. Together they raise `GromClient.API_VERSION` from 14 to 15
and add three Binder methods. The fifteen gates in `tools/run-gates` are the
baseline; every phase below adds tests, not gates that replace them.

**Phase 1AL (D148)** — the measured reachability probe and the three named
roads — is released as `v0.42.0`. It adds one Binder method (API 16) and no
route, and it is described in §24. The gate-cache defect found while verifying
it is §25 (D149).

**Phase 1AM (D150)** — the public address an operator publishes for a tunnel
Grom does not run — is released as `v0.43.0`. It adds no route and no Binder
method (`GromClient.API_VERSION` stays 16), and it is described in §26. The
`cloudflared`/Tailscale comparison that led to it is §26.1.

**Phases 1AA (T-04), 1AB (T-11), 1AC (D137, D138), 1AD, 1AE, 1AF, 1AG, 1AH,
1AI, 1AJ, 1AK, 1AL and 1AM are released as `v0.33.0`, `v0.34.0`, `v0.35.0`,
`v0.36.0`, `v0.37.0`, `v0.38.0`, `v0.39.0`, `v0.40.0`, `v0.41.0`, `v0.42.0`
and `v0.43.0`.** They are described in §13–§26.
"Done" on a row means the code and its JVM tests are in the tagged tree and the
release workflow built and published both APKs — not that anything was measured
on a physical phone (B2). For 1AC specifically, the live edge was exercised from
this environment: handshake, authentication, the port-0 assignment, the banner,
the host key and a request carried end to end through the tunnel were measured
(D137). Delivery was not reproducible later the same day, and that is stated in
§15.3 rather than smoothed over. The renewal moment of a full 60-minute session
and everything on a physical device were not measured.

**The next concrete action**, in order, is: (1) a **B2 run on a physical phone**
with the `v0.43.0` APK, because seven releases of behaviour (the tunnel, the
connect card, app keys, staging, releases, the measured roads and the published
address) are still unmeasured on glass; then (2) the **directory source (the
last half of T-12)**.
The ZIP half landed as 1AH, the way an operator **hands** Grom the archive
landed as 1AI (`ACTION_GET_CONTENT` → `appsStageJson` → the same `LocalSource`),
and the network road landed as 1AJ (`appsStageUrlJson` → `HttpSource` →
`LocalSource`; HTTPS only, no redirect, capped). A **directory** source still
needs a recursive SAF walk and (on the current dependency policy) either
`androidx.documentfile` or a hand-written `DocumentsContract` recursion. T-13 is
no longer open. T-16/T-17, T-03 and T-11
landed as 1Y, 1Z and 1AB; 1AC added the public URL and the static bearer key
(D137, D138) and is released as `v0.35.0`; 1AD audited both and fixed the defects
it found (D139) in `v0.36.0`; 1AE fixed the SSH check path (D141) in `v0.37.0`;
1AF told a client how to connect and taught the SDK the app key (D142) in
`v0.38.0`; 1AG added labels, chosen permissions and single-key revocation (D143)
in `v0.39.0`. T-05, T-06 and T-07 still have no file, and §4
records what that means for closing 1B. §9–§20 below record exactly what landed,
what is deliberately still open, and why.

---

## 2. Ordering rules

1. **No phase skipping.** A phase's entry criteria are the previous phase's exit
   gate. The only exception is a spike (`[RESEARCH]`), which is allowed to run
   early, produces a written result, and ships nothing.
2. **Code-complete ≠ closed.** A phase whose gate includes a `[DEVICE]` item is
   closed only when hardware has run it. Mark it `code-complete` and do not claim
   the phase. This applies to Phase 2 onward.
3. **Policy before transport.** A rule that decides something (validation, port
   choice, health arithmetic, scope) lands as pure Kotlin with a JVM test
   (D30) before any route or UI exposes it.
4. **One gate per decision.** Every new decision gets a test or a
   `tools/test-policy` invariant in the same change that introduces it, and the
   invariant is proven to fail on a seeded violation (T-09 is the template).
5. **No new dependency without a decision.** A dependency added in a phase is a
   `Dxx` plus a `third_party/THIRD_PARTY.md` row (D17, S1-R026), not a build-file
   edit.
6. **The baseline never goes red.** `tools/run-gates` must be green at every
   phase boundary; a phase may add tests, never weaken one.

---

## 3. Dependency edges

`A → B` means B cannot start until A is green.

```
Phase 0 (F1) ─▶ Phase 1A (done) ─▶ Phase 1C (done) ─▶ Phase 1B ─▶ Phase 2 ─▶ Phase 3 ─▶ Phase 4 ─▶ Phase 5 ─▶ Phase 6

Phase 1C is orthogonal to 1B: it changed *where* the server lives and how an
operator sees it, not the application-manager core. It is sequenced first only
because the engine extraction touches every file, and doing it after the
Application Manager would have made a large mechanical move collide with new
code.

Phase 1B   T-01 ─▶ T-02 ─▶ T-03 ─▶ T-04       (T-05, T-06, T-07, T-08 beside it; T-09 last)
Phase 2    T-10 ─▶ T-11 ─▶ {T-12, T-13, T-18, T-38}; T-05 ─▶ T-14 ─▶ T-15 ─▶ T-16 ─▶ T-17 ─▶ T-19
Phase 3    T-21, T-22, T-23 on T-14; T-24 on T-06; T-25 on T-21+T-24; T-26 on T-06+T-08
Phase 4    T-27 ─▶ T-28 ─▶ T-33; T-27 ─▶ T-29 ─▶ T-30 ─▶ T-32; T-17+T-29 ─▶ T-31
Phase 5    T-34 ─▶ T-35 ─▶ T-36; T-37 on T-10+T-17
Phase 6    T-39 ─▶ T-40 ─▶ T-41 ─▶ T-42
```

Edges that are easy to forget:

- **T-05 (child process) blocks T-14 (Node runtime)**, not the other way round.
  Extracting the launcher first is what makes the second runtime a file instead of
  a fork of `ServerRuntime`.
- **T-16 (gateway) blocks every "expose this app" story.** Without it the only way
  to reach an app is to bind a LAN port, which is exactly what the plan forbids.
- **T-07 (scopes) no longer blocks T-11 (deploy).** T-11 landed as an
  operator-only loopback route (`POST /grom/v1/apps/deploy`): there is no
  `apps.deploy` scope and no data-plane deploy route, so nothing in the tree
  checks a scope for it. T-07 still blocks T-28 (pairing), because a pairing
  without scopes is the thing scopes fix.
- **T-27 (identity) blocks T-28, T-29, T-30, T-31.** Nothing multi-device exists
  before there is a node identity.
- **T-33 (discovery) is a hint** and may ship after everything else in Phase 4; it
  blocks nothing.

---

## 4. Phases and hard gates

Each gate is a command or a named test. "Green" means the command exits 0 on a
clean clone with the pinned toolchain, or the named test passes.

### Phase 0 — F1 walking skeleton — **done**

Gate (historic): `tools/run-gates` 9/9, `docs/F1-implementation-plan.md` §Status.

### Phase 1A — reference configuration — **done**

Delivered:

| file | what it is |
|---|---|
| `superserver/nostr/Nip19.kt` | `npub` validation: bech32 (not bech32m), 32-byte payload, hex accepted and normalised to `npub1…`; every other HRP, bad checksum and mixed case refused |
| `superserver/nostr/RelayUrl.kt` | `ws://`/`wss://` only, host/port/path, no userinfo, query, fragment or control characters; at most 8, 512 characters each |
| `superserver/nostr/RemoteBridgeHint.kt` | label ≤ 80 and description ≤ 240 characters; secret-shaped input (`nsec1…`, private-key headers, `password=`, `bearer …`) refused outright |
| `superserver/SuperStatusDocument.kt` | the reference block of the authenticated `/v1/status`; `lightningHealth.reachable` is `null` until probed, never assumed |
| `superserver/ConfigExport.kt` | the sanitized Copy-config document, built from an allow-list rather than by serialising the config |

Decisions: **D52** — reference configuration is stored and validated, never
dialled (no relay connection, no tunnel); **D53** — status and export are
allow-lists and carry no credential field; **D54** — a reference-only change is
applied in place, without rebuilding the listener, so sessions and SSE streams
survive. Nothing here is a runtime capability claim; it is configuration with
validation.

Gate (historic and still binding):

| check | command | result required |
|---|---|---|
| baseline gates | `tools/run-gates` | 9/9 |
| NIP-19 validation | `Nip19Test` (`:app:testServer29DebugUnitTest`) | bad checksum, `nsec1…`, mixed case, 31-byte payload all refused |
| relay validation | `RelayUrlTest` | `wss`/`ws` accepted; userinfo, query, fragment refused |
| bridge hint | `RemoteBridgeHintTest` | secret-shaped input refused |
| config refusal codes | `SuperServerConfigTest` | `BAD_NPUB`, `BAD_RELAY`, `TOO_MANY_RELAYS`, `BAD_REMOTE_BRIDGE` all exercised |
| reference-only reload | `SuperServerConfigTest.sameRuntimePolicyIgnoresOnlyReferenceFields` | sessions and SSE survive; `super.reload.reference` is appended (S5-R034) |
| status / export shape | `SuperStatusDocumentTest`, `ConfigExportTest` | no password hash, no sealed key, no `nsec`, no audit record |
| no relay connection | `tools/test-policy` (#23) | no `Socket`, `URL`, `WebSocket` or `openConnection` under `superserver/nostr` |
| no credential leak | `tools/test-policy` (#24) | `passwordHash`, `apiKeySealed`, `nsec1`, `PRIVATE KEY` absent from the status and export sources |
| no new outbound path | `tools/test-policy` (#17) | the "one hardcoded URL" invariant still passes |

The static count is a claim: it is 24 in this tree (17 in the F1 plan). When a
phase adds an invariant, update the header comment in `tools/test-policy` and the
count in `tools/run-gates` in the same change.

The records are **D52** (reference configuration, never dialled), **D53**
(status and export are allow-lists), **D54** (a reference-only change does not
restart the listener), with the normative text in S5-R032–R034. If the log, the
spec and the code ever disagree, that is a defect in 1A and the phase reopens.

### Phase 1C — embeddable engine, dashboard, SSH bridge — **done**

Delivered:

| file | what it is |
|---|---|
| `engine/` | the server as an Android library (`app.grom.engine`); every server package moved here, `app/` is a host |
| `engine/.../embed/GromEmbed.kt` | consent, start, embedded client, heartbeat, bounded project registration |
| `engine/.../embed/GromProject.kt` | typed registration, heartbeat, namespaced `put`/`get` (D61) |
| `engine/.../projects/ProjectNamespace.kt` | `p:<projectId>:` prefix, ownership gate |
| `engine/.../projects/ProjectRegistry.kt` | project records with heartbeat-derived `alive`/`stale`, atomic file, 8 projects |
| `engine/.../ssh/SshTarget.kt` | target model, validators, draft, limits (8 targets, 2 active) |
| `engine/.../ssh/SshTargetStore.kt` | sealed secrets, TOFU pin storage, no plaintext on disk |
| `engine/.../ssh/SshKeys.kt` | Ed25519 generation, OpenSSH `PROTOCOL.key` writer, one loader for generated and imported keys |
| `engine/.../ssh/SshTunnelManager.kt` | MINA SSHD client, TOFU verify, one `tcpip-forward`, `SshForwardingPolicy` |
| `sdk/.../IGromServer.aidl` | API 3: projects, export, agentExec, SSH, lightning probe |
| `app/.../ui/DashboardModel.kt` | pure lamp projection (green only for measured values) |
| `app/.../ui/MenuModel.kt` | menu order (`ssh` … `update`, `invite`, `help`), role split, section titles |
| `app/.../GromActivity.kt` | hero + "Now serving" only, header Menu; invite and help are menu entries (D69) |
| `docs/EMBEDDING.md`, `docs/SSH-BRIDGE.md` | host guide and bridge guide |

Gate: `tools/run-gates` 9/9, policy **29/29**, `SshTunnelManagerTest` proving a
real reverse forward against an in-process SSH server, `DashboardModelTest`,
both flavours green, lint 0/0.

Not closed by this phase: **nothing here has run on a phone.** The SSH tunnel is
proven against a real SSH implementation on the JVM, not on device hardware.

### Phase 1B — core hardening — **code-complete (runtime half), not closed**

Phase 1B is **not** the next phase: §1 row 1B records it as `done (runtime half)`,
and the next concrete action named in §1 is the directory source (the last half
of T-12; T-13 landed as 1AJ). This section used to say
`next` while the table below named test classes that do not exist in the tree, so
a reader could believe eight gates were green when four of them were only planned.
The table below is the state that is real on this tree after 1Z, and it names a file only
when that file is in the tree.

Entry: Phase 1A green. Deliverables: T-01 … T-09.

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | **15/15** (the count lives in `tools/run-gates`; §8 lists every step) |
| manifest | `AppSpecTest` (`apps/AppSpec.kt`, `AppSpecValidator`) | every refusal code in §G.3 exercised; one accept |
| ports | `AppPortsTest` (`apps/AppPorts.kt`, range `47200..47299`) | allocate, release, collision, exhaustion, stable reuse |
| health arithmetic | `AppSupervisorTest` (`apps/AppSupervisor.kt`) | pass, flake, timeout, never-up |
| deploy gate | `HealthGateTest` (`apps/HealthGate.kt`, `HealthGateRunner`) | two consecutive passes within grace, a timeout with no answer, an unstable streak, a fail on exit |
| status | `SuperStatusDocumentTest` (`superserver/SuperRouter.kt`, `status()`) | additive fields only; `api` unchanged |
| new invariant | `tools/test-policy` (#25) | fails on a seeded adapter reference outside `adapters/` |
| releases | `ReleaseStoreTest` (`apps/ReleaseStore.kt`) | layout, two pointer files, atomic staging rename, retention (current + previous + proven), rollback by file operation |
| child process | **not built** — `proc/ChildProcess.kt` does not exist (T-05); the agent keeps its own `agent/NodeAgentProcess.kt` | — |
| adapter registry | **not built** — `adapters/` does not exist (T-06) | — |
| scopes | **not built** — `auth/Scope.kt` does not exist (T-07); the only scope model is `cluster/PeerRecord.kt` `PeerScope` | — |

Exit: every gate that exists is green. 1B **cannot** close while T-05, T-06 and
T-07 have no file: the exit criterion is the whole table, not the green rows. The old wording ("No device item, so 1B can actually close") described a
plan as if it were a state.

`core/HealthGateTest` tests the agent's `GROM_READY` line
(`core/HealthGate.kt`) and is a different thing from the deploy gate.
The deploy gate is `apps/HealthGate.kt` and is gated by `apps/HealthGateTest`
(plus `HealthGateRunnerTest` and `AppHealthGateManagerTest`); the supervision
arithmetic stays `AppSupervisor` and `AppSupervisorTest`.

### Phase 2 — Application Manager MVP

Entry: 1B closed. That entry condition is **not met today** (see the Phase 1B
table: T-05, T-06 and T-07 have no file). Phase 2 has nevertheless been
built in parallel, because the tasks that block 1B are not the ones an operator
needs first. Deliverables: T-10 … T-20, T-38.

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | **15/15** |
| gateway | `GatewayTest` (`superserver/AppGateway.kt`) | no route to `/grom/v1/*`; no `Upgrade`; no `X-Grom-*` passthrough; loopback only |
| app routes | `SuperServerIntegrationTest` (`superserver/SuperRouter.kt`) | 401/403/404/405/413/429 unchanged in shape |
| supervisor | `AppSupervisorTest` | crash window, backoff, quarantine, health |
| secrets | `AppSecretsTest` (`apps/AppRegistry.kt`) | sealed at rest; absent from status and logs |
| backup | `AppBackupTest` | checksummed manifest; all-or-nothing restore |
| device checklist | §V.5 of the master plan | **cannot be signed without hardware** |
| deploy transaction | **built as phase 1AB** — `apps/DeployTransaction.kt`, gated by `DeployTransactionTest` and `AppDeployManagerTest`; the T-20 fixture exists as `engine/src/test/.../fixtures/FixtureApp.kt` | `DeployTransactionTest`, `AppDeployManagerTest` |
| local + HTTPS sources | **built for the phone path** — `apps/source/LocalSource.kt` (1AH, D144) plus the picker and Binder surface (1AI, D145) stage a ZIP that the operator chose with `ACTION_GET_CONTENT`; the directory half and `apps/source/HttpSource.kt` (T-13) are **not built** | `LocalSourceTest`, `AppStageManagerTest`, `StagePickTest` |
| Node runtime adapter | **not built** — `apps/runtime/NodeRuntime.kt` does not exist (T-14); the launch contract is `apps/AppLauncher.kt` | — |
| static host | **not built** — `apps/StaticHost.kt` does not exist (T-15) | — |
| retention | `ReleaseStoreTest` (`apps/ReleaseStore.kt`) | current + previous + three older proven releases, bytes reclaimed reported, unproven never pruned |

Exit: **closed** only when every row above exists and is green **and** the device
checklist has been run and recorded in `docs/DEVICES.md`. Until then the release
notes say `unverified on hardware`, and this phase is `code-complete (runtime
half)` — which is what §1 says.

### Phase 3 — runtimes and adapters

Entry: Phase 2 code-complete. Deliverables: T-21 … T-26.

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | 15/15 |
| binary runtime | `BinaryRuntimeTest` + device smoke | the mechanism works on hardware, or the adapter is withdrawn |
| python spike | written result in `docs/RUNTIME.md` | either a runnable bionic CPython with `sqlite3` and `ssl`, or `[RESEARCH]` stays and nothing ships |
| go/rust spike | written result | DNS and TLS roots resolved, or `[RESEARCH]` stays |
| second adapter | `LndBackendTest` | proves the contract needs no `ServerRuntime` change |
| ledger rule | `tools/check-third-party` | a copyleft row without a `constraint:` note fails |
| status | `StatusDocumentTest` | runtimes and their probes are visible, `MISSING` names the file |

Exit: all green, with the explicit possibility that a runtime is **dropped**
rather than shipped. A failed spike that is recorded is a passing phase.

### Phase 4 — multi-device

Entry: Phase 3 closed. Deliverables: T-27 … T-33.

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | 15/15 |
| identity | `NodeIdentityTest` | deterministic `nodeId`; seed never leaves sealed storage |
| pairing | `PairingTest` | no auto-approve; revocation effective on the next request; code single-use and expiring |
| registry | `NodeRegistryTest` | stale after 45 s, unreachable after 120 s, never shown as live |
| heartbeat | `HeartbeatTest` | stale timestamp and bad signature both `401` |
| cluster | `ClusterIntegrationTest` | two `ServerRuntime` instances over loopback; local work survives control loss |
| placement | `PlacementTest` | `NO_ELIGIBLE_NODE` instead of pending forever |
| CLI | `tools/test-cli` | every command against a live loopback server |
| discovery | `DiscoveryTest` | announce only; no trust decision |

Exit: green, plus a two-device manual checklist `[DEVICE]`.

### Phase 5 — backup, CLI, advanced

Entry: Phase 4 closed. Deliverables: T-34 … T-38 (T-31 may land here if Phase 4
ran long).

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | 15/15 |
| format | `BackupFormatTest` | AEAD, authenticated manifest, path escape refused |
| round trip | `BackupRoundTripTest` | export → wipe → import → every entry verified |
| restore report | `RestoreVerificationTest` | a failing app keeps its old directory and is reported |
| exclusion | `tools/test-policy` (new) | no token, identity or pairing keys in an archive |
| events | `EventBusTest` | bounded queue, drop counting |

Exit: green.

### Phase 6 — production

Entry: Phase 5 closed. Deliverables: T-39 … T-42.

| gate item | command | pass condition |
|---|---|---|
| baseline | `tools/run-gates` | 15/15 on the tagged commit |
| release | `.github/workflows/release.yml` | both APKs, runtime inside, `apksigner verify` passes |
| soak | `tools/soak` | 72 h with a written result (memory, restarts, chain integrity) |
| device matrix | `docs/DEVICES.md` | §K rows replaced with measured ones |
| review | `docs/SECURITY-REVIEW.md` | every finding fixed or recorded as accepted |

Exit: a release a stranger can install, run and recover.

---

## 5. Task table

Task | Depends on | Gate
---|---|---
T-01 manifest | Phase 1A | `AppManifestTest`
T-02 port allocator | T-01 | `PortAllocatorTest`
T-03 release store | T-01, T-02 | `ReleaseStoreTest`
T-04 health gate | T-03 | `HealthGateTest`
T-05 child process | Phase 1A | `ChildProcessTest`, `tools/test-agent`
T-06 adapter registry | T-05 | `AdapterRegistryTest`
T-07 scopes | Phase 1A | `ScopeTest`, static invariant
T-08 status fields | T-01 | `StatusDocumentTest`
T-09 static invariant | T-06, T-07 | `tools/test-policy` (#25), seeded failure
T-10 app supervisor | T-04, T-05 | `AppSupervisorTest`
T-11 deploy transaction | T-03, T-04, T-10 | `DeployTransactionTest`, `AppDeployManagerTest`
T-12 local source | T-11 | `LocalSourceTest`
T-13 HTTPS source | T-11 | `HttpSourceTest`
T-14 Node runtime | T-05, T-06 | `NodeRuntimeTest`
T-15 static host | T-14 | `StaticHostTest`
T-16 gateway | T-15 | `GatewayTest`
T-17 app routes | T-11, T-16 | `SuperServerIntegrationTest`
T-18 secret sets | T-05, T-11 | `SecretSetTest`
T-19 UI apps card | T-17 | lint, pure UI-state test
T-20 fixture app | T-10 | used by T-11…T-17
T-21 binary runtime | T-14 | `BinaryRuntimeTest`, device smoke
T-22 Python spike | T-14 | written result in `docs/RUNTIME.md`
T-23 Go/Rust spike | T-14 | written result
T-24 LND backend | T-06 | `LndBackendTest`
T-25 ledger rule | T-21, T-24 | `tools/check-third-party` seeded failure
T-26 runtime status | T-06, T-08 | `StatusDocumentTest`
T-27 node identity | Phase 2 | `NodeIdentityTest`
T-28 pairing | T-07, T-27 | `PairingTest`
T-29 registry | T-27 | `NodeRegistryTest`
T-30 heartbeat | T-27, T-29 | `HeartbeatTest`
T-31 CLI | T-17, T-29 | `tools/test-cli`
T-32 placement | T-29, T-30 | `PlacementTest`
T-33 discovery | T-28 | `DiscoveryTest`, no trust decision
T-34 backup format | Phase 3 | `BackupFormatTest`
T-35 export/import | T-34 | `BackupRoundTripTest`
T-36 restore report | T-35 | `RestoreVerificationTest`
T-37 SSE app events | T-10, T-17 | `EventBusTest`
T-38 retention | T-03 | `ReleaseStoreTest`
T-39 production signing | Phase 5 | tag build, `apksigner verify`
T-40 soak | T-39 | 72 h written result
T-41 device matrix | T-40 | `docs/DEVICES.md` measured rows
T-42 security review | T-41 | `docs/SECURITY-REVIEW.md`

---

## 6. Critical path and parallel tracks

**Critical path:** T-01 → T-03 → T-04 → T-10 → T-11 → T-16 → T-17 → T-20 →
Phase 2 gate → T-27 → T-29 → T-30 → Phase 4 gate → T-35 → Phase 5 gate → T-39 →
Phase 6 gate.

Parallel work that blocks nothing on the critical path:

- **T-05 / T-06** (child process, adapter registry) beside T-01…T-04.
- **T-07 / T-08 / T-09** (scopes, status, invariant) beside T-10…T-13.
- **T-21…T-26** (runtime and adapter work, spikes) can start once T-14 lands; a
  spike is allowed to run earlier and ship nothing.
- **T-31 (CLI)** can start as soon as app routes exist; it is a client, not a
  foundation.
- **T-41 (device matrix)** can start the moment hardware is available, in any
  phase; every measurement unblocks a `[DEVICE]` line in `docs/GROM_MASTER_PLAN.md`
  §K.

---

## 7. What not to start early

| tempting work | why it waits |
|---|---|
| a scheduler or placement heuristic | Phase 4, and only the fixed-order rule in §M.6 |
| a web dashboard | never (master plan §E.3) |
| dynamic plugin loading | never (S5-R020) |
| a bundled tunnel or relay client | never (D52–D54; tunnels stay the operator's) |
| multi-tenant isolation | never on Android (§P.7); a Linux node is the answer |
| a second runtime before `RuntimeAdapter` exists | Phase 3; T-14 then T-21 |
| backup before the release layout is stable | Phase 5; a backup format over a moving layout is a migration cost |
| production signing before the feature set freezes | Phase 6 (D4 still governs until then) |

---

## 8. Definition of done for any phase

Run, in this order, and paste the result into the phase's entry in this file:

```bash
tools/run-gates                                  # 15 baseline gates (below)
gradle :app:testServer29DebugUnitTest            # + the phase's new tests
gradle :app:testPeripheral26DebugUnitTest
tools/test-policy                                # count = the claim in its header
tools/check-third-party                          # ledger matches the build
tools/verify-ipc-signing                         # C-008, needs the three APKs
tools/check-flavours                             # what each role actually bundles (D87)
tools/check-embed                                # a host APK from an unrelated root (D112)
tools/test-agent                                 # secrets over stdin, not argv
tools/test-agent-runtime                         # agent protocol on the real Node
tools/check-site                                 # the download page stays static
tools/test-fleet                                 # tools/grom-fleet protocol tests
tools/test-hub                                   # tools/grom-hub roster tests
tools/test-relay                                 # the WAN relay over a real loopback socket
tools/test-provision                             # tools/grom-provision tests (no phone)
gradle :app:lintServer29Debug :app:lintPeripheral26Debug
```

Every command above is a step of `tools/run-gates` itself, in the same order, so
this list and the script cannot describe two different suites. The count in the
first line is the number of `step` calls in `tools/run-gates`; it is **15** today
and the script is the authority, not this file.

Plus, for a phase with a `[DEVICE]` item: the checklist in master plan §V.5,
recorded in `docs/DEVICES.md` with the device model, Android version and the date.
A phase without that record is `code-complete`, never `closed`.

### Phase 1D — operator alerts, project ergonomics — **done**

Delivered:

| file | what it is |
|---|---|
| `engine/.../notify/NotifySettings.kt` | enabled / chat ID / sealed token, stable validation codes |
| `engine/.../notify/NotifySettingsStore.kt` | owner-only atomic JSON, 64 KiB cap, token only as `SecretBox` ciphertext |
| `engine/.../notify/NotifyEvent.kt` | the fixed event table (17 codes: 16 state events plus the test message), each with one English sentence |
| `engine/.../notify/NotifyRules.kt` | pure `classify(action, detail)`: unknown actions ignored, detail parsed for a code only |
| `engine/.../notify/TelegramNotifier.kt` | one daemon worker, 16-message queue, 10 s coalescing, 20/min, 2 attempts, 8 s timeout |
| `engine/.../notify/NotifyStatus.kt` | the sanitised `{enabled, configured, lastDelivery}` block |
| `app/.../ui/NotifyModel.kt` | pure lamp projection: green only after a measured `ok=true` |
| `app/.../ui/HelpModel.kt` | role-aware help: three blocks on `peripheral26`, four on `server29` |
| `sdk/.../IGromServer.aidl` | API 5: `notifySettingsJson`, `notifySaveSettings`, `notifyTestJson` |

Gate: `tools/run-gates` 9/9, policy **33/33**, both flavours green, lint 0/0,
`TelegramNotifierTest` proving the queue, coalescing, the two attempts, the rate
limit and that a token never appears in an error.

Not closed by this phase: **no message has been sent to the real Bot API from a
device.** The tests use a fake transport; the host half is code-reviewed only.

Exit criteria for anything that depends on the VPS side: the operator's `Send
test message` must return `ok` on a physical phone before an alert is trusted —
recorded as a B2 item, not a JVM item.

### Phase 1E — fleet view, Phase A — **done (code)**

The smallest step toward several devices: an external, read-only view. It adds
no identity, no pairing, no aggregation and **no change to Grom**.

| file | what it is |
|---|---|
| `tools/grom-fleet` | launcher; requires only a JDK 17 |
| `tools/fleet/GromFleet.java` | one file: config validation, password login, Ed25519 `grom-ed25519-v1` signing, a small JSON reader, table renderer |
| `tools/fleet/fleet.example.json` | the documented config shape, with both auth modes |
| `tools/test-fleet` | 18 protocol tests against a real loopback server |
| `docs/FLEET.md` | setup, schema, lamp semantics, security notes |

Why it is not in the app: `tools/test-policy` #17/#27 keep the compiled hosts and
the socket surface fixed, and the fleet tool deliberately adds neither. It calls
only `POST /v1/login`, `GET /v1/status` and `GET /v1/health` — the endpoints that
already exist — and it is not part of any APK.

Gate: `tools/run-gates` **10/10** (the fleet self-test is the new tenth gate),
policy **33/33** unchanged, both flavours and lint unchanged.

Not closed by this phase: nothing has been run against a physical phone from
this repository (B2). The first real run is the operator's, with their own
credentials.

### Phase 1F — device identity, pairing and fleet, Phase B — **done (code)**

| file | what it is |
|---|---|
| `engine/.../cluster/NodeIdentity.kt` | one Ed25519 key per device, sealed seed, corrupt-file refusal |
| `engine/.../cluster/PeerRecord.kt` | scopes, paired record, measured state, address validation |
| `engine/.../cluster/PeerStore.kt` | atomic JSON, size cap, revoke |
| `engine/.../cluster/Pairing.kt` | one-time code, signed hello/accept, operator decision |
| `engine/.../cluster/PeerClient.kt` | signed `GET /v1/status` over the shared transport |
| `engine/.../cluster/FleetService.kt` | join, confirm, refresh, reset |
| `engine/.../cluster/FleetStatus.kt` | `{nodeId,label}` only |
| `superserver/SuperAuth.kt`, `SuperRouter.kt` | principals, `SCOPE_REQUIRED`, `/v1/config`, pairing routes |
| `app/.../ui/FleetModel.kt`, `GromActivity.kt` | measured lamps, pairing dialogs, refresh |
| `docs/CLUSTER.md` | the operator guide and the security model |

Gate: `tools/run-gates` **10/10**, policy **37/37**, both flavours green, lint
0/0. Pairing, the scope matrix and the seeded-seed rule are also pinned by
`tools/test-policy` #34–#37.

Not closed by this phase: nothing has been run against a physical phone (B2),
there is no TLS (D47), no global revoke, and pairwise pairing does not scale
beyond a handful of devices. **Phase C (VPS hub)** is the answer for many phones
behind CGNAT and needs its own decision.

### Phase 1G — VPS hub and inbound-only trust, Phase C — **done**

| file | what it is |
|---|---|
| `tools/grom-hub` | launcher; requires only a JDK 17 |
| `tools/hub/GromHub.java` | identity init, signed poller, loopback roster, self-test |
| `tools/hub/hub.example.json` | documented schema, one port per phone |
| `tools/test-hub` | protocol tests against a strict signature verifier |
| `engine/.../cluster/PeerStore.kt` | `grant()`: derived id, no address, scopes required |
| `engine/.../cluster/PeerClient.kt` | `PEER_NO_ADDRESS`: an empty address is never dialled |
| `engine/.../ssh/SshTargetStore.kt` | one forward port per host (`BAD_FORWARD_PORT_CONFLICT`) |
| `engine/.../ssh/SshTunnelManager.kt` | `SSH_FORWARD_REFUSED` for a refused forward |
| `app/.../GromActivity.kt`, `ui/FleetModel.kt` | "Trust a key", inbound-only rows |
| `docs/HUB.md` | topology, setup, failure behaviour, security |

Gate: `tools/run-gates` **11/11** (the hub self-test is the new eleventh gate),
policy **41/41**, both flavours green, lint 0/0.

Not closed by this phase: nothing has been run against a physical phone (B2) or
a real VPS from this repository; there is no phone-side roster (C3, deliberately
deferred); the hub is a single point of *observation*, not of operation; and a
phone that is off produces no message and no row update.

### Phase 1H — provisioning from a computer — **done**

Follows the review of comparable projects (MDMesh, phoneborg, phonenode, hmdm)
and the agreed order: provisioning first, the "Doctor" diagnostics second.
Nothing here installs other applications' APKs and nothing becomes a device
owner — Grom keeps hosting its own Node/static apps (D79).

| file | what it is |
|---|---|
| `tools/grom-provision` | launcher; requires a JDK 17 and `adb` |
| `tools/provision/GromProvision.java` | `list` / `plan` / `apply` / `emit` / `doctor`, plus 96 in-process cases |
| `tools/test-provision` | the gate: runs the real tool against a fake `adb` |
| `docs/PROVISION.md` | what it does, what it refuses to do, exit codes, limits |

What it settles, measured from the device rather than assumed: the installed
`versionName` (so a blank phone shows `-`), the battery-exemption state (so a
vendor that ignored the request is `partial`, not "done"), the arm64 runtime
requirement (`no-arm64` before an install that would fail later), and the
forward port each phone owns (41001–41099, fed to `tools/grom-hub` through
`emit`).

Gate: `tools/run-gates` **12/12** (the provisioning self-test is the new twelfth
gate), policy **42/42** (#42 bans destructive commands and shell-string
execution in that tool), both flavours green, lint 0/0.

Not closed by this phase: no physical phone was provisioned from this
repository (B2); the tool does not configure the app (no `Public access`, no SSH
target, no pairing) because those are per-device confirmations; and it needs a USB
cable. The follow-up item — explaining *why* Android stopped a server — is Phase
1I below.

### Phase 1I — Doctor diagnostics — **done**

The second half of the agreed order: after provisioning a phone, explain why it
keeps stopping. Nothing here changes a system setting on its own, runs a shell or
polls in the background (D80).

| file | what it is |
|---|---|
| `engine/.../doctor/DoctorFacts.kt` | the measurement, every field nullable |
| `engine/.../doctor/DoctorRules.kt` | thresholds, exit-reason levels, the verdict — pure |
| `engine/.../doctor/DoctorFacade.kt` | merges probe + engine status + run marker — pure |
| `engine/.../doctor/DoctorDocument.kt` | the allow-listed document `/v1/status` and `doctorJson()` use |
| `engine/.../doctor/RunMarkerStore.kt` | the one remembered fact, 4 KiB, atomic, corrupt ⇒ unknown |
| `engine/.../doctor/AndroidDoctorProbe.kt` | the only file here that touches the platform |
| `app/.../ui/DoctorModel.kt` | lamps, rows, fact formatting — pure `Lamp` mapping |
| `tools/grom-provision doctor` | reads the facts an app cannot, `--fix` for two of them |

What it settles, measured rather than assumed: whether the phone is exempt from
Doze, whether background work is restricted, the standby bucket, whether the
running notification is visible, the platform's own exit reason (API 30+), and
whether the previous process ended without `onDestroy`. Three of those are also
published in `/v1/status` so a hub can say *why* a phone is unreachable (D84).

Gate: `tools/run-gates` **12/12**, policy **48/48** (#43 one Android adapter,
#44 no shell, #45 no scheduler, #46 permission budget, #47 three status fields,
#48 the API version has one source),
engine **610** and app **63 + 63** JVM tests, `tools/test-provision` **96/96**,
lint 0/0.

Not closed by this phase: no physical phone was measured from this repository
(B2); the Doctor raises the odds of surviving and explains a failure, it does not
promise uptime; and force-stop remains unbeatable.

### Phase 1J — "2 in 1": a host app that ships Grom — **done**

The shipping gap between "the engine is embeddable" and "an operator can install
one app that has a server". Three pieces, each with a decision:

| decision | change |
|---|---|
| **D85** | `core/ControlPort` + `GromEmbed.Options.controlPort`: the host chooses the loopback control port; a taken port is `PORT_IN_USE`, never a silent fallback and never a signature/network failure |
| **D86** | `IGromServer.superSaveConfig` (API 9) + `SuperServerConfigInput`: a host configures the data plane with the screen's own validation, and `SuperServerHost` never binds a plane it was not asked to start |
| **D87** | the peripheral flavour excludes `jniLibs`: ~39 MB → ~1.6 MB release (~2.2 MB debug), because that role never executes the agent |

`docs/TWO-IN-ONE.md` is the guide: modules, runtime, port, consent, foreground
start, boot, battery, data plane, coexistence with a standalone Grom, and the
codes a host must handle.

Gate: `tools/run-gates` **13/13** (new `tools/check-flavours`), policy **51/51**
(#49 port choice, #50 one validation contract, #51 lean peripheral),
`ControlPortTest` **5**, `SuperServerConfigInputTest` **10**, `check-flavours`
**8/8** with the runtime installed (6/6 and an explicit note without it), lint
0/0.

Not closed by this phase: no host application was built against this repository
in CI (the two `testapps` only prove the signing gate); a companion-install model
(two APKs, one flow) still needs a trust decision, because a third-party host
cannot sign with Grom's key; and the runtime is still arm64-only.

### Phase 1K — "2 in 1" without complications — **done**

Phase 1J made the combination *possible*. This phase makes it *simple*, i.e.
something a host can ship without re-implementing the engine's honesty rules:

| decision | change |
|---|---|
| **D88** | consent records `(noticeVersion, time)`; a start that declares different text is `CONSENT_OUTDATED`, so an old "yes" cannot authorise new behaviour |
| **D89** | `GromEmbed.AUTO_PORT`: the port is resolved before the start (`ControlPort.resolve`), reused while free, persisted and returned; a running listener never moves and nothing falls back silently |
| **D90** | `EmbedHealth.of(report)` + `GromEmbed.health`: a state, a headline code and at most four `(code, EmbedAction)` pairs, projected from the Doctor's own rules; the engine returns codes, never sentences |

Two defects found in the audit were fixed on the way: `GromClient` dropped a dead
service registration without calling `unbindService` (a connection leak that also
made every later `bind` a no-op), and `GromClient.bind` could not bind **without
starting** the server, so a health check would have created the service it was
asked to inspect.

Gate: `tools/run-gates` **13/13**, policy **55/55** (#52 pure embed model, #53
consent and port decisions, #54 every code documented, #55 the notification
worker is closed), JVM tests **801** (engine **672**, sdk **3**, app **63 + 63**),
of which `EmbedHealthTest` **18**, `EmbedConsentTest` **7**, `EmbedSettingsTest`
**6**, `GromEmbedStartCodeTest` **3** and `ControlPortResolveTest` **13**, lint
0/0.

Not closed: the companion model (model B in `docs/TWO-IN-ONE.md`) is still out of
scope — it needs a second trust relation, not code. (A host APK *is* built from
an unrelated root since D112: `tools/check-embed`.)

### Phase 1L — universal client connect — **done**

Grom is usable as a local server without either side inventing a protocol. The
gap was discovery (there was none) and permissions (a client that needed a
service had to be handed an operator key):

| decision | change |
|---|---|
| **D91** | `GET /grom/v1/connect`: an anonymous base document (schema, api, versions, auth methods, scopes, measured endpoint, route map) that adds the caller's capabilities and the readable service list only with a valid credential; an invalid credential is `401`, never a downgrade |
| **D92** | `PeerScope.SERVICES_READ`/`SERVICES_CALL` + `Plugin.scopedOps()`, an op-level allow-list with an empty default; `AgentPlugin` publishes `echo`, `kv.get`, `kv.put`, `ping`; `LightningPlugin` publishes nothing |
| **D93** | `app.grom.sdk.connect`: a dependency-free HTTP client with an injected `GromSigner`, a purpose-built JSON reader/writer, and a `canonicalString` pinned byte-for-byte to the server's `RequestSigner`; `examples/connect` is a compiled, tested module |

`docs/specs/S6-client-connect.md` is the integrator document: discovery,
compatibility, both authentication mechanisms, scopes, services, RPC, the error
table, reconnect and the reference code. `/v1/health`, `/v1/status`, `/v1/config`
and every existing operator route are unchanged; the Binder API stays **9**.

Gate: `tools/run-gates` **13/13**, policy **59/59** (#56 connect route, #57
scoped services, #58 SDK has no key and no dependency, #59 connect is an
allow-list), `ConnectRouterTest` **13**, `GromConnectClientTest` **15**,
`GromJsonTest` **8**, `ConnectExampleTest` **3**, lint 0/0.

Not closed: MCP is not implemented (the RPC already describes and calls a
service; an adapter can be a separate bridge when an MCP-only client appears);
`/v1/events` stays operator-only, so a scoped client refreshes on open, not by
push; and no third-party application has been built against the SDK in CI yet.

### Phase 1M — AI gateway — **done**

Grom can be the AI endpoint of the phone: one local API, the operator's own
provider accounts, and a catalogue that is also the spending limit.

| decision | change |
|---|---|
| **D94** | `AiGateway`: three upstream protocols (OpenAI-compatible, Anthropic, Gemini) behind `POST /v1/ai/chat/completions`, `POST /v1/ai/messages`, `POST /v1/ai/v1/messages`, and a `ai` service for clients that already speak `/v1/plugins/{id}/rpc`. Seven vendor presets plus `custom` (any of the three protocols); a model outside the catalogue is never forwarded; a parameter Grom does not implement is refused by name |
| **D95** | keys sealed by `SecretBox` before they are written, never projected (operator view says `keySet`), endpoints `https` or loopback `http` only, redirects never followed, upstream error text truncated and free of URL and key |
| **D96** | the gateway never polls: a provider is measured only by the operator's **Test** (one `max_tokens: 1` call) or by a real request; `available` in the catalogue is configuration, and S7 says so |
| **D97** | streaming rides `SuperResponse.Stream`: pre-flight refusals are JSON before the head, later failures are error events, and a client disconnect stops the upstream read |

Scopes grew by exactly two — `ai.read` and `ai.chat` — and `services.call`
deliberately grants neither: the `ai` service publishes an empty `scopedOps` and
declares its operations through `Plugin.requiredScopes`. API **10** adds seven
Binder methods for the screen (`aiStatusJson`, `aiSaveProviderJson`,
`aiRemoveProvider`, `aiSaveModelJson`, `aiRemoveModel`, `aiConfigureJson`,
`aiProbeProviderJson`).

`docs/AI.md` is the operator guide and `docs/specs/S7-ai-gateway.md` the
integrator contract; `app.grom.sdk.connect` gained `aiCatalog`, `aiChat` and
`aiChatStream`.

Gate: `tools/run-gates` **13/13**, policy **65/65** (#60 keys sealed and
unprojected, #61 ai scopes, #62 endpoint policy, #63 no socket in the adapters,
#64 published under `ai.read` and nothing polls), `AiProviderTest` **13**,
`AiStoreTest` **14**, `AiGatewayTest` **26**, `AiRouterTest` **11**,
`AiGatewayIntegrationTest` **4** (three over a real loopback socket, one opt-in
live call), `GromConnectClientTest` **+8**, lint 0/0.

Not closed: tools/function calling, images, audio and embeddings are refused
rather than implemented; no vendor has been called with a real key from this
repository (the live test is opt-in via `GROM_AI_LIVE_*`); and a vendor SDK needs
a password session token, because it cannot sign Grom's Ed25519 requests.

### Fix shipped with 0.17.1 — the agent's argv (D98)

Verifying the published artifact found a real defect: `AgentLauncher` passed
`--experimental-default-type=commonjs`, which the pinned Node v24.22.3 rejects
with `bad option`. The agent therefore exited before `GROM_AGENT_READY` — the
server would look installed and dead. The switch is gone (the agent is CommonJS,
which the pinned runtime loads by default), `AgentLauncherTest` pins the
six-element argv, policy #65 keeps unproven engine switches out, and
`scripts/build-node-android.sh --verify` now starts the packaged binary with the
launcher's exact argv and waits for readiness, so this class of defect fails a
gate instead of a phone.

### Phase 1M2 — the server network — **done**  
*(the second increment that landed under the 1M label; 1M above is the AI gateway)*

Several phones, each a complete Grom, that can find each other, see what the
others serve and call one of those services — while every phone stays
independent. There is no second server: the mesh adds discovery (D99/D103), a
roster (D100) and a relay (D100), and every call is the existing signed HTTP
API.

- **Discovery is a hint, never trust.** A signed LAN beacon (Ed25519 over node
  id, port, timestamp and nonce, ±120 s) proves only that the sender holds the
  key it names; a BLE advertisement is eight unsigned bytes and carries no
  request; a Wi-Fi Direct DNS-SD record is chosen by the group owner; a bonded
  Classic link proves only that Android paired once. Pairing remains the only
  trust path, and the book of sightings is bounded (32) and expires (120 s).
- **Carriers by capability.** LAN/VPN over TCP, Wi-Fi Direct group-owner IP,
  Bluetooth Classic as secure RFCOMM carrying the same HTTP/1.1
  (`bt://<MAC>`), and BLE for discovery only. No new request format.
- **A scoped relay.** `GET /v1/mesh` needs `mesh.read` and carries no endpoint;
  `POST /v1/mesh/call` needs `mesh.call`, a paired target and an operation the
  target published. The peer applies its own scopes and its operator's
  per-peer service allow-list (D101, empty = the old behaviour).
- **No polling.** The roster refreshes on open, on Refresh or after an action;
  the only periodic work is the opt-in beacon.

Gate: `tools/run-gates` **13/13**, policy **73/73** (#66–#73), `MeshBeaconTest`
**4**, `BleAdvertisementTest` **4**, `DiscoveryBookTest` **5**,
`MeshSettingsTest` **6**, `MeshCatalogTest` **5**, `MeshCallerTest` **12**,
`MeshDocumentsTest` **3**, `HttpWireTest` **7**, `BluetoothJsonTransportTest`
**4**, `LanBeaconNodeTest` **3**, `MeshRouterTest` **5**, `MeshServiceTest` **4**,
`PeerSharesTest` **6**, `MeshIntegrationTest` **6** (two and three real servers
over real loopback sockets), `MeshModelTest` **7**, plus the updated
menu/contract tests; lint 0/0.

Not closed: no physical phone has run the radios; Wi-Fi Direct groups with more
than one Grom server need a real service record; BLE never carries data; and the
mesh adds no background watching.

### Phase 1N — an SSH/VPS you can diagnose, and more than one — **done**

Reported from use: *"I cannot connect to my VPS over the public address and
password."* The engine had an answer and two of them were wrong.

- **The code came from the exception class** (D105). MINA's `SshException` *is*
  an `IOException`, so a rejected password was reported as `SSH_UNAVAILABLE` —
  "connection refused / DNS / network". The attempt now records the stage it is
  in (`resolve`, `connect`, `handshake`, `auth`, `forward`) and the code follows
  from it; a refused TCP connect, which MINA surfaces from the connect future,
  is separated from a handshake failure by the cause chain.
- **A wrong password on first use was reported as a changed host key.** The
  catch block treated "no pin, but a fingerprint was confirmed" as a mismatch.
  Only the key verifier may claim `HOST_KEY_MISMATCH` now.
- **OpenSSH's PAM answers a password login as one non-echoing
  `keyboard-interactive` prompt**, which the client never answered, so a correct
  password failed as "exhausted methods". `SshPasswordInteraction` answers
  exactly that prompt and declines everything else.
- **A pasted password** with a line break is refused (`BAD_PASSWORD`) instead of
  stored as a secret that can never authenticate.
- **`sshVerify`** runs resolve/connect/handshake/host-key/auth without the data
  plane and requests the forward only when one is running, reporting
  `forwardChecked`. The screen says "accepted, but the tunnel was not tested"
  rather than "connected" (D106).
- **Many servers, one current.** The current server is one id in the file,
  shown first and marked, carried by `/v1/status` as `current: true`, and cleared
  when deleted. Live tunnels go from two to four, because that was the cap that
  forced an operator with three hosts to forget one (D107).

- **The test gate could pass on a filtered run** (D108). `tools/test-agent` runs
  `:engine:testDebugUnitTest --tests 'app.grom.server.agent.*'`, and Gradle keeps
  one results directory per task and clears it at the start of every run — so
  the filtered run erased the full suite's evidence. 92 test classes became five
  result files, 43 of 838 tests had run, and `run-gates` still printed "JVM
  tests: OK". The gate now clears the results before running, `tools/
  check-test-reports` compares the test classes on disk with the XML Gradle
  actually wrote (and fails on a subset), and the filtered run writes to its own
  directory.

Gate: `tools/run-gates` **13/13**, policy **78/78** (#74–#78), `SshTunnelManagerTest`
**14** (wrong password, closed port, unresolvable name, keyboard-interactive-only
server, verify with and without the data plane), `SshTargetStoreTest` **16**
(pasted line break, the current id), plus the SDK contract at API 12; lint 0/0.

Not closed: no physical phone has dialled a real VPS; the `SSH_UNAVAILABLE` path
for a build without Ed25519 is still untestable on a normal JVM; and four live
tunnels are still four threads the phone pays for.

### Phase 1O — a Bluetooth switch that belongs to Grom (D109) — **done**

The mesh had Bluetooth but no way to say "not over Bluetooth": discovery started
the LE advertiser, the LE scanner and the RFCOMM listener unconditionally, and an
operator who wanted the LAN beacon alone had to turn discovery off as well.

- **`MeshSettings.bluetooth`** (default `true`) decides whether *Grom* uses the
  two Bluetooth carriers. Off leaves the LAN and Wi-Fi Direct untouched, reports
  the Bluetooth rows as *"off — Bluetooth is not used for the server network"*
  rather than as failures, and drops the Bluetooth sightings already in the
  discovery book so a switched-off carrier cannot keep offering a pairing.
- **The system radio stays the operator's.** Nothing in `mesh/` calls `enable()`,
  `disable()`, `ACTION_REQUEST_ENABLE` or `createBond()`; when the radio is off
  the screen measures that (`bluetoothOn`, `platformOn`) and offers Android's own
  Bluetooth settings page. Android 13+ would refuse the alternative anyway.
- **The BLE advertisement fits now.** v0.19.0 added the 128-bit UUID list *and*
  the 128-bit service data: 47 bytes of the legacy 31, refused with
  `ADVERTISE_FAILED_DATA_TOO_LARGE` while the row still said "ready". The data
  field alone is 29 bytes and already names the UUID; the scan runs two filters
  so a v0.19.0 phone is still seen, and `BleAdvertisement.legacyAdvertisementBytes()`
  pins the arithmetic.
- **A refusal is visible.** A recorded radio failure wins over `available`, keeps
  the platform code (`BLE_ADVERTISE_FAILED:1`), and the pure model turns known
  codes into sentences while printing an unknown one verbatim.

No AIDL method was added: the switch travels through the existing
`meshConfigureJson`, so the IPC contract stays at API 12.

Gate: `tools/run-gates` **13/13**, policy **80/80** (#79–#80),
`MeshSettingsTest` **8**, `MeshServiceTest` **8**, `DiscoveryBookTest` **6**,
`BleAdvertisementTest` **5**, `MeshModelTest` **10**.

Not closed: no phone has advertised or scanned under the new budget; the BLE
adapter itself is Android-only and not JVM-tested (policy #66 keeps it thin), and
a mixed-version mesh still relies on the service-data filter for the older side.

### Phase 1P — the tunnel carries only what is bound, and says what the server accepts — **done**

Two defects from use, both of the "looks connected" kind:

- **A green tunnel that carried nothing** (D111). The forwarding filter accepted a
  `forwarded-tcpip` channel only when its destination was loopback on the
  data-plane port. That was written when the data plane could only be loopback;
  `LAN` binds the phone's own address, and MINA asks the filter with exactly the
  endpoint we registered — so every connection was refused while the state said
  `CONNECTED`. The filter now allows the single endpoint from our own request, and
  nothing else.
- **"Wrong password" and "this server does not take passwords" were the same
  sentence** (D110). The server names the methods it accepts in
  `SSH_MSG_USERAUTH_FAILURE`; the driver kept that list in a `protected` field and
  only logged it. `SshAuthMethods` now records the offered list per connection
  (filtered, at most six, empty = not measured), and a requested method that is
  not offered returns `SSH_AUTH_METHOD_NOT_ALLOWED`. With
  `PermitRootLogin prohibit-password` — the default on a Hetzner or Debian cloud
  image — that is the difference between a password problem and a policy.

Gate: `tools/run-gates` **13/13**, policy **82/82** (#81, #82),
`SshForwardingPolicyTest` **6**, `SshAuthMethodsTest` **9**,
`SshTunnelManagerTest` (a LAN-bound data plane carrying real bytes).

Not closed: a phone that changes network while the tunnel is up keeps a forward
registered to the old address and must reconnect; and the list cannot separate a
wrong password from a PAM policy that refuses the user — with
`keyboard-interactive` offered, the answer stays `SSH_AUTH_FAILED` (D110).

### Phase 1S — the data plane follows the network — **done**

The plane binds the address `SuperBindPolicy.resolve` picks **at start**, and a
`LAN` bind is a specific `192.168.x.y`. A phone leaves that network constantly,
and the socket survives: the plane answered `running: true` on an address the
device no longer had, the beacon advertised it, the SSH tunnel's forward named
an endpoint nothing served (D111 pins a forward to one endpoint), and the Doctor
said `OK`
because `running` was the whole measurement. The fourth instance of "a lamp that
cannot be true", and the first one where the lamp was green.

- **`BindFreshness` (`FRESH` / `STALE` / `UNKNOWN`) and
  `SuperBindPolicy.isStale(bound, addresses)`.** No `BindMode` parameter: the
  resolution already says which kind of address it is, and only a *specific*
  address can go stale — loopback is always assigned, the wildcard follows the
  interfaces. `addresses` is nullable, so a failed enumeration is `UNKNOWN`, never
  `STALE` (D114).
- **A callback, not a timer.** `NetworkWatcher` registers the default-network
  callback for the lifetime of the service and asks `refreshDataPlane()`. The
  decision is `DataPlaneRebindPolicy.decide(serving, freshness)`: `REBIND` in
  exactly one combination, so a capabilities update cannot tear down a working
  plane and a stopped plane is never bound.
- **A forced reload.** The document did not change, so the ordinary reference-only
  shortcut of `reload()` would have kept the dead address. `reload(forceRebind)`
  is the difference between *reference edit* and *rebind*.
- **The status and the Doctor say it.** `stale: true | false | null` in the
  status and in the connect document; `DATA_PLANE_ADDRESS_STALE` at `BAD` with
  `RESTART_SERVER` — the mirror of D113, where the port was the fault and a
  restart could not help.

Tests: `SuperBindPolicyTest` (the matrix, both null cases),
`DataPlaneRebindPolicyTest` (every combination), `DataPlaneRebindIntegrationTest`
(a real socket: the port is released, the new address serves, the old one
refuses), `DoctorRulesTest`, `DoctorFacadeTest`, `EmbedHealthTest`.

Gate: `tools/run-gates` **14/14**, policy **91/91** (#89–#91), lint 0/0.

Not closed: the callback is Android and untestable in this repository, so it is
pinned by policy while the decision it feeds is tested exhaustively. A rebind
drops in-flight connections — the cost of an address that moved, and cheaper than
a plane that answers nobody. A phone in Doze may not deliver the callback at all,
which is why the row is measured on every status read as well.

### Phase 1Q — the embedding guide is executed, and builds in someone else's root — **done**

The "2 in 1" guide had never been run by anything. A host project that followed it
verbatim failed twice:

- **The agent script was resolved from `rootProject`** — correct only while Grom
  *is* the root project. A host that vendored `engine/`, `sdk/` and `agent/` under
  `third_party/grom/` got *"File '<host>/agent/grom-agent.js' specified for
  property 'sourceFile' does not exist"* while the file sat beside the engine
  module. The path is now `layout.projectDirectory.file("../agent/grom-agent.js")`,
  which is the same value inside this repository and correct everywhere else
  (D112).
- **The duplicate `META-INF` files were left to the consumer.** `sshd-core` and
  `sshd-common` both ship `DEPENDENCIES`, `LICENSE` and `NOTICE`, and they are
  merged by the module that *packages*. A `packaging` block in `:engine` is
  ignored for the host — verified against AGP 8.11 by adding it and watching the
  same failure — so the pickFirsts live in the host build file, documented with
  the exact error they prevent, and pinned by policy #85 against a library-side
  "fix" that would silently do nothing.
- **Nothing had a caller.** `GromEmbed` was used by its own tests and by no
  module, the reference app talks to the service directly, and the C-008 test
  apps depend only on `:sdk` — so a wrong guide was invisible. `examples/embedded`
  is now a compiled module that calls the documented API, and its tests pin the
  sentences and the consent rule.
- **`tools/check-embed` is the gate**: an isolated root with no `agent/` at its
  top level, the three directories vendored under `third_party/grom/`, and a host
  APK built from the documented build file. It asserts the APK, the packaged agent
  asset, the private service and the absence of an IPC permission.

The guide also gained the measured numbers: the engine and its dependencies add
**~5.6 MB** to a host APK without the runtime (not the "~2–3 MB" it claimed), and
the merged manifest is listed in full — the mesh brings Bluetooth and Wi-Fi Direct
entries that the old text said did not exist.

Gate: `tools/run-gates` **14/14** (new `check-embed`), policy **85/85** (#83–#85),
`examples/embedded` **18** tests, lint 0/0.

Not closed: the example is a library, so no host *application* runs on a device in
this repository; a real host that already has its own `packaging` block must merge
the patterns rather than replace them; and the engine is still one module, so a
host cannot opt out of the mesh permissions it does not use.

### Phase 1R — two embedded servers on one phone (D113) — **done**

`GromEmbed.Options.dataPlanePort` closes the last coexistence hole. D85/D89 moved
the control port and called the problem solved, but the **public data plane**
defaulted to 47002 for the standalone app and for every host, so the second server
bound its control port, reported `running: true`, and never served a byte on
`/v1/*`.

- `DataPlanePort` mirrors `ControlPort` with an automatic band of `47003..47099`
  (below the control band, above the standalone default, so two automatic choices
  cannot collide), a remembered choice, a probe on the address the plane will
  really bind (LAN included), and `PORT_IN_USE`/`PORT_CONFLICT`/
  `BAD_DATA_PLANE_PORT` instead of a silent move.
- The port travels with the service start, so a **live** plane is moved on its
  own and the control plane keeps serving — no `PORT_CHANGE_RESTART_REQUIRED`
  here, because a change really is possible.
- `DATA_PLANE_BIND_FAILED` names a held port from `super.error`'s `BIND_FAILED`
  prefix, carries the platform token sanitised to a class name, and offers
  `CHANGE_DATA_PLANE_PORT` instead of a restart that fails identically.
- The boot recipe is the host's: receiver + `RECEIVE_BOOT_COMPLETED` in the host
  manifest, `GromEmbed.setStartOnBoot` at run time, and `tools/check-embed`
  builds that recipe so it cannot drift into something that does not merge.

Gate: `tools/run-gates` **14/14**, policy **88/88** (#86–#88), lint 0/0.

Not closed **at the time of this phase**: a host could not opt out of the mesh
permissions it did not use (the `core`/`mesh` split was not built), there were no
instrumentation tests, and nothing here was measured on a physical phone (B2).

That first gap is **closed since Phase 1T** (D115): `:engine` carries a `profile`
flavour dimension, `engine/src/main/AndroidManifest.xml` declares the 7 `core`
permissions, and `engine/src/mesh/AndroidManifest.xml` adds the 10 radio
permissions and the two `uses-feature` entries. The other two remain open.

---

## 9. Hosted programs — what landed and what did not (D126, D127)

**Landed (2026-11).** The runtime half of phase 1B. `engine/.../apps/` now carries
a definition with validation and stable codes (`AppSpec`, `AppSpecValidator`), an
atomically written registry that refuses to load a corrupt file rather than
serving an empty list (`AppRegistry`), automatic port allocation disjoint from
every port the server binds (`AppPorts`, 47200–47299), a per-program supervisor
with backoff, quarantine and health (`AppSupervisor`), a bounded redacting log
(`AppLogBuffer`), per-program directories and an environment built from scratch
(`AppLayout`), the launch itself (`AppLauncher`), and the Android half that
actually spawns, pipes and probes (`AndroidAppManager`). Control surface:
`GET /grom/v1/apps`, `POST /grom/v1/apps/{action,install,backup,restore}` and
`GET /grom/v1/apps/logs`, `GET /grom/v1/apps/backups`, behind the existing bearer
authentication, plus an `apps` block in the status document.

Tasks closed, each mapped to the class that actually exists:

| task | in the tree as |
|---|---|
| T-02 — port allocation | `apps/AppPorts.kt` (`47200..47299`), gated by `AppPortsTest` |
| T-04 — supervision arithmetic | `apps/AppSupervisor.kt`, gated by `AppSupervisorTest`; `core/HealthGate.kt` is the agent's `GROM_READY` line, a different thing |
| T-04 — deploy health gate | `apps/HealthGate.kt` + `HealthGateRunner` + `apps/AppProbe.kt`, gated by `HealthGateTest`, `HealthGateRunnerTest`, `AppProbeTest` and `AppHealthGateManagerTest`; §13 |
| T-08 — status fields | the `apps` block from `AndroidAppManager.status()`, gated by `SuperStatusDocumentTest` and `AppsModelTest` |
| T-10 — supervisor | `apps/AppSupervisor.kt`, gated by `AppSupervisorTest` |
| T-11 — the deploy transaction | `apps/DeployTransaction.kt` + `AndroidAppManager.deploy()`; see §14 |
| T-26 — runtime capability in status | `runtimePresent` in the status block |
| T-05 — child process | **not closed**: `proc/ChildProcess.kt` does not exist; `agent/NodeAgentProcess.kt` and `AndroidAppManager` each keep their own spawn/pump code |

**Not landed, in dependency order.**

| Task | Why it is next, and what is missing |
|---|---|
| T-12, T-13 — local and HTTPS sources | A definition points at a directory the operator already filled. There is no "install this artifact" step, and no `npm` on the device (APPS.md §2), so dependencies must arrive vendored. T-03 landed as phase 1Z (the store that receives an artifact) and T-12's ZIP half landed as phase 1AH (`apps/source/LocalSource.kt`, D144). The picker that hands the archive to it landed as phase 1AI (API 14, D145). Still missing: the directory source, and T-13 |
| T-18 — secret sets | **Landed (D128)**: `secretEnv` names are sealed at rest and an unreadable one refuses the start. What is still missing is a UI to *enter* a new value for an existing program (the definition dialog replaces it whole) |
| T-19 — UI card | **Landed (D126)**: `Meni → Hosted apps`, backed by Binder API 13 |
| T-34–T-36 — server-wide encrypted backup and restore | **Not built.** The wording here used to say "landed (D129)", but D129 landed `apps/AppBackup.kt`: a per-program directory archive with a SHA-256 manifest and an all-or-nothing restore. The server-wide container those tasks name — `backup/BackupFormat.kt` with AEAD and PBKDF2, `backup/BackupService.kt`, `backup/RestoreReport.kt` — does not exist, and `BackupFormatTest`/`BackupRoundTripTest` do not exist either |
| T-21 — binary runtime | Out of scope: Android denies `execve` of app storage (APPS.md §3.1), so a second native runtime needs the native-library route first |

Gate: `tools/test-policy` **148/148** at the time (this phase added #111–#115; the tool now has 177), `docs/APPS.md`.

---

## 10. Hosted programs, completed (D128–D130)

**Landed (2026-11).** The three gaps §9 left open, and the UI:

- **D128** — a declared secret is sealed through `AndroidKeystoreSecretBox`; a
  definition with a secret and no box is refused rather than written in the
  clear, and a sealed value that cannot be opened is named in the status and
  stops the program (`APP_SECRET_UNREADABLE`) instead of starting it without a
  key.
- **D129** — `AppBackup`: a directory archive with a per-file SHA-256 manifest,
  a restore that verifies everything before writing anything, refuses a path
  that could leave the program's directory, never follows a symlink, and needs
  `replace=true` to overwrite live data.
- **D130** — `AppPowerPolicy` + `AppWakeLock`: a partial wake lock only while a
  program runs, bounded to ten minutes and renewed by the supervisor, released
  when the last program stops.
- **Binder API 13** — seven methods (`appsStatusJson`, `appsActionJson`,
  `appsInstallJson`, `appsLogsJson`, `appsBackupJson`, `appsBackupsJson`,
  `appsRestoreJson`), every one through `requireSameSigner()`, and
  `Meni → Hosted apps` as their view.

Still open, and why:

| Gap | Why it is still open |
|---|---|
| **Per-program public exposure beyond the gateway** | T-16/T-17 are landed (D133): a program is reachable through `/v1/apps/{id}/proxy/*` for a caller holding `apps.call`. What is not built is a *name* in front of it — which program on which hostname for which client. The release store that would name a version landed as T-03 (`v0.32.0`), but there is still no hostname or per-program authorisation model, so the SSH tunnel or a relay remains the way the world reaches the data plane |
| Dependency installation | no `npm` on the device; programs ship `node_modules` |
| A UI that edits one secret without replacing the definition | the definition dialog installs whole documents today |
| Real-device behaviour | no phone and no emulator in this environment (B2) |

Gate: `tools/test-policy` **148/148** at the time (this phase added #116–#120; the tool now has 177), `docs/APPS.md`.

---

## 11. The gateway to a hosted program (D133, T-16/T-17)

**Landed (2026-11).** Phase 1Y. Before it, a hosted program listened on loopback
and **nothing in Grom proxied to it**: it could do background work and be reached
by other software on the phone, but not through the authenticated data plane. That
was supervision, not serving.

| piece | file | what it decides |
|---|---|---|
| decisions and the seam | `superserver/AppGateway.kt` (`AppGateway`, `AppGatewayPort`, `AppTarget`) | which port may be dialled, which headers cross, whether an upgrade is refused |
| the wire | `superserver/net/LoopbackTransport.kt` | one loopback socket, one request, one response, `Connection: close` |
| data-plane routes | `superserver/SuperRouter.kt` (`appRoute`) | `/v1/apps`, `/v1/apps/{id}`, `{id}/logs`, `{id}/{start,stop,restart,reset}`, `{id}/proxy/<path>` |
| operator route | `http/Router.kt` (`proxyTargetFor`, `appProxy`) | `/grom/v1/apps/{id}/proxy/<path>` on the bearer-authenticated loopback plane |
| live state | `ServerRuntime.kt` (`hostedApps`, `controlGateway`) | a port only while the process `isAlive`; Grom's own ports added to the refusal set |
| grants | `cluster/PeerRecord.kt` | `apps.read`, `apps.call` grantable to a peer; `apps.control` **not** |

What the bridge refuses, and the answer it gives:

| refused | answer | why |
|---|---|---|
| `Upgrade` header | `501 NOT_SUPPORTED` | no frame protocol on either plane (D46); decided before a socket opens |
| program pinned to a Grom port | `502 PROXY_TARGET_REFUSED` | `AppPorts` allows any port above 1024; this is the guard against a control-plane bypass |
| program not running | `503 APP_NOT_RUNNING` | a program in `BACKOFF` still remembers a port; dialling it would report a timeout instead of the truth |
| id not matching `^[a-z][a-z0-9-]{2,47}$` | `404 APP_NOT_FOUND` | an id is a name, never a path |
| `..`, backslash, control character, leading `//` in the path | `400 BAD_PROXY_PATH` | the path is forwarded verbatim and must still be a path |
| body over `maxBodyBytes` | `413 PAYLOAD_TOO_LARGE` | checked before connecting |
| upstream body over the fixed cap | `502 APP_RESPONSE_TOO_LARGE` | a program cannot exhaust server memory through the bridge |
| `/v1/apps/{id}/rollback` | `200`, or the store's code (`NOTHING_TO_ROLL_BACK`, `RELEASE_STATE_BROKEN`, `RELEASE_SWAP_FAILED`) | T-03 landed as phase 1Z: the swap is a file operation (`apps/ReleaseStore.kt`); the route keeps `apps.control`, the one scope a paired device cannot hold |

`Authorization`, `Cookie` and every `X-Grom-*` are stripped in both directions, and
a program's `Set-Cookie` is not relayed. A response keeps the program's own
`Content-Type` and bytes through `SuperResponse.Raw`; the head is still built by
the server, with `Connection: close`, `Cache-Control: no-store`,
`X-Content-Type-Options: nosniff` and a header sanitiser.

**Still open after 1Y:** a *name* in front of the gateway (which program on which
hostname for which client) — the tunnel or a relay remains how the world reaches
the data plane; and the deploy transaction (T-11), which landed as phase 1AB (§14)
in, now has a gate (T-04, §13), and still has no source (T-12/T-13).

Gate: `tools/test-policy` **148/148** at the time (1Y added #127–#132; the tool now has 177), `GatewayTest` (15
cases against a real loopback program), `AppsRouterTest` (13 cases), `docs/APPS.md`
§5.4a, `docs/specs/S5-super-server.md` S5-R066.

---

## 12. Releases, pointers and rollback (D134, T-03)

**Landed (2026-11).** Phase 1Z. Before it, a hosted program had exactly one copy
of its code — `apps/<id>/app/` — and no record of what that copy was. "Roll
back" had nothing to roll back to, so the data plane refused the route rather
than promise one.

| piece | file | what it decides |
|---|---|---|
| the store | `apps/ReleaseStore.kt` (`ReleaseStore`, `Pointers`, `Release`, `Result`) | which versions exist, which one is live, what retention may delete |
| the manager | `apps/AndroidAppManager.kt` (`createRelease`, `releases`, `rollback`) | stop before the swap, restart after it, report the two outcomes separately |
| the plane | `superserver/SuperRouter.kt` (`RELEASES_SEGMENT`, `ROLLBACK_SEGMENT`), `http/Router.kt` (`APP_RELEASES`, `APP_RELEASE`, `APP_ROLLBACK`) | `GET …/releases` under `apps.read`; `POST …/rollback` under `apps.control` |
| the seam | `superserver/AppGateway.kt` (`releases`, `rollback`), `ServerRuntime.kt` (`hostedApps`) | a router that has no manager answers `APPS_NOT_AVAILABLE`, never an invented version |

The layout it adds:

```
apps/<id>/
  app/                 the live copy the launcher runs (unchanged)
  releases/
    <version>/         a stored snapshot of some `app/`
    <version>.json     proven, createdAtMs, bytes, files
  current              one version, written last
  previous             one version, written last
```

What the store refuses, and the answer it gives:

| refused | answer | why |
|---|---|---|
| a version that is not `MAJOR.MINOR.PATCH[-tag]` | `BAD_RELEASE_VERSION` | a version becomes a directory name, so `../x` must be refused as a shape, not as a path |
| a version that is already stored | `RELEASE_EXISTS` | two releases cannot share one directory, and silently overwriting one is worse |
| code that holds a symlink | `RELEASE_UNSAFE_FILE` | a link can point outside the program's directory, so it is neither measured nor copied |
| a tree over 20 000 files or 512 MiB | `RELEASE_TOO_LARGE` | a release is not a backup of the world; the cap is checked while walking |
| less free space than the copy plus 256 MiB | `INSUFFICIENT_SPACE` | a release that fills the disk takes the server down with it |
| a rollback with no previous release | `NOTHING_TO_ROLL_BACK` | the first release has no earlier one, and that is a normal state |
| a pointer that names a missing release | `RELEASE_STATE_BROKEN` | the store reports a broken pointer instead of guessing a different version (the D121 rule) |

The two properties the tests assert:

- **`previous` is written before `current`.** A process that dies between the two
  leaves the release that was running as the one `current` names; the new one
  exists but is not live.
- **Retention never deletes `current`, `previous`, or an unproven release.** It
  keeps the current one, the previous one, and three older proven ones (five by
  default), and it reports the bytes it reclaimed.

Rollback is a file operation, not a rebuild: the program is stopped,
`releases/<previous>/` is copied into `app/` through a staging rename, the two
pointers are flipped, and the program is started again. No network, no compiler.
A start that fails after the swap is reported **beside** the rollback, not folded
into it: the version did change, and hiding that would hide which one is on disk.

Gate: `tools/test-policy` **148/148** at the time (1Z added #133–#136; the tool now has 177), `ReleaseStoreTest`
(34 cases on the JVM, 23 when 1Z landed), `AppReleaseManagerTest` (5 cases), `AppsRouterTest`
(13 cases), `RouterTest` (`AppsRoutesTest` adds the three control-plane routes),
`docs/APPS.md` §5.4a, `docs/specs/S5-super-server.md` S5-R067.

---

## 13. The deploy health gate (D135, T-04)

**Landed and released as `v0.33.0`.** Phase 1AA. Before it, a
hosted program was reported `RUNNING` the moment its process existed and a
release could be recorded as `proven` only because an operator said so. Nothing
measured whether the program answered its own health endpoint, so "the process
exists" was the closest thing to "the program works" that the tree had.

**What landed:**

| file | what it is |
|---|---|
| `apps/HealthGate.kt` | the decision: `PASSED`, `FAILED`, `TIMED_OUT`, `UNSTABLE`; no socket, no process, no file |
| `apps/HealthGate.kt` → `HealthGateRunner` | the loop: checks the deadline, checks liveness, probes, sleeps; clock and sleep are parameters |
| `apps/AppProbe.kt` | the one loopback HTTP GET that the gate and the supervisor both use |
| `AndroidAppManager.prove()` | measures a **running** program and records the verdict |
| `AndroidAppManager.createRelease(requireGate = true)` | a measured release: the gate runs first, and nothing is stored when it fails |
| `AndroidAppManager.status()` | a `gate` block per program: outcome, code, `proven`, elapsed — `null` until a gate ran |

**The four verdicts, and why there are four:**

| outcome | rule | why it is separate |
|---|---|---|
| `PASSED` | two consecutive successes at or before the deadline | §G.4: one probe can pass on a process that dies a second later |
| `FAILED` | the process exited while the gate was open | waiting out the grace would probe a corpse |
| `TIMED_OUT` | the grace ended with **zero** successes | "never came up" is a start failure |
| `UNSTABLE` | the grace ended with successes but never two in a row | "came up and then stopped" is a crash loop, a different repair |

A success that arrives after the deadline is not counted. A final verdict never
changes. The streak, not the running total, is what passes the gate.

**Wiring, and where it stops:**

- `createRelease(id, version, requireGate = true, graceMs = ...)` — the gate
  runs **before** `ReleaseStore.create`. A failed gate returns the gate's code
  with `stored = false`, and nothing is copied, so the answer cannot be read as a
  release that exists. An ungated `createRelease` keeps its old meaning: the
  operator asserts the installed code is worth returning to.
- `prove(id)` refuses a program that is not running (`APP_NOT_RUNNING`) instead
  of starting it: measuring must not become a lifecycle action the operator did
  not ask for.
- `GET /v1/apps/{id}/gate` needs `apps.read` and only reads the last verdict.
- `POST /grom/v1/apps/gate` is operator-only (loopback plane) because a gate
  holds the program's health endpoint open for up to the grace window.
- The runtime takes the manager **out of its own lock** before calling either,
  so a 30-second gate cannot stall the server it is supervising. Policy #141
  pins the order.

**Still open after 1AA:** the deploy transaction that installs a *candidate* —
landed as **1AB** (§14); the sources that produce a candidate (T-12/T-13); a UI
action for `prove`/`requireGate`; and any measurement on a physical phone.

Gate: `tools/test-policy` **148/148** at the time (1AA added #137–#142; the tool now has 177), `HealthGateTest`
(15 cases), `HealthGateRunnerTest` (6 cases), `AppProbeTest` (6 cases against a
real loopback `ServerSocket`), `AppHealthGateManagerTest` (7 cases, three of them
exercising a real spawn, and one of those answering it on the port the manager
allocated),
`AppsRouterTest` (`/gate` as a read, no POST), `RouterTest`/`AppsRoutesTest`
(the operator route), `docs/APPS.md` §5.4b, `docs/specs/S5-super-server.md`
S5-R068.

---

## 14. The deploy transaction (D136, T-11)

**Landed and released as `v0.34.0`.** Phase 1AB. Before it, a release could be
recorded and rolled back, and a running program could be gated (1AA), but there
was no way to install *new* code through Grom at all: the operator copied files
into `app/` and every safety property the plan describes — stage the candidate,
prove it away from the live port, swap it in, roll back if the swap is worse —
was absent.

**What landed:**

| file | what it is |
|---|---|
| `apps/DeployTransaction.kt` | `AppDeploy`: the ten steps of §G.4 in order, over thirteen injected effects; four report fields that keep a rollback from being read as a success (`deployed`, `step`, `rolledBack`, `restoreCode`) |
| `apps/ReleaseStore.kt` → `promote` | rename `staging/` → `releases/<version>/`, metadata `proven = false`, **no pointer** |
| `apps/ReleaseStore.kt` → `publish` | metadata `proven = true`, then `previous`, then `current` **last**, then retention; a failed `current` write puts `previous` back |
| `apps/ReleaseStore.kt` → `install` / `restorePrevious` / `discardPrevious` | materialise a release into `app/`, park the replaced code at `app.old`, put it back, delete it |
| `apps/AppLauncher.kt` | `build(..., codeDir)` — the candidate is read from the staging tree, not from `app/` |
| `apps/AndroidAppManager.kt` → `deploy()` | the effects: a temporary port that is not the stable one, a candidate not registered in `running`, two `measure()` calls, the swap, the undo, the recorded stable verdict |
| `http/Router.kt`, `ServerRuntime.kt` | `POST /grom/v1/apps/deploy` (operator only), audited `apps.deploy` / `apps.deploy.failed` / `apps.deploy.rolled_back`, called outside `lock` |
| `http/Router.kt` → `appDeploy` default | a control plane with no manager answers `APPS_NOT_AVAILABLE` |

**The order, and what each failure leaves behind**, is the whole content of the
phase. It is §G.4 with two additions that the tree forced: `INSTALL` (the
launcher runs `app/`, so the promoted release has to be materialised before the
stable start) and `app.old` (a first deploy has no `current` release to restore,
so the replaced code is parked for the length of one deploy).

| failure | live program | `app/` | pointers | staging |
|---|---|---|---|---|
| preflight | untouched | untouched | untouched | kept |
| candidate gate | untouched, still running | untouched | untouched | deleted |
| promote | restarted from unchanged code | untouched | untouched | renamed, then kept as the release |
| install | restarted | restored by the swap | untouched | release kept |
| stable start | parked code restarted | parked code back | untouched | release kept, unproven |
| stable gate | parked code restarted | parked code back | untouched | release kept, unproven |
| publish | parked code restarted | parked code back | `previous` restored | release kept, unproven |

**What is testable without a phone:** the step order and every branch above
(`DeployTransactionTest`, 14 cases, with a recorder); the store primitives
(`ReleaseStoreTest`, 11 new cases — 23 when 1Z landed); and the real thing — a candidate launched
from a staging tree through the manager's own `ProcessBuilder` path, answering a
real probe on a temporary port, then on the stable port, and a rollback that puts
the old code back (`AppDeployManagerTest`, 8 cases: four refusals that spawn nothing, two
happy-path deploys and the stable-gate rollback that spawn `fixtures/FixtureApp.kt`,
and one timeout case that spawns a child which never listens).

**What is not testable here:** anything Android-specific. The candidate is a
child JVM on the test host; on a phone it is `libnode.so` under bionic, and
`androidTest` is still empty. Nothing in this phase has been measured on a
physical device.

**What it still cannot do:** there is no source that produces
`releases/<version>.staging/` (T-12/T-13), no dependency installation, no Binder
method or UI for a deploy (API 14), and no data-plane route at all.

Gate: `tools/test-policy` **148/148** at the time (1AB added #143–#148; 1AC added #149–#156), `DeployTransactionTest`
(14), `ReleaseStoreTest` (34), `AppDeployManagerTest` (8), `DeployIntegrationTest`
is not a separate file — the end-to-end proof is `AppDeployManagerTest`, which
spawns a real program; `docs/APPS.md` §5.4c, `docs/specs/S5-super-server.md`
S5-R069.


---

## 15. A public HTTPS address, and a key an ordinary app can send (D137, D138)

Phase **1AC**, released as `v0.35.0`. Two gaps were closed and neither of them
touched the control plane, T-12/T-13, the Hosted-apps UI, API 14 or signing.

### 15.1 The public URL (D137)

Before this phase Grom could only tunnel to a server the operator owns: fixed
remote port, loopback bind, no address to report. A client that needs a public
HTTPS endpoint had nothing.

| What changed | Where |
|---|---|
| A provider on the target: `vps` (unchanged behaviour) or `pinggy` | `ssh/SshTarget.kt` |
| Port **0** and the wildcard bind for an edge; the derived user name; a sealed, optional token | `SshTarget`, `SshTargetStore` (file version 3) |
| The only session channel in the tree, reached only for an edge | `ssh/TunnelSession.kt` |
| The address parser: by scheme, HTTPS first, the edge's own pages excluded, bounded input | `ssh/PublicUrl.kt` |
| Renewal two minutes before the stated end, with a bounded backoff | `ssh/PublicTunnelSchedule.kt` |
| `publicUrl` / `expiresAtMs` / `assignedPort` per tunnel, one top-level address in `/v1/status` | `SshTunnelManager`, `ServerRuntime` |
| URL row with **Copy** and **Stop**, provider picker and token field | `GromActivity.kt` (SSH section) |

**A claim I had to withdraw during this phase.** I first read
`SshForwardingPolicy` as comparing the *remote* requested endpoint and "fixed" a
latent bug where a forward port differed from the data plane's. The in-process
SSH integration test refused every channel after that change, so I instrumented
the filter against a real MINA server: MINA hands it the **local destination**
(`127.0.0.1:<data plane port>`, or the LAN address when the plane is bound
there), never the remote bind — even when the remote port was assigned. The
original D111 rule was correct and is restored; the extra machinery is gone.
Check 81 is back to the local-endpoint assertions and the class comment now
records the measurement instead of the guess.

### 15.2 The static bearer key (D138)

The data plane could authenticate a password exchange or an Ed25519 signature.
An ordinary app can do neither — it has a URL field and an API-key field.

- `BearerKeyConfig` stores `secretSha256` and nothing else; the secret is 32
  random bytes, shown once, compared in constant time.
- `SuperAuth.authenticate` maps a matching key to
  `Principal.Peer(nodeId = "key:<id>", scopes = …)`, so every existing scope
  check applies unchanged.
- Scopes are limited to `PeerScope.PEER_GRANTABLE`; a key asking for
  `apps.control` is refused by `validate` (`BAD_BEARER_SCOPE`).
- `/grom/v1/connect` lists `bearer` only when an enabled key exists.
- The Access screen creates and removes keys through the store it already
  writes, so `API_VERSION` stays **13** and no Binder method was added.

### 15.3 What is proven here, and what is not

**Proven on the JVM:** the parser (16 cases), the wait loop (5), the schedule
(6), the bounded capture (5), the store's provider/port/token rules (9 new), the
store's refused-rollback and failed-publish undo (2 new), the filter's
destination rule (1), an edge target end to end (1), the bearer key (15) and its
routing consequence (6) — 66 new cases (the module total goes from 1556 at
v0.34.0 to 1622). `tools/test-policy` had **160** checks after 1AF; #149–#157 pin
the one-session-channel rule, the recorded assigned port, the sealed token, port
0, the renewal schedule, the scoped principal, the digest-only storage, the single
public address and the capture's monitor (the one object two pump threads write
to); #158–#160 (D142) pin the connect card's measured-only address, its URL-only
Copy, and the SDK's app-key bearer header. Phase 1AG adds #161–#162 (§19).

**Measured against the live edge (2026-12-02, re-checked 2026-12-03), and what
still is not.** The edge was reachable from this environment: the handshake,
`auth+http` authentication, a port-0 forward with an assigned port, the banner
(two HTTPS addresses, a stated 60-minute lifetime and the dashboard address the
parser drops), the RSA host key (`sha256` Base64
`7208O3+gtzwdBVNHCUy9fy4m3EhTLmittcKYEDOnIq8=`) and a **request carried end to
end** — `HTTP 200`, the loopback program's body, and the program's own log line
— were all observed, with a forwarding filter that mirrors
`SshForwardingPolicy`. On 2026-12-03 a request reached the loopback program
again (logged `HIT path=/grom-policy-today`), and the captured banner fed to the
real `PublicUrl` selected the HTTPS address and read 3,600,000 ms.

**Delivery is not reproducible on demand.** Later on 2026-12-03 the same probe
still handshook, authenticated, took an assigned port and read the banner, but a
request to the issued address never arrived: TLS to
`https://<id>.run.pinggy-free.link` was reset by the peer and
`https://<id>.free.pinggy.net` did not resolve. No cause is claimed. The forward,
the assignment and the banner — the parts Grom implements — are what was
exercised; whether a session carries traffic is confirmed on a phone.

What is **not** measured: the renewal moment of a real 60-minute session (the
schedule is unit-tested, the fifty-eight-minute behaviour is not), address
stability across renewals, background survival under Doze, and any physical
phone. The first thing to do on a phone is connect once and read the row.

### 15.4 What is still open

1. **T-12/T-13** — still the next action, unchanged by this phase.
2. **A stable URL** — the free plan's address changes on every renewal; the
   edge's paid tier or the operator's own VPS is the only stable answer.
3. **UDP** — not reachable through a session channel; the edge's CLI does it, the
   SSH protocol does not.
4. **Per-key limits** — no expiry, no per-key rate limit, no scope editor.
5. **Rate limiting is per tunnel, not per client** — a request that arrives through
   the forward has the loopback source address, so every client behind the public
   URL shares one request bucket and one failed-login lockout. No forwarded
   address header is read. `docs/SSH-BRIDGE.md` §7b states the consequence.
6. **B2** — no physical phone, so `androidTest` is still empty.

---

## 16. The audit of 1AC: nineteen real defects, and the limits it did not move (D139)

Phase **1AD**, released as `v0.36.0`. This phase adds no capability, no route and
no dependency. It is the tree read again after it shipped, and it changed three
kinds of thing: defects in the 1AC code, defects in the release store that only a
failure-injection test reaches, and statements in these documents that described
behaviour the code did not have.

### 16.1 What was wrong, and why the fix is the fix

| Defect | File | What went wrong | Fix |
|---|---|---|---|
| The lifetime check ran **after** the multiply | `ssh/PublicUrl.kt` | `value * factor` wraps; a negative product passes `> MAX_LIFETIME_MS` and becomes a "measured" lifetime | refuse when `value > MAX_LIFETIME_MS / factor`, before multiplying |
| Case-insensitive match, case-sensitive ranking | `ssh/PublicUrl.kt` | `HTTPS://` was recognised and then never preferred | `regionMatches(..., ignoreCase = true)` in all three places |
| `rank()` was O(n²) | `ssh/PublicUrl.kt` | `seen.indexOf` as a tie-breaker over every address in a banner | one integer key; `sortedWith` is stable |
| A failed `open` leaked a channel | `ssh/TunnelSession.kt` | the channel is registered before `open`/`verify`; a throw left it open | close the created channel in `catch` |
| Two pump threads, one buffer, no monitor | `ssh/TunnelSession.kt` | stdout and stderr are pumped on separate threads into one `StringBuilder`; the address could be lost or torn | `@Synchronized` writes through one `appendByte`; check 157 pins it |
| `TunnelInfo` | `ssh/SshTunnelManager.kt` | eleven fields, zero references | removed |
| An edge refused on Ed25519 it never uses | `ssh/SshTunnelManager.kt` | the key preflight ran for every `auth = KEY` target | skipped for `isPublicTunnel()` |
| `SHA256:unavailable` could be pinned | `ssh/SshTunnelManager.kt` | an unobserved key was written as the target's expectation and locked it forever | pin only an observed key |
| A stale close cleared a newer tunnel | `ssh/SshTunnelManager.kt` | the callback removed by `target.id`, so a renewal's predecessor could delete its successor | identity check (`gone.session !== closed`) and remove the specific entry |
| `HOST_KEY_MISMATCH` only when printed | `ssh/SshTunnelManager.kt` | the verdict was tied to whether a fingerprint existed | verdict first, fingerprint after |
| `token` beat `clearToken` | `ssh/SshTargetStore.kt` | clearing and setting in one update kept the token | the clear wins |
| An unknown scope was dropped silently | `superserver/SuperServerConfig.kt` | a key quietly lost a permission instead of the configuration being refused | preserve it; `decodedScopes()` returns `null` → `BAD_BEARER_SCOPE` |
| `publish` left a false `proven = true` | `apps/ReleaseStore.kt` | metadata written before the pointers; a failed `current` write left a gate claim | restore the previous metadata on refusal |
| A refused `rollback` left `app/` unnamed | `apps/ReleaseStore.kt` | the swap precedes the pointer writes; a failure left code the store did not name running | restore `previous` **and** reinstall `app/` from `current` |
| A pointer write had a window with no file | `apps/ReleaseStore.kt` | `delete()` then `renameTo()` | rename over the existing file, `copyTo` fallback |
| A secret shown after a failed write | `GromActivity.kt` | the one-time key was displayed even when persisting failed | `persistSuperConfig` returns `Boolean`; show the secret only on success |
| An edge looked like it had a password | `GromActivity.kt` | empty password accepted for a VPS, refused after the dialog closed | edge targets are not treated as having a stored secret |
| The row ignored the address | `GromActivity.kt` | `publicUrl`/`expiresAtMs` were not in the repaint signature | both are |
| A comment described the wrong renewal order | `ssh/PublicTunnelSchedule.kt` | said the new session starts before the old ends; the code closes the old first | the comment and D137 rule 4 state the gap |

### 16.2 Proven here

**On the JVM:** the parser (16 cases), the wait loop (5), the schedule (6), the
bounded capture (5, including a two-writer race driven by a `CountDownLatch`),
the store's provider/port/token rules (9 new), the release store's refused-write
undo (2 new, with failing-point injection), the filter's destination rule (1), an
edge target end to end (1), the bearer key (15) and its routing consequence (6)
— **66 new cases** since `v0.34.0` (1556 → 1622). `tools/test-policy` has
**157** checks; the audit added #157 for the capture's monitor.

**Against the live edge (host only):** the handshake, `auth+http`
authentication, a port-0 forward with an assigned port, the banner (two HTTPS
addresses, a stated 60-minute lifetime and the dashboard address the parser
drops), the RSA host key and a request carried end to end are recorded in §15.3.
Delivery was **not** reproducible on demand later the same day, and §15.3 says
so; no cause is claimed.

### 16.3 Not proven, and unchanged by this phase

1. **No physical phone** — `androidTest` is still empty (B2). The screen, Keystore
   sealing on the device, Doze and background survival are unmeasured.
2. **No real renewal moment** — the schedule is a tested pure function; the
   fifty-eighth minute of a real session was not observed.
3. **No real second application** — `Server URL + API Key` is proven by
   `BearerRouterTest` on the JVM, not by a client.
4. **Delivery through the edge is not reproducible on demand** from this
   environment — the one thing a phone must confirm first.
5. **Policy check 157 is narrow** — it pins `@Synchronized` plus `appendByte`.
   An equivalent implementation that synchronises explicitly would fail it. That
   is a deliberate, documented cost, not a defect.
6. **The bearer key has no scope editor, expiry or per-key limit** — it is issued
   with the grantable set and revoked by deletion.

### 16.4 What is still open

Unchanged from §15.4: **T-12/T-13** first, because T-11 has no candidate source;
a stable address needs the paid tier or the operator's own VPS; UDP is not
reachable through a session channel; rate limiting is per tunnel because the
forward's source is loopback; and **B2** is still the measurement that matters.

### 16.5 The release that had to be fixed to exist (D140)

The first `v0.36.0` tag run failed before it built anything: the Termux pool now
answers 404 for `nodejs-lts_24.22.3_aarch64.deb`, so
"Assemble and verify the arm64 runtime" could not fetch the pinned runtime.
**Nothing was published** — no release object was created and `releases/latest`
still answered `v0.35.0`. The pin moved to `24.23.0` (same sonames, same
measured V8/ABI/SQLite, re-verified by execution), the tag was moved once to the
commit carrying that fix, and only then did the release run. A tag whose release
exists is never moved.

---

## 17. The SSH check explains itself, and EdDSA is there before the handshake (D141)

Phase **1AE**, released as `v0.37.0`. It adds no capability, no route, no
dependency and no test gate. It is three defects on one path — *External
servers → Test connection* — found after an operator reported that the check says
**failed** against his own VPS.

### 17.1 What was wrong, and why the fix is the fix

| Defect | File | What went wrong | Fix |
|---|---|---|---|
| The EdDSA provider was registered by the key path only | `ssh/SshTunnelManager.kt` | `SshKeys` registers the CC0 `net.i2p.crypto:eddsa` provider inside its own functions, so a **password** target opened a client with no EdDSA provider. MINA needs it to verify an `ssh-ed25519` host key, which OpenSSH 8.8+ offers by default, so the handshake could fail for a reason unrelated to the password and was reported as `SSH_HANDSHAKE_FAILED` | `SshTunnelManager.open()` calls `SshKeys.ensureProvider()` before the client is built; idempotent, harmless where the platform already has EdDSA |
| A thrown Binder call became a shrug | `GromActivity.kt` | `sshRun` wrapped the call in `runCatching { … }.getOrNull()`, so the exception — including the `IllegalStateException("GROM_E_<code>: …")` the same file raises — reached the screen as a null reply, and the operator read "SSH: failed" | the exception is kept and named through `ssh_err_call`; the message is a code, a stage or a socket error, never a credential |
| Two SSH methods let an `ApiException` cross Binder | `service/GromService.kt` | `sshConnect` and `sshVerify` were the only SSH methods that threw instead of returning `GROM_E_<code>`, and an escaped exception is indistinguishable from a crash at the caller | both map it the same way as their siblings |

**The one test:** `a password check registers the Ed25519 provider by itself`
learns the target's host key, then removes the provider and proves a password
check puts it back. It fails on the old code and passes on the new; that is the
only part of this phase proven by a failing test, because it is the only part
that is a deterministic function of the code. The other two are proven by reading
the path.

### 17.2 Proven here

**On the JVM:** the whole SSH package (`app.grom.server.ssh.*`) — **88 tests, 0
failures** — now includes the provider-registration case. The module total goes
from 1622 to **1623**; `tools/test-policy` stays at **157** checks (this phase
adds no new gate rule). Lint is clean on both flavours.

### 17.3 Not proven, and unchanged by this phase

1. **No physical phone** — `androidTest` is still empty (B2). The dialog, the
   message on screen and the whole path on a device are unmeasured.
2. **No live OpenSSH server** — the test drives MINA against an in-process
   server. Which of the three defects (if any) produced the operator's failure is
   **not** known, and this phase does not claim to know.
3. **No real renewal or second application** — unchanged from §16.3.

### 17.4 What is still open

Unchanged: **T-12/T-13** (candidate sources), **API 14 + UI** for Hosted apps,
**B2** (the first phone) and **D4** (the production signing key). The next
diagnostic step is the operator's own report: with this build the screen names
the reason instead of saying "failed", so the next message is evidence.

## 18. The address a client can use, and the key the SDK can send (D142)

Phase **1AF**, released as `v0.38.0`. It adds no route, no dependency, no Binder
method and no `API_VERSION` change. It closes the two ends of a wire D138 left
open: the server advertised a static bearer key that `:sdk` could not construct,
and the *Public access* screen printed a bare listener address with no scheme, no
header and no Copy button.

### 18.1 What changed

| Piece | File | What it does |
|---|---|---|
| The projection | `app/.../ui/ConnectModel.kt` (new, pure Kotlin) | Decides whether a client-facing URL exists at all, and which one: tunnel `https` first, then the measured `host:port` for loopback/LAN. No URL over a stopped, failed or stale plane; none for a wildcard bind |
| The card | `app/.../GromActivity.kt` (`buildAccessSection`, `renderConnectCard`, `copyConnectUrl`) | Shows the URL, the `Authorization: Bearer YOUR_APP_KEY` header, the shared scopes of the enabled keys, one `curl` line, and a **Copy server URL** row that copies the URL and nothing else |
| The copy path | `GromActivity.kt` | Painter and Copy call the same `connectCard()`, so the string copied is by construction the string shown |
| The SDK | `sdk/.../GromConnectClient.kt` | `GromCredential.AppKey(secret)` and `appKey(secret)`; both `call` and `aiChatStream` send `Authorization: Bearer <secret>` and nothing else |
| The contract | `docs/specs/S6-client-connect.md` | "Two mechanisms" → three; new §5.3 (S6-R037/R038); the discovery note that an app key lands as a `peer` with `nodeId = "key:<id>"`; the app-key example in §11 |
| The words | `app/src/main/res/values/strings.xml` | Section subtitles and the two guide entries now say *External servers* = the tunnel that carries traffic outward, *Public access* = the local API and the key an app sends; the guide names the forward port as a server-side number |

### 18.2 Proven here

**On the JVM:** `ConnectModelTest` **15** cases — loopback, LAN, live tunnel,
stopped plane with a live tunnel present, stale bind, failed start, wildcard bind,
key/no-key probe, differing scopes, empty scopes, unreadable scopes, invalid
tunnel URL, fallback to the local plane, and the empty status. Plus
`GromConnectClientTest` **+2** (an app key on a normal call, and on a streamed
chat; both assert the bearer header and the absence of signing headers). The
module totals go from 1623 to **1655**: `:sdk` 57 → 59, `:app` 96 → 111 on each
of the two flavours.

`tools/test-policy` grows from 157 to **160**: #158 pins the measured-only
address (and that the model imports no `android.*`), #159 pins that Copy takes
the URL and that the model holds no secret field, #160 pins the bearer header on
both SDK paths.

### 18.3 Not proven, and unchanged by this phase

1. **No physical phone** — the card's layout, selectable text, the Copy button and
   its disabled state, and a refresh under Doze are unmeasured (B2).
2. **No live tunnel in this pass** — the `publicUrl` the card reads was measured in
   D137; forwarding through the edge remains as unproven as that record says.
3. **No third-party app** pointed at the URL with the key; `BearerRouterTest` and
   the SDK tests are the only evidence.

### 18.4 What is still open

Unchanged: **P4** (a "last external client" timestamp — the only way the phone can
answer "does my public URL work"), **T-12/T-13**, **API 14 + UI**, **B2** and
**D4**. **P3** (per-key labels, chosen scopes and single-key revocation) landed as
1AG (§19) and is released as `v0.39.0`.

## 19. An app key is named, scoped and revoked one at a time (D143)

Phase **1AG**, released as `v0.39.0`. It was implemented on top of `v0.38.0` and
measured on the JVM; the device-side behaviour is still unmeasured (B2).

### 19.1 What changed

| Piece | File | What it does |
|---|---|---|
| The rules | `app/.../ui/BearerKeyModel.kt` (new, pure Kotlin) | Derives the grantable options from `PeerScope.PEER_GRANTABLE` (each with a string resource, so a new grant without a label is a red test), normalises the label, validates the chosen permissions, builds the list rows, and revokes exactly one key by id |
| The create dialog | `GromActivity.kt` (`createBearerKey`) | A label field and one checkbox per grantable permission, all ticked by default so the previous behaviour is one tap away; the positive button is overridden so a refused selection keeps the dialog and the typed name |
| The list | `GromActivity.kt` (`showBearerKeysDialog`) | One block per key: `label · keyId`, the scopes it stores (or *unreadable*), and a disabled note; the password-only warning is unchanged |
| Revocation | `GromActivity.kt` (`showBearerRevokePicker`, `confirmBearerRevoke`) | A picker naming every key, a confirmation naming the one about to disappear, then `BearerKeyModel.revoke` — exactly one record. "Revoke all" stays in the picker |
| The secret | unchanged | Shown once at creation, displayed only by `showBearerSecret`; never in a list, a status, an export or a log |
| The words | `strings.xml` | Eight permission labels, the create/list/revoke strings, and the *Public access* guide now says each key gets a name and only the permissions ticked |

### 19.2 Proven here

**On the JVM:** `BearerKeyModelTest` **15** cases (grantable set equals the peer
set and excludes `apps.control`, every permission has a distinct label, blank and
trimmed labels, over-long label refused, empty/unknown/non-grantable selections
refused, the issued record carries exactly the ticked grants, duplicate ticks are
one grant, rows name label and id and print sorted scopes, an unlabelled key is
identified by its id, an unreadable scope list is not "empty", an empty list is
readable-and-empty, revoking one leaves the others as the same records, an absent
id is refused, a second revoke of the same id is refused). `BearerKeyTest` **+2**
(the revoked secret is refused while the other key still authenticates; two keys
carry two different principal scope sets). Module totals: `:app` 111 → **126** on
each flavour (`:app` classes 11 → 12), `:engine` 1346 → **1348**.

`tools/test-policy` grows from 160 to **162**: #161 pins the operator-typed label
and ticked permissions, the derived grantable set, and the absence of a secret
field in the model; #162 pins that the single-key path calls `revoke` and does not
clear the list, that no export or status document carries `bearerKeys`, and that
both revocation tests exist. Both were shown red on a regression and green again
after the file was restored byte-identically.

### 19.3 Not proven, and deliberately not done

1. **No physical phone** — the dialog layout (a scrollable checkbox list), the
   picker, the confirmation and the whole flow under Doze are unmeasured (B2).
2. **No scope editing, expiry or rotation window** — replacing a key is "issue a
   new one, revoke the old". That is a decision, not an omission (§19.1).
3. **No third-party app** reading a key from this screen.

---

## 20. A candidate arrives as a ZIP (D144, T-12 half)

Phase **1AH**, released as `v0.40.0`. T-11 landed a transaction
that reads `releases/<version>.staging/`; nothing produced one. This phase is the
producer for the ZIP case, and nothing else:

| The piece | File | What it is |
|---|---|---|
| The source | `apps/source/LocalSource.kt` (new, pure Kotlin over `java.io`/`java.util.zip`) | Checks every entry name before a path is built, counts bytes **written** against the store's ceilings, enforces the store's disk margin, unpacks into `releases/<version>.unpacking/`, and turns it into `.staging/` with one `renameTo` |
| The drop-box | `files/grom/apps/.incoming/<name>` | The only directory a stage reads from; the name is a bare file name, checked by `LocalSource.safeName` |
| The manager | `AndroidAppManager.stage()` | Resolves the name inside the drop-box, takes the same `deployLock` as `deploy()`, reports `files`/`bytes`/`entry` |
| The route | `POST /grom/v1/apps/stage` | Operator-only, `{"id","version","zip"}`; audited as `apps.stage` / `apps.stage.failed`; **no** data-plane route |

### 20.1 Why a ZIP, and what "one rename" buys

A ZIP is one picker result, one integrity unit and one file to delete, and
`java.util.zip` is in the JDK and on Android — so the phase adds **no
dependency**. The rename is the safety property: a half-unpacked archive lives in
`<version>.unpacking`, which is not a version, not a staging tree and invisible to
both the release list and the deploy. `retain` reclaims a stale one
(`ReleaseStore.UNPACK_SUFFIX`), and a refused stage deletes it immediately.

The ceiling is on what is **written**, never on the size a ZIP header claims: a
header can lie, and a decompression bomb is what a lying header looks like.

### 20.2 Proven here

**On the JVM:** `LocalSourceTest` **21** cases — the staging tree and its exact
contents, the unpacking directory gone, the wrapper strip and the rule that a
correct tree is not flattened, entry point missing, `../`, absolute, `./`,
backslash traversal, a non-archive, an empty archive (a distinct code from a
non-archive), an archive of directories only (not called empty), the file
ceiling, the byte ceiling, the disk margin, an unmeasurable filesystem not being
a refusal, a path as a version, an existing version, an interrupted unpack not
surviving the next stage, four refusals all leaving nothing behind, and the
drop-box name grammar.

`AppStageManagerTest` **5** cases — unknown program, a name that is a path (five
forms), a missing archive, a successful stage producing exactly the tree `deploy`
reads, and a refused archive leaving no staging tree.
`AppDeployManagerTest` **+1** — **the join**: a candidate that arrived as a ZIP,
staged, then deployed through the real transaction with a real child JVM, and
`app/version.txt` holding the archive's value afterwards.
`AppsRoutesTest` **+2** — `/apps/stage` is an operator POST and never a GET; the
same test covers `/apps/deploy`, which had **no route test at all** before this
phase despite being released in 1AB.

Module totals: `:engine` 1348 → **1377** tests (classes 140 → **142**); the whole
JVM suite is **174 classes / 1716 tests**, 0 failures, 1 skipped.

`tools/test-policy` grows from 162 to **165**: #163 pins the segment check and the
absence of Android/network imports in the source; #164 pins that the drop-box name
is a bare name and the route is loopback-only; #165 pins the
unpacking→staging rename, so extraction can never write straight into a staging
tree. Each was shown red on a regression and green again after the file was
restored byte-identically.

### 20.3 Not proven, and deliberately not done

1. **No physical phone** — the picker, the drop-box as a directory the operator can
   reach, and the whole flow under Doze are unmeasured (B2). `androidTest` is
   still empty.
2. **No UI and no Binder method** *in this phase*. That gap was closed by phase
   1AI (§21, API 14, D145): the archive is now handed over by the system picker.
3. **No directory source** (the other half of T-12) and **no HTTPS archive**
   (T-13).
4. **No signature or digest check of the archive** — the operator is the one who
   put it there, and the deploy's health gates are the only proof of the code.
5. **No dependency installation** — the archive must already contain
   `node_modules` (APPS.md §2).

## 21. The picker hands over a document (D145, T-12 completed for the phone)

Phase **1AI**, released as `v0.40.0`. D144 produced a staging tree from a ZIP;
the only ways in were a shell and a loopback route that also needs a shell. This
phase is the last metre: a file chooser, and the three Binder methods that let
the phone finish the deploy.

| The piece | File | What it is |
|---|---|---|
| The picker | `GromActivity.pickRelease()` | `ACTION_GET_CONTENT` + `CATEGORY_OPENABLE`, MIME-filtered; the operator's choice *is* the read grant |
| The dialog | `showStageDialog(uri)` | program chooser, version field (suggested from the file name only when the suggestion already is a version), "Stage" that keeps the dialog open on a rejected version |
| The rules | `ui/StagePick.kt` (new, pure Kotlin) | the store's grammar reused, `content://` only, one-line label, the two request bodies |
| The manager | `AndroidAppManager.stageStream()` | the same staging body as `stage()`, with a caller-opened stream |
| The Binder surface | API 14 in `IGromServer.aidl` | `appsStageJson`, `appsDeployJson`, `appsReleasesJson`, all behind `requireSameSigner()` |
| The service | `GromService.appsStageJson` | opens the `content://` document, answers `STAGE_PICK_INVALID` for anything else, hands the stream to the engine |
| The screen | *Hosted apps → Deliver a release* | stage, then offer the deploy |

### 21.1 Why the stream, and what the two paths share

The picker hands back one `content://` URI, not a path, so there is nothing in
the drop-box to name. Rather than copy the file into `.incoming` first (double
I/O, a second place to clean up, and a copy the ceilings would have to guard
again), the service opens the stream and the manager unpacks it directly. The
manager's `stageInput` is the one body both entry points call, so the picker
path inherits every D144 rule: segment checks before a path is built, ceilings on
bytes **written**, the store's disk margin, and one `renameTo` from
`<version>.unpacking` to `<version>.staging`.

### 21.2 The leak that the new path exposed

`LocalSource.stage` closed the caller's stream only around the extraction, so the
refusals decided before a byte was read (`BAD_RELEASE_VERSION`,
`RELEASE_EXISTS`, `INSUFFICIENT_SPACE`, `STAGE_DIRECTORY_FAILED`) returned with
the stream open. On the drop-box path that was an invisible descriptor leak; on
the Binder path it would be one per refused request. The body is split into
`stage`/`stageChecked` and the `finally` now covers every refusal. `LocalSourceTest`
asserts it with a tracked stream and three early refusals.

### 21.3 Proven here

`StagePickTest` **10** cases; `LocalSourceTest` **+2**; `AppStageManagerTest`
**+3**; `GromClientContractTest` moved to API 14. Policy **#166–#168**: the
picker model reuses the store grammar and never sends a path field; the service
accepts only `content://`; the app offers stage and deploy and never builds the
program's directory itself.

Module totals: `:engine` 1377 → **1382** tests; `:app` 126 → **136** on each
flavour (13 classes); the whole JVM suite is **176 classes / 1741 tests**, 0
failures, 1 skipped. `tools/test-policy` grows from 165 to **168**; each new
check was shown red on a regression and green again after the file was restored
byte-identically.

### 21.4 Not proven, and deliberately not done

1. **No physical phone** — the picker itself, the dialog, the Spinner, the deploy
   under Doze and the read grant surviving a process restart are unmeasured
   (B2). `androidTest` is still empty.
2. **No directory source** (the other half of T-12) and **no HTTPS archive**
   (T-13).
3. **No digest or signature of the archive.** The operator chose the file; the
   deploy's two health gates are still the only proof of the code.
4. **No rollback or gate button.** Those remain loopback routes; API 14 exposes
   the release list but not a rollback action.

---

## 22. A candidate fetched over HTTPS (D146, T-13)

Phase **1AJ**, released as `v0.41.0`. 1AH produced a staging tree from a ZIP and
1AI let the phone hand one over, but both need the archive on the device. This
phase is the network road, and it adds transport policy on top of the archive
rules rather than beside them.

| The piece | File | What it is |
|---|---|---|
| The source | `engine/.../apps/source/HttpSource.kt` (new, pure Kotlin) | one HTTPS URL, no redirect, a capped download, then the same `LocalSource.stage` |
| The manager | `AndroidAppManager.stageUrl()` | the host-only label, the shared `deployLock`, the same `stageAnswer` |
| The route | `POST /grom/v1/apps/stage-url` | loopback only; no data-plane route |
| The Binder | API 15 `appsStageUrlJson` | `{id, version, url}`, behind `requireSameSigner()` |
| The screen | *Hosted apps → Install from URL* | program, URL and version; scheme checked before the call |

### 22.1 The transport rules, and why each one exists

1. **HTTPS only, checked before the socket.** `http://` is `STAGE_URL_INSECURE`.
   There is no flag that permits cleartext: the archive becomes code the
   launcher may run, and a phone fetching it over cleartext can have the deploy
   rewritten in transit.
2. **No redirects.** A `3xx` is `STAGE_HTTP_REDIRECT`. A signed query string
   would otherwise be replayed to a host the operator did not choose.
3. **Two caps.** A declared `Content-Length` over the cap is refused before the
   body is read; the stream is counted as it is read, so a lying header cannot
   smuggle a bomb. The ceiling on bytes **written** stays `LocalSource`'s.
4. **Transport failures keep a transport code.** `LocalSource` cannot know where
   a read failure came from and answers `STAGE_UNREADABLE`; a tracker in
   `HttpSource` turns that into `STAGE_HTTP_FAILED` (or `STAGE_HTTP_TOO_LARGE`).
5. **The URL never leaves the call.** The only derived value allowed in a log
   line or a label is the host; the URL itself is not stored anywhere.

### 22.2 Proven here

`HttpSourceTest` **14** cases; `AppStageManagerTest` **+2**; `StagePickTest`
**+3**; `RouterTest` **+1** (the route requires the token, carries the body and
refuses a `GET`). `GromClientContractTest` moves to API 15. Policy **#169** and
**#171**.

### 22.3 Not proven, and deliberately not done

1. **No physical phone** — the URL dialog, a real fetch over a mobile network and
   the download under Doze are unmeasured (B2).
2. **No directory source** (the other half of T-12), no digest or signature of
   the archive, no mirror, no proxy, no retry.
3. **No live HTTPS fetch was measured from this environment.** The transport's
   rules are asserted against an injected opener; the platform connection itself
   is `HttpsURLConnection`, which is the platform's own code.

---

## 23. The phone can roll back and measure (D147, API 15)

Phase **1AK**, released as `v0.41.0`. T-03 and T-04 shipped rollback and the
health gate as loopback routes; the release list 1AI added was read-only on the
phone. This phase closes the loop.

| The piece | File | What it is |
|---|---|---|
| The rules | `app/.../ui/ReleaseModel.kt` (new, pure Kotlin) | the release view, the rollback rule, the gate summary, the two bodies |
| The Binder | API 15 `appsRollbackJson`, `appsGateJson` | the same engine methods the loopback routes run, behind `requireSameSigner()` |
| The screen | the hosted program's dialog | *Releases* and *Check health now*; the Releases dialog offers *Roll back to previous* only when a previous release exists |

### 23.1 The rules the model keeps

- A rollback is offered only when `previous` is non-null. The server would refuse
  it anyway, but a button that is always present teaches the operator to press a
  refusal.
- A staged candidate is not drawn as a release; it becomes one when a deploy
  promotes it.
- The confirmation names both versions, from the same read the list used.
- A gate outcome is read, never inferred: an unknown word is unknown, not
  "passed".

### 23.2 Proven here

`ReleaseModelTest` **11** cases; policy **#170** and **#171**;
`GromClientContractTest` moved to API 15 (shared with §22).

### 23.3 Not proven, and deliberately not done

1. **No physical phone** — the three dialogs, the spinner and a rollback under
   Doze are unmeasured (B2).
2. **No release pinning or pruning UI**, no "promote this release" action, no
   gate scheduling. The list shows what the store reports; the actions are the
   two the routes already had.

---

## 24. An address is shown with the answer behind it (D148, 1AL)

Implemented after `v0.41.0`; released as `v0.42.0`. The survey
that motivated it is recorded in `docs/HOMEDROID.md` (behaviour only; GPL
boundary stated). The delta was not "another server": Grom already had the bind
policy, staleness, rebind-on-network-change, bearer keys and the SSH edge. The
gap was that nothing proved an address answers, and that the card printed one
road where a phone has up to three.

| The piece | File | What it is |
|---|---|---|
| The probe | `engine/.../superserver/net/ReachProbe.kt` (new) | one base URL, `GET /v1/health`, no credential, bounded, stable codes |
| The recording | `SuperServerHost.probeNow()` | stores the answer with its timestamp; cleared on every (re)start |
| The status | `super.lanAddress`, `super.connections`, `super.maxConnections`, `super.probe` | measured values, no secret |
| The Binder | API 16 `superProbeJson()` | behind `requireSameSigner()`, no new route |
| The card | `app/.../ui/ConnectModel.kt` | three `Endpoint`s — local, LAN, remote — each with its own measured state and Copy |
| The dashboard | `ui/DashboardModel.kt` | a fifth *Now serving* row: `connections / maxConnections` |

### 24.1 The rules

1. **Only a `200` status line is "up".** A refusal, a timeout, an unroutable
   host and an unreadable reply keep distinct codes; a captive portal or another
   service on the port is not Grom answering.
2. **What is dialled follows the bind.** Loopback for `LOOPBACK`, the bound
   address for `LAN`; a wildcard bind is dialled on loopback and on the measured
   LAN address (when one exists). The wildcard literal itself is never dialled.
3. **`https` is `unknown`.** A phone probing its own public URL leaves through
   the carrier and comes back; a failure there is not evidence about the server.
4. **A probe is an operator action.** `status` opens no sockets; the answer is
   stored with its timestamp and dropped when the listener is rebuilt.
5. **A measurement belongs to one URL.** After a network change the old `up` is
   not shown against the new address.
6. **A LAN listener does not answer on loopback.** The card names only the roads
   the current bind actually serves.

### 24.2 Proven here

`ReachProbeTest` **15** cases (the unauthenticated request, a `200`, every
non-200, the four transport codes, an exchange that throws, `https` unknown,
what is not a base URL, the default port, a real loopback server, a closed port,
the target rules per bind, a stopped plane, an unprobed result, a slow answer);
`ConnectModelTest` **25** (10 new: the wildcard's loopback road, the wildcard's
LAN road, the three roads side by side, the loopback + tunnel pair, a measured
answer attached to its own URL, a different address's measurement dropped, a
failed probe, a tunnel that is never "measured", the LAN-literal rules, the
loopback port rules, and a stopped plane dropping every road);
`DashboardModelTest` **13** (1 new: clients counted only while measured
running). Policy **#172–#176**.

### 24.3 Not proven, and deliberately not done

1. **No physical phone** — the four card rows, Copy, the background probe and
   the Doze case are unmeasured (B2).
2. **No periodic probe**, no probe of a tunnel URL, no ICMP, no traceroute, no
   port scan, no new route on the data plane, no dependency.
3. **A remote client's success is still not provable from the phone.** The app
   can prove that this process answers where it says it does; it cannot prove
   that a stranger reached it through a carrier.

---

## 25. The test gate could be satisfied by the build cache (D149)

Found while verifying 1AL, not caused by it. `tools/run-gates` ran the six JVM
test tasks with `--rerun` and its own comment claimed that this defeats the build
cache. It does not: `--rerun` drops the up-to-date check, and this project sets
`org.gradle.caching=true`, so a module whose inputs did not change is still
restored **FROM-CACHE** with the *old* JUnit `timestamp`. `check-test-reports`
only compared result files with test classes, so a cached run passed.

**Measured:** a gate started at 15:46 logged `sdk:testDebugUnitTest FROM-CACHE`
while its XML said `06:07:46Z`; `examples/connect` said `06:11`. Those tests had
not run. Any earlier "every class ran" claim resting on `--rerun` alone was
unreliable for unchanged modules.

**Fixed:** the runner passes `--rerun --no-build-cache`, records `SINCE_EPOCH`
before the tests start, and hands it to `check-test-reports`, which now rejects
any result whose embedded timestamp predates it. CI (`setup-gradle` caches the
build cache) deletes the five `test-results` directories instead, because
`--rerun` is a *task* option: prefixing the task names with it is rejected
("Unknown command-line option '--rerun'") — measured on the `v0.42.0` tag in run
`47896477654`, where that step failed and no release was published. Policy
**#177** pins the runner, the checker, CI and the `org.gradle.caching=true`
setting, and rejects the broken CI invocation.

**Proof:** with the 15:46 cached results still on disk,
`SINCE_EPOCH=$(date +%s) ./tools/check-test-reports` failed with
`sdk: 5 result(s) are from an earlier execution (oldest 06:07:46)` and
`examples/connect: 2 result(s) … (oldest 06:11:05)`, exit 1. The final gate run
below uses the fixed invocation and its results are timestamped by this run.

---

## 26. A published address is the operator's, and it is never a lamp (D150, 1AM)

Implemented after `v0.42.0`; released as `v0.43.0`. The question was whether
Grom should bundle a tunnel client to get a **stable** public address without a
VPS. The answer was no, and the reason is measurable rather than aesthetic.

### 26.1 What the two candidates would cost

| | `cloudflared` (token) | Tailscale (userspace) |
|---|---|---|
| binary | **37,846,263 B** for linux-arm64 `2026.12.0`; `gzip -9` **18,358,255 B** | `tailscaled` plus a patched build |
| where it must live | `nativeLibraryDir` — Android 10+ refuses to `exec` a file the app wrote (D34) | same |
| effect on the APK | `grom-server29.apk` is 39.7 MB → about **57 MB (+45 %)** for everyone | +20–30 MB |
| account / domain | Cloudflare account **and** a domain in its zone | Tailscale account |
| the address | **not readable by Grom**: the ingress lives in Cloudflare's dashboard | readable from `tailscaled`'s LocalAPI |
| the invariant it breaks | the operator can map the hostname to `127.0.0.1:47001`, the control plane, and Grom can neither prevent nor notice it | userspace mode maps **every** loopback port into the tailnet, replacing the bind policy (D5) with ACLs |
| what it adds to the release pipeline | a pinned binary + digest, the pin class that broke `v0.36.0` (D140) | a patched source build |

Both tools are permissively licensed (cloudflared Apache-2.0, Tailscale BSD-3),
so nothing here is a licence objection.

### 26.2 The decision

The operator may type **one public `https` base URL**. Grom stores it, prints it,
copies it and publishes it in `status` and in *Copy config* — and never measures
it. That covers a `cloudflared` the operator runs elsewhere, a paid Pinggy
domain, Caddy on a VPS and Tailscale Funnel with one field and no bundled byte.

| The piece | File | What it is |
|---|---|---|
| The rule | `superserver/net/OperatorPublicUrl.kt` (new) | `https` base URL, optional port, no path/query/fragment/credentials, not a loopback host |
| The storage | `SuperServerConfig.operatorUrl` | `BAD_OPERATOR_URL` (even while disabled), written as typed, nulled in `runtimePolicy()` so an edit never rebinds |
| The status | `operatorUrl = {url, source: "operator", measured: false}` | the two labels are what keep it from becoming a green lamp |
| The export | `ConfigExport.dataPlane.publicUrl` + `publicUrlSource` | it is public by construction and the bridge points clients at it |
| The card | `EndpointKind.PUBLISHED` in `ui/ConnectModel.kt` | leads the card, always `reachable = null`; the tunnel road stays beside it |
| The writer | `GromActivity.showPublishedUrlDialog()` | the only place the value is typed, checked by the engine rule before it is saved |

### 26.3 The rules

1. **`https` only** — a plain `http` published address would put an app key on
   the wire.
2. **A base URL** — no path, query, fragment or credentials.
3. **Not this phone** — `localhost`, `0.0.0.0` and `127.0.0.0/8` are typos.
4. **Never measured** — no probe is run against it, `Check reachability` is not
   offered when it is the only road, and the screen says *provided by you, not
   measured*.
5. **No rebind** — it is a reference value, applied in place (S5-R041).
6. **The published road leads** — it is the address the operator chose for
   clients and the only one that survives a tunnel Grom does not run.

### 26.4 Proven here

`OperatorPublicUrlTest` **11** cases (the accepted shapes, blank, plain `http`,
a non-URL, path/query/fragment/credentials, the loopback family, the port
bounds, invalid names, the IPv4 range, IPv6 and the length cap);
`SuperServerConfigTest` **+4** (validation and round trip, refused while
disabled, a malformed value kept so validation can name it, no rebind);
`SuperStatusDocumentTest` **+2**; `ConfigExportTest` **+1**; `ConnectModelTest`
**+6** (published first and unmeasured, leading a live tunnel, a foreign source
ignored, a non-https value ignored, a stopped plane and a stale bind dropping
it). Policy **#178–#181**.

### 26.5 Not proven, and deliberately not done

1. **No physical phone** — the dialog, the row, Copy and the focus/keyboard
   behaviour are unmeasured (B2).
2. **No tunnel was started.** Nothing here dials the address; the claim is only
   that Grom prints what the operator named, labelled as theirs.
3. **No bundling** — no `cloudflared`, no Tailscale, no new dependency, no new
   route, no Binder method.
