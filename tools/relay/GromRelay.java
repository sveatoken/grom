// SPDX-License-Identifier: Apache-2.0

/**
 * grom-relay — the minimal WAN node that makes the rendezvous and mailbox layer
 * reachable over the internet (D123–D125).
 *
 * It is deliberately a *separate* program, not a part of the phone:
 *
 *  * it runs on a JDK 17 and nothing else — no Docker, no PostgreSQL, no systemd
 *    unit, no build step (`java --source 17 tools/relay/GromRelay.java`);
 *  * it stores **signed rendezvous claims** and **ciphertext only**; it never
 *    holds a key, a token or a password, so a message it cannot read is the
 *    point of the design, not a gap in it;
 *  * it opens one inbound listener, which is loopback by default. The operator
 *    puts TLS in front (Cloudflare Tunnel, Caddy, an SSH reverse tunnel). That
 *    is D47: the transport is outside the process.
 *
 * The phone never calls out by itself (D16). A host application, or the SDK's
 * `WanRelayClient`, publishes a record and drains a mailbox when it chooses to.
 *
 * Routes (all JSON, all under /wan/v1):
 *
 *    POST   /rendezvous                publish a signed record
 *    GET    /rendezvous/{nodeId}       read the freshest fresh record
 *    POST   /signal                    store one signed OFFER/ANSWER/CONFIRM
 *    GET    /signal/{sessionId}?after= read signals with a sequence above `after`
 *    POST   /mailbox                   store one ciphertext envelope (sender-signed)
 *    GET    /mailbox/{nodeId}          read the inbox of that node (node-signed)
 *    DELETE /mailbox/{nodeId}/{id}     delete after delivery / acknowledgement
 *    GET    /health                    liveness, no counters and no addresses
 *
 * The four `x-grom-*` signature headers are exactly the data plane's scheme
 * (D42, S5-R017): `grom-ed25519-v1 \n METHOD \n path \n timestamp \n nonce \n
 * sha256hex(body)`. A mailbox call additionally carries `x-grom-public-key`, so
 * the node is self-certifying — the key id is a hash of that key, and the path's
 * node id must equal it. No directory lookup and no registration is needed to
 * prove who is calling.
 *
 * What a hostile operator can do: refuse, delay, drop and (for an address) lie
 * by withholding a newer record. What it cannot do: read a message, forge a
 * record or a signal for someone else's node id, or make one node's mailbox
 * readable by another.
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class GromRelay {

    static final int API = 1;
    static final String BASE = "/wan/v1";
    static final String HEALTH = BASE + "/health";
    static final String RENDEZVOUS = BASE + "/rendezvous";
    static final String SIGNAL = BASE + "/signal";
    static final String MAILBOX = BASE + "/mailbox";

    // Bounds. Every one of them exists so a hostile caller cannot spend the
    // operator's disk or memory: the node is a courier, and a courier has a
    // finite bag.
    static final int MAX_BODY_BYTES = 320 * 1024;
    static final int MAX_RECORDS = 256;
    static final int MAX_ENDPOINTS = 4;
    static final long RECORD_MAX_TTL_MS = 6L * 60 * 60 * 1000;
    static final int MAX_SIGNALS_PER_SESSION = 8;
    static final long SIGNAL_TTL_MS = 5L * 60 * 1000;
    static final int MAX_MESSAGES_PER_RECIPIENT = 512;
    static final long MAX_BYTES_PER_RECIPIENT = 16L * 1024 * 1024;
    static final int MAX_CIPHERTEXT_BYTES = 256 * 1024;
    static final long ENVELOPE_MAX_TTL_MS = 24L * 60 * 60 * 1000;
    static final int MIN_NONCE_BYTES = 12;
    static final int MAX_NONCE_BYTES = 24;
    static final long CLOCK_SKEW_SECONDS = 300;
    static final long SIGNATURE_NONCE_WINDOW_MS = 600_000;
    static final int MAX_SIGNATURE_NONCES = 4096;
    static final long SIGNAL_WINDOW_MS = 120_000;

    static final Pattern NODE_ID = Pattern.compile("[0-9a-f]{16}");
    static final Pattern PUBLIC_KEY_HEX = Pattern.compile("[0-9a-f]{64}");
    static final Pattern ENVELOPE_ID = Pattern.compile("[0-9a-f]{32,64}");
    static final Pattern SESSION_ID = Pattern.compile("[0-9a-f]{32,128}");
    static final Pattern SIGNATURE_NONCE = Pattern.compile("[A-Za-z0-9_-]{8,128}");
    static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:]+");
    static final Pattern HOST_LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?");
    static final Pattern PLAINTEXT_KEY =
            Pattern.compile("text|body|content|message|plaintext|payload|data|secret");

    static final Set<String> PLAINTEXT_KEYS = Set.of(
            "text", "body", "content", "message", "plaintext", "payload", "data", "secret");

    static final SecureRandom RANDOM = new SecureRandom();
    static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    // --------------------------------------------------------------------- cli

    record Cli(
            int port,
            String host,
            Path store,
            String publicUrl,
            boolean acknowledgePublic,
            boolean verbose,
            boolean printConfig,
            boolean selfTest,
            boolean help
    ) {
        static Cli parse(String[] args) {
            int port = 47010;
            String host = "127.0.0.1";
            Path store = Path.of(System.getProperty("user.home"), ".grom-relay");
            String publicUrl = null;
            boolean acknowledgePublic = false;
            boolean verbose = false;
            boolean printConfig = false;
            boolean selfTest = false;
            boolean help = false;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--port" -> port = Integer.parseInt(next(args, ++i, arg));
                    case "--host" -> host = next(args, ++i, arg);
                    case "--store" -> store = Path.of(next(args, ++i, arg));
                    case "--public-url" -> publicUrl = next(args, ++i, arg);
                    case "--acknowledge-public" -> acknowledgePublic = true;
                    case "--verbose" -> verbose = true;
                    case "--print-config" -> printConfig = true;
                    case "--self-test" -> selfTest = true;
                    case "--help", "-h" -> help = true;
                    default -> throw new IllegalArgumentException("unknown argument: " + arg);
                }
            }
            return new Cli(port, host, store, publicUrl, acknowledgePublic, verbose,
                    printConfig, selfTest, help);
        }

        static String next(String[] args, int index, String flag) {
            if (index >= args.length) throw new IllegalArgumentException(flag + " needs a value");
            return args[index];
        }
    }

    public static void main(String[] args) {
        Cli cli;
        try {
            cli = Cli.parse(args);
        } catch (RuntimeException bad) {
            System.err.println("grom-relay: " + bad.getMessage());
            System.err.println("grom-relay --help");
            System.exit(2);
            return;
        }
        if (cli.help()) {
            usage(System.out);
            return;
        }
        int code;
        try {
            code = cli.selfTest() ? SelfTest.run() : serve(cli);
        } catch (RefuseStart refusal) {
            System.err.println("grom-relay: " + refusal.getMessage());
            code = 3;
        } catch (Exception failure) {
            System.err.println("grom-relay: " + failure.getClass().getSimpleName()
                    + ": " + failure.getMessage());
            code = 1;
        }
        if (code != 0) System.exit(code);
    }

    static void usage(java.io.PrintStream out) {
        out.println("grom-relay " + API + " — the minimal WAN rendezvous and mailbox node");
        out.println();
        out.println("usage: tools/grom-relay [options]");
        out.println();
        out.println("  --port <n>              listen port (default 47010)");
        out.println("  --host <addr>           bind address (default 127.0.0.1)");
        out.println("  --store <dir>           state directory (default ~/.grom-relay)");
        out.println("  --public-url <url>      the https URL a phone will use; printed by --print-config");
        out.println("  --acknowledge-public    required to bind anything that is not loopback");
        out.println("  --print-config          print the phone-side settings and exit");
        out.println("  --self-test             run the protocol self-test on a loopback port and exit");
        out.println("  --verbose               log one line per request (method, path, status; no bodies)");
        out.println("  --help                  this text");
        out.println();
        out.println("TLS belongs in front of this listener (D47). The relay never terminates it.");
    }

    static int serve(Cli cli) throws Exception {
        if (cli.port() < 1 || cli.port() > 65535) throw new IllegalArgumentException("port out of range");
        boolean loopback = isLoopback(cli.host());
        if (!loopback && !cli.acknowledgePublic()) {
            throw new IllegalArgumentException(
                    "refusing to bind " + cli.host() + " without --acknowledge-public: "
                            + "the relay would be reachable without TLS in front of it");
        }
        if (cli.printConfig()) {
            printConfig(cli);
            return 0;
        }
        Relay relay = new Relay(cli.store());
        HttpServer server = HttpServer.create(new InetSocketAddress(cli.host(), cli.port()), 0);
        server.createContext(BASE, exchange -> relay.handle(exchange, cli.verbose()));
        server.setExecutor(null);
        server.start();
        System.out.println("grom-relay: listening on http://" + cli.host() + ":"
                + server.getAddress().getPort());
        System.out.println("grom-relay: store " + cli.store().toAbsolutePath());
        System.out.println("grom-relay: TLS must terminate in front of this listener (D47)");
        if (cli.publicUrl() != null) System.out.println("grom-relay: public URL " + cli.publicUrl());
        System.out.println("grom-relay: ready");
        // HttpServer keeps the JVM alive through its dispatcher thread; wait
        // explicitly so a shutdown hook is not needed for the test harness.
        Thread.currentThread().join();
        return 0;
    }

    static void printConfig(Cli cli) {
        String url = cli.publicUrl() != null
                ? cli.publicUrl()
                : "http://" + cli.host() + ":" + cli.port();
        System.out.println("grom-relay " + API + " configuration");
        System.out.println();
        System.out.println("  listen        http://" + cli.host() + ":" + cli.port());
        System.out.println("  store         " + cli.store().toAbsolutePath());
        System.out.println("  phone URL     " + url);
        System.out.println();
        System.out.println("Start it with:");
        System.out.println("  tools/grom-relay --port " + cli.port()
                + " --store " + cli.store() + (cli.publicUrl() != null
                ? " --public-url " + cli.publicUrl() : ""));
        System.out.println();
        System.out.println("A phone publishes with POST " + RENDEZVOUS + " and drains with");
        System.out.println("GET " + MAILBOX + "/{nodeId}. Both are signed; the relay stores no key.");
    }

    static boolean isLoopback(String host) {
        if (host.equals("localhost")) return true;
        try {
            return java.net.InetAddress.getByName(host).isLoopbackAddress();
        } catch (Exception unknown) {
            return false;
        }
    }

    // ------------------------------------------------------------------ server

    /** Thrown when a damaged store must stop the node instead of serving empty (D121). */
    static final class RefuseStart extends RuntimeException {
        RefuseStart(String message) {
            super(message);
        }
    }

    static final class Relay {
        final Store store;
        final Map<String, Rec> book = new LinkedHashMap<>();
        final Map<String, List<Entry>> signals = new LinkedHashMap<>();
        final LinkedHashMap<String, Long> seenNonces = new LinkedHashMap<>();
        final AtomicLong signalSequence = new AtomicLong(1);

        Relay(Path root) throws IOException {
            this.store = new Store(root);
            loadRendezvous();
            loadSignals();
        }

        void handle(HttpExchange exchange, boolean verbose) throws IOException {
            long nowMs = System.currentTimeMillis();
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body;
            try {
                body = new String(readBody(exchange), StandardCharsets.UTF_8);
            } catch (PayloadTooLarge tooLarge) {
                sendError(exchange, 413, "PAYLOAD_TOO_LARGE", "the body exceeds " + MAX_BODY_BYTES + " bytes");
                return;
            }
            int status;
            try {
                status = route(exchange, method, path, body, nowMs);
            } catch (RefuseStart refusal) {
                throw refusal;
            } catch (RuntimeException failure) {
                // A malformed document is the caller's fault, not a crash. The
                // message names a code, never a value from the body.
                sendError(exchange, 400, "BAD_REQUEST", "the request could not be handled");
                status = 400;
            }
            if (verbose) {
                System.out.println("grom-relay: " + method + " " + path + " -> " + status);
            }
        }

        // One lock over the whole routing decision: the book, the signal map and
        // the nonce cache are shared, and a minimal node has no reason to trade
        // that safety for throughput it will never see.
        synchronized int route(HttpExchange exchange, String method, String path, String body, long nowMs)
                throws IOException {
            if (path.equals(HEALTH)) {
                if (!method.equals("GET")) return methodNotAllowed(exchange);
                return send(exchange, 200, map(
                        "ok", true,
                        "service", "grom-relay",
                        "api", API));
            }
            if (path.equals(RENDEZVOUS)) {
                if (!method.equals("POST")) return methodNotAllowed(exchange);
                return publish(exchange, body, nowMs);
            }
            if (path.startsWith(RENDEZVOUS + "/")) {
                if (!method.equals("GET")) return methodNotAllowed(exchange);
                return lookup(exchange, path.substring(RENDEZVOUS.length() + 1), nowMs);
            }
            if (path.equals(SIGNAL)) {
                if (!method.equals("POST")) return methodNotAllowed(exchange);
                return postSignal(exchange, body, nowMs);
            }
            if (path.startsWith(SIGNAL + "/")) {
                if (!method.equals("GET")) return methodNotAllowed(exchange);
                return pullSignals(exchange, path.substring(SIGNAL.length() + 1),
                        exchange.getRequestURI(), nowMs);
            }
            if (path.equals(MAILBOX)) {
                if (!method.equals("POST")) return methodNotAllowed(exchange);
                return putEnvelope(exchange, method, path, body, nowMs);
            }
            if (path.startsWith(MAILBOX + "/")) {
                String rest = path.substring(MAILBOX.length() + 1);
                int slash = rest.indexOf('/');
                if (slash < 0) {
                    if (!method.equals("GET")) return methodNotAllowed(exchange);
                    return listInbox(exchange, method, path, body, rest, nowMs);
                }
                if (!method.equals("DELETE")) return methodNotAllowed(exchange);
                return deleteEnvelope(exchange, method, path, body,
                        rest.substring(0, slash), rest.substring(slash + 1), nowMs);
            }
            return sendError(exchange, 404, "NOT_FOUND", "no such route");
        }

        // ----------------------------------------------------------- rendezvous

        int publish(HttpExchange exchange, String body, long nowMs) throws IOException {
            Map<String, Object> document = object(body);
            if (document == null) return sendError(exchange, 400, "INVALID_RECORD", "not a JSON object");
            Rec record = Rec.parse(document);
            if (record == null) return sendError(exchange, 400, "INVALID_RECORD", "the record is malformed");
            if (!record.verify(nowMs)) {
                return sendError(exchange, 400, "INVALID_RECORD",
                        "the record is expired or its signature does not verify");
            }
            String offer = offer(record, nowMs);
            if (offer.equals("rejected_full")) {
                return sendError(exchange, 507, "REJECTED_FULL",
                        "the rendezvous book is full of fresh claims");
            }
            if (offer.equals("rejected_stale")) {
                return sendError(exchange, 409, "REJECTED_STALE",
                        "a newer claim for that identity is already held");
            }
            return send(exchange, 200, map(
                    "ok", true,
                    "offer", offer,
                    "nodeId", record.nodeId,
                    "sequence", record.sequence));
        }

        String offer(Rec record, long nowMs) {
            pruneBook(nowMs);
            Rec existing = book.get(record.nodeId);
            if (existing != null && existing.isFresh(nowMs)) {
                if (record.sequence < existing.sequence) return "rejected_stale";
                if (record.sequence == existing.sequence) {
                    return record.signature.equals(existing.signature)
                            ? "rejected_duplicate" : "rejected_stale";
                }
            }
            boolean isNew = existing == null || !existing.isFresh(nowMs);
            if (isNew && book.size() >= MAX_RECORDS) return "rejected_full";
            book.put(record.nodeId, record);
            persistRendezvous();
            return isNew ? "accepted_new" : "accepted_newer";
        }

        int lookup(HttpExchange exchange, String nodeId, long nowMs) throws IOException {
            if (!NODE_ID.matcher(nodeId).matches()) {
                return sendError(exchange, 400, "BAD_NODE_ID", "node ids are 16 lowercase hex");
            }
            pruneBook(nowMs);
            Rec record = book.get(nodeId);
            if (record == null) return sendError(exchange, 404, "NOT_FOUND", "no fresh claim for that node");
            return send(exchange, 200, map("ok", true, "record", record.toJson()));
        }

        // --------------------------------------------------------------- signals

        int postSignal(HttpExchange exchange, String body, long nowMs) throws IOException {
            Map<String, Object> document = object(body);
            if (document == null) return sendError(exchange, 400, "INVALID_SIGNAL", "not a JSON object");
            Punch signal = Punch.parse(document);
            if (signal == null) return sendError(exchange, 400, "INVALID_SIGNAL", "the signal is malformed");
            if (!signal.verify(nowMs)) {
                return sendError(exchange, 400, "INVALID_SIGNAL",
                        "the signal is stale or its signature does not verify");
            }
            pruneSignals(nowMs);
            List<Entry> session = signals.computeIfAbsent(signal.sessionId, key -> new ArrayList<>());
            String lastKind = session.isEmpty() ? null : session.get(session.size() - 1).punch.kind;
            if (!acceptsAfter(lastKind).contains(signal.kind)) {
                return sendError(exchange, 409, "SIGNAL_OUT_OF_ORDER",
                        "the next signal for this session must be "
                                + String.join(",", acceptsAfter(lastKind)));
            }
            if (session.size() >= MAX_SIGNALS_PER_SESSION) {
                return sendError(exchange, 507, "SESSION_FULL", "this session already has its signals");
            }
            long sequence = signalSequence.getAndIncrement();
            session.add(new Entry(sequence, signal));
            persistSignals(signal.sessionId);
            return send(exchange, 200, map("ok", true, "sessionId", signal.sessionId, "sequence", sequence));
        }

        int pullSignals(HttpExchange exchange, String sessionId, URI uri, long nowMs) throws IOException {
            if (!SESSION_ID.matcher(sessionId).matches()) {
                return sendError(exchange, 400, "BAD_SESSION_ID", "session ids are 32–128 lowercase hex");
            }
            long after = 0L;
            String raw = query(uri, "after");
            if (raw != null) {
                try {
                    after = Long.parseLong(raw);
                } catch (NumberFormatException bad) {
                    return sendError(exchange, 400, "BAD_REQUEST", "`after` is not a number");
                }
                if (after < 0) return sendError(exchange, 400, "BAD_REQUEST", "`after` is negative");
            }
            pruneSignals(nowMs);
            List<Entry> session = signals.getOrDefault(sessionId, List.of());
            List<Object> selected = new ArrayList<>();
            long last = 0L;
            for (Entry entry : session) {
                if (entry.sequence > after) selected.add(entry.punch.toJson());
                last = Math.max(last, entry.sequence);
            }
            return send(exchange, 200, map("ok", true, "sessionId", sessionId, "signals", selected, "last", last));
        }

        // --------------------------------------------------------------- mailbox

        int putEnvelope(HttpExchange exchange, String method, String path, String body, long nowMs)
                throws IOException {
            Map<String, Object> document = object(body);
            if (document == null) return sendError(exchange, 400, "INVALID_ENVELOPE", "not a JSON object");
            Envelope envelope = Envelope.parse(document);
            if (envelope == null) {
                return sendError(exchange, 400, "INVALID_ENVELOPE",
                        "the envelope is malformed or carries a plaintext field");
            }
            Auth auth = authenticate(exchange, method, path, body, nowMs);
            if (auth.error != null) return sendError(exchange, auth.status, auth.error, auth.message);
            if (!auth.keyId.equals(envelope.senderNodeId)) {
                return sendError(exchange, 403, "NODE_MISMATCH",
                        "the signature key does not own senderNodeId");
            }
            if (envelope.isExpired(nowMs)) {
                return sendError(exchange, 400, "EXPIRED", "the envelope is already expired");
            }
            PutResult result = store.putEnvelope(envelope, nowMs);
            return switch (result) {
                case ACCEPTED -> send(exchange, 200, map("ok", true, "stored", true, "duplicate", false));
                case DUPLICATE -> send(exchange, 200, map("ok", true, "stored", false, "duplicate", true));
                case FULL -> sendError(exchange, 507, "MAILBOX_FULL", "the recipient's mailbox is full");
                case EXPIRED -> sendError(exchange, 400, "EXPIRED", "the envelope is already expired");
                case INVALID -> sendError(exchange, 400, "INVALID_ENVELOPE", "the envelope is malformed");
            };
        }

        int listInbox(HttpExchange exchange, String method, String path, String body,
                      String nodeId, long nowMs) throws IOException {
            if (!NODE_ID.matcher(nodeId).matches()) {
                return sendError(exchange, 400, "BAD_NODE_ID", "node ids are 16 lowercase hex");
            }
            Auth auth = authenticate(exchange, method, path, body, nowMs);
            if (auth.error != null) return sendError(exchange, auth.status, auth.error, auth.message);
            if (!auth.keyId.equals(nodeId)) {
                return sendError(exchange, 403, "NODE_MISMATCH",
                        "a node may read only its own mailbox");
            }
            List<Object> envelopes = new ArrayList<>();
            for (Envelope envelope : store.listEnvelopes(nodeId, nowMs)) envelopes.add(envelope.toJson());
            return send(exchange, 200, map("ok", true, "nodeId", nodeId, "envelopes", envelopes));
        }

        int deleteEnvelope(HttpExchange exchange, String method, String path, String body,
                           String nodeId, String id, long nowMs) throws IOException {
            if (!NODE_ID.matcher(nodeId).matches()) {
                return sendError(exchange, 400, "BAD_NODE_ID", "node ids are 16 lowercase hex");
            }
            if (!ENVELOPE_ID.matcher(id).matches()) {
                return sendError(exchange, 400, "BAD_ENVELOPE_ID", "envelope ids are 32–64 lowercase hex");
            }
            Auth auth = authenticate(exchange, method, path, body, nowMs);
            if (auth.error != null) return sendError(exchange, auth.status, auth.error, auth.message);
            if (!auth.keyId.equals(nodeId)) {
                return sendError(exchange, 403, "NODE_MISMATCH",
                        "a node may delete only from its own mailbox");
            }
            boolean deleted = store.deleteEnvelope(nodeId, id);
            return send(exchange, 200, map("ok", true, "deleted", deleted));
        }

        // ------------------------------------------------------------------ auth

        /**
         * Verifies the four data-plane signature headers plus `x-grom-public-key`.
         * The nonce is remembered only after the signature verifies, so an
         * unauthenticated caller cannot grow the cache.
         */
        Auth authenticate(HttpExchange exchange, String method, String path, String body, long nowMs) {
            String keyId = header(exchange, "x-grom-key");
            String publicKey = header(exchange, "x-grom-public-key");
            String timestamp = header(exchange, "x-grom-timestamp");
            String nonce = header(exchange, "x-grom-nonce");
            String signature = header(exchange, "x-grom-signature");
            if (keyId == null || publicKey == null || timestamp == null
                    || nonce == null || signature == null) {
                return Auth.error(401, "UNAUTHORIZED", "signed request headers are incomplete");
            }
            if (!NODE_ID.matcher(keyId).matches() || !PUBLIC_KEY_HEX.matcher(publicKey).matches()) {
                return Auth.error(401, "UNAUTHORIZED", "the key id or public key is malformed");
            }
            if (!publicKeyId(publicKey).equals(keyId)) {
                // Self-certifying: the key id is a hash of the key. A mismatch
                // means the caller is presenting someone else's id.
                return Auth.error(401, "UNAUTHORIZED", "the key id is not derived from that key");
            }
            long seconds;
            try {
                seconds = Long.parseLong(timestamp);
            } catch (NumberFormatException bad) {
                return Auth.error(401, "SIGNATURE_STALE", "the timestamp is not a number");
            }
            long skew = Math.abs(nowMs / 1000 - seconds);
            if (skew > CLOCK_SKEW_SECONDS) {
                return Auth.error(401, "SIGNATURE_STALE", "the request is outside the accepted window");
            }
            if (!SIGNATURE_NONCE.matcher(nonce).matches()) {
                return Auth.error(401, "SIGNATURE_BAD_NONCE", "the nonce is missing or malformed");
            }
            String canonical = canonical(method, path, body, timestamp, nonce);
            if (!verify(publicKey, canonical, signature)) {
                return Auth.error(401, "SIGNATURE_INVALID", "the signature does not verify");
            }
            if (!rememberNonce(nonce, nowMs)) {
                return Auth.error(401, "SIGNATURE_REPLAYED", "the nonce was already used");
            }
            return new Auth(keyId, null, 0, null);
        }

        synchronized boolean rememberNonce(String nonce, long nowMs) {
            pruneNonces(nowMs);
            if (seenNonces.containsKey(nonce)) return false;
            seenNonces.put(nonce, nowMs);
            while (seenNonces.size() > MAX_SIGNATURE_NONCES) {
                var iterator = seenNonces.keySet().iterator();
                if (!iterator.hasNext()) break;
                iterator.next();
                iterator.remove();
            }
            return true;
        }

        synchronized void pruneNonces(long nowMs) {
            var iterator = seenNonces.entrySet().iterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                if (nowMs - entry.getValue() >= SIGNATURE_NONCE_WINDOW_MS) iterator.remove();
            }
        }

        // ------------------------------------------------------------- lifecycle

        void loadRendezvous() throws IOException {
            Path file = store.root.resolve("rendezvous.json");
            if (!Files.exists(file)) return;
            String text;
            try {
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException unreadable) {
                throw new RefuseStart("the rendezvous store could not be read: " + file);
            }
            Object parsed;
            try {
                parsed = Json.parse(text);
            } catch (RuntimeException corrupt) {
                // D121: never silently empty. Recreating a directory of claims
                // empty is a lesser failure than pretending nothing was there.
                throw new RefuseStart("the rendezvous store is corrupt; move it aside to start fresh: " + file);
            }
            if (!(parsed instanceof Map<?, ?> map)) {
                throw new RefuseStart("the rendezvous store is not a JSON object: " + file);
            }
            Object records = map.get("records");
            if (!(records instanceof List<?> list)) return;
            long nowMs = System.currentTimeMillis();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> document = (Map<String, Object>) raw;
                Rec record = Rec.parse(document);
                if (record == null || !record.isFresh(nowMs)) continue;
                book.put(record.nodeId, record);
            }
        }

        void persistRendezvous() {
            List<Object> records = new ArrayList<>();
            for (Rec record : book.values()) records.add(record.toJson());
            try {
                store.writeAtomic(store.root.resolve("rendezvous.json"),
                        Json.write(map("api", API, "records", records)));
            } catch (IOException failure) {
                // A failed write must not fail the request that succeeded in
                // memory; the next offer rewrites the whole document.
                if (Boolean.getBoolean("grom.relay.strict")) {
                    throw new RefuseStart("the rendezvous store could not be written");
                }
            }
        }

        void loadSignals() throws IOException {
            Path dir = store.root.resolve("signals");
            if (!Files.isDirectory(dir)) return;
            long nowMs = System.currentTimeMillis();
            try (var entries = Files.list(dir)) {
                for (Path file : entries.toList()) {
                    if (!file.getFileName().toString().endsWith(".json")) continue;
                    Object parsed;
                    try {
                        parsed = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                    } catch (Exception corrupt) {
                        // Signals live for five minutes; a damaged one is debris.
                        Files.deleteIfExists(file);
                        continue;
                    }
                    if (!(parsed instanceof Map<?, ?> map)) continue;
                    if (!(map.get("signals") instanceof List<?> list)) continue;
                    List<Entry> session = new ArrayList<>();
                    for (Object item : list) {
                        if (!(item instanceof Map<?, ?> raw)) continue;
                        @SuppressWarnings("unchecked")
                        Map<String, Object> document = (Map<String, Object>) raw;
                        Punch signal = Punch.parse(document);
                        if (signal == null || nowMs - signal.createdAtMs > SIGNAL_TTL_MS) continue;
                        long sequence = ((Number) document.getOrDefault("sequence", 0)).longValue();
                        session.add(new Entry(sequence, signal));
                        signalSequence.updateAndGet(current -> Math.max(current, sequence + 1));
                    }
                    if (!session.isEmpty()) {
                        signals.put(session.get(0).punch.sessionId, session);
                    }
                }
            }
        }

        void persistSignals(String sessionId) {
            List<Entry> session = signals.getOrDefault(sessionId, List.of());
            Path file = store.root.resolve("signals").resolve(sessionId + ".json");
            List<Object> encoded = new ArrayList<>();
            for (Entry entry : session) {
                Map<String, Object> document = new LinkedHashMap<>(entry.punch.toJson());
                document.put("sequence", entry.sequence);
                encoded.add(document);
            }
            try {
                store.writeAtomic(file, Json.write(map("api", API, "signals", encoded)));
            } catch (IOException ignored) {
                // Ephemeral by design; losing a signal costs a retry, not data.
            }
        }

        synchronized void pruneBook(long nowMs) {
            book.entrySet().removeIf(entry -> !entry.getValue().isFresh(nowMs));
        }

        synchronized void pruneSignals(long nowMs) {
            for (Map.Entry<String, List<Entry>> entry : new ArrayList<>(signals.entrySet())) {
                List<Entry> session = entry.getValue();
                session.removeIf(signal -> nowMs - signal.punch.createdAtMs > SIGNAL_TTL_MS);
                if (session.isEmpty()) {
                    signals.remove(entry.getKey());
                    try {
                        Files.deleteIfExists(store.root.resolve("signals")
                                .resolve(entry.getKey() + ".json"));
                    } catch (IOException ignored) {
                        // Debris is pruned on the next pass.
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------- wire types

    record Auth(String keyId, String error, int status, String message) {
        static Auth error(int status, String code, String message) {
            return new Auth(null, code, status, message);
        }
    }

    enum PutResult { ACCEPTED, DUPLICATE, FULL, EXPIRED, INVALID }

    record End(String host, int port, String kind) {

        String authority() {
            return kind.equals("ipv6") ? "[" + host + "]:" + port : host + ":" + port;
        }

        Map<String, Object> toJson() {
            return map("host", host, "port", port, "kind", kind);
        }

        static End parse(Object raw) {
            if (!(raw instanceof Map<?, ?> map)) return null;
            Object hostValue = map.get("host");
            Object portValue = map.get("port");
            Object kindValue = map.get("kind");
            if (!(hostValue instanceof String host)) return null;
            if (!(portValue instanceof Number portNumber)) return null;
            int port = portNumber.intValue();
            if (port < 1 || port > 65535) return null;
            host = host.trim();
            if (host.isEmpty() || host.length() > 253) return null;
            if (host.chars().anyMatch(Character::isISOControl)) return null;
            String kind = kindValue instanceof String text
                    ? text.toLowerCase(Locale.ROOT)
                    : (host.contains(":") ? "ipv6" : (IPV4.matcher(host).matches() ? "ipv4" : "hostname"));
            switch (kind) {
                case "ipv4" -> {
                    Matcher matcher = IPV4.matcher(host);
                    if (!matcher.matches()) return null;
                    for (int i = 1; i <= 4; i++) {
                        int octet = Integer.parseInt(matcher.group(i));
                        if (octet > 255) return null;
                    }
                }
                case "ipv6" -> {
                    if (!IPV6.matcher(host).matches() || host.chars().filter(c -> c == ':').count() < 2) {
                        return null;
                    }
                }
                case "hostname" -> {
                    if (host.contains(":")) return null;
                    if (!validHostname(host)) return null;
                }
                default -> {
                    return null;
                }
            }
            return new End(host.toLowerCase(Locale.ROOT), port, kind);
        }
    }

    static final class Rec {
        final String nodeId;
        final String publicKey;
        final List<End> endpoints;
        final long issuedAtMs;
        final long expiresAtMs;
        final long sequence;
        final String signature;

        Rec(String nodeId, String publicKey, List<End> endpoints, long issuedAtMs,
            long expiresAtMs, long sequence, String signature) {
            this.nodeId = nodeId;
            this.publicKey = publicKey;
            this.endpoints = endpoints;
            this.issuedAtMs = issuedAtMs;
            this.expiresAtMs = expiresAtMs;
            this.sequence = sequence;
            this.signature = signature;
        }

        boolean isFresh(long nowMs) {
            return nowMs >= issuedAtMs && nowMs <= expiresAtMs;
        }

        String canonical() {
            StringBuilder out = new StringBuilder();
            out.append("grom-rendezvous/1\n");
            out.append(nodeId).append('\n');
            out.append(publicKey).append('\n');
            out.append(issuedAtMs).append('\n');
            out.append(expiresAtMs).append('\n');
            out.append(sequence).append('\n');
            for (int i = 0; i < endpoints.size(); i++) {
                if (i > 0) out.append(',');
                out.append(endpoints.get(i).authority());
            }
            out.append('\n');
            return out.toString();
        }

        boolean verify(long nowMs) {
            if (nodeId == null || !NODE_ID.matcher(nodeId).matches()) return false;
            if (publicKey == null || !PUBLIC_KEY_HEX.matcher(publicKey).matches()) return false;
            if (issuedAtMs < 0 || expiresAtMs <= issuedAtMs) return false;
            if (expiresAtMs - issuedAtMs > RECORD_MAX_TTL_MS) return false;
            if (sequence < 1) return false;
            if (endpoints.isEmpty() || endpoints.size() > MAX_ENDPOINTS) return false;
            List<String> authorities = new ArrayList<>();
            for (End endpoint : endpoints) authorities.add(endpoint.authority());
            if (authorities.size() != Set.copyOf(authorities).size()) return false;
            if (!isFresh(nowMs)) return false;
            if (!publicKeyId(publicKey).equals(nodeId)) return false;
            return GromRelay.verify(publicKey, canonical(), signature);
        }

        Map<String, Object> toJson() {
            List<Object> encoded = new ArrayList<>();
            for (End endpoint : endpoints) encoded.add(endpoint.toJson());
            return map(
                    "nodeId", nodeId,
                    "publicKey", publicKey,
                    "endpoints", encoded,
                    "issuedAtMs", issuedAtMs,
                    "expiresAtMs", expiresAtMs,
                    "sequence", sequence,
                    "signature", signature);
        }

        static Rec parse(Map<String, Object> body) {
            Object nodeId = body.get("nodeId");
            Object publicKey = body.get("publicKey");
            Object issuedAt = body.get("issuedAtMs");
            Object expiresAt = body.get("expiresAtMs");
            Object sequence = body.get("sequence");
            Object signature = body.get("signature");
            Object rawEndpoints = body.get("endpoints");
            if (!(nodeId instanceof String) || !(publicKey instanceof String)
                    || !(issuedAt instanceof Number) || !(expiresAt instanceof Number)
                    || !(sequence instanceof Number) || !(signature instanceof String)
                    || !(rawEndpoints instanceof List<?> list)) {
                return null;
            }
            if (list.isEmpty() || list.size() > MAX_ENDPOINTS) return null;
            List<End> endpoints = new ArrayList<>();
            for (Object raw : list) {
                End endpoint = End.parse(raw);
                if (endpoint == null) return null;
                endpoints.add(endpoint);
            }
            return new Rec((String) nodeId, (String) publicKey, endpoints,
                    ((Number) issuedAt).longValue(), ((Number) expiresAt).longValue(),
                    ((Number) sequence).longValue(), (String) signature);
        }
    }

    /** One stored signal and the sequence the relay assigned it. */
    static final class Entry {
        final long sequence;
        final Punch punch;

        Entry(long sequence, Punch punch) {
            this.sequence = sequence;
            this.punch = punch;
        }
    }

    static final class Punch {
        final String nodeId;
        final String publicKey;
        final String sessionId;
        final String kind;
        final End endpoint;
        final End observed;
        final long createdAtMs;
        final String signature;

        Punch(String nodeId, String publicKey, String sessionId, String kind,
              End endpoint, End observed, long createdAtMs, String signature) {
            this.nodeId = nodeId;
            this.publicKey = publicKey;
            this.sessionId = sessionId;
            this.kind = kind;
            this.endpoint = endpoint;
            this.observed = observed;
            this.createdAtMs = createdAtMs;
            this.signature = signature;
        }

        String canonical() {
            StringBuilder out = new StringBuilder();
            out.append("grom-punch/1\n");
            out.append(nodeId).append('\n');
            out.append(publicKey).append('\n');
            out.append(sessionId).append('\n');
            out.append(kind).append('\n');
            out.append(endpoint == null ? "none" : endpoint.authority()).append('\n');
            out.append(createdAtMs).append('\n');
            return out.toString();
        }

        boolean verify(long nowMs) {
            if (nodeId == null || !NODE_ID.matcher(nodeId).matches()) return false;
            if (publicKey == null || !PUBLIC_KEY_HEX.matcher(publicKey).matches()) return false;
            if (sessionId == null || !SESSION_ID.matcher(sessionId).matches()) return false;
            if (createdAtMs < 0) return false;
            if (Math.abs(nowMs - createdAtMs) > SIGNAL_WINDOW_MS) return false;
            if (!publicKeyId(publicKey).equals(nodeId)) return false;
            return GromRelay.verify(publicKey, canonical(), signature);
        }

        static Punch parse(Map<String, Object> body) {
            Object nodeId = body.get("nodeId");
            Object publicKey = body.get("publicKey");
            Object sessionId = body.get("sessionId");
            Object kind = body.get("kind");
            Object createdAt = body.get("createdAtMs");
            Object signature = body.get("signature");
            if (!(nodeId instanceof String nodeIdText)) return null;
            if (!(publicKey instanceof String publicKeyText)) return null;
            if (!(sessionId instanceof String sessionIdText)) return null;
            if (!(kind instanceof String kindText)) return null;
            if (!(createdAt instanceof Number created)) return null;
            if (!(signature instanceof String signatureText)) return null;
            End endpoint = body.get("endpoint") == null ? null : End.parse(body.get("endpoint"));
            if (body.get("endpoint") != null && endpoint == null) return null;
            End observed = body.get("observed") == null ? null : End.parse(body.get("observed"));
            if (body.get("observed") != null && observed == null) return null;
            return new Punch(nodeIdText, publicKeyText, sessionIdText,
                    kindText.toLowerCase(Locale.ROOT), endpoint, observed,
                    created.longValue(), signatureText);
        }

        Map<String, Object> toJson() {
            return map(
                    "nodeId", nodeId,
                    "publicKey", publicKey,
                    "sessionId", sessionId,
                    "kind", kind,
                    "endpoint", endpoint == null ? null : endpoint.toJson(),
                    "observed", observed == null ? null : observed.toJson(),
                    "createdAtMs", createdAtMs,
                    "signature", signature);
        }
    }

    static Set<String> acceptsAfter(String previous) {
        if (previous == null) return Set.of("offer");
        return switch (previous) {
            case "offer" -> Set.of("answer");
            case "answer" -> Set.of("confirm");
            default -> Set.of();
        };
    }

    static final class Envelope {
        final String id;
        final String senderNodeId;
        final String recipientNodeId;
        final String ciphertext;
        final String nonce;
        final long createdAtMs;
        final long expiresAtMs;

        Envelope(String id, String senderNodeId, String recipientNodeId, String ciphertext,
                 String nonce, long createdAtMs, long expiresAtMs) {
            this.id = id;
            this.senderNodeId = senderNodeId;
            this.recipientNodeId = recipientNodeId;
            this.ciphertext = ciphertext;
            this.nonce = nonce;
            this.createdAtMs = createdAtMs;
            this.expiresAtMs = expiresAtMs;
        }

        boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }

        int sizeBytes() {
            return ciphertext.length() + nonce.length() + 96;
        }

        Map<String, Object> toJson() {
            return map(
                    "id", id,
                    "senderNodeId", senderNodeId,
                    "recipientNodeId", recipientNodeId,
                    "ciphertext", ciphertext,
                    "nonce", nonce,
                    "createdAtMs", createdAtMs,
                    "expiresAtMs", expiresAtMs);
        }

        static Envelope parse(Map<String, Object> body) {
            for (Object key : body.keySet()) {
                if (key instanceof String text && PLAINTEXT_KEYS.contains(text.toLowerCase(Locale.ROOT))) {
                    return null;
                }
            }
            Object id = body.get("id");
            Object sender = body.get("senderNodeId");
            Object recipient = body.get("recipientNodeId");
            Object ciphertext = body.get("ciphertext");
            Object nonce = body.get("nonce");
            Object createdAt = body.get("createdAtMs");
            Object expiresAt = body.get("expiresAtMs");
            if (!(id instanceof String idText) || !ENVELOPE_ID.matcher(idText).matches()) return null;
            if (!(sender instanceof String senderText) || !NODE_ID.matcher(senderText).matches()) return null;
            if (!(recipient instanceof String recipientText) || !NODE_ID.matcher(recipientText).matches()) {
                return null;
            }
            if (senderText.equals(recipientText)) return null;
            if (!(ciphertext instanceof String cipherText)) return null;
            if (!(nonce instanceof String nonceText)) return null;
            if (!(createdAt instanceof Number created) || !(expiresAt instanceof Number expires)) return null;
            long createdMs = created.longValue();
            long expiresMs = expires.longValue();
            if (createdMs < 0 || expiresMs <= createdMs) return null;
            if (expiresMs - createdMs > ENVELOPE_MAX_TTL_MS) return null;
            byte[] payload = decodeBase64(cipherText);
            if (payload == null || payload.length == 0 || payload.length > MAX_CIPHERTEXT_BYTES) return null;
            byte[] iv = decodeBase64(nonceText);
            if (iv == null || iv.length < MIN_NONCE_BYTES || iv.length > MAX_NONCE_BYTES) return null;
            return new Envelope(idText, senderText, recipientText, cipherText, nonceText, createdMs, expiresMs);
        }
    }

    static final class Store {
        final Path root;

        Store(Path root) throws IOException {
            this.root = root;
            Files.createDirectories(root);
            Files.createDirectories(root.resolve("signals"));
            Files.createDirectories(root.resolve("mailbox"));
        }

        PutResult putEnvelope(Envelope envelope, long nowMs) {
            Path directory = root.resolve("mailbox").resolve(envelope.recipientNodeId);
            Path target = directory.resolve(envelope.id + ".json");
            if (Files.exists(target)) return PutResult.DUPLICATE;
            try {
                Files.createDirectories(directory);
            } catch (IOException cannotCreate) {
                return PutResult.INVALID;
            }
            List<Envelope> current = listEnvelopes(envelope.recipientNodeId, nowMs);
            if (current.size() >= MAX_MESSAGES_PER_RECIPIENT) return PutResult.FULL;
            long bytes = 0;
            for (Envelope existing : current) bytes += existing.sizeBytes();
            if (bytes + envelope.sizeBytes() > MAX_BYTES_PER_RECIPIENT) return PutResult.FULL;
            try {
                writeAtomic(target, Json.write(envelope.toJson()));
                return PutResult.ACCEPTED;
            } catch (IOException failure) {
                return PutResult.INVALID;
            }
        }

        List<Envelope> listEnvelopes(String recipientNodeId, long nowMs) {
            Path directory = root.resolve("mailbox").resolve(recipientNodeId);
            if (!Files.isDirectory(directory)) return List.of();
            List<Envelope> envelopes = new ArrayList<>();
            try (var entries = Files.list(directory)) {
                for (Path file : entries.toList()) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".json")) continue;
                    Object parsed;
                    try {
                        parsed = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                    } catch (Exception corrupt) {
                        continue;
                    }
                    if (!(parsed instanceof Map<?, ?> raw)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> document = (Map<String, Object>) raw;
                    Envelope envelope = Envelope.parse(document);
                    // The directory is the authority for the recipient, so a
                    // document cannot be filed under the wrong peer by editing it.
                    if (envelope == null || !envelope.recipientNodeId.equals(recipientNodeId)) continue;
                    if (envelope.isExpired(nowMs)) {
                        try {
                            Files.deleteIfExists(file);
                        } catch (IOException ignored) {
                            // Pruned on the next read.
                        }
                        continue;
                    }
                    envelopes.add(envelope);
                }
            } catch (IOException unreadable) {
                return List.of();
            }
            envelopes.sort((left, right) -> {
                int byTime = Long.compare(left.createdAtMs, right.createdAtMs);
                return byTime != 0 ? byTime : left.id.compareTo(right.id);
            });
            return envelopes;
        }

        boolean deleteEnvelope(String recipientNodeId, String id) {
            Path directory = root.resolve("mailbox").resolve(recipientNodeId);
            try {
                boolean deleted = Files.deleteIfExists(directory.resolve(id + ".json"));
                if (deleted) {
                    try (var entries = Files.list(directory)) {
                        if (entries.findAny().isEmpty()) Files.deleteIfExists(directory);
                    } catch (IOException ignored) {
                        // An empty directory is noise, not an error.
                    }
                }
                return deleted;
            } catch (IOException failure) {
                return false;
            }
        }

        void writeAtomic(Path target, String text) throws IOException {
            Files.createDirectories(target.getParent());
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            restrict(temp);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        static void restrict(Path file) {
            try {
                Files.setPosixFilePermissions(file, Set.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (Exception ignored) {
                // A filesystem without POSIX modes is the caller's environment.
            }
        }
    }

    // ------------------------------------------------------------------ crypto

    static String canonical(String method, String path, String body, String timestamp, String nonce) {
        return "grom-ed25519-v1\n"
                + method.toUpperCase(Locale.ROOT) + "\n"
                + path + "\n"
                + timestamp + "\n"
                + nonce + "\n"
                + sha256Hex(body.getBytes(StandardCharsets.UTF_8));
    }

    static String publicKeyId(String publicKeyHex) {
        byte[] raw = hexDecode(publicKeyHex);
        if (raw == null || raw.length != 32) return "";
        return hex(sha256(raw), 8);
    }

    static boolean verify(String publicKeyHex, String message, String signatureBase64) {
        byte[] raw = hexDecode(publicKeyHex);
        if (raw == null || raw.length != 32) return false;
        byte[] signature = decodeBase64(signatureBase64);
        if (signature == null || signature.length != 64) return false;
        try {
            PublicKey key = rawPublicKey(raw);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(message.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(signature);
        } catch (Exception invalid) {
            return false;
        }
    }

    static PublicKey rawPublicKey(byte[] raw) throws Exception {
        // Ed25519 SubjectPublicKeyInfo is a fixed 12-byte prefix + the raw key.
        byte[] prefix = hexDecode("302a300506032b6570032100");
        byte[] encoded = new byte[prefix.length + raw.length];
        System.arraycopy(prefix, 0, encoded, 0, prefix.length);
        System.arraycopy(raw, 0, encoded, prefix.length, raw.length);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
    }

    static byte[] rawPublicKey(PublicKey key) {
        byte[] encoded = key.getEncoded();
        byte[] raw = new byte[32];
        System.arraycopy(encoded, encoded.length - 32, raw, 0, 32);
        return raw;
    }

    static String hex(byte[] bytes, int count) {
        StringBuilder out = new StringBuilder(count * 2);
        for (int i = 0; i < count && i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out.append(Character.forDigit(value >>> 4, 16))
                    .append(Character.forDigit(value & 0x0f, 16));
        }
        return out.toString();
    }

    static String hex(byte[] bytes) {
        return hex(bytes, bytes.length);
    }

    static byte[] hexDecode(String text) {
        if (text == null || text.length() % 2 != 0) return null;
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(text.charAt(i * 2), 16);
            int lo = Character.digit(text.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static String sha256Hex(byte[] bytes) {
        return hex(sha256(bytes));
    }

    static byte[] decodeBase64(String value) {
        if (value == null || value.isEmpty() || value.length() > 4096) return null;
        for (Base64.Decoder decoder : List.of(Base64.getDecoder(), Base64.getUrlDecoder())) {
            try {
                return decoder.decode(value);
            } catch (IllegalArgumentException ignored) {
                // Try the other alphabet.
            }
        }
        return null;
    }

    static boolean validHostname(String host) {
        if (host.isEmpty() || host.length() > 253) return false;
        String trimmed = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (trimmed.isEmpty()) return false;
        for (String label : trimmed.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) return false;
            if (!HOST_LABEL.matcher(label.toLowerCase(Locale.ROOT)).matches()) return false;
        }
        return true;
    }

    // -------------------------------------------------------------- http utils

    static final class PayloadTooLarge extends RuntimeException {
    }

    static byte[] readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > MAX_BODY_BYTES) throw new PayloadTooLarge();
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    static String header(HttpExchange exchange, String name) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null ? null : value.trim();
    }

    static String query(URI uri, String key) {
        String raw = uri.getRawQuery();
        if (raw == null) return null;
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            String name = equals < 0 ? pair : pair.substring(0, equals);
            if (name.equals(key)) {
                return equals < 0 ? "" : pair.substring(equals + 1);
            }
        }
        return null;
    }

    static int methodNotAllowed(HttpExchange exchange) throws IOException {
        return sendError(exchange, 405, "METHOD_NOT_ALLOWED", "this route accepts a different method");
    }

    static int sendError(HttpExchange exchange, int status, String code, String message)
            throws IOException {
        return send(exchange, status, map(
                "ok", false,
                "error", map("code", code, "message", message)));
    }

    static int send(HttpExchange exchange, int status, Map<String, Object> document) throws IOException {
        byte[] bytes = Json.write(document).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return status;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            Object parsed = Json.parse(body);
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            out.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return out;
    }

    // -------------------------------------------------------------- self-test

    /**
     * A protocol self-test that starts a real server on an ephemeral loopback
     * port and drives it over HTTP. It is the gate `tools/test-relay` runs, so a
     * change that breaks the wire format fails here before it fails on a phone.
     */
    static final class SelfTest {

        static int run() throws Exception {
            Path store = Files.createTempDirectory("grom-relay-selftest");
            int checks = 0;
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            Relay relay = new Relay(store);
            server.createContext(BASE, exchange -> relay.handle(exchange, false));
            server.setExecutor(null);
            server.start();
            int port = server.getAddress().getPort();
            String base = "http://127.0.0.1:" + port;
            try {
                checks += runChecks(base, relay, store);
            } finally {
                server.stop(0);
                deleteTree(store);
            }
            System.out.println("relay self-test: OK (" + checks + " checks)");
            return 0;
        }

        static int runChecks(String base, Relay relay, Path store) throws Exception {
            int checks = 0;

            // A health answer that names the service and no counters.
            Resp health = get(base + HEALTH);
            check("health answers 200", health.status == 200);
            check("health names the service", health.body.contains("\"service\":\"grom-relay\""));
            checks += 2;

            // A real identity, exactly as a phone would hold it.
            KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
            KeyPair identity = generator.generateKeyPair();
            String publicKeyHex = hex(rawPublicKey(identity.getPublic()));
            String nodeId = publicKeyId(publicKeyHex);
            check("a node id is a hash of the key", NODE_ID.matcher(nodeId).matches() && nodeId.length() == 16);
            checks++;

            long nowMs = System.currentTimeMillis();
            Rec record = signedRecord(identity, publicKeyHex, nodeId, nowMs, 7L);
            Resp publish = post(base + RENDEZVOUS, Json.write(record.toJson()), null);
            check("a signed record is accepted", publish.status == 200
                    && publish.body.contains("\"offer\":\"accepted_new\""));
            checks++;

            Resp lookup = get(base + RENDEZVOUS + "/" + nodeId);
            check("the record can be looked up", lookup.status == 200
                    && lookup.body.contains("\"nodeId\":\"" + nodeId + "\""));
            checks++;

            Resp older = post(base + RENDEZVOUS, Json.write(signedRecord(identity, publicKeyHex, nodeId, nowMs, 6L).toJson()), null);
            check("an older sequence is refused", older.status == 409
                    && older.body.contains("REJECTED_STALE"));
            checks++;

            Rec tampered = signedRecord(identity, publicKeyHex, nodeId, nowMs, 8L);
            Map<String, Object> tamperedJson = new LinkedHashMap<>(tampered.toJson());
            tamperedJson.put("endpoints", List.of(map("host", "203.0.113.99", "port", 47002, "kind", "ipv4")));
            Resp badSignature = post(base + RENDEZVOUS, Json.write(tamperedJson), null);
            check("a tampered record is refused", badSignature.status == 400
                    && badSignature.body.contains("INVALID_RECORD"));
            checks++;

            Resp unknown = get(base + RENDEZVOUS + "/0000000000000000");
            check("an unknown node is 404", unknown.status == 404);
            checks++;

            // Punch signalling: OFFER, ANSWER, CONFIRM, then nothing.
            KeyPair initiator = generator.generateKeyPair();
            KeyPair responder = generator.generateKeyPair();
            String initiatorId = publicKeyId(hex(rawPublicKey(initiator.getPublic())));
            String responderId = publicKeyId(hex(rawPublicKey(responder.getPublic())));
            String sessionId = "a".repeat(64);
            String initiatorKey = hex(rawPublicKey(initiator.getPublic()));
            String responderKey = hex(rawPublicKey(responder.getPublic()));

            Resp offer = post(base + SIGNAL,
                    Json.write(punch(initiator, initiatorKey, initiatorId, sessionId, "offer", nowMs).toJson()), null);
            check("an offer is accepted", offer.status == 200);
            checks++;
            Resp answer = post(base + SIGNAL,
                    Json.write(punch(responder, responderKey, responderId, sessionId, "answer", nowMs).toJson()), null);
            check("an answer follows an offer", answer.status == 200);
            checks++;
            Resp confirm = post(base + SIGNAL,
                    Json.write(punch(initiator, initiatorKey, initiatorId, sessionId, "confirm", nowMs).toJson()), null);
            check("a confirm follows an answer", confirm.status == 200);
            checks++;
            Resp outOfOrder = post(base + SIGNAL,
                    Json.write(punch(initiator, initiatorKey, initiatorId, sessionId, "offer", nowMs).toJson()), null);
            check("a second offer is out of order", outOfOrder.status == 409
                    && outOfOrder.body.contains("SIGNAL_OUT_OF_ORDER"));
            checks++;
            Resp pulled = get(base + SIGNAL + "/" + sessionId + "?after=1");
            check("signals after a sequence are returned", pulled.status == 200
                    && pulled.body.contains("\"kind\":\"answer\"")
                    && pulled.body.contains("\"kind\":\"confirm\""));
            checks++;

            // Mailbox: no header is no entry.
            Envelope envelope = envelope("c".repeat(48), initiatorId, responderId, nowMs);
            Resp noAuth = post(base + MAILBOX, Json.write(envelope.toJson()), null);
            check("an unsigned mailbox put is refused", noAuth.status == 401
                    && noAuth.body.contains("UNAUTHORIZED"));
            checks++;

            Map<String, String> senderAuth = authHeaders(initiator, initiatorKey, initiatorId,
                    "POST", MAILBOX, Json.write(envelope.toJson()), nowMs);
            Resp stored = post(base + MAILBOX, Json.write(envelope.toJson()), senderAuth);
            check("a signed envelope is stored", stored.status == 200
                    && stored.body.contains("\"stored\":true"));
            checks++;

            Map<String, String> senderAuthAgain = authHeaders(initiator, initiatorKey, initiatorId,
                    "POST", MAILBOX, Json.write(envelope.toJson()), nowMs);
            Resp duplicate = post(base + MAILBOX, Json.write(envelope.toJson()), senderAuthAgain);
            check("a duplicate envelope is idempotent", duplicate.status == 200
                    && duplicate.body.contains("\"duplicate\":true"));
            checks++;

            Map<String, String> recipientAuth = authHeaders(responder, responderKey, responderId,
                    "GET", MAILBOX + "/" + responderId, "", nowMs);
            Resp inbox = get(base + MAILBOX + "/" + responderId, recipientAuth);
            check("the recipient reads its inbox", inbox.status == 200
                    && inbox.body.contains("\"ciphertext\""));
            checks++;

            Map<String, String> otherAuth = authHeaders(initiator, initiatorKey, initiatorId,
                    "GET", MAILBOX + "/" + responderId, "", nowMs);
            Resp stolen = get(base + MAILBOX + "/" + responderId, otherAuth);
            check("another node cannot read that inbox", stolen.status == 403
                    && stolen.body.contains("NODE_MISMATCH"));
            checks++;

            Map<String, String> deleteAuth = authHeaders(responder, responderKey, responderId,
                    "DELETE", MAILBOX + "/" + responderId + "/" + envelope.id, "", nowMs);
            Resp deleted = delete(base + MAILBOX + "/" + responderId + "/" + envelope.id, deleteAuth);
            check("the recipient deletes after delivery", deleted.status == 200
                    && deleted.body.contains("\"deleted\":true"));
            checks++;

            Map<String, String> recipientAuthAgain = authHeaders(responder, responderKey, responderId,
                    "GET", MAILBOX + "/" + responderId, "", nowMs);
            Resp emptyInbox = get(base + MAILBOX + "/" + responderId, recipientAuthAgain);
            check("the deleted message is gone", emptyInbox.status == 200
                    && emptyInbox.body.contains("\"envelopes\":[]"));
            checks++;

            // A plaintext field is refused by shape.
            Map<String, Object> plaintext = new LinkedHashMap<>(envelope.toJson());
            plaintext.put("text", "hello");
            Resp plaintextPut = post(base + MAILBOX, Json.write(plaintext), senderAuth);
            check("a plaintext field is refused", plaintextPut.status == 400
                    && plaintextPut.body.contains("INVALID_ENVELOPE"));
            checks++;

            // A nonce is accepted once and refused on the second use.
            Map<String, String> replayAuth = authHeaders(responder, responderKey, responderId,
                    "GET", MAILBOX + "/" + responderId, "", nowMs);
            Resp firstUse = get(base + MAILBOX + "/" + responderId, replayAuth);
            check("a fresh signed read succeeds", firstUse.status == 200);
            Resp replay = get(base + MAILBOX + "/" + responderId, replayAuth);
            check("a replayed nonce is refused", replay.status == 401
                    && replay.body.contains("SIGNATURE_REPLAYED"));
            checks += 2;

            // A stale timestamp is refused.
            Map<String, String> staleAuth = authHeaders(responder, responderKey, responderId,
                    "GET", MAILBOX + "/" + responderId, "", nowMs - 3600_000);
            Resp stale = get(base + MAILBOX + "/" + responderId, staleAuth);
            check("a stale timestamp is refused", stale.status == 401
                    && stale.body.contains("SIGNATURE_STALE"));
            checks++;

            // An oversized body is refused before it is parsed.
            String oversize = "{\"id\":\"" + "d".repeat(200) + "\",\"pad\":\"" + "x".repeat(MAX_BODY_BYTES) + "\"}";
            Resp tooLarge = post(base + MAILBOX, oversize, senderAuth);
            check("an oversized body is refused", tooLarge.status == 413);
            checks++;

            // A record survives a restart of the node on the same store.
            Relay restarted = new Relay(store);
            check("a record survives a restart", restarted.book.containsKey(nodeId));
            checks++;

            // A damaged store refuses to start instead of serving empty (D121).
            Path damaged = Files.createTempDirectory("grom-relay-damaged");
            Files.writeString(damaged.resolve("rendezvous.json"), "{not json");
            boolean refused = false;
            try {
                new Relay(damaged);
            } catch (RefuseStart expected) {
                refused = true;
            }
            check("a corrupt store refuses to start", refused);
            checks++;
            deleteTree(damaged);

            return checks;
        }

        static void check(String name, boolean ok) {
            if (!ok) throw new AssertionError("self-test failed: " + name);
            System.out.println("  ok  " + name);
        }

        static Rec signedRecord(KeyPair identity, String publicKeyHex, String nodeId,
                                long nowMs, long sequence) throws Exception {
            List<End> endpoints = List.of(
                    new End("203.0.113.7", 47002, "ipv4"),
                    new End("2001:db8::1", 443, "ipv6"));
            Rec unsigned = new Rec(nodeId, publicKeyHex, endpoints, nowMs, nowMs + 600_000, sequence, "");
            byte[] signature = sign(identity, unsigned.canonical());
            return new Rec(nodeId, publicKeyHex, endpoints, nowMs, nowMs + 600_000, sequence,
                    Base64.getEncoder().encodeToString(signature));
        }

        static Punch punch(KeyPair identity, String publicKeyHex, String nodeId,
                           String sessionId, String kind, long nowMs) throws Exception {
            Punch unsigned = new Punch(nodeId, publicKeyHex, sessionId, kind, null, null, nowMs, "");
            byte[] signature = sign(identity, unsigned.canonical());
            return new Punch(nodeId, publicKeyHex, sessionId, kind, null, null, nowMs,
                    Base64.getEncoder().encodeToString(signature));
        }

        static Envelope envelope(String id, String sender, String recipient, long nowMs) {
            byte[] ciphertext = new byte[64];
            RANDOM.nextBytes(ciphertext);
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            return new Envelope(id, sender, recipient,
                    Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),
                    nowMs, nowMs + 600_000);
        }

        static Map<String, String> authHeaders(KeyPair identity, String publicKeyHex, String nodeId,
                                               String method, String path, String body, long nowMs)
                throws Exception {
            String timestamp = Long.toString(nowMs / 1000);
            byte[] nonceBytes = new byte[16];
            RANDOM.nextBytes(nonceBytes);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
            String canonical = canonical(method, path, body, timestamp, nonce);
            byte[] signature = sign(identity, canonical);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("x-grom-key", nodeId);
            headers.put("x-grom-public-key", publicKeyHex);
            headers.put("x-grom-timestamp", timestamp);
            headers.put("x-grom-nonce", nonce);
            headers.put("x-grom-signature", Base64.getEncoder().encodeToString(signature));
            headers.put("Content-Type", "application/json; charset=utf-8");
            return headers;
        }

        static byte[] sign(KeyPair identity, String message) throws Exception {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(identity.getPrivate());
            signer.update(message.getBytes(StandardCharsets.UTF_8));
            return signer.sign();
        }

        record Resp(int status, String body) {
        }

        static Resp get(String url) throws Exception {
            return get(url, Map.of());
        }

        static Resp get(String url, Map<String, String> headers) throws Exception {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
            for (Map.Entry<String, String> header : headers.entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            return exchange(builder.build());
        }

        static Resp post(String url, String body, Map<String, String> headers) throws Exception {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (headers != null) {
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    builder.header(header.getKey(), header.getValue());
                }
            }
            return exchange(builder.build());
        }

        static Resp delete(String url, Map<String, String> headers) throws Exception {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).DELETE();
            for (Map.Entry<String, String> header : headers.entrySet()) {
                builder.header(header.getKey(), header.getValue());
            }
            return exchange(builder.build());
        }

        static Resp exchange(HttpRequest request) throws Exception {
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            return new Resp(response.statusCode(), response.body());
        }

        static void deleteTree(Path root) {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // A leftover temp directory is harmless.
                    }
                });
            } catch (IOException ignored) {
                // Same.
            }
        }
    }

    // -------------------------------------------------------------------- json

    /**
     * The same minimal RFC 8259 reader and writer the other single-file tools
     * carry (`tools/hub`, `tools/fleet`): no dependency, a bounded depth and an
     * input cap, so a hostile body cannot exhaust the stack.
     */
    static final class Json {

        static final int MAX_DEPTH = 32;

        static Object parse(String text) {
            Parser parser = new Parser(text);
            Object value = parser.value(0);
            parser.skipWhitespace();
            if (!parser.atEnd()) {
                throw new IllegalArgumentException("trailing characters at offset " + parser.index);
            }
            return value;
        }

        static String write(Object value) {
            StringBuilder out = new StringBuilder();
            writeValue(out, value, 0);
            return out.toString();
        }

        static void writeValue(StringBuilder out, Object value, int depth) {
            if (depth > MAX_DEPTH) throw new IllegalArgumentException("json is nested too deeply");
            if (value == null) {
                out.append("null");
            } else if (value instanceof String text) {
                writeString(out, text);
            } else if (value instanceof Boolean || value instanceof Number) {
                out.append(value);
            } else if (value instanceof Map<?, ?> map) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) out.append(',');
                    first = false;
                    writeString(out, String.valueOf(entry.getKey()));
                    out.append(':');
                    writeValue(out, entry.getValue(), depth + 1);
                }
                out.append('}');
            } else if (value instanceof Iterable<?> list) {
                out.append('[');
                boolean first = true;
                for (Object element : list) {
                    if (!first) out.append(',');
                    first = false;
                    writeValue(out, element, depth + 1);
                }
                out.append(']');
            } else {
                writeString(out, value.toString());
            }
        }

        static void writeString(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            out.append('"');
        }

        static final class Parser {
            final String text;
            int index;

            Parser(String text) {
                this.text = text;
            }

            boolean atEnd() {
                return index >= text.length();
            }

            void skipWhitespace() {
                while (index < text.length()) {
                    char c = text.charAt(index);
                    if (c == ' ' || c == '\t' || c == '\n' || c == '\r') index++;
                    else break;
                }
            }

            char peek() {
                if (index >= text.length()) throw error("unexpected end of input");
                return text.charAt(index);
            }

            RuntimeException error(String message) {
                return new IllegalArgumentException(message + " at offset " + index);
            }

            Object value(int depth) {
                if (depth > MAX_DEPTH) throw error("json is nested too deeply");
                skipWhitespace();
                if (atEnd()) throw error("unexpected end of input");
                char c = peek();
                return switch (c) {
                    case '{' -> object(depth);
                    case '[' -> array(depth);
                    case '"' -> string();
                    case 't' -> literal("true", Boolean.TRUE);
                    case 'f' -> literal("false", Boolean.FALSE);
                    case 'n' -> literal("null", null);
                    default -> number();
                };
            }

            Object literal(String word, Object value) {
                if (text.startsWith(word, index)) {
                    index += word.length();
                    return value;
                }
                throw error("invalid literal");
            }

            Map<String, Object> object(int depth) {
                Map<String, Object> map = new LinkedHashMap<>();
                index++;
                skipWhitespace();
                if (peek() == '}') {
                    index++;
                    return map;
                }
                while (true) {
                    skipWhitespace();
                    if (peek() != '"') throw error("expected a string key");
                    String key = string();
                    skipWhitespace();
                    if (peek() != ':') throw error("expected ':'");
                    index++;
                    map.put(key, value(depth + 1));
                    skipWhitespace();
                    if (peek() == ',') {
                        index++;
                        continue;
                    }
                    if (peek() == '}') {
                        index++;
                        return map;
                    }
                    throw error("expected ',' or '}'");
                }
            }

            List<Object> array(int depth) {
                List<Object> list = new ArrayList<>();
                index++;
                skipWhitespace();
                if (peek() == ']') {
                    index++;
                    return list;
                }
                while (true) {
                    list.add(value(depth + 1));
                    skipWhitespace();
                    if (peek() == ',') {
                        index++;
                        continue;
                    }
                    if (peek() == ']') {
                        index++;
                        return list;
                    }
                    throw error("expected ',' or ']'");
                }
            }

            String string() {
                index++;
                StringBuilder out = new StringBuilder();
                while (true) {
                    if (index >= text.length()) throw error("unterminated string");
                    char c = text.charAt(index++);
                    if (c == '"') return out.toString();
                    if (c != '\\') {
                        out.append(c);
                        continue;
                    }
                    if (index >= text.length()) throw error("unterminated escape");
                    char escape = text.charAt(index++);
                    switch (escape) {
                        case '"' -> out.append('"');
                        case '\\' -> out.append('\\');
                        case '/' -> out.append('/');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (index + 4 > text.length()) throw error("bad unicode escape");
                            out.append((char) Integer.parseInt(text.substring(index, index + 4), 16));
                            index += 4;
                        }
                        default -> throw error("bad escape");
                    }
                }
            }

            Object number() {
                int start = index;
                if (peek() == '-') index++;
                while (!atEnd() && "0123456789.eE+-".indexOf(text.charAt(index)) >= 0) index++;
                String slice = text.substring(start, index);
                try {
                    if (slice.contains(".") || slice.contains("e") || slice.contains("E")) {
                        return Double.parseDouble(slice);
                    }
                    return Long.parseLong(slice);
                } catch (NumberFormatException bad) {
                    throw error("invalid number");
                }
            }
        }
    }

    private GromRelay() {
    }
}
