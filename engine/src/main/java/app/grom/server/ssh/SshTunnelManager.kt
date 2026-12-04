// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.ClientUserAuthServiceFactory
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.server.forward.ForwardingFilter
import org.apache.sshd.server.forward.TcpForwardingFilter
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The in-process reverse SSH tunnel (D58).
 *
 * Grom is the SSH *client*. It opens a session to an operator-owned host and
 * requests exactly one thing: a remote `tcpip-forward` from that host back to
 * the local data plane. It never opens a shell, an exec channel, a subsystem,
 * agent forwarding or a local/dynamic forward, so the session cannot be used to
 * run anything on the VPS or to reach anything except the Grom port.
 *
 * The host key is pinned on first use (TOFU). A pinned key that changes is a
 * hard refusal (`HOST_KEY_MISMATCH`); the operator must clear the pin
 * deliberately. A target with no pin is refused at connect unless the caller
 * passes the fingerprint it saw, which is how the UI asks for confirmation.
 *
 * Nothing here is optimistic: `CONNECTED` is set only after the server has
 * acknowledged the remote forward. Every other path reports a stable code, and
 * an authentication refusal additionally reports the methods the server said it
 * accepts when that reply was seen (D110) — an empty list means "not measured".
 */
class SshTunnelManager(
    private val store: SshTargetStore,
    private val audit: (String, String) -> Unit,
    private val logger: (String) -> Unit,
    /**
     * Where the remote port should be forwarded to on this device. Null means
     * the data plane is not running, in which case a tunnel would be a lie.
     */
    private val localTarget: () -> Pair<String, Int>?,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    enum class State(val wireName: String) {
        DISCONNECTED("disconnected"),
        CONNECTING("connecting"),
        CONNECTED("connected"),
        FAILED("failed")
    }

    /**
     * Where an attempt stopped (D105).
     *
     * The failure code is derived from the stage that threw, not from the
     * exception class. MINA raises `SshException` — which *is* an `IOException`
     * — for a rejected password, so mapping by type reported "network
     * unreachable" for a wrong password and sent the operator hunting for a
     * firewall that was never the problem.
     */
    enum class Stage(val wireName: String) {
        RESOLVE("resolve"),
        CONNECT("connect"),
        HANDSHAKE("handshake"),
        AUTH("auth"),
        FORWARD("forward")
    }

    sealed class Result {
        data class Connected(
            val fingerprint: String,
            val learned: Boolean,
            /**
             * The public address the edge issued, when this was a public-URL
             * target and it answered with one (D137). Null is a measurement:
             * either the target is a VPS, or the edge printed no address.
             */
            val publicUrl: String? = null,
            /** When that address stops working, as the edge stated it. */
            val expiresAtMs: Long? = null,
            /** The port the edge assigned, or 0 when Grom asked for a fixed one. */
            val assignedPort: Int = 0
        ) : Result()
        data class HostKeyUnverified(val fingerprint: String) : Result()
        data class HostKeyMismatch(val pinned: String, val observed: String) : Result()
        data class Failed(
            val code: String,
            val message: String,
            val stage: Stage = Stage.AUTH,
            /**
             * The methods the server said it would accept, when an
             * authentication attempt actually received that reply (D110).
             * Empty means "not measured", never "nothing is allowed".
             */
            val authMethods: List<String> = emptyList()
        ) : Result()

        /**
         * A credential check that did not need the data plane (D106).
         * [forwardChecked] says whether the reverse port was actually
         * requested; with the data plane off it is `false`, never "ok".
         */
        data class Verified(
            val fingerprint: String,
            val learned: Boolean,
            val forwardChecked: Boolean
        ) : Result()
    }

    /** What `open` is for: a live tunnel, or a one-shot credential check. */
    private enum class Mode { FORWARD, VERIFY }

    private class Active(
        val target: SshTarget,
        val client: SshClient,
        val session: ClientSession,
        val sinceMs: Long,
        @Volatile var stoppedByOperator: Boolean = false,
        /** The session channel reading a public-URL edge's banner (D137). */
        @Volatile var banner: TunnelSession? = null,
        /** The address the edge issued, or null when it issued none. */
        @Volatile var publicUrl: String? = null,
        @Volatile var expiresAtMs: Long? = null,
        @Volatile var assignedPort: Int = 0
    )

    private val admission = Any()
    private val active = ConcurrentHashMap<String, Active>()
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    /** One credential check at a time per target; it opens its own session. */
    private val verifying = ConcurrentHashMap.newKeySet<String>()

    /**
     * Public-URL targets the operator wants running (D137). A renewal replaces a
     * session without the operator asking again, so "wanted" is a separate fact
     * from "currently up" — an operator Stop clears it, a failed renewal does
     * not.
     */
    private val wanted = ConcurrentHashMap.newKeySet<String>()

    /** One renewal loop per public-URL target, keyed by target id. */
    private val keepers = ConcurrentHashMap<String, Thread>()

    @Volatile
    private var failures: Map<String, Pair<String, Long>> = emptyMap()

    fun state(id: String): State = when {
        active.containsKey(id) -> State.CONNECTED
        connecting.contains(id) -> State.CONNECTING
        failures.containsKey(id) -> State.FAILED
        else -> State.DISCONNECTED
    }

    fun isActive(id: String): Boolean = active.containsKey(id)

    fun activeCount(): Int = active.size

    /** For the phone: includes the host and the user. Never leaves the device. */
    fun statusForUi(): List<Map<String, Any?>> {
        val now = clock()
        val activeId = store.activeId()
        // The operator's current server is shown first, and the rest keep their
        // saved order (D107). Sorting in the projection rather than in the store
        // keeps the file in the order the operator created it.
        val targets = store.list().sortedBy { if (it.id == activeId) 0 else 1 }
        return targets.map { target ->
            val current = active[target.id]
            val failure = failures[target.id]
            linkedMapOf(
                "id" to target.id,
                "label" to target.label,
                "host" to target.host,
                "port" to target.port,
                "username" to target.username,
                "auth" to target.auth.wireName,
                "provider" to target.provider.wireName,
                "tokenSet" to target.hasToken(),
                "configured" to target.isConfigured(),
                "forwardPort" to target.remoteForwardPort,
                "hostKeySha256" to target.hostKeySha256,
                "publicKeyLine" to target.publicKeyLine,
                // The address the edge issued for the *live* session (D137).
                // It is re-read from the projection every time, so a renewed
                // session shows its new address and never the old one.
                "publicUrl" to current?.publicUrl,
                "expiresAtMs" to current?.expiresAtMs,
                "assignedPort" to (current?.assignedPort ?: 0),
                "state" to state(target.id).wireName,
                "sinceMs" to (current?.sinceMs ?: failure?.second ?: 0L),
                "lastError" to failure?.first,
                "current" to (target.id == activeId),
                "nowMs" to now
            )
        }
    }

    /**
     * For `/v1/status`: label and measured state only. The host, the user and
     * the fingerprint stay on the device; the remote bridge does not need them.
     *
     * A public URL is the one address that does travel, because it is by
     * definition public and it is the whole point of the tunnel (D137).
     */
    fun statusForServer(): Map<String, Any?> {
        val activeId = store.activeId()
        val saved = store.list()
        val tunnels = saved.map { target ->
            val current = active[target.id]
            linkedMapOf<String, Any?>(
                "id" to target.id,
                "label" to target.label,
                "state" to state(target.id).wireName,
                "provider" to target.provider.wireName,
                "publicUrl" to current?.publicUrl,
                "expiresAtMs" to current?.expiresAtMs,
                "sinceMs" to (current?.sinceMs ?: failures[target.id]?.second ?: 0L),
                "lastError" to failures[target.id]?.first,
                // Which VPS is the operator's current one. The id is opaque and
                // already in this projection; no address is added (D59).
                "current" to (target.id == activeId)
            )
        }
        val anyConnected = tunnels.any { it["state"] == State.CONNECTED.wireName }
        // The single address a client should use, if there is exactly one live
        // public tunnel. With several, the caller decides — Grom does not pick
        // one and present it as "the" server.
        val live = tunnels.filter {
            it["state"] == State.CONNECTED.wireName && it["publicUrl"] != null
        }
        val single = live.singleOrNull()
        return linkedMapOf(
            "configured" to saved.isNotEmpty(),
            "connected" to anyConnected,
            "active" to active.size,
            "publicUrl" to single?.get("publicUrl"),
            "publicUrlTargetId" to single?.get("id"),
            "publicUrlCount" to live.size,
            "tunnels" to tunnels
        )
    }

    // ------------------------------------------------------------------ connect

    /**
     * Blocking; call from a background thread. [trustHostKey] is the fingerprint
     * the operator confirmed for an unpinned target.
     */
    fun connect(id: String, trustHostKey: String? = null): Result {
        val target = store.find(id)
            ?: return Result.Failed("TARGET_NOT_FOUND", "no SSH target with that id")
        val problem = preflight(target)
        if (problem != null) return problem

        synchronized(admission) {
            if (active.containsKey(id)) {
                return Result.Failed("ALREADY_CONNECTED", "this tunnel is already connected")
            }
            if (!connecting.add(id)) {
                return Result.Failed("CONNECTING", "a connection attempt is already running")
            }
            if (active.size + connecting.size > SshTarget.MAX_ACTIVE) {
                connecting.remove(id)
                return Result.Failed(
                    "TOO_MANY_TUNNELS",
                    "at most ${SshTarget.MAX_ACTIVE} tunnels may be active at once"
                )
            }
        }

        try {
            // The forward needs somewhere to land, so a connect without the data
            // plane is refused *before* a socket exists. `verify` is the call
            // that proves the credentials without it (D106).
            val local = localTarget()
                ?: return fail(
                    id,
                    "DATA_PLANE_NOT_RUNNING",
                    "the public data plane is off, so there is nothing to forward to; " +
                        "use Test connection to check the server and password"
                )
            return open(target, local, trustHostKey, Mode.FORWARD)
        } finally {
            connecting.remove(id)
        }
    }

    /**
     * Checks one saved server without changing anything that is running
     * (D106): resolve, connect, handshake, host key and authentication are
     * always attempted. The reverse forward is attempted only when the data
     * plane is up, and the result says which of the two happened.
     *
     * It writes only what the operator asked for: a confirmed host key becomes
     * the pin, exactly as a first connect would.
     */
    fun verify(id: String, trustHostKey: String? = null): Result {
        val target = store.find(id)
            ?: return Result.Failed("TARGET_NOT_FOUND", "no SSH target with that id")
        val problem = preflight(target)
        if (problem != null) return problem
        if (!verifying.add(id)) {
            return Result.Failed("CONNECTING", "a connection attempt is already running")
        }
        return try {
            open(target, localTarget(), trustHostKey, Mode.VERIFY)
        } finally {
            verifying.remove(id)
        }
    }

    /** Shared refusals that need no socket. */
    private fun preflight(target: SshTarget): Result.Failed? {
        if (!target.enabled) {
            return Result.Failed("TARGET_DISABLED", "this target is disabled")
        }
        if (!target.isConfigured()) {
            return Result.Failed(
                if (target.auth == SshAuth.KEY) "KEY_MISSING" else "PASSWORD_MISSING",
                "no usable credential is stored for this target"
            )
        }
        // An edge authenticates with its token in the user name and a placeholder
        // password; it never uses the Ed25519 key path, so a build without an
        // Ed25519 provider can still run an edge target. The stored `auth` field
        // of an edge is not a credential (D137).
        if (!target.isPublicTunnel() && target.auth == SshAuth.KEY && !SshKeys.isSupported()) {
            return Result.Failed(
                "SSH_UNAVAILABLE",
                "this build has no Ed25519 provider; key authentication cannot be used"
            )
        }
        return null
    }

    private fun open(
        target: SshTarget,
        local: Pair<String, Int>?,
        trustHostKey: String?,
        mode: Mode
    ): Result {
        val secret = store.openSecret(target)
            ?: return fail(
                target.id,
                if (target.auth == SshAuth.KEY) "KEY_MISSING" else "PASSWORD_MISSING",
                "no usable credential is stored for this target"
            )
        // An edge takes its access token in the user name (D137). It is opened
        // here, used once to build that name, and never stored in the session.
        val token = if (target.isPublicTunnel()) store.openToken(target) else null
        val sessionUser = target.sessionUsername(token)
        val pairs = if (target.auth == SshAuth.KEY && !target.isPublicTunnel()) {
            SshKeys.keyPairFromPrivateText(secret)?.let { listOf(it) }
                ?: return fail(target.id, "KEY_INVALID", "the stored private key cannot be parsed")
        } else {
            null
        }

        val observed = AtomicReference<String?>(null)
        val mismatch = AtomicReference(false)
        // The stage is the diagnosis (D105). It is advanced immediately before
        // the call that can fail, so the code names what actually broke. A
        // reference rather than a local keeps the write on the path that throws
        // — the compiler cannot see that a Java call may unwind, and would
        // otherwise fold the assignment away as dead.
        val stage = AtomicReference(Stage.RESOLVE)

        // The remote endpoint Grom asks for. For an edge that assigns a port
        // this is 0, and the answer names the port that was assigned; that
        // number is reported to the operator and used in the log, and it plays
        // no part in the forwarding filter, which is given the local destination
        // by MINA (D137).
        val remoteHost = target.remoteBindHost()

        // The Ed25519 provider has to be registered before the client is built,
        // not only when a key is generated or parsed. MINA needs it to verify an
        // `ssh-ed25519` host key, which OpenSSH 8.8+ offers by default on a
        // stock Ubuntu/Debian install. Until now the provider was registered as
        // a side effect of the key-authentication path only, so a password
        // target against a modern server could fail the handshake for a reason
        // that had nothing to do with the password (D141). Idempotent, and
        // harmless where the platform already supports EdDSA.
        SshKeys.ensureProvider()
        val client = SshClient.setUpDefaultClient()
        // Record what the server says it will accept, so a rejected password can
        // be told apart from a server that does not accept passwords at all
        // (D110). The factory is the driver's own class with one hook added; if
        // the hook is never called the list stays empty and nothing changes.
        val authMethods = SshAuthMethods()
        // The default list is installed on `start()`, not by `setUpDefaultClient`,
        // so it is named explicitly here rather than read back from the client.
        client.serviceFactories = SshClient.DEFAULT_SERVICE_FACTORIES.map { factory ->
            if (factory is ClientUserAuthServiceFactory) authMethods else factory
        }
        // MINA rejects an incoming forwarded-tcpip channel when the client has no
        // forwarding filter, and an accept-all filter would let a compromised
        // server reach any port on the phone. This policy allows exactly one
        // destination: the local endpoint we asked to expose (D58, D111). A null
        // local endpoint matches nothing, which is what a verify without a data
        // plane wants. MINA hands the filter the local destination even when the
        // remote port was assigned (D137), so no remote value is part of it.
        client.forwardingFilter = SshForwardingPolicy(local)
        client.serverKeyVerifier = ServerKeyVerifier { _, _, key: PublicKey ->
            val fingerprint = SshKeys.fingerprint(key)
            observed.set(fingerprint)
            val pinned = target.hostKeySha256
            val trust = trustHostKey?.trim()
            val accepted = when {
                pinned != null -> constantTimeEquals(pinned, fingerprint)
                trust != null -> constantTimeEquals(trust, fingerprint)
                else -> false
            }
            // Only a key that was checked and did not match is a mismatch. The
            // old form set this only for a pin, so an operator who confirmed the
            // fingerprint on first use and then typed a wrong password was told
            // "the host key changed" — a sentence that describes a machine
            // substitution and is the opposite of what happened (D105).
            if (!accepted && (pinned != null || trust != null)) mismatch.set(true)
            accepted
        }

        var session: ClientSession? = null
        try {
            client.start()
            // A name that does not resolve is a typo, not a firewall, and it
            // gets its own code. MINA folds the lookup into its connect future
            // and wraps the cause, so the exception carries nothing this code
            // can classify — the lookup is therefore done once, here, and its
            // failure is reported as the form problem it is (D105). The bind
            // path still never resolves (S5-R005); this is a dialled target the
            // operator typed.
            val resolved = try {
                java.net.InetAddress.getByName(target.host)
            } catch (dns: Throwable) {
                runCatching { client.stop() }
                return fail(
                    id = target.id,
                    code = "SSH_HOST_UNKNOWN",
                    message = "that host name could not be resolved; " +
                        "check the spelling or use the IP address",
                    stage = Stage.RESOLVE
                )
            }
            stage.set(Stage.CONNECT)
            val connect = client.connect(sessionUser, resolved.hostAddress, target.port)
            // The TCP connection is up before this; what can fail now is the key
            // exchange and the host-key check, which is a different diagnosis.
            stage.set(Stage.HANDSHAKE)
            connect.verify(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val established: ClientSession = connect.session
            session = established

            stage.set(Stage.AUTH)
            if (pairs != null) {
                established.keyIdentityProvider = KeyIdentityProvider { pairs }
            } else {
                established.addPasswordIdentity(secret)
                // OpenSSH with PAM answers a password login as a single
                // non-echoing keyboard-interactive prompt, which is not the
                // `password` method at all. Without a handler the challenge is
                // never answered and a correct password fails as "exhausted
                // methods" (D105).
                established.userInteraction = SshPasswordInteraction(secret)
            }
            established.auth().verify(AUTH_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            // The only thing this session is allowed to do (D58).
            //
            // This is a separate stage because a server refusing the forward is
            // a different problem from a network failure: the port is already in
            // use, the server forbids forwards, or the address is not allowed.
            // Reporting `SSH_FAILED` there would send the operator to look at
            // the network (D78).
            // A live tunnel already holds this target's remote port, so asking
            // for it again would be refused by our own session and reported as
            // "the server refused the forward port" — the opposite of the truth.
            // The forward is therefore only requested when this target is not
            // already up, and `forwardChecked` says which happened.
            val forwardChecked = local != null && !active.containsKey(target.id)
            var boundPort = target.remoteForwardPort
            if (local != null && !active.containsKey(target.id)) {
                stage.set(Stage.FORWARD)
                try {
                    val bound = established.startRemotePortForwarding(
                        SshdSocketAddress(remoteHost, target.remoteForwardPort),
                        SshdSocketAddress(local.first, local.second)
                    )
                    // An edge answers with the port it assigned; a VPS answers
                    // with the port it was asked for. The assignment is a
                    // measurement, so it is recorded rather than assumed (D137).
                    if (bound != null && bound.port > 0) boundPort = bound.port
                } catch (refused: Throwable) {
                    runCatching { established.close(true) }
                    runCatching { client.stop() }
                    return fail(
                        id = target.id,
                        code = if (target.isPublicTunnel()) {
                            "SSH_EDGE_REFUSED"
                        } else {
                            "SSH_FORWARD_REFUSED"
                        },
                        message = if (target.isPublicTunnel()) {
                            "the edge refused to open a tunnel; it may be rate " +
                                "limiting this device or already have one running"
                        } else {
                            "the server refused the remote forward port " +
                                "${target.remoteForwardPort} (is it already in use?)"
                        },
                        stage = Stage.FORWARD
                    )
                }
            }

            // A pin is only ever a key that was actually seen. The fallback
            // string is for the reply when the verifier was somehow never
            // called; writing it to the store would pin a value no server can
            // present and lock the target out until the operator cleared it.
            // `SshKeys.fingerprint` uses the same constant when a key cannot be
            // fingerprint at all, and that is "not measured" too.
            val observedFingerprint = observed.get()
                ?.takeUnless { it == SshKeys.UNAVAILABLE_FINGERPRINT }
            val fingerprint = observedFingerprint ?: SshKeys.UNAVAILABLE_FINGERPRINT
            val learned = target.hostKeySha256 == null && observedFingerprint != null
            if (learned && observedFingerprint != null) {
                store.pinHostKey(target.id, observedFingerprint)
                audit("ssh.hostkey.learned", "target=${target.id}")
            }

            if (mode == Mode.VERIFY) {
                // Nothing is left running: a check must not change the state the
                // operator is looking at.
                runCatching { established.close(false) }
                runCatching { client.stop() }
                // A check that has just proved the credentials is a measurement,
                // so it clears the failure the row would otherwise keep showing:
                // a green sentence above a red lamp is exactly the dishonesty
                // this screen exists to avoid.
                failures = failures - target.id
                audit(
                    "ssh.verify",
                    "target=${target.id} ok=true forward=$forwardChecked"
                )
                return Result.Verified(fingerprint, learned, forwardChecked)
            }

            // A public-URL edge hands the address over on a session channel
            // (D137). Opening it is the last measured step of a connect: a
            // forward that is up but has no address is reported as exactly
            // that, and the tunnel itself is kept.
            var banner: TunnelSession? = null
            var publicUrl: String? = null
            var expiresAtMs: Long? = null
            if (target.isPublicTunnel()) {
                val reader = TunnelSession(established, clock = clock)
                val found = reader.openAndRead()
                banner = reader
                publicUrl = found.preferred
                if (publicUrl != null) {
                    expiresAtMs = PublicTunnelSchedule.expiresAt(clock(), found.lifetimeMs)
                    audit(
                        "ssh.public.url",
                        "target=${target.id} url=$publicUrl stated=${found.lifetimeMs != null}"
                    )
                } else {
                    // Not a failure of the tunnel, and never filled in with a
                    // guess: the row says the address is unknown.
                    audit("ssh.public.missing", "target=${target.id}")
                    logger(
                        "public tunnel up without an address: ${target.label} " +
                            "(port ${boundPort} assigned); the edge printed none"
                    )
                }
            }

            val current = Active(
                target = target,
                client = client,
                session = established,
                sinceMs = clock(),
                banner = banner,
                publicUrl = publicUrl,
                expiresAtMs = expiresAtMs,
                assignedPort = if (target.isPublicTunnel()) boundPort else 0
            )
            active[target.id] = current
            failures = failures - target.id
            established.addSessionListener(object : SessionListener {
                override fun sessionClosed(closed: Session) {
                    // Remove only the entry this session owns. A renewal
                    // replaces the map entry before it closes the old session;
                    // a late callback for that old session must not tear down
                    // the replacement that now carries the same target id.
                    val gone = active[target.id] ?: return
                    if (gone.session !== closed) return
                    if (!active.remove(target.id, gone)) return
                    runCatching { gone.banner?.close() }
                    runCatching { gone.client.stop() }
                    if (!gone.stoppedByOperator) {
                        failures = failures + (target.id to ("SSH_SESSION_CLOSED" to clock()))
                        audit("ssh.closed", "target=${target.id}")
                    }
                }
            })
            audit(
                "ssh.connect",
                "target=${target.id} provider=${target.provider.wireName} " +
                    "host=${target.host}:${target.port} " +
                    "forward=${target.remoteBindHost()}:$boundPort"
            )
            logger(
                "ssh tunnel up: ${target.label} -> " +
                    "${target.remoteBindHost()}:$boundPort"
            )
            if (target.isPublicTunnel()) {
                wanted.add(target.id)
                startKeeper(target.id)
            }
            return Result.Connected(fingerprint, learned, publicUrl, expiresAtMs, current.assignedPort)
        } catch (failure: Throwable) {
            runCatching { session?.close(true) }
            runCatching { client.stop() }
            // "Unavailable" is not a fingerprint an operator can confirm, so it
            // is treated as no measurement here too.
            val fingerprint = observed.get()
                ?.takeUnless { it == SshKeys.UNAVAILABLE_FINGERPRINT }
            // The verifier is the only thing allowed to claim a mismatch: it
            // says a key was compared and differed. That verdict does not
            // depend on the fingerprint being printable.
            if (mismatch.get()) {
                val code = "HOST_KEY_MISMATCH"
                failures = failures + (target.id to (code to clock()))
                audit("ssh.hostkey.mismatch", "target=${target.id}")
                return Result.HostKeyMismatch(
                    target.hostKeySha256 ?: trustHostKey ?: "",
                    fingerprint ?: SshKeys.UNAVAILABLE_FINGERPRINT
                )
            }
            if (fingerprint != null && target.hostKeySha256 == null && trustHostKey == null) {
                audit("ssh.hostkey.unverified", "target=${target.id}")
                return Result.HostKeyUnverified(fingerprint)
            }
            val diagnosis = diagnose(failure, stage.get(), target.auth, authMethods.lastOffered)
            return fail(
                target.id,
                diagnosis.code,
                diagnosis.message,
                diagnosis.stage,
                diagnosis.authMethods
            )
        }
    }

    fun disconnect(id: String) {
        // An operator Stop is the end of the intent, not a pause: the keeper
        // stops renewing and the address is gone for good (D137).
        wanted.remove(id)
        stopKeeper(id)
        val current = active.remove(id) ?: return
        current.stoppedByOperator = true
        runCatching { current.banner?.close() }
        runCatching { current.session.close(true) }
        runCatching { current.client.stop() }
        failures = failures - id
        audit("ssh.disconnect", "target=$id")
        logger("ssh tunnel down: ${current.target.label}")
    }

    /** Stops every tunnel; used when the server stops or the app exits. */
    fun stopAll() {
        // Every intent is dropped first, so a renewal in flight cannot bring a
        // tunnel back after the server was asked to stop.
        wanted.clear()
        for (id in keepers.keys.toList()) {
            stopKeeper(id)
        }
        for (id in active.keys.toList()) {
            disconnect(id)
        }
    }

    // ------------------------------------------------- public URL renewal (D137)

    /**
     * The renewal loop for one public-URL target.
     *
     * It does one thing: wait until the schedule says the session is near its
     * end, then replace it. The decision is [PublicTunnelSchedule], which is
     * pure and tested; this is only the waiting.
     *
     * A failed renewal does not clear the intent — the operator asked for a
     * public address, and a dropout is not a request to stop. It backs off and
     * tries again, and every attempt is audited so the screen can explain a
     * tunnel that keeps changing its name.
     */
    private fun startKeeper(id: String) {
        if (keepers.containsKey(id)) return
        val keeper = Thread({
            val me = Thread.currentThread()
            var failures = 0
            try {
                while (wanted.contains(id)) {
                    val current = active[id]
                    if (current == null) {
                        // The session died by itself. It is still wanted, so the
                        // replacement is attempted after a backoff rather than
                        // only at the end of a session that no longer exists.
                        sleepQuietly(PublicTunnelSchedule.retryDelayMs(failures))
                        if (!wanted.contains(id)) return@Thread
                        val retried = connectIfStillWanted(id)
                        failures = if (retried is Result.Connected) 0 else failures + 1
                        continue
                    }
                    val expiresAt = current.expiresAtMs
                    if (expiresAt == null) {
                        // No stated end: the keeper has no moment to act on, so
                        // it stops rather than inventing one. The session is up
                        // and the address is whatever the edge issued.
                        return@Thread
                    }
                    val now = clock()
                    if (!PublicTunnelSchedule.shouldRenew(now, expiresAt)) {
                        val until = PublicTunnelSchedule.renewAt(expiresAt) - now
                        sleepQuietly(until.coerceIn(1L, MAX_KEEPER_SLEEP_MS))
                        continue
                    }
                    audit("ssh.renew.start", "target=$id expiresAt=$expiresAt")
                    val replaced = renewNow(id)
                    if (replaced is Result.Connected) {
                        failures = 0
                    } else {
                        failures++
                        audit(
                            "ssh.renew.failed",
                            "target=$id code=" +
                                ((replaced as? Result.Failed)?.code ?: "unknown")
                        )
                        sleepQuietly(PublicTunnelSchedule.retryDelayMs(failures))
                    }
                }
            } finally {
                // Leaving the loop is not the operator's Stop — it may have
                // found no stated expiry — but the slot has to be freed either
                // way, or a later connect for this target would never start a
                // second loop.
                keepers.remove(id, me)
            }
        }, "grom-ssh-public-$id")
        keeper.isDaemon = true
        keepers[id] = keeper
        keeper.start()
    }

    private fun stopKeeper(id: String) {
        keepers.remove(id)?.let { thread ->
            thread.interrupt()
        }
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis.coerceAtLeast(1L))
        } catch (_: InterruptedException) {
            // A Stop interrupts the wait; the loop re-checks the intent.
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Replaces a live session with a new one, without the operator asking.
     *
     * The old session is closed while it is still marked as not being an
     * operator stop, so the session listener does not record a spurious
     * `SSH_SESSION_CLOSED` failure over a renewal that is working.
     */
    private fun renewNow(id: String): Result {
        val previous = active.remove(id)
        if (previous != null) {
            previous.stoppedByOperator = true
            runCatching { previous.banner?.close() }
            runCatching { previous.session.close(true) }
            runCatching { previous.client.stop() }
        }
        return connectIfStillWanted(id)
    }

    /**
     * Connects, then closes the result if the operator stopped while the
     * connection was in flight.
     *
     * A renewal is a background action on the operator's behalf, not a licence to
     * keep a tunnel alive after they pressed Stop. The window is small but real:
     * the socket work happens outside any lock, so a Stop can land between the
     * request and the answer. Without this check the answer would re-register a
     * session the operator had already closed, and the row would show a tunnel
     * that Stop did not stop.
     */
    private fun connectIfStillWanted(id: String): Result {
        val result = connect(id)
        if (result is Result.Connected && !wanted.contains(id) && active.containsKey(id)) {
            disconnect(id)
        }
        return result
    }

    // ------------------------------------------------------------------ helpers

    private fun fail(
        id: String,
        code: String,
        message: String,
        stage: Stage = Stage.AUTH,
        authMethods: List<String> = emptyList()
    ): Result {
        failures = failures + (id to (code to clock()))
        audit("ssh.failed", "target=$id code=$code stage=${stage.wireName}")
        logger("ssh failed: target=$id code=$code stage=${stage.wireName}")
        return Result.Failed(code, message, stage, authMethods)
    }

    /**
     * A diagnosis: a stable code, a sentence an operator can act on, and the
     * stage it really belongs to (a refused TCP connect surfaces from MINA
     * during session verification, so the raw stage would say "handshake").
     */
    private data class Diagnosis(
        val code: String,
        val message: String,
        val stage: Stage,
        val authMethods: List<String> = emptyList()
    )

    /**
     * Turns a failure into a code by the stage that threw (D105).
     *
     * The stages are advanced immediately before each call, so this never has
     * to guess from an exception class — and the driver's own message is never
     * used, because it can carry the host, the user name or a key fragment.
     *
     * An authentication failure is split once more (D110): when the server
     * actually said which methods it accepts and the stored credential's method
     * is not among them, the answer is not "wrong password" but "this server
     * does not accept that kind of login". That is the difference between an
     * operator retyping a correct password and an operator turning
     * `PasswordAuthentication` on (or generating a key).
     */
    private fun diagnose(
        failure: Throwable,
        stage: Stage,
        auth: SshAuth,
        offered: List<String>
    ): Diagnosis = when (stage) {
        Stage.RESOLVE -> Diagnosis(
            "SSH_HOST_UNKNOWN",
            "that host name could not be resolved; check the spelling or use the IP address",
            Stage.RESOLVE
        )
        // MINA reports a refused TCP connection when the connect future is
        // verified, which is also where the handshake happens — so the stage
        // alone cannot tell them apart. The cause chain can: a refused port or a
        // dead host carries `ConnectException`/`NoRouteToHostException` all the
        // way down, and a handshake failure never does.
        Stage.CONNECT, Stage.HANDSHAKE -> when {
            hasCause<java.net.UnknownHostException>(failure) -> Diagnosis(
                "SSH_HOST_UNKNOWN",
                "that host name could not be resolved; " +
                    "check the spelling or use the IP address",
                Stage.RESOLVE
            )
            hasCause<java.net.NoRouteToHostException>(failure) ||
                hasCause<java.net.ConnectException>(failure) -> Diagnosis(
                "SSH_HOST_UNREACHABLE",
                "nothing accepted a connection on that address and port; " +
                    "is sshd running, and is the port open in the firewall?",
                Stage.CONNECT
            )
            hasCause<java.net.SocketTimeoutException>(failure) ||
                hasCause<java.util.concurrent.TimeoutException>(failure) -> Diagnosis(
                "SSH_TIMEOUT",
                "no answer in time; a firewall or the wrong port is the usual cause",
                Stage.CONNECT
            )
            stage == Stage.CONNECT -> Diagnosis(
                "SSH_HOST_UNREACHABLE",
                "the connection could not be established; check the address and port",
                Stage.CONNECT
            )
            else -> Diagnosis(
                "SSH_HANDSHAKE_FAILED",
                "the host answered but the SSH handshake did not complete " +
                    "(a proxy, a blocked port or a very old server)",
                Stage.HANDSHAKE
            )
        }
        Stage.AUTH -> authDiagnosis(auth, offered)
        Stage.FORWARD -> Diagnosis(
            "SSH_FORWARD_REFUSED",
            "the server refused the remote forward port",
            Stage.FORWARD
        )
    }

    /**
     * "The password is wrong" and "this server does not take passwords" are
     * different sentences, and only the server can tell them apart. [offered] is
     * empty when no failure reply was seen, and then the generic answer stands.
     */
    private fun authDiagnosis(auth: SshAuth, offered: List<String>): Diagnosis {
        val methods = offered.joinToString(", ")
        if (offered.isNotEmpty()) {
            if (auth == SshAuth.PASSWORD && !SshAuthMethods.acceptsPassword(offered)) {
                return Diagnosis(
                    "SSH_AUTH_METHOD_NOT_ALLOWED",
                    "this server does not accept password login; it offers: $methods",
                    Stage.AUTH,
                    offered
                )
            }
            if (auth == SshAuth.KEY && !SshAuthMethods.acceptsPublicKey(offered)) {
                return Diagnosis(
                    "SSH_AUTH_METHOD_NOT_ALLOWED",
                    "this server does not accept public key login; it offers: $methods",
                    Stage.AUTH,
                    offered
                )
            }
        }
        return Diagnosis(
            "SSH_AUTH_FAILED",
            if (auth == SshAuth.KEY) "the server rejected the username or that key"
            else "the server rejected the username or the password",
            Stage.AUTH,
            offered
        )
    }

    /** True when [type] appears anywhere in the cause chain (bounded walk). */
    private inline fun <reified T : Throwable> hasCause(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 8) {
            if (current is T) return true
            current = current.cause
            depth++
        }
        return false
    }

    private fun constantTimeEquals(left: String, right: String): Boolean =
        MessageDigest.isEqual(
            left.toByteArray(Charsets.UTF_8),
            right.toByteArray(Charsets.UTF_8)
        )

    companion object {
        private const val CONNECT_TIMEOUT_MS: Long = 15_000
        private const val AUTH_TIMEOUT_MS: Long = 15_000

        /**
         * The longest the renewal loop sleeps in one go. Waking periodically
         * keeps an injected clock honest in tests and lets a Stop be noticed
         * without waiting out an hour-long session.
         */
        private const val MAX_KEEPER_SLEEP_MS: Long = 30_000
    }
}

/**
 * The client-side forwarding policy of the SSH bridge (D58, D111).
 *
 * It answers `true` for one thing only: a `forwarded-tcpip` channel whose
 * destination is the exact local endpoint this connection asked to expose.
 * Agent forwarding, X11, local listens and every other destination are refused,
 * so a malicious or misconfigured server cannot use the session to reach another
 * service on the phone.
 *
 * The destination is *not* assumed to be loopback. The data plane may be bound
 * to loopback (the default), to the phone's LAN address (which the mesh needs),
 * or to the wildcard, and the forward has to land on whichever of those is
 * actually listening — otherwise the tunnel reports `CONNECTED` and then drops
 * every connection, which is worse than a refusal because the screen says it is
 * fine (D111). The address is taken from our own request, never from the server,
 * so the rule stays exactly as narrow as one endpoint.
 *
 * MINA hands this filter the endpoint the client is about to *dial*, which is the
 * local destination (D137 measured this against a real in-process server: the
 * address passed in is the local target, not the remote bind, even when the
 * remote port was assigned by the server). Comparing against anything else would
 * refuse every channel of a working tunnel.
 *
 * This class is pure and unit-tested without a network.
 */
internal class SshForwardingPolicy(private val local: Pair<String, Int>?) : ForwardingFilter {

    override fun canForwardAgent(session: Session?, requestType: String?): Boolean = false

    override fun canForwardX11(session: Session?, requestType: String?): Boolean = false

    override fun canListen(address: SshdSocketAddress?, session: Session?): Boolean = false

    override fun canConnect(
        type: TcpForwardingFilter.Type?,
        address: SshdSocketAddress?,
        session: Session?
    ): Boolean {
        if (type != TcpForwardingFilter.Type.Forwarded || address == null) return false
        val requested = local ?: return false
        if (address.port != requested.second) return false
        val host = address.hostName ?: return false
        return canonical(host) == canonical(requested.first)
    }

    /** Loopback spellings are the same endpoint; everything else is compared as-is. */
    private fun canonical(host: String): String {
        val lowered = host.trim().lowercase()
        return if (lowered == "localhost" || lowered == "::1") "127.0.0.1" else lowered
    }
}
