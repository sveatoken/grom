# Hosted applications and databases (D126–D130)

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

`libnode.so` is a repackaged Termux build (`nodejs-lts_24.22.3_aarch64.deb`
and its shared objects), executed from the APK native library directory.

| Capability | Result | Note |
|---|---|---|
| Version | **v24.22.3**, V8 13.6, `modules` ABI 137 | |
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

All seven sit behind the existing bearer authentication; nothing unauthenticated
was added. They live on the **control plane** (loopback only), like every other
`/grom/v1/*` route — a hosted program is administered from the phone, never from
the network.

The same actions are on the Binder surface as API 13 (`appsStatusJson`,
`appsActionJson`, `appsInstallJson`, `appsLogsJson`, `appsBackupJson`,
`appsBackupsJson`, `appsRestoreJson`), every one of them through
`requireSameSigner()`. `Meni → Hosted apps` is a view of that surface: the
lamps come from the published document, and an action is one exact word.

The section itself decides nothing. `AppsModel` maps `(state, health)` to a lamp
and refuses to make "the port is open" look like "it works": a running program
whose probe failed is red, and one nothing has measured yet is grey. Restore is
confirmed before it replaces data, and uninstall says what it deletes.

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
