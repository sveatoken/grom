# Hosted applications and databases (D126–D133)

Grom was one server. This document is about the other direction: Grom as a
platform that **runs the operator's own Node programs**, and the database
question that follows from it.

It is written from measurements, and every measurement says where it was taken.
Anything that was not measured is labelled as a decision or as a gap — never as
a result.

---

## 1. How this was measured, and what that is worth

| Measurement | Where it ran | What it proves |
|---|---|---|
| Node capability matrix | the **bundled** `libnode.so` from the APK, executed on an aarch64 host running an Android kernel, reporting `platform: "android"` | what the shipped bionic build of Node actually does |
| PGlite / PostgreSQL feature matrix | same binary, same host | what the WebAssembly build does under the shipped runtime |
| PGlite socket + `pg` driver | same binary, same host | that the PostgreSQL wire protocol is spoken |
| Android `execve` rule | Grom's own source (`AgentLauncher.kt`, D34) and the platform rule it cites | why a native PostgreSQL server cannot be started from app storage |
| Terminal behaviour | **nothing** — no phone, no emulator, no `adb` in this environment | *(nothing)* |

**The honest limit.** No physical phone was used. No emulator either: the
environment has no `/dev/kvm` and no `adb`. So every number below is a
measurement of the **software**, not of a particular phone's behaviour under
Doze, a vendor killer or a real battery.

---

## 2. The Node runtime that ships

`libnode.so` is a repackaged Termux build (`nodejs-lts_24.23.0_aarch64.deb`
and its shared objects), executed from the APK native library directory.

| Capability | Result | Note |
|---|---|---|
| Version | **v24.23.0**, V8 13.6.233.17, `modules` ABI 137 | |
| ARM64 | yes — `aarch64`, bionic | |
| ESM | **yes**, including top-level `await` | `import` of `node:` builtins works |
| Multiple independent processes | **yes** — two children of the same runtime, distinct pids | `child_process.spawn(process.execPath, …)` |
| `node:sqlite` | **yes**, 3.54.1 | `DatabaseSync`, `BEGIN`/`ROLLBACK` work |
| `node:crypto` | GCM, Ed25519, scrypt, **argon2** | all present |
| `node:fs/promises` | yes | |
| `node:net`, `node:http`, `node:http2` | yes | servers bind and answer |
| `fetch` | **yes** (undici) | verified against a loopback HTTP server |
| `node:worker_threads`, `WebAssembly` | yes | |
| Intl | yes (`libicu` 79) | |
| **`npm`** | **no** | no `npm` binary and no `node_modules` ship in the APK |

**Consequence of no `npm`:** dependencies cannot be installed on the device.
A program that needs packages must arrive with its `node_modules` already
inside its own directory. Grom does not reach the network to fetch them (D16),
so this is a design boundary, not a missing feature to add later.

---

## 3. Databases

### 3.1 PostgreSQL (native)

PostgreSQL 18.7 exists for aarch64 Android (Termux package). It was downloaded
and inspected:

- the `postgres` binary contains **20 occurrences** of
  `/data/data/com.termux/files/usr` — the prefix is compiled in;
- it needs `libandroid-execinfo`, `libandroid-shmem`, `libicu`, `libxml2`,
  `libssl`, `libcrypto`, `libz`, `readline`.

But the deeper problem is not packaging. Grom targets SDK 36, and **Android
denies `execve()` of files in app-private storage for apps targeting API 29+**.
That is why Grom's own runtime is packaged as an APK native library and executed
from `ApplicationInfo.nativeLibraryDir` (D34). A PostgreSQL server is a
standalone executable; there is no APK native-library path for one, and
PostgreSQL cannot be `dlopen`ed as a library.

| Question | Answer |
|---|---|
| Installable as a package on the device? | Only inside Termux, as a separate app with a separate prefix |
| Runnable inside a Grom app? | **No** — `execve` from app storage is denied; the prefix is also hard-coded |
| Runnable as a service? | No systemd, no init: it would need a foreground service wrapping it, which it cannot be |
| Verdict | **Not viable** without changing the app's target SDK, which is not on the table |

### 3.2 PGlite

`@electric-sql/pglite` 0.6.1 is PostgreSQL compiled to WebAssembly. It runs
**inside** the Node runtime, so no `execve` and no prefix exist to be blocked.

Measured on the bundled runtime:

