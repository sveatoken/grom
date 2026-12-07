# Homedroid: what was examined, and what Grom adopted

This note is a record of an **engineering comparison**, not a port. Homedroid
(`github.com/sudiptacmd/homedroid`) is GPL-3.0; Grom is Apache-2.0. No Homedroid
source file, asset, string table or dependency was copied, and nothing here is a
translation of its code. The file exists so that a later reader can see why D148
looks the way it does, and can check the licence boundary instead of trusting it.

## What Homedroid is

From its repository and README (read 2026-12-07, `main`, 603 files):

- A Kotlin Android app that turns a phone into a home server with **no root**:
  it ships native daemons (an SSH server, Caddy, `cloudflared`, Tailscale, a
  proot/Alpine runtime) and supervises them as child processes.
- A **web dashboard** served by the app on a fixed port (`8800`), implemented as
  one large HTML asset plus `/api/…` JSON routes (asset `dashboard.html`, about
  738 KB text, one file). Web hosting (Caddy) is a separate, configurable port
  (`8080`); SSH is `8022` by default and configurable.
- The dashboard has task-grouped pages (Overview, Apps/Modules, Files, Network,
  Deploys, Databases, Mail, AI, MCP, Terminal, Settings) and a mobile drawer;
  the repo's own `docs/design/dashboard-critique.md` audits it and lists the
  same weaknesses (twelve ungrouped destinations, small touch targets, flat
  hierarchy).

## The mechanisms, as observed

| Area | How Homedroid does it |
|---|---|
| Address detection | `ConnectivityManager` link properties for the Wi-Fi/Ethernet networks, read when the value is needed; the first non-loopback IPv4 link address supplies the LAN URL and the firewall's CIDR list. No `NetworkCallback` registration was found, so the address is re-read rather than pushed. |
| HTTP server | A minimal hand-written HTTP/1.1 server: one thread per connection, one request per connection, bounded pool and queue, no external HTTP library. |
| Dashboard auth | A generated dashboard password stored through a keystore-backed secret store; hashed, expiring sessions; a per-peer budget (5 failures) and an account-wide budget (50) with a 15-minute cooldown; bearer tokens accepted for API calls; cross-origin form posts refused by checking `Origin`/`Sec-Fetch-Site`. |
| Remote access | Optional `cloudflared` child process with the tunnel token passed **in the environment** (so it does not appear in `ps`); optional Tailscale daemon with auth key, advertised routes, tags, and Serve/Funnel publishing. Both are modules the operator enables. |
| Service management | Each daemon is a `Spec` (argv, env, workdir) run on its own thread in its own session; restart with exponential backoff and a reset after a stable run; stop signals the whole process group (SIGTERM, then SIGKILL). |
| Metrics | CPU from `/proc/<pid>/stat` ticks of its **own** processes (Android hides system-wide figures), RX/TX from `TrafficStats`, CPU temperature from `/sys/class/thermal`, thermal status from `PowerManager`. |
| Discovery | An **on-demand** LAN survey: NSD/mDNS browse, SSDP, then port probes over the phone's own /24. It is not a permanent advertisement. |
| Errors | A dashboard status banner with the escaped message and a retry, instead of a silent stale page. |

## What Grom already had (verified in this tree, `v0.41.0`)

Grom is not starting from zero on any of the above:

- A data plane on `47002` with an explicit bind policy (loopback, LAN, wildcard),
  staleness detection (D114) and an automatic rebind on a network change
  (`NetworkWatcher` + `DataPlaneRebindPolicy`).
- A connect card (D142) that builds its URL from the measured status, bearer app
  keys with per-key labels/scopes/revocation (D138, D143), and a public HTTPS
  address through an SSH edge (D137).
- A supervisor for hosted programs with restarts, logs and a deploy transaction
  (T-03…T-13), plus telemetry (memory/battery samples) and a Doctor.

So the useful delta was **not** "add a server" or "add a tunnel". It was the one
thing Grom said but never measured: **does the address it prints actually
answer**, and the fact that it printed only *one* address when a phone has up to
three roads to the same server.

## What was adopted (D148), and why it is original

| Adopted idea | Grom's own implementation |
|---|---|
| Prove the address, don't infer it | `ReachProbe` (new, pure Kotlin + one socket): dials `GET /v1/health`, requires a `200` status line, bounded by a connect/read timeout and a line cap, with its own stable codes. Homedroid has no equivalent self-probe; this goes beyond it. |
| Name localhost, LAN and remote separately | `ConnectModel` now yields up to three `Endpoint`s with their own measured state and their own Copy action; the bind rules are Grom's own (`BindMode`, `BindFreshness`). |
| Show active connections | `SuperServer` already tracks accepted sockets; the status now publishes the count and the ceiling, and the dashboard shows `n / max`. |
| Say why an address is absent | Each road carries a reason from the measured state; nothing is greyed out silently. |

Deliberately **not** adopted: the single-file HTML dashboard (Grom's UI is native
and its data plane is an API, not a web console), the proot/Alpine runtime, the
bundled Caddy/cloudflared/Tailscale binaries (large, and Grom's remote story is
the SSH edge plus a bearer-key API), NSD discovery (Grom has signed mesh beacons;
an always-on advertisement is a privacy decision of its own), and the
per-daemon process-group supervisor (Grom's `AppSupervisor` already does this for
hosted programs).

## The remote-access comparison behind D150

The survey also asked whether Grom should bundle a tunnel client to get a stable
public address without a VPS. What the reference does, as observed:

- **`cloudflared`** is one `Spec` with the tunnel token in its environment and
  `run` as argv. The ingress mapping (`hostname → http://localhost:8800`) lives
  in Cloudflare's dashboard, so the application never knows its own public URL
  and never prints it; the supervisor's `RUNNING` means "the process is alive",
  not "the edge is connected".
- **Tailscale** runs `tailscaled --tun=userspace-networking`; in that mode the
  tailnet's `<tailnet-IP>:port` is forwarded to `127.0.0.1:<port>` for every
  port, and `tailscale serve/funnel` publishes a dashboard port. Its address is
  readable from the LocalAPI, which the reference does use.

Grom's decision (D150) was to bundle **neither**: the measured cost is a 37.8 MB
binary (+45 % on a 39.7 MB APK, in `nativeLibraryDir` because Android refuses to
`exec` a file the app wrote), a pinned binary in the release pipeline, and — for
`cloudflared` — an ingress that an operator can point at the control plane
without Grom noticing. The useful part of both paths is the **stable address**,
and that is one `https` base URL the operator types. Grom stores, prints,
copies and exports it, and never measures it. See `docs/GROM_IMPLEMENTATION_ROADMAP.md`
§26 for the measured comparison.

## The licence boundary, concretely

- No file was copied or adapted; the new code is `ReachProbe` and the
  `ConnectModel` extension, both written against Grom's own requirements.
- No dependency was added; `ReachProbe` uses `java.net.Socket`.
- No Homedroid asset, string, icon, colour or port is reused. Grom's ports
  (`47001`, `47002`, `47003`) and its naming are its own.
- The comparison above is behavioural: it names ports and mechanisms observed in
  the reference, which is what a licence review needs to see separated from the
  implementation.
