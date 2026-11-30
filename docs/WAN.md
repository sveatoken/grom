# Grom — reaching peers over the internet, and surviving a phone

This document describes the **WAN and resilience layer** added in v0.26.0 and
the **relay node and phone client** added in v0.27.0:
what already existed, what was missing, and what is now a pure, tested
component and what is deliberately still the operator's job.

The short version: Grom now *decides* how a phone can be reached over the
internet (direct, hole-punch or relay), how a message waits for a sleeping peer,
how two devices remember each other's keys and agree on shared state, how the
screen states the connection, and how a damaged store is handled after a kill.
It does **not** open a new outbound socket, add a dependency, or run a timer
(D16, D47).

---

## 1. What already existed

| Capability | Where | Limit |
|---|---|---|
| Same-network discovery | `mesh/` LAN beacon, BLE advert, Wi-Fi Direct DNS-SD, BT Classic | LAN, or a VPN the operator runs |
| Reachability from outside | `ssh/` reverse tunnel to a VPS (D105–D111) | needs an SSH account and a VPS |
| Background survival | foreground service, `START_STICKY`, run marker, `NetworkWatcher` (D114) | Doze and vendor killers are unbeatably external |
| Diagnostics | `doctor/` (10 checks) | measures the device, not the network path |
| Client access | `GromConnectClient(baseUrl)` + `GromTransport` | the caller had to pick the URL itself |

What was missing is the layer above those: an internet rendezvous, an offline
queue, a contact/key store, a state merge, an explicit connection state, and a
recovery decision. That is what follows.

---

## 2. Rendezvous, hole-punching and the relay (D117)

A phone behind CGNAT has no inbound address. The rendezvous layer maps an
**identity** to its **current addresses**, and lets two peers try to punch a path
between themselves instead of routing every byte through a relay.

```
peer A ──signed record──► rendezvous node ◄──signed record── peer B
   │                          │  (claims only, never content)
   └──── OFFER / ANSWER / CONFIRM (signed) ────┘
                 │
                 ▼
        direct dial, hole-punch, or relay
```

### 2.1 The record is a signed claim, not a directory entry

`RendezvousRecord` names a node id, its Ed25519 public key, up to four
`WanEndpoint`s, a `sequence`, a time window and a signature over the canonical
bytes. Three properties matter:

- **The rendezvous node cannot forge one.** It would need the identity's key.
- **It cannot replay an old one meaningfully.** `RendezvousBook` keeps the
  highest `sequence`; an older record is `REJECTED_STALE`, and an expired one is
  `REJECTED_INVALID`.
- **It cannot grow the book without bound.** A full book answers
  `REJECTED_FULL`; it never evicts a fresh entry to admit a new one.

The record carries no message, key, token or password. There is nowhere to put
one.

### 2.2 A punch carries signalling, never data

`PunchSignal` is `OFFER → ANSWER → CONFIRM`; each message is signed, carries a
session id fixed by the initiator, and is accepted only inside a ±120 s window.
`PunchSignal.acceptsAfter` states the only legal next kind, so a stray or replayed
message is dropped rather than acted on.

The relay's `observed` address is **outside** the signature and is **not measured
by the relay**. `tools/relay/GromRelay.java` reads `observed` from the request
body and forwards it (`Punch.parse`), and contains no `getRemoteAddress` call at
all, so the field is a *claim by the sender*, not an observation. It is carried as
a hint about whether a direct path is plausible and is never an identity; a
hostile relay can rewrite it, and so can the sender. An earlier version of this
section said "only the relay can know it", which the code does not implement.
Deriving it from the socket — and refusing a body-supplied value — is a real
change to the protocol, listed as open work rather than done.

### 2.3 The route defaults to the relay

`Reachability.decide` takes measured NAT facts and answers one of four paths:

| Situation | Path | Reason |
|---|---|---|
| A public side exists | `DIRECT` | `PUBLIC_ENDPOINT` |
| A datagram already arrived | `HOLE_PUNCH` | `PUNCH_CONFIRMED` |
| Both sides are cone NATs | `HOLE_PUNCH` | `CONE_BOTH` |
| A symmetric side, or an unmeasured NAT | `RELAY` | `SYMMETRIC_NAT` / `NAT_UNKNOWN` |
| No peer endpoint, or no relay | `RELAY` / `NONE` | `NO_PEER_ENDPOINT` |

The bias is deliberate: a wrong `DIRECT` costs a timeout on **every** call, while
a relay always works, only slower. `NONE` is a real answer, so a caller reports
it instead of retrying forever.