| Feature | Result |
|---|---|
| `version()` | `PostgreSQL 19.0 (PGlite 0.6.1) on wasm32` |
| JSONB (`->`, `->>`) | works |
| `gen_random_uuid()` | works |
| `NUMERIC(78,0)` | **exact** — 39 digits round-trip as text |
| `RETURNING` | works |
| `ON CONFLICT … DO UPDATE` | works |
| `FOR UPDATE` | works |
| casts (`::int`, `::date`, `::numeric(78,0)::text`) | works |
| **PL/pgSQL triggers** | works (`language plpgsql`, `CREATE TRIGGER`) |
| **advisory locks** | `pg_try_advisory_lock` / `pg_advisory_unlock` work |
| transactions + `ROLLBACK` | works |
| 8 concurrent queries on one instance | works |
| persistence across a **fresh process** | works (cluster on disk) |
| on-disk size | **39 MB** for a nearly empty cluster |
| boot time | **≈14.2 s** (`bootMs`) in this environment |
| RSS | **≈310 MB** (`external` 246 MB — the WASM heap) |
| PostgreSQL wire protocol over TCP (`pglite-socket` + real `pg` driver) | **works** — connected, queried, `NUMERIC(78,0)` preserved |

**Verdict:** genuinely PostgreSQL-compatible for the features above, and it can
speak the wire protocol to ordinary PostgreSQL drivers on loopback. It is also
**the most expensive thing on the phone**: one instance is ~310 MB and 14 s to
boot. Two instances is over 600 MB.

### 3.3 SQLite (`node:sqlite`)

| | Result |
|---|---|
| Engine | SQLite 3.54.1, built into the runtime |
| Cost | **≈43 MB RSS**, effectively instant |
| Transactions / `ROLLBACK` | yes |
| Durability | file-backed, survives a fresh process |
| Backup | file copy, or `VACUUM INTO` |
| Multiple independent databases | yes — one file per application |
| **Large `NUMERIC` values** | **read back as IEEE-754 doubles** — `123456789012345678901234567890` became `1.2345678901234568e+29` |

That last line is the single most important database fact in this document.
SQLite stores it exactly if the column is `NUMERIC`/`TEXT`, but `node:sqlite`
binds and returns JavaScript numbers unless the value is read as `TEXT`. **A
financial program must store amounts as `TEXT` (or as integer minor units), not
as a JS number.** PGlite does not have this problem: `NUMERIC(78,0)` came back
exact.

### 3.4 Choosing

| | PostgreSQL | PGlite | SQLite |
|---|---|---|---|
| Runs on Grom | **no** | yes (in-process) | yes (built in) |
| ARM64/bionic | n/a | WASM — architecture-free | native, shipped |
| Service or in-process | service | in-process | in-process |
| RAM | n/a | ~310 MB | ~43 MB |
| Boot | n/a | ~14 s | ~0 ms |
| PostgreSQL SQL | yes | **yes** (verified above) | no |
| PostgreSQL wire protocol | yes | **yes** (via `pglite-socket`) | no |
| Financial precision | yes | **yes** | yes, **if stored as TEXT/integer** |
| Verdict | not viable | opt-in for PostgreSQL semantics | **default** |

The rule encoded as `AppBackendDecision`:

- **SQLite by default** — smallest, fastest, no daemon, and durable.
- **PGlite when PostgreSQL semantics are needed and memory allows** — it is the
  only way to get PL/pgSQL, advisory locks and the PostgreSQL wire protocol on
  this platform.

---

## 4. What Grom already had, and what was missing

| Component | Before this change | Now |
|---|---|---|
| Foreground service, `START_STICKY` | yes | unchanged |
| Boot auto-start | yes (`server29` + `GromEmbed.setStartOnBoot`) | unchanged |
| Agent supervisor with backoff, quarantine, run marker | yes (one program: the agent) | unchanged |
| Port allocation for the server's own listeners | yes (`ControlPort`, `DataPlanePort`) | unchanged |
| Secrets at rest | yes (`AndroidKeystoreSecretBox`, AES-256-GCM, non-exportable key) | unchanged |
| Per-project KV store | yes (32 KiB values) | unchanged |
| **Generic application manager** | **absent** (`apps/` did not exist) | **D126** |
| **Multi-process supervisor with per-app policy** | **absent** | **D126** |
| **Per-app directory and environment isolation** | **absent** | **D126** |
| **App port allocation** | **absent** | **D126** |
| **Health checks, log capture, restart/quarantine** | **absent** | **D126** |
| **Database backend selection** | **absent** | **D127** |
| **Sealed per-program secrets** | **absent** (the document was plaintext) | **D128** |
| **Backup and restore of one program** | **absent** | **D129** |
| **WakeLock while programs run** | **absent** | **D130** — scoped and bounded |
| **Control surface in the app** | **absent** | **D126** — Binder API 13 plus a menu section |
| Reverse proxy / per-app public exposure | **absent** | still absent — see §7 |

---

## 5. What was built (D126–D130)

Everything with a decision in it is pure Kotlin and tested on the JVM; the
Android class only does what a JVM cannot.

| File | Role |
|---|---|
| `apps/AppSpec.kt` | the definition, its validation and the stable rejection codes |
| `apps/AppRegistry.kt` | the installed set, persisted atomically; a corrupt file refuses to load |
| `apps/AppPorts.kt` | automatic port allocation, disjoint from every port Grom uses |
| `apps/AppSupervisor.kt` | per-program state machine: backoff, quarantine, health |
| `apps/AppLogBuffer.kt` | bounded, redacting log per program |
| `apps/AppLayout.kt` | the program's three directories, its environment, and `AppBackendDecision` |
| `apps/AppLauncher.kt` | argv / environment / working directory |
| `apps/AppBackup.kt` | an archive with a checksummed manifest, and an all-or-nothing restore (D129) |
| `apps/AppPowerPolicy.kt` | when the CPU may be held awake (D130) |
| `apps/AndroidAppManager.kt` | spawn, pipe, probe, restart, backup — the only Android process code |
| `service/AppWakeLock.kt` | the bounded partial wake lock itself |

### 5.1 Why a program can run at all

Because the mechanism already existed for the agent (D34): the Node binary is an
APK **native library**, so `execve` is allowed; the program is a `.js` file that
Node *reads*. The definition can therefore point at the operator's own code
without any binary being placed in writable storage.

### 5.2 Isolation, concretely

- one directory tree per program: `apps/<id>/app`, `data`, `logs`;
- the environment is **built from scratch** — the server's `PATH`, `HOME` and
  every exported variable are absent;
- `GROM_APP_ID`, `GROM_APP_PORT`, `GROM_APP_DATA`, `GROM_APP_LOG` and the
  database variables are owned by the supervisor and **cannot be set** by a
  definition (rejected at validation, and ignored again when the environment is
  built);
- the entry is a relative path inside the program's directory: `..`, an absolute
  path and a non-script extension are refused;
- the working directory is the program's own `app/`, so a relative `require`
  cannot leave it;
- an environment name declared in `secretEnv` is sealed with
  `AndroidKeystoreSecretBox` exactly as the SSH and AI credentials already are,
  so the registry document never holds the credential (D128). A sealed value
  that cannot be opened is **named** in the status and the program is refused
  with `APP_SECRET_UNREADABLE`, because starting it without the key fails later
  in a place that looks like a program bug. The log buffer additionally redacts
  anything shaped like a bearer token, password or API key.

### 5.3 Ports

Automatic range **47200–47299**, chosen to be disjoint from 47001 (control
plane), 47002 (data plane), 47003–47099 (automatic data plane) and
47100–47199 (automatic control port). An explicit port is used exactly and a
taken one is **named**, never silently replaced.

### 5.4 Control surface

| Method | Path | Meaning |
|---|---|---|
| `GET` | `/grom/v1/apps` | installed programs, their state, port, pid, restarts, health |
| `POST` | `/grom/v1/apps/action` | `{"id": …, "action": "start"\|"stop"\|"restart"\|"reset"\|"uninstall"}` |
| `GET` | `/grom/v1/apps/logs?id=…&limit=…` | the program's own log tail |
| `POST` | `/grom/v1/apps/install` | a definition, in the registry's own document shape |
| `POST` | `/grom/v1/apps/backup` | `{"id": …, "includeCode": false}` — a new archive (D129) |
| `GET` | `/grom/v1/apps/backups?id=…` | the archives that exist for one program |
| `POST` | `/grom/v1/apps/restore` | `{"id": …, "name": …, "replace": true}` |
| `GET` | `/grom/v1/apps/releases?id=…` | stored versions, the `current` and `previous` pointers (T-03) |
| `POST` | `/grom/v1/apps/release` | `{"id": …, "version": "1.2.3"}` — records the installed code (T-03) |
| `POST` | `/grom/v1/apps/rollback` | `{"id": …}` — swaps `current` and `previous` (T-03) |
| `POST` | `/grom/v1/apps/gate` | `{"id": …}` — runs the deploy health gate on a running program (T-04) |
| `POST` | `/grom/v1/apps/deploy` | `{"id": …, "version": "1.2.3"}` — the deploy transaction for a staged candidate (T-11) |
| `POST` | `/grom/v1/apps/stage` | `{"id": …, "version": "1.2.3", "zip": "wallet.zip"}` — unpacks a ZIP from the drop-box into a staging tree (T-12, D144) |
| `POST` | `/grom/v1/apps/stage-url` | `{"id": …, "version": "1.2.3", "url": "https://…"}` — fetches one HTTPS archive into a staging tree (T-13, D146) |