### 2.4 Where the transport lives

`wan/` is pure Kotlin. It opens no socket, resolves no name and runs no timer —
the same rule `superserver/nostr` follows (policy #23), and the reason the whole
layer is a JVM test. The actual relay is the operator's own node, outside the
process. Grom does not call out by itself (D16); a relay is a decision the
operator makes and configures.

---

## 3. Offline delivery: an encrypted mailbox and an ACK'd outbox (D118)

### 3.1 The envelope has no plaintext field

`MailboxEnvelope` is `id`, sender, recipient, `ciphertext`, `nonce`,
`createdAtMs`, `expiresAtMs`. `fromJson` additionally refuses `text`, `body`,
`content`, `message`, `plaintext`, `payload`, `data` or `secret`. Grom cannot
verify that the bytes are encrypted — it does not hold the key and must not — so
the guarantee is narrower and stronger: **nothing Grom writes is readable, and a
document shaped like plaintext is refused.**

### 3.2 Delivery deletes

`FileMailboxStore` writes one file per message with temp-then-rename, one
directory per recipient. `Outbox.ack` removes the durable copy; expiry and the
retry budget remove it too. A `.tmp` older than the TTL is debris and is pruned.

### 3.3 The outbox dedupes, orders and waits

| Property | Rule |
|---|---|
| Dedupe | keyed by message id; a replayed batch is a no-op |
| Order | per recipient, oldest first; a newer message waits behind an older one to the same peer, and does not block a different peer |
| Retry | exponential backoff 15 s → 30 min, eight attempts |
| ACK | a message leaves only on an ACK or on expiry; an unacknowledged `IN_FLIGHT` message returns to `PENDING` |
| Bounds | 256 KiB per payload, 24 h maximum TTL, 512 messages / 16 MiB per recipient |

A lost ACK therefore costs one duplicate attempt. A duplicate delivery is
detectable by the recipient from the envelope id.

---

## 4. Contacts and shared state (D119)

### 4.1 A contact is a public key

`ContactBook.add` refuses a **different key under a known node id** with
`KEY_CONFLICT`; the operator must remove and re-add. The id *is* a hash of the
key, so the alternative would let an import swap the key a fingerprint was
verified against. A contact has no private-key field and no seed; `verify` is the
only thing that makes it trusted.

### 4.2 A merge has a total order

`StateSync.merge` orders by `version`, then `updatedAtMs`, then `deviceId`, so two
phones applying the same batches in either order end up with the same map. A
tombstone wins by the same rules and carries no value. A secret-shaped value is
refused at merge time — a state map is not a vault.

---

## 5. The connection state and the device window (D120)

`GET /v1/status` (and therefore `GromConnectClient.status`) now carries:

```json
"reachability": { "state": "lan", "reachable": true },
"telemetry": {
  "samples": 12, "networkChanges": 1, "screenOff": 1,
  "processRestarts": 0, "relayReconnects": 0,
  "memoryMinBytes": 41000000, "memoryMaxBytes": 52000000,
  "batteryStart": 90, "batteryEnd": 85, "batteryDelta": -5,
  "lastNetworkChangeMs": 1700000000000
}
```

`reachability.state` is one of `relay`, `lan`, `local`, `offline`, `unknown`.
`unknown` means a fact was not measured; an unmeasured network is never called
`lan`, and a bind whose address left the device (D114) is `offline`. The document
carries **no address** (D59).

`TelemetryWindow` is a bounded, in-memory ring: 256 samples, 24 hours, a kind and
one number. A status read samples memory and battery at most once a minute; a
network callback records a network change; the Doctor marker records a restart
when the previous process died without a clean stop. Nothing is persisted.

### 5.1 Device checklist

The window is what a real-phone test reads back:

1. Install `grom-server29.apk`, enable Public access, join a Wi-Fi.
2. Switch Wi-Fi ↔ mobile data and reopen the app: `networkChanges` grows and
   `lastNetworkChangeMs` is recent; the data plane rebinds (D114).
3. Turn the screen off for ten minutes and return: the server is still in the
   notification, and `screenOff`/`processRestarts` say what happened.
4. Watch `batteryDelta` over an hour: a large negative number is the drain the
   Doctor battery row exists to explain.
5. `memoryMaxBytes` over a day: a number that climbs without falling is a leak
   worth a bug report.

---

## 6. Recovery after an unclean stop (D121)

`StoreRecovery` is the decision, not the mechanism. It receives a list of stores
with their observed state and answers:

| Observed | Verdict |
|---|---|
| nothing present | `FRESH_START` — create empty stores |
| everything valid | `HEALTHY` |
| a `.tmp`, or a damaged optional store | `QUARANTINE` — drop debris, serve the rest |
| a damaged **required** store (identity, pairing) | `REFUSE_START` |

The invariant is **never silently empty**: the only path to an empty store is
that there was nothing to serve. Recreating an identity empty would mint a new
node and orphan every peer; a red screen with a reason is the lesser failure.

---

## 7. One client, local or remote (D122)

```kotlin
// configuration, not code:
val endpoint = ServerEndpoint.fromConfig("local:47002")      // this phone
// or ServerEndpoint.fromConfig("https://vps.example.com:443") // anywhere else

val client = endpoint!!.client()                             // same client, same calls
```

`local:<port>` produces `http://127.0.0.1:<port>`. A remote endpoint must be a
full `http(s)://host:port`; a bare `host:port` is refused, because guessing a
scheme would silently choose a security level. An empty value falls back to
nothing, never to a public default.

---

## 8. What is deliberately not here

- **No built-in STUN/TURN client.** A new dependency and an outbound call; the
  operator's relay is the transport.
- **No central Grom relay service.** A trust and cost decision, not code.
- **No UDP data path in the engine.** D47 keeps TLS and the data path outside.
- **No persistent mailbox beyond its TTL.** That would be an archive, which is a
  different privacy decision.
- **No automatic contact import.** A signed record proves the key, not that the
  operator wants it.
- **No instrumentation tests.** They need a device or an emulator; this layer is
  tested as pure decisions, and the device checklist in §5.1 is the manual test.

## 9. Honest limits

- **No physical phone** has run this yet (B2). The pure decisions are exhaustive
  under JVM tests; the Android surfaces (`NetworkWatcher`, battery property) are
  thin and unmeasured here.
- **NAT facts are an input.** Nothing in this repository probes a NAT type; the
  caller supplies `NatType.UNKNOWN` until something measures it, and an unknown
  NAT correctly yields `RELAY`.
- **The relay is the operator's.** Grom decides *that* a relay is the path; it
  does not run one.
- **`reachability` describes this device's view**, not the peer's. Two phones can
  disagree while a VPN or a tunnel is in flux; that disagreement is itself worth
  seeing.

## 10. Enforced by

**v0.26.0:** `WanEndpointTest`, `RendezvousRecordTest`, `RendezvousBookTest`,
`PunchSignalTest`, `ReachabilityTest`, `MailboxEnvelopeTest`,
`FileMailboxStoreTest`, `OutboxTest`, `ContactBookTest`, `StateSyncTest`,
`ConnectionStateTest`, `TelemetryWindowTest`, `StoreRecoveryTest`,
`ServerEndpointTest`, and `tools/test-policy` #100–#106.

**v0.27.0:** `tools/test-relay` (27 checks over a real loopback socket),
`WanRelayClientTest` (the phone's half against the same canonical string),
`AnnounceSequenceTest`, and `tools/test-policy` #107–#110. The two halves are
deliberately tested against one canonical string: a relay and a client that
disagree about it would only fail against each other, which is the slowest
possible way to find out.

---

## 11. The relay node (D123)

v0.26.0 decided *that* a relay is a path and left the node to the operator. This
is that node: `tools/grom-relay`, a single-file JDK 17 program in the same shape
as `tools/grom-hub`. It needs one JDK and one directory — no Docker, no
PostgreSQL, no systemd unit, no build step, no Gradle module.

```bash
tools/grom-relay --port 47010 --store ~/.grom-relay --public-url https://relay.example.com
```

It binds `127.0.0.1` by default. Anything else is refused unless you pass
`--acknowledge-public`, because the listener speaks plain HTTP — TLS belongs in
front of it (D47). `--print-config` prints the phone-side URL and nothing secret.

### 11.1 Routes

| Method | Path | Who signs | What it does |
|---|---|---|---|
| `POST` | `/wan/v1/rendezvous` | the record itself | publish a signed claim; highest sequence wins |
| `GET` | `/wan/v1/rendezvous/{nodeId}` | — | read the freshest fresh claim, or 404 |
| `POST` | `/wan/v1/signal` | the signal itself | store one `OFFER`/`ANSWER`/`CONFIRM` |
| `GET` | `/wan/v1/signal/{sessionId}?after=N` | — | signals above a sequence |
| `POST` | `/wan/v1/mailbox` | the sender's key | store one ciphertext envelope |
| `GET` | `/wan/v1/mailbox/{nodeId}` | that node's key | read and prune the inbox |
| `DELETE` | `/wan/v1/mailbox/{nodeId}/{id}` | that node's key | delete after acknowledgement |
| `GET` | `/wan/v1/health` | — | liveness; no counters and no addresses |

### 11.2 Why a mailbox call is self-certifying

The relay keeps no key table. A node id **is** a hash of the public key (D117), so
a request that carries the public key and a signature over the canonical string
proves itself:

```
x-grom-key:         <16 hex node id>
x-grom-public-key:  <64 hex raw key>
x-grom-timestamp:   <unix seconds, ±300 s>
x-grom-nonce:       <8–128 [A-Za-z0-9_-], one use per 10 minutes>
x-grom-signature:   <base64 Ed25519 over the canonical string>
```

The canonical string is the data plane's, unchanged (D42, S5-R017):

```
grom-ed25519-v1
<METHOD>
<path>
<timestamp>
<nonce>
<sha256hex(body)>
```

The relay refuses unless `keyId(publicKey) == x-grom-key` **and** that id matches
the path or the envelope's sender. Registration would be a directory of identities
that could be harvested; this has none.

### 11.3 What it stores, and what it never can

| Stored | Never stored |
|---|---|
| signed rendezvous claims (bounded 256, TTL ≤ 6 h) | a private key, seed or password |
| punch signals (8 per session, TTL 5 min) | message plaintext (there is no field for it) |
| ciphertext envelopes (512 per recipient, ≤ 16 MiB, TTL ≤ 24 h) | a token, a session, an audit trail of bodies |

Every write is temp-then-rename with mode 0600. An acknowledgement deletes the
message; there is no archive. A damaged `rendezvous.json` **refuses to start**
rather than serving an empty directory (D121).

### 11.4 What a hostile operator can and cannot do

It can refuse, delay or drop anything, and it can withhold a newer rendezvous
record (so a peer dials an address that no longer answers). It cannot read a
message, cannot forge a claim or a signal for someone else's node id, and cannot
let one node read another's inbox. This is the same trust boundary the relay's
README has always described; the difference is that it is now executable.

---

## 12. The phone side: `WanRelayClient` (D125)

```kotlin
val relay = WanRelayClient(
    baseUrl = "https://relay.example.com",
    publicKeyHex = myPublicKeyHex,          // 64 hex
    signer = mySigner,                      // the existing GromSigner
    transport = UrlConnectionTransport()    // the existing seam
)

val record = RendezvousRecord.signOver(
    seed = mySeed, nodeId = myNodeId, publicKeyHex = myPublicKeyHex,
    endpoints = listOf(wanEndpoint), issuedAtMs = now, expiresAtMs = now + 600_000,
    sequence = AnnounceSequence.next(lastPublished, now)
)
relay.publish(record.toJson())
val theirRecord = relay.lookup(theirNodeId)
relay.putEnvelope(envelope.toJson())
relay.pull().forEach { envelope -> /* decrypt with the peer's key; then */ relay.ack(envelope["id"] as String) }
```

It holds no private key and adds no dependency: the same `GromTransport`,
`GromSigner` and `canonicalString` as every other SDK call. The inbox path is
derived from the public key, so there is no method that takes another node's id —
reading someone else's mailbox is not expressible.

The publish counter is `AnnounceSequence.next(last, nowMs)` in the engine: the
larger of `last + 1` and the clock, so two announcements in one millisecond are
still ordered and a phone whose clock moved backwards after a reboot cannot
publish something the relay sees as older than what it already holds. The host
persists `last`; the engine exposes only the rule.

**Nothing in `ServerRuntime` calls the relay.** D16 stands: the phone does not
reach out by itself. A host application, a tool or the operator drives the client
when they choose to.

### 12.1 Running it on a VPS

```bash
# on the VPS, as your own user — no root, no container
git clone <your fork> && cd grom
tools/grom-relay --port 47010 --store ~/.grom-relay --public-url https://relay.example.com

# TLS in front, either:
#  * Cloudflare Tunnel:  cloudflared tunnel --url http://127.0.0.1:47010
#  * Caddy:              relay.example.com { reverse_proxy 127.0.0.1:47010 }
```

There is no inbound port to open for Cloudflare Tunnel: `cloudflared` connects out.
With Caddy, 80/443 must be reachable. In both cases the relay itself stays on
loopback, and the phone only ever sees `https://`.