Fourteen sit behind the existing bearer authentication; nothing
unauthenticated was added. They live on the **control plane** (loopback only),
like every other `/grom/v1/*` route — a hosted program is administered from the
phone, never from the network.

Seven of these actions are on the Binder surface as API 13 (`appsStatusJson`,
`appsActionJson`, `appsInstallJson`, `appsLogsJson`, `appsBackupJson`,
`appsBackupsJson`, `appsRestoreJson`); API 14 adds the release picker
(`appsStageJson`, `appsDeployJson`, `appsReleasesJson`), every one of them through
`requireSameSigner()`. API 15 adds the HTTPS source (`appsStageUrlJson`) and the
two release actions (`appsRollbackJson`, `appsGateJson`). Only `release` (the
operator's "record the installed code" call) has **no** Binder method and stays on
the loopback plane.
`Meni → Hosted apps` is a view of the Binder surface: the lamps come from the
published document, and an action is one exact word.

The release picker is the one path a phone can take end to end: *Hosted apps →
Deliver a release* opens the system picker, names the program and the version,
stages the archive through `appsStageJson` (a `content://` document, unpacked by
`LocalSource` exactly as the drop-box path is), and then offers the deploy that
the loopback route would have run.

The section itself decides nothing. `AppsModel` maps `(state, health)` to a lamp
and refuses to make "the port is open" look like "it works": a running program
whose probe failed is red, and one nothing has measured yet is grey. Restore is
confirmed before it replaces data, and uninstall says what it deletes.

### 5.4a The gateway: the only route to a program (D133, T-16/T-17)

Until this landed a hosted program listened on loopback and **nothing in Grom
proxied to it**: it could do background work and be reached by other software on
the phone, but not through the authenticated data plane. That was supervision,
not serving. It is now `superserver/AppGateway.kt` (the decisions) plus
`superserver/net/LoopbackTransport.kt` (one socket, one request, one response).

| Method | Path | Grant |
|---|---|---|
| `GET` | `/v1/apps` | `apps.read` |
| `GET` | `/v1/apps/{id}` | `apps.read` |
| `GET` | `/v1/apps/{id}/logs` | `apps.control` |
| `POST` | `/v1/apps/{id}/{start,stop,restart,reset}` | `apps.control` |
| any | `/v1/apps/{id}/proxy/<path>` | `apps.call` |
| `GET` | `/v1/apps/{id}/releases` | `apps.read` |
| `POST` | `/v1/apps/{id}/rollback` | `apps.control` |
| `GET` | `/v1/apps/{id}/gate` | `apps.read` |
| any | `/grom/v1/apps/{id}/proxy/<path>` (loopback, operator) | the bearer token |

`apps.control` is **not** in `PeerScope.PEER_GRANTABLE`: a paired device may use a
program and may not decide whether it runs. `apps.read` and `apps.call` are, so a
paired device or an operator key can reach one program without seeing the
control plane.

What the bridge refuses, and why:

| refusal | code | reason |
|---|---|---|
| `Upgrade` header | `501 NOT_SUPPORTED` naming `websocket` | there is no frame protocol on either plane (D46), and the refusal happens **before** a socket opens |
| a program pinned to 47001/47002/47110 or the live data-plane port | `502 PROXY_TARGET_REFUSED` | `AppPorts` lets an operator pin any port above 1024, so this is the guard that keeps the proxy from becoming a control-plane bypass |
| a program that is not running | `503 APP_NOT_RUNNING` | a program in `BACKOFF` still remembers a port; dialling it would report a timeout where the truth is "it is not running" |
| an id that is not `^[a-z][a-z0-9-]{2,47}$` | `404 APP_NOT_FOUND` | an id is a name, never a path |
| `..`, a backslash, a control character, or a leading `//` in the path | `400 BAD_PROXY_PATH` | the path is forwarded verbatim, and it must still be a path — `//host` reads as an authority |
| a body over `maxBodyBytes` | `413 PAYLOAD_TOO_LARGE` | checked before connecting |
| an upstream body over the fixed cap | `502 APP_RESPONSE_TOO_LARGE` | a program cannot exhaust the server's memory through the bridge |

Two headers never cross, in either direction: `Authorization`/`Cookie` (the
credential that reached the gateway belongs to Grom, and a program must not be
able to replay it) and every `X-Grom-*`. A `Set-Cookie` from a program is not
relayed either, because it is scoped to that program's own origin.

The response keeps the program's own `Content-Type` and its bytes — a new
`SuperResponse.Raw` exists for exactly that, because forcing `application/json`
on an image is a lie about the bytes. The program's headers are still written
through a sanitiser that removes CR, LF and NUL, so a program cannot split a
response head.

**Rollback exists, and it is a file operation (T-03).** `apps/ReleaseStore.kt`
keeps every release as `releases/<version>/` beside a `<version>.json`, with two
pointer files — `current` and `previous` — that hold one version each. A rollback
is `POST /v1/apps/{id}/rollback` on the data plane, or `POST /grom/v1/apps/rollback`
on the loopback plane: the program is stopped,
`releases/<previous>/` is copied back into `app/` through a staging rename, and
the two pointers are flipped. No network, no compiler, no rebuild.

The three routes are separated by grant: listing releases
(`GET /v1/apps/{id}/releases`) needs `apps.read`, a rollback needs
`apps.control`, and neither is the proxy (`apps.call`). `apps.control` is the one
scope a paired device can never hold, so a peer can read a program's versions and
cannot replace the code it runs.

Versions are `MAJOR.MINOR.PATCH` with an optional dotted pre-release tag; the
grammar is checked before the string becomes a directory name, so `../x` is
refused as a version rather than as a path. Retention keeps `current`,
`previous`, and three older **proven** releases (five by default) and reports the
bytes it reclaimed; it never deletes a release that was stored without being
marked usable (the `proven` flag). `previous` is written before `current`, so a process that dies in
between leaves the release that was running as the one `current` names.

There is still no *name* in front of the gateway — publishing one program to the
world at a hostname is a separate decision.

### 5.4b The deploy health gate (D135, T-04)

A release is `proven` when it answered its own `healthPath` twice in a row,
within a grace window, on a live process. That decision is `apps/HealthGate.kt`
and it is pure: no socket, no process, no file. `HealthGateRunner` drives it from
a probe, with the clock and the sleep passed in, so the loop is tested without a
phone. `apps/AppProbe.kt` is the one loopback HTTP GET that the gate and the
supervision watchdog both use, so they cannot disagree about what "up" means.

| outcome | rule | what it means |
|---|---|---|
| `PASSED` | two consecutive successes at or before the deadline | the release may be recorded as `proven` |
| `FAILED` | the process exited while the gate was open | no further probe can succeed, so it does not wait out the grace |
| `TIMED_OUT` | the grace ended with **zero** successes | the program never came up |
| `UNSTABLE` | the grace ended with successes but never two in a row | it came up and then stopped: a flake |

A success that arrives after the deadline is not counted, and a final verdict
never changes.

**How it is used.** `POST /grom/v1/apps/gate` measures a **running** program and
records the verdict; `status()` exposes it as a `gate` block per program (`null`
until a gate ran). `POST /grom/v1/apps/release` takes `"requireGate": true` (and
an optional `"graceMs"`): the gate runs first and the release is stored only when
it passed. A failed gate returns its own code (`GATE_TIMEOUT`,
`GATE_UNSTABLE`, `GATE_FAILED`) with `"stored": false`, and nothing is copied.
Without `requireGate`, `createRelease` keeps its old meaning — the operator
asserts the installed code is worth returning to — and that is **not** a
measurement.

`GET /v1/apps/{id}/gate` is a read (`apps.read`) of the last verdict; running a
gate is an action on the loopback plane only, because it holds the program's
health endpoint open for up to the grace window.

API 15 adds `appsGateJson`, so the phone can run the same gate: *Check health
now* in the program's dialog (§5.4g).

**Built on top of it (T-11):** the staged cutover that starts a *candidate* on a
temporary port, gates it, swaps it in and rolls back on failure — see §5.4c. The
tree a deploy reads has three producers: the drop-box (§5.4d), the picker
(§5.4e) and an HTTPS URL (§5.4f). What still does not exist is the directory
source (the other half of T-12).

### 5.4c The deploy transaction (D136, T-11)

A deploy replaces the code a program runs, and a program has one stable port, one
`app/` directory and one data directory. So the deploy is staged rather than
swapped in place:

| step | what happens | what is true if it fails |
|---|---|---|
| `PREFLIGHT` | version grammar, staging tree present, entry present in it | nothing ran; `DEPLOY_STAGING_MISSING`, `BAD_RELEASE_VERSION`, `APP_ENTRY_MISSING` |
| `CANDIDATE_START` | the staged code is started on a **temporary** port, from `releases/<version>.staging/` | nothing ran; the staging tree is kept |
| `CANDIDATE_GATE` | two consecutive answers within the grace (T-04) | the staging tree is deleted, the live program was never stopped, `app/` untouched |
| `STOP_CURRENT` | the live program is stopped | — |
| `PROMOTE` | `staging/` → `releases/<version>/` | the old program is started again from untouched `app/` |
| `INSTALL` | the release is materialised into `app/`, the replaced code is parked at `app.old` | the swap itself puts `app/` back; the program is started again |
| `STABLE_START` | the program is started on its **stable** port | the parked code is put back and started; `DEPLOY_START_FAILED` |
| `STABLE_GATE` | the same gate, on the port a caller dials | the parked code is put back and started; the gate's own code (`GATE_TIMEOUT`, `GATE_UNSTABLE`, `GATE_FAILED`) |
| `PUBLISH` | metadata `proven`, then `previous`, then `current` **last** | the installed code is rolled back; `RELEASE_POINTER_FAILED` |
| `DONE` | the parked code is deleted | — |

**Why the second gate exists.** The candidate answered on a temporary port with a
temporary `GROM_APP_PORT`. That proves the *code* starts and serves; it does not
prove that the program, once it is `app/` on the port callers have been using,
comes up again. The plan asks for both, and a program that only ever listens on a
port it was told once is exactly the kind of bug the second gate catches.

**What a failed deploy leaves behind.** A failed candidate leaves nothing but its
staging tree, deleted. A failure after `INSTALL` leaves the promoted release on
disk with `proven = false` — retention never prunes an unproven release, and the
release list shows it, so "we tried this version and it did not pass" is
answerable later. The pointers never move for an unproven release.

The table above is about **returned** failures, which the transaction undoes. A
process death between `INSTALL` and `PUBLISH` is different: `app/` already holds
the new code, so the launcher restarts on that code while `current` still names
the old release and the new one stays unproven. The operator sees it in the
release list and can `activate` it or roll back; no pointer moved by itself.

**Rollback on failure is a file operation**, not a rebuild: the code that was
replaced is parked at `app.old` for the length of one deploy and put back through
the same swap `rollback` uses. That is what makes a failed deploy recoverable
even on a program's **first** deploy, where there is no `current` release to go
back to.

**Operator only.** `POST /grom/v1/apps/deploy` is on the loopback control plane.
There is no data-plane deploy route at all: a deploy replaces code, and no
paired-device scope should mean that (`apps.control` is already never grantable;
a deploy is a stronger act than a rollback because it takes a new candidate).

**Refusals, and the step they happen at**, are stable codes. The transaction
answers its own four (`DEPLOY_STAGING_MISSING`, `DEPLOY_CANDIDATE_START_FAILED`,
`DEPLOY_START_FAILED`, and `DEPLOY_OK` when the release is live and proven) and
otherwise reports the code of the operation that refused:
`BAD_RELEASE_VERSION`, `RELEASE_STATE_BROKEN`, `APP_ENTRY_MISSING` from
preflight; the gate's own `GATE_TIMEOUT`/`GATE_UNSTABLE`/`GATE_FAILED`;
`RELEASE_RENAME_FAILED` from promotion; `RELEASE_SWAP_FAILED`,
`RELEASE_NOT_FOUND`, `INSUFFICIENT_SPACE` from the install; and
`RELEASE_POINTER_FAILED`/`RELEASE_METADATA_FAILED` from publication.
`restoreCode` is attached when the rollback's own restore or restart failed —
the answer never folds that into a success.

### 5.4d The candidate source (D144, T-12 half)

A deploy needs `releases/<version>.staging/`. This is what produces it.

| where | what |
|---|---|
| the drop-box | `files/grom/apps/.incoming/<name>.zip` — a bare file name, nothing else |
| the source | `apps/source/LocalSource.kt` — checks every entry name, unpacks into `releases/<version>.unpacking/`, and turns it into `.staging/` with **one** `renameTo` |
| the manager | `AndroidAppManager.stage(id, version, name)` — shares `deployLock` with `deploy()`, so an unpack cannot land mid-deploy |
| the route | `POST /grom/v1/apps/stage` with `{"id","version","zip"}`, loopback only, audited `apps.stage` / `apps.stage.failed` |

**What is refused, and with which code:**

| input | code |
|---|---|
| an entry name that is absolute, or has `..`, `.`, an empty segment, a colon or a NUL | `STAGE_UNSAFE_ENTRY` |
| the drop-box name is not a bare name | `STAGE_UNSAFE_NAME` |
| the named archive is not in the drop-box | `STAGE_ARCHIVE_MISSING` |
| the stream is not an archive / is a valid empty archive | `STAGE_NOT_A_ZIP` / `STAGE_EMPTY_ARCHIVE` |
| more than 20 000 files, or more than 512 MB written | `STAGE_TOO_LARGE` |
| less than the 256 MB margin left on disk | `STAGE_INSUFFICIENT_SPACE` |
| the program's entry point is not in the archive | `APP_ENTRY_MISSING` |
| the version grammar, or a version that already exists | `BAD_RELEASE_VERSION` / `RELEASE_EXISTS` |

**Two properties that matter more than the codes.** First, the size ceiling counts
bytes **written**, so an archive whose headers lie hits the same wall as an honest
one. Second, nothing becomes a *candidate* until the whole archive has been read
and the entry point found: extraction happens in `<version>.unpacking`, which is
not a version and not a staging tree, so a refusal or a crash cannot leave
something a deploy would start. `retain` reclaims a stale `.unpacking` directory
with the stale staging trees it already swept.

**What it does not do.** No directory source, no signature check of the archive,
and no dependency installation (there is no `npm` on the device — §2). The picker
is §5.4e and the HTTPS source is §5.4f; T-13 landed as phase 1AJ (D146).

### 5.4e The picker: a document, not a path (D145, API 14)

The drop-box in §5.4d needs a shell to fill it. On a phone the operator has the
system picker instead, and API 14 is the three methods that carry it.

| where | what |
|---|---|
| the picker | *Hosted apps → Deliver a release* runs `ACTION_GET_CONTENT` with `CATEGORY_OPENABLE`; the operator's choice is the read grant |
| the dialog | names the program and the version; the version is suggested from the file name only when the suggested value already is a version |
| the model | `ui/StagePick.kt` — the store's own grammar, `content://` only, the one-line label, the request bodies |
| the service | `appsStageJson` opens the document with `ContentResolver` and hands the stream to the manager |
| the manager | `AndroidAppManager.stageStream()` — the same `stageInput` the drop-box path uses |
| the deploy | `appsDeployJson` runs the transaction from §5.4, so the phone finishes the flow |

**One code exists only here:** a picker result that is not a `content://`
document, or a provider that refuses the read, is `STAGE_PICK_INVALID`. Every
other refusal is the one in the table above, because the bytes go through the
same source.

**The name is a log word.** It reaches the program's log and the audit line, and
`LocalSource.label` makes it one printable line of at most 64 characters. It is
never used to build a `File`, so it cannot point anywhere.

**The stream is closed on every path.** `LocalSource.stage` closes the caller's
stream in a `finally` that covers the refusals decided before a byte is read. A
refused pick therefore does not leak a descriptor.

### 5.4f A candidate fetched over HTTPS (D146, API 15, T-13)

The drop-box needs a shell and the picker needs the file on the phone. This is the
network road: one operator URL, fetched and staged by the same archive source.

| where | what |
|---|---|
| the source | `apps/source/HttpSource.kt` — one HTTPS URL, no redirect, a capped download, then `LocalSource.stage` |
| the manager | `AndroidAppManager.stageUrl(id, version, url)` — the same `deployLock` and the same answer as the other two sources |
| the route | `POST /grom/v1/apps/stage-url` with `{"id","version","url"}`, loopback only, audited `apps.stage` / `apps.stage.failed` |
| the Binder | API 15 `appsStageUrlJson`, behind `requireSameSigner()` |
| the screen | *Hosted apps → Install from URL* — program, URL and version; the scheme is checked before the call |

**The transport's rules, and why each exists:**

| rule | code | why |
|---|---|---|
| only `https://` | `STAGE_URL_INSECURE` | the archive becomes code the launcher may run; cleartext can be rewritten in transit, and there is no flag that permits it |
| a `3xx` is refused, the `Location` is not followed | `STAGE_HTTP_REDIRECT` | a signed query would be replayed to a host the operator did not choose |
| the declared `Content-Length` over the cap | `STAGE_HTTP_TOO_LARGE` | refused before the body is read |
| the bytes actually read over the cap | `STAGE_HTTP_TOO_LARGE` | a lying header cannot smuggle a decompression bomb |
| a read or connection failure | `STAGE_HTTP_FAILED` | a transport failure is not an unreadable archive |
| a URL that will not parse, has no host, or carries user-info | `STAGE_URL_INVALID` | the source never opens an address it cannot name |

Every archive-level refusal is still the table in §5.4d, because the body goes
through `LocalSource`. The URL is never stored or logged; the only value derived
from it that may reach a log line or a label is the **host**.

### 5.4g Rollback and the gate from the phone (D147, API 15)

The release list API 14 added was read-only on the phone. API 15 adds the two
actions the list exists for, and a pure model (`ui/ReleaseModel.kt`) that decides
what the screen may offer.

| where | what |
|---|---|
| the model | `ui/ReleaseModel.kt` — the release view, the rollback rule, the gate summary, the two bodies; no `android.*` |
| the list | *Releases* reads `appsReleasesJson`: a version is `current` or `previous` only when the pointer says so |
| the actions | *Check health now* → `appsGateJson` (program dialog); *Roll back to previous* → `appsRollbackJson` (only inside *Releases*, when a previous release exists) |
| the confirmation | names both versions, from the same read the list used; a rollback is offered only when `previous` is non-null |
| the verdict | read from the measured answer; an outcome word the screen does not know is shown as unknown, never "passed" |

Neither action adds a route: both call the same engine methods as
`POST /grom/v1/apps/rollback` and `POST /grom/v1/apps/gate`, and neither is
reachable on the data plane.

## 5.5 Backup, restore, and the wake lock

Backups are directories under `files/grom/app-backups/<id>/<epoch>` holding a
`manifest.json` (one path, size and SHA-256 per file) plus `data/` and,
optionally, `app/`. A restore verifies **every** file before writing anything,
refuses a path that could leave the program's directory, never follows a
symlink, and needs `replace=true` to overwrite live data (D129). A tampered
archive is refused whole rather than half-applied.

The wake lock is held only while at least one program runs, for a ten-minute
window that the supervisor renews, and is released when the last program stops
(D130). It is not a "keep the server awake forever" switch.

---

## 6. What a program can rely on

```kotlin
AppSpec(
    id = "wallet-api",
    title = "Wallet API",
    entry = "main.js",
    args = emptyList(),
    env = mapOf("RPC_URL" to "https://…"),
    port = PortMode.Auto,
    healthPath = "/healthz",
    backend = AppBackend.Sqlite
)
```

The program receives `GROM_APP_PORT` (its listener), `GROM_APP_DATA` (its
writable directory), `GROM_APP_DB` and `GROM_APP_DB_URL` when a backend is
selected, and `GROM_APP_LOG`.

A credential is declared, never inferred:

```kotlin
AppSpec(
    id = "wallet-api",
    title = "Wallet API",
    entry = "main.js",
    env = mapOf("RPC_URL" to "https://…", "API_KEY" to "…"),
    secretEnv = setOf("API_KEY"),     // sealed at rest (D128)
    backend = AppBackend.Sqlite
)
```

---

## 7. What is still missing

| Gap | Why it is still open |
|---|---|
| **Dependency installation** | no `npm` on the device. Programs must ship `node_modules`; a program that needs PGlite must vendor it |
| **Per-program public exposure / reverse proxy** | a program listens on loopback. Exposing one is the same problem SSH tunnelling already solves for the data plane, and doing it per program needs its own decision (which program may be exposed, on which hostname) |
| **Real-device behaviour** | untested on a phone — no device and no emulator here. Screen-off execution, Doze and a vendor killer are measured in the JVM only as decisions |

---

## 8. Honest summary of costs

| What | Measured |
|---|---|
| Bare Node program | ≈42 MB RSS |
| Node program with `node:sqlite` | ≈43 MB RSS |
| Node program with PGlite | ≈310 MB RSS, ≈14 s to first query |
| PGlite cluster on disk | ≈39 MB for an empty database |
| APK growth from all of the above | **0 bytes** — no new dependency was added to the app |

Grom deliberately did not bundle PGlite: it is 29 MB of `node_modules` on disk
and would be dead weight for every operator who does not need PostgreSQL.
