package nok.core.tls;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import nok.core.BigInt;
import nok.core.Entropy;
import nok.core.Sha256;

/**
 * TLS 1.2 client handshake state machine and application-data path for exactly one
 * cipher suite, TLS_RSA_WITH_AES_128_CBC_SHA (0x00,0x2F).
 *
 * One suite, one version, no resumption, no renegotiation, no client certificates.
 * Everything this class does not implement it REJECTS rather than tolerates: a
 * ServerHello that selects anything else, a ServerKeyExchange, a CertificateRequest or
 * a post-handshake HelloRequest all end the connection. On a phone with a 2MB heap the
 * cost of a wrong branch is measured in unexplainable sync failures, so there are as
 * few branches as the protocol allows.
 *
 * Why static RSA, which the IETF now says MUST NOT be offered: it is the only key
 * exchange whose client side is one modular exponentiation with a small public
 * exponent. Ephemeral DH or ECDHE would need a full private-key modexp or curve
 * arithmetic, which the E71's KVM cannot do in an acceptable time. The honest cost is
 * that this connection has no forward secrecy: an attacker who records it and later
 * obtains GitHub's private key can decrypt it. That trade is documented in the plan and
 * is why the direct path is opt-in with the LAN bridge as the default.
 *
 * javax-free by construction: it takes java.io streams, so nok.sys.TlsSocket can hand
 * it a SocketConnection's streams on the device while the desktop suite hands it byte
 * arrays. This is also what makes an offline end-to-end handshake test possible.
 *
 * host must be a DNS name. It goes into the SNI extension verbatim and into the
 * certificate hostname check; an IP literal would be a spec violation in SNI and would
 * fail X509.hostMatches anyway.
 *
 * Threading: not thread-safe. One connection, one thread.
 */
public final class TlsClient {

    /** TLS 1.2. The only version this client will speak. */
    private static final int VER_HI = 3;
    private static final int VER_LO = 3;

    /** TLS_RSA_WITH_AES_128_CBC_SHA. */
    private static final int SUITE = 0x002f;
    /** TLS_EMPTY_RENEGOTIATION_INFO_SCSV: says "I have never renegotiated" without
     *  needing the renegotiation_info extension parser. */
    private static final int SCSV = 0x00ff;

    private static final int CT_CCS = 20;
    private static final int CT_ALERT = 21;
    private static final int CT_HANDSHAKE = 22;
    private static final int CT_APPDATA = 23;

    private static final int HS_CLIENT_HELLO = 1;
    private static final int HS_SERVER_HELLO = 2;
    private static final int HS_CERTIFICATE = 11;
    private static final int HS_SERVER_KEY_EXCHANGE = 12;
    private static final int HS_CERTIFICATE_REQUEST = 13;
    private static final int HS_SERVER_HELLO_DONE = 14;
    private static final int HS_CLIENT_KEY_EXCHANGE = 16;
    private static final int HS_FINISHED = 20;

    /** TLSCiphertext.fragment maximum, RFC 5246 6.2.3. Checked against the cleartext
     *  record header BEFORE the fragment is allocated, so a hostile length cannot make
     *  the client reserve a buffer it has no memory for. */
    private static final int MAX_FRAGMENT = 18432;
    /** TLSPlaintext.fragment maximum; write() splits at this, TlsRecord.seal enforces it. */
    private static final int MAX_PLAIN = 16384;
    /** Cap on one reassembled handshake message. The real GitHub Certificate message is
     *  about 5KB; 64KB leaves generous room while still bounding the heap a malicious
     *  server can make this client allocate before any authentication has happened. */
    private static final int MAX_HANDSHAKE_MSG = 65536;
    /** verify_data length for every TLS 1.2 cipher suite that does not say otherwise. */
    private static final int VERIFY_LEN = 12;

    /**
     * Millisecond tick-overs each Entropy.stir() on the handshake path is asked
     * to harvest.
     *
     * 64, not the old 4096, and the unit changed. The old argument was loop
     * ITERATIONS, and a measurement of that loop on a desktop JVM (~60,000
     * iterations per millisecond) found stir(4096) harvested nothing at all in
     * 17 of 20 calls and stir(1024) in 18 of 20 -- so on most handshakes the
     * "generous jitter harvest" before the ClientHello contributed a compile-
     * time constant XOR the wall clock. Only stir(1000000) harvested every
     * time, at ~16.45 samples. Entropy.stir now counts tick-overs, so 64 asks
     * for four times what that reliably-harvesting call delivered, and costs
     * ~64ms of wall clock (a tick is a millisecond) on any device, fast or
     * slow. Twice per handshake that is ~130ms against a connection that
     * already spends a network round trip and a 2048-bit modexp -- unmeasurable
     * to the user, and the one thing standing between this client and a
     * recoverable premaster if the pool ever comes up unseeded.
     */
    private static final int STIR_TICKS = 64;

    private final InputStream in;
    private final OutputStream out;
    private final String host;
    private final byte[] pinnedRootDer;

    private byte[] clientRandom;
    private byte[] serverRandom;
    /**
     * Set once sendClientHello's entropy gate has passed. Re-asserted immediately
     * before the premaster is drawn: the gate lives in sendClientHello because
     * failing there means nothing was ever put on the wire, but the value it
     * protects is drawn two methods later, and a future reordering that skipped
     * the gate would otherwise be silent.
     */
    private boolean entropyGateOk;
    private byte[] master;
    private TlsRecord rec;

    /** Every handshake-LAYER byte seen or sent, in order, for the Finished hashes.
     *  Record headers and ChangeCipherSpec are not handshake messages and are not in
     *  here; getting that wrong is invisible until the server rejects Finished. */
    private byte[] transcript = new byte[0];

    /** Plaintext handshake bytes read but not yet consumed. Handshake messages do not
     *  have to align with records in either direction: one record may carry several
     *  messages, and one message may span records. */
    private byte[] pending = new byte[0];
    private int pendingOff;

    /** Content type of the record readRecord() last returned. */
    private int lastType;
    /** True once ServerHello has fixed the version, after which record-layer versions
     *  other than 03 03 are a protocol error rather than a legacy client-hello quirk. */
    private boolean versionFixed;

    private boolean done;
    private boolean closed;
    private boolean sawCloseNotify;

    public TlsClient(InputStream netIn, OutputStream netOut, String host,
            byte[] pinnedRootDer) {
        if (netIn == null || netOut == null || host == null || pinnedRootDer == null) {
            throw new IllegalArgumentException("TlsClient: null constructor argument");
        }
        this.in = netIn;
        this.out = netOut;
        this.host = host;
        this.pinnedRootDer = pinnedRootDer;
    }

    // ---- handshake ---------------------------------------------------------

    /**
     * Runs the full flow: ClientHello, ServerHello/Certificate/ServerHelloDone, chain
     * verification against the pinned root, ClientKeyExchange, ChangeCipherSpec, both
     * Finished messages. Returns only when the connection is authenticated, encrypted
     * and both sides have proved they derived the same master secret.
     */
    public void handshake() throws IOException {
        if (done || closed) {
            throw new TlsException("TLS: handshake already run");
        }
        sendClientHello();
        readServerHello();
        byte[][] chain = readCertificate();
        readServerHelloDone();

        // Fail here, before a single secret is derived: everything after this point
        // encrypts to whoever sent that chain.
        if (!X509.verifyChain(chain, pinnedRootDer, host, System.currentTimeMillis())) {
            throw new TlsException("TLS: certificate chain not trusted for " + host);
        }

        byte[] preMaster = sendClientKeyExchange(chain[0]);
        deriveKeys(preMaster);
        sendChangeCipherSpec();
        sendFinished();
        readServerFinished();
        done = true;

        // A successful handshake is the point in this app's life where the most real
        // entropy has just been gathered: two jitter harvests, the network round-trip
        // timings, and whatever the user typed before the sync fired. Roll the stored
        // seed forward so the NEXT launch inherits it. Doing it only at startup, as
        // the first fix did, threw all of that away -- destroyApp() is not called when
        // the user quits via notifyDestroyed and a battery pull never calls anything,
        // so the run-to-run chain grew by exactly one startup stir per launch.
        //
        // Once per successful handshake, not per record or per request: on this app
        // the write is a whole-table RMS rewrite. Entropy.persistSeed swallows any
        // storage failure, so a full flash cannot fail a handshake that has already
        // completed.
        Entropy.persistSeed();
    }

    private void sendClientHello() throws IOException {
        // EVERY deliberate entropy harvest for this whole handshake happens here,
        // before a single byte reaches the wire. That ordering is the fix for a
        // demonstrated break, and it is worth being precise about why, because the
        // obvious placement -- harvest again just before the premaster, where the
        // secret is -- is the one that fails.
        //
        // The 28 bytes below go out in the clear, so for any GUESSED pool state an
        // attacker can compute them and compare: they are a 224-bit offline check
        // on the pool at this instant. Anything already in the pool when they are
        // drawn is therefore confirmable on its own, without touching anything
        // added later. When the harvest was split -- some before the hello, some
        // before the premaster -- that check let the attacker solve the two halves
        // INDEPENDENTLY, paying 2^a + 2^b instead of 2^(a+b). The second audit ran
        // exactly this against the production call order and dropped a 2^32 joint
        // space in 61,880 guesses, recovering the premaster in 553ms.
        //
        // Moving the whole harvest in front of the publication restores the
        // product: the same 224-bit oracle now costs the attacker the entire
        // harvest at once, because there is no later instalment left to search
        // separately. Two stirs rather than one because the budget was always two
        // stirs' worth (~130ms) and splitting it lets the gate below require both
        // to have measured jitter, which one long stir could not distinguish from
        // one lucky stretch.
        Entropy.feed(System.currentTimeMillis());
        int gaps1 = Entropy.stirJitter(STIR_TICKS);
        Entropy.feed(System.currentTimeMillis());
        int gaps2 = Entropy.stirJitter(STIR_TICKS);

        // Fail closed, and fail BEFORE the hello rather than before the premaster:
        // by the time the premaster is drawn the 28 bytes are already published and
        // have already committed the pool, so the last point at which refusing
        // costs the attacker nothing is here.
        //
        // The condition measures jitter (distinct gaps between tick-overs), not
        // tick COUNT. The count answers "did the clock change value", which on a
        // device where one loop iteration takes >= 1ms is trivially yes with a spin
        // trace of 1,2,3,...,N and zero unpredictability absorbed -- the old guard
        // passed that regime with a full harvest. BOTH stirs must clear the bar,
        // not either: one is a sample of one.
        //
        // And Entropy.isSeeded() now means "a plausible device secret is in the
        // pool" rather than "seed() was called with something non-empty", which is
        // what made the old guard unreachable from the second launch onward.
        //
        // Reaching the throw takes a device with no measurable clock jitter AND no
        // token, no vault key and no stored seed. The honest answer to that
        // combination is no connection: a premaster from that pool is a published
        // one, and this connection is carrying the token.
        entropyGateOk = gaps1 >= Entropy.MIN_JITTER_GAPS
                && gaps2 >= Entropy.MIN_JITTER_GAPS;
        if (!entropyGateOk && !Entropy.isSeeded()) {
            throw new TlsException("TLS: no usable entropy for the premaster secret"
                    + " (clock jitter " + gaps1 + "/" + gaps2 + " distinct gaps, need "
                    + Entropy.MIN_JITTER_GAPS + "; no device secret seeded)");
        }
        // Past the gate the seed carried it, so record that too: the assertion
        // before the premaster asks whether the gate ran, not which arm passed.
        entropyGateOk = true;

        long secs = System.currentTimeMillis() / 1000L;
        clientRandom = new byte[32];
        clientRandom[0] = (byte) (secs >>> 24);
        clientRandom[1] = (byte) (secs >>> 16);
        clientRandom[2] = (byte) (secs >>> 8);
        clientRandom[3] = (byte) secs;
        // PUBLIC stream: these bytes are about to be broadcast. Drawing them from
        // the same stream as the premaster would mean publishing a block of the
        // stream the premaster comes out of; the domain-separation label makes
        // this draw reveal nothing about that stream (Entropy class comment 6).
        byte[] rnd = Entropy.randomPublic(28);
        System.arraycopy(rnd, 0, clientRandom, 4, 28);

        byte[] exts = extensions();
        byte[] body = new byte[2 + 32 + 1 + 2 + 4 + 2 + 2 + exts.length];
        int p = 0;
        body[p++] = (byte) VER_HI;
        body[p++] = (byte) VER_LO;
        System.arraycopy(clientRandom, 0, body, p, 32);
        p += 32;
        body[p++] = 0;                      // no session id: resumption is not implemented
        body[p++] = 0;                      // cipher_suites length
        body[p++] = 4;
        body[p++] = (byte) (SUITE >>> 8);
        body[p++] = (byte) SUITE;
        body[p++] = (byte) (SCSV >>> 8);
        body[p++] = (byte) SCSV;
        body[p++] = 1;                      // one compression method,
        body[p++] = 0;                      // null (compression is a CRIME risk anyway)
        body[p++] = (byte) (exts.length >>> 8);
        body[p++] = (byte) exts.length;
        System.arraycopy(exts, 0, body, p, exts.length);

        writeHandshake(HS_CLIENT_HELLO, body);
    }

    /**
     * server_name (RFC 6066) and signature_algorithms (RFC 5246 7.4.1.4.1).
     *
     * SNI is not optional in practice: api.github.com is one name among many on a
     * shared front end and a hello without it gets either the wrong certificate or an
     * alert. signature_algorithms is what makes the server sign its certificate chain
     * with something this client can verify.
     *
     * rsa_pkcs1_sha256 (04 01) is the ONLY entry. rsa_pkcs1_sha1 (02 01) used to be
     * offered alongside it and is gone: SHA-1 has had practical collisions since
     * SHAttered (2017) and a chosen-prefix collision since 2020, which is exactly the
     * primitive a forged certificate signature needs, and offering it buys nothing
     * here. The real api.github.com chain is a sha256 leaf under sha384 intermediates,
     * so nothing operational depended on the second entry -- it only widened what a
     * server could talk this client into accepting. A server with nothing better than
     * SHA-1 to sign with now gets a handshake_failure, which is the correct answer.
     */
    private byte[] extensions() throws TlsException {
        byte[] name = asciiBytes(host);
        byte[] out2 = new byte[4 + 5 + name.length + 4 + 4];
        int p = 0;
        out2[p++] = 0;                          // server_name = 0x0000
        out2[p++] = 0;
        out2[p++] = (byte) ((5 + name.length) >>> 8);
        out2[p++] = (byte) (5 + name.length);
        out2[p++] = (byte) ((3 + name.length) >>> 8);   // ServerNameList length
        out2[p++] = (byte) (3 + name.length);
        out2[p++] = 0;                          // NameType host_name
        out2[p++] = (byte) (name.length >>> 8);
        out2[p++] = (byte) name.length;
        System.arraycopy(name, 0, out2, p, name.length);
        p += name.length;
        out2[p++] = 0;                          // signature_algorithms = 0x000d
        out2[p++] = 0x0d;
        out2[p++] = 0;
        out2[p++] = 4;
        out2[p++] = 0;                          // list length
        out2[p++] = 2;
        out2[p++] = 4;                          // sha256
        out2[p++] = 1;                          // rsa
        return out2;
    }

    private void readServerHello() throws IOException {
        byte[] body = expect(HS_SERVER_HELLO);
        // version(2) random(32) session_id_len(1) ... suite(2) compression(1)
        if (body.length < 38) {
            throw new TlsException("TLS: short ServerHello");
        }
        if ((body[0] & 0xff) != VER_HI || (body[1] & 0xff) != VER_LO) {
            throw new TlsException("TLS: server chose version "
                    + (body[0] & 0xff) + "." + (body[1] & 0xff) + ", not TLS 1.2");
        }
        serverRandom = new byte[32];
        System.arraycopy(body, 2, serverRandom, 0, 32);
        int sidLen = body[34] & 0xff;
        // A session id is legal (and ignored - we never resume), but it must fit.
        if (sidLen > 32 || 35 + sidLen + 3 > body.length) {
            throw new TlsException("TLS: bad ServerHello session_id");
        }
        int p = 35 + sidLen;
        int suite = ((body[p] & 0xff) << 8) | (body[p + 1] & 0xff);
        if (suite != SUITE) {
            throw new TlsException("TLS: server chose cipher suite 0x"
                    + Integer.toHexString(suite) + ", not 0x2f");
        }
        if (body[p + 2] != 0) {
            throw new TlsException("TLS: server chose a compression method");
        }
        // Extensions are deliberately not parsed. The only one we could act on is
        // renegotiation_info, and we never renegotiate; the SCSV in the hello already
        // told the server so.
        versionFixed = true;
    }

    private byte[][] readCertificate() throws IOException {
        byte[] body = expect(HS_CERTIFICATE);
        if (body.length < 3) {
            throw new TlsException("TLS: short Certificate");
        }
        int total = u24(body, 0);
        if (total != body.length - 3) {
            throw new TlsException("TLS: Certificate length mismatch");
        }
        int count = 0;
        int p = 3;
        while (p < body.length) {
            if (p + 3 > body.length) {
                throw new TlsException("TLS: truncated Certificate entry");
            }
            int len = u24(body, p);
            if (len <= 0 || p + 3 + len > body.length) {
                throw new TlsException("TLS: bad Certificate entry length");
            }
            p += 3 + len;
            count++;
            if (count > X509.MAX_CHAIN) {
                throw new TlsException("TLS: certificate chain too long");
            }
        }
        if (count == 0) {
            throw new TlsException("TLS: empty certificate chain");
        }
        byte[][] chain = new byte[count][];
        p = 3;
        for (int i = 0; i < count; i++) {
            int len = u24(body, p);
            chain[i] = new byte[len];
            System.arraycopy(body, p + 3, chain[i], 0, len);
            p += 3 + len;
        }
        return chain;
    }

    private void readServerHelloDone() throws IOException {
        byte[] body = nextHandshake();
        if (lastType == HS_SERVER_KEY_EXCHANGE || lastType == HS_CERTIFICATE_REQUEST) {
            // Neither can occur for a static-RSA suite, and a real api.github.com
            // handshake on 0x002f sends neither. Anything that does is either a
            // different key exchange the client never agreed to or an attempt to get
            // it to sign something.
            throw new TlsException("TLS: unexpected handshake message "
                    + lastType + " for a static-RSA suite");
        }
        if (lastType != HS_SERVER_HELLO_DONE) {
            throw new TlsException("TLS: expected ServerHelloDone, got " + lastType);
        }
        if (body.length != 0) {
            throw new TlsException("TLS: ServerHelloDone is not empty");
        }
    }

    /** Returns the premaster secret; the caller derives from it and then forgets it. */
    private byte[] sendClientKeyExchange(byte[] leafDer) throws IOException {
        X509 leaf = X509.parse(leafDer);
        // The server flight just arrived over the network, so the time it took is a
        // real, externally-influenced quantity. It is folded in because it is free and
        // more input never hurts -- but NOTHING here is counted on, and there is no
        // stir at this point any more. Entropy added after the ClientHello is entropy
        // the 28 published bytes do not commit to, which is precisely what let the
        // second audit search it separately for 2^b instead of jointly for 2^(a+b);
        // the whole harvest now sits in front of the hello (see sendClientHello).
        Entropy.feed(System.currentTimeMillis());

        // The gate that decides whether this pool may produce a premaster at all ran
        // in sendClientHello, before anything was published. This is the assertion
        // that it ran: a reordering that reached the secret without it must stop here
        // rather than quietly emit a guessable premaster.
        if (!entropyGateOk) {
            throw new TlsException("TLS: premaster drawn before the entropy gate");
        }

        byte[] preMaster = new byte[48];
        preMaster[0] = (byte) VER_HI;
        preMaster[1] = (byte) VER_LO;
        // SECRET stream. This is the one value in the handshake that must stay secret
        // forever; for a static-RSA suite it IS the session.
        byte[] rnd = Entropy.random(46);
        System.arraycopy(rnd, 0, preMaster, 2, 46);

        byte[] enc = rsaEncryptPkcs1(leaf.modulus, leaf.pubExp, preMaster);
        byte[] body = new byte[2 + enc.length];
        body[0] = (byte) (enc.length >>> 8);
        body[1] = (byte) enc.length;
        System.arraycopy(enc, 0, body, 2, enc.length);
        writeHandshake(HS_CLIENT_KEY_EXCHANGE, body);
        return preMaster;
    }

    private void deriveKeys(byte[] preMaster) {
        master = masterSecret(preMaster, clientRandom, serverRandom);
        byte[] kb = keyBlock(master, clientRandom, serverRandom);
        byte[] cMac = new byte[20];
        byte[] sMac = new byte[20];
        byte[] cKey = new byte[16];
        byte[] sKey = new byte[16];
        System.arraycopy(kb, 0, cMac, 0, 20);
        System.arraycopy(kb, 20, sMac, 0, 20);
        System.arraycopy(kb, 40, cKey, 0, 16);
        System.arraycopy(kb, 56, sKey, 0, 16);
        rec = new TlsRecord(cMac, sMac, cKey, sKey);
    }

    private void sendChangeCipherSpec() throws IOException {
        // ChangeCipherSpec has its own content type and is NOT a handshake message:
        // appending it to the transcript is a classic way to produce a Finished the
        // server will reject with no useful diagnostic.
        writeRecord(CT_CCS, new byte[] { 1 });
    }

    private void sendFinished() throws IOException {
        byte[] verify = Prf.prf(master, "client finished", Sha256.hash(transcript),
                VERIFY_LEN);
        byte[] msg = new byte[4 + VERIFY_LEN];
        msg[0] = (byte) HS_FINISHED;
        msg[3] = (byte) VERIFY_LEN;
        System.arraycopy(verify, 0, msg, 4, VERIFY_LEN);
        // Into the transcript BEFORE it is sealed: the server's Finished covers this
        // message, so the hash used to check it must already include it.
        appendTranscript(msg);
        // PUBLIC stream: the explicit CBC IV is prepended to the record in the clear,
        // so like ClientHello.random it is 16 more bytes of pool output the attacker
        // gets for free -- one per record, for the life of the connection. It still
        // has to be UNPREDICTABLE in advance (that is what the TLS 1.1+ explicit IV
        // is for, against BEAST), and it is: a public-stream block is HMAC under the
        // same unknown pool. Only its destination differs.
        writeRecord(CT_HANDSHAKE, rec.seal(CT_HANDSHAKE, msg, Entropy.randomPublic(16)));
    }

    private void readServerFinished() throws IOException {
        byte[] frag = readRecord();
        if (lastType == CT_ALERT) {
            throwAlert(frag);
        }
        if (lastType != CT_CCS) {
            throw new TlsException("TLS: expected ChangeCipherSpec, got type " + lastType);
        }
        if (frag.length != 1 || frag[0] != 1) {
            throw new TlsException("TLS: bad ChangeCipherSpec");
        }
        // Anything still buffered from before the CCS would be a handshake message the
        // server sent in the clear and expected us to accept after the switch.
        if (pending.length - pendingOff != 0) {
            throw new TlsException("TLS: plaintext handshake data after ChangeCipherSpec");
        }

        byte[] expected = Prf.prf(master, "server finished", Sha256.hash(transcript),
                VERIFY_LEN);
        byte[] cipherFrag = readRecord();
        if (lastType == CT_ALERT) {
            // Still plaintext-looking here only if the server bailed before its CCS;
            // after CCS an alert is encrypted, so decrypt before decoding.
            throwAlert(rec.open(CT_ALERT, cipherFrag));
        }
        if (lastType != CT_HANDSHAKE) {
            throw new TlsException("TLS: expected server Finished, got type " + lastType);
        }
        byte[] msg = rec.open(CT_HANDSHAKE, cipherFrag);
        if (msg.length != 4 + VERIFY_LEN || (msg[0] & 0xff) != HS_FINISHED
                || u24(msg, 1) != VERIFY_LEN) {
            throw new TlsException("TLS: malformed server Finished");
        }
        byte[] got = new byte[VERIFY_LEN];
        System.arraycopy(msg, 4, got, 0, VERIFY_LEN);
        // Constant time: this is the one comparison an attacker can retry, and a
        // byte-at-a-time exit would let them search verify_data one byte per attempt.
        if (!constantTimeEquals(got, expected)) {
            throw new TlsException("TLS: server Finished did not verify");
        }
    }

    // ---- key schedule (public so the desktop suite can pin it against an oracle) ----

    /**
     * RFC 5246 8.1: master_secret = PRF(pre_master_secret, "master secret",
     * ClientHello.random || ServerHello.random)[0..47].
     */
    public static byte[] masterSecret(byte[] preMaster, byte[] clientRandom,
            byte[] serverRandom) {
        return Prf.prf(preMaster, "master secret", concat(clientRandom, serverRandom), 48);
    }

    /**
     * RFC 5246 6.3: key_block = PRF(master_secret, "key expansion",
     * ServerHello.random || ClientHello.random). Note the randoms are the OTHER way
     * round than in masterSecret - that reversal is in the RFC, it is not a typo here,
     * and getting it wrong produces a client that interoperates only with itself.
     *
     * 72 bytes = 20 client MAC || 20 server MAC || 16 client key || 16 server key. TLS
     * 1.2 CBC takes a fresh explicit IV per record, so no IV block is drawn here.
     */
    public static byte[] keyBlock(byte[] master, byte[] clientRandom,
            byte[] serverRandom) {
        return Prf.prf(master, "key expansion", concat(serverRandom, clientRandom), 72);
    }

    /**
     * RSAES-PKCS1-v1_5 encryption (RFC 8017 7.2.1) of msg under the leaf's public key.
     * EM = 00 || 02 || PS || 00 || msg, where PS is k-|msg|-3 NON-ZERO random bytes.
     *
     * The zero-rejection loop matters: a padding string containing a zero byte makes
     * the server's unpadding find the separator early and recover the wrong premaster,
     * which shows up as a bad_record_mac roughly one handshake in three. Replacing a
     * zero with a fixed constant would "work" and quietly shrink the padding's entropy,
     * so bytes are redrawn instead.
     *
     * Public because the desktop suite decrypts the output with a JCA private key to
     * check the EM structure byte for byte; nothing else outside this class calls it.
     */
    public static byte[] rsaEncryptPkcs1(byte[] modulus, byte[] pubExp, byte[] msg)
            throws TlsException {
        int k = modulus.length;
        if (k < msg.length + 11) {
            throw new TlsException("TLS: RSA key too small for PKCS#1 v1.5");
        }
        int psLen = k - msg.length - 3;
        byte[] em = new byte[k];
        em[0] = 0;
        em[1] = 2;
        int filled = 0;
        while (filled < psLen) {
            // SECRET stream: PS sits inside the RSA ciphertext next to the premaster
            // and never appears in the clear, so it belongs on the same side of the
            // domain separation as the premaster itself.
            byte[] r = Entropy.random(psLen - filled);
            for (int i = 0; i < r.length && filled < psLen; i++) {
                if (r[i] != 0) {
                    em[2 + filled] = r[i];
                    filled++;
                }
            }
        }
        em[2 + psLen] = 0;
        System.arraycopy(msg, 0, em, 3 + psLen, msg.length);
        BigInt c = new BigInt(em).modPow(new BigInt(pubExp), new BigInt(modulus));
        // toBytes(k) re-pads to the modulus length: TLS carries the ciphertext as
        // exactly k bytes, leading zeros included.
        return c.toBytes(k);
    }

    // ---- application data --------------------------------------------------

    /**
     * Encrypts appData into one or more application-data records. Splits at the 2^14
     * TLSPlaintext limit, which a 40KB request body will cross.
     */
    public void write(byte[] appData) throws IOException {
        if (!done) {
            throw new TlsException("TLS: write before handshake");
        }
        if (closed) {
            throw new TlsException("TLS: write after close");
        }
        int off = 0;
        while (off < appData.length) {
            int len = Math.min(MAX_PLAIN, appData.length - off);
            byte[] chunk = new byte[len];
            System.arraycopy(appData, off, chunk, 0, len);
            // PUBLIC stream: the explicit CBC IV goes out in the clear. See sendFinished.
            writeRecord(CT_APPDATA, rec.seal(CT_APPDATA, chunk, Entropy.randomPublic(16)));
            off += len;
        }
    }

    /**
     * Returns the next application-data record's plaintext, or null once the server has
     * sent close_notify.
     *
     * A connection that just ends, with no close_notify, is a TlsException and not a
     * quiet EOF: that is exactly what a truncation attack looks like, and returning null
     * for it would let an attacker end a response wherever it suited them.
     */
    public byte[] read() throws IOException {
        if (!done) {
            throw new TlsException("TLS: read before handshake");
        }
        while (true) {
            if (sawCloseNotify) {
                return null;
            }
            byte[] frag = readRecord();
            if (lastType == CT_APPDATA) {
                byte[] plain = rec.open(CT_APPDATA, frag);
                // A zero-length application-data record is legal (some stacks send them
                // as an anti-BEAST measure); it is not end of data, so keep reading.
                if (plain.length > 0) {
                    return plain;
                }
            } else if (lastType == CT_ALERT) {
                byte[] alert = rec.open(CT_ALERT, frag);
                if (alert.length == 2 && alert[1] == 0) {
                    sawCloseNotify = true;
                    return null;
                }
                throwAlert(alert);
            } else if (lastType == CT_HANDSHAKE) {
                // A HelloRequest, i.e. an invitation to renegotiate. This client never
                // does, and the safe answer to "let's do the handshake again" from an
                // unauthenticated position is to stop.
                throw new TlsException("TLS: handshake message after the handshake");
            } else {
                throw new TlsException("TLS: unexpected record type " + lastType);
            }
        }
    }

    /**
     * Sends close_notify and drops the streams. Best effort throughout: this runs on the
     * failure path too, where the socket may already be gone, and an exception here
     * would mask whatever actually went wrong.
     */
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (rec != null && done) {
                // PUBLIC stream: explicit CBC IV, in the clear. See sendFinished.
                writeRecord(CT_ALERT, rec.seal(CT_ALERT, new byte[] { 1, 0 },
                        Entropy.randomPublic(16)));
            }
        } catch (Throwable t) {
            // ignored on purpose
        }
        try {
            out.close();
        } catch (Throwable t) {
            // ignored on purpose
        }
        try {
            in.close();
        } catch (Throwable t) {
            // ignored on purpose
        }
    }

    // ---- record and handshake framing --------------------------------------

    private void writeHandshake(int hsType, byte[] body) throws IOException {
        byte[] msg = new byte[4 + body.length];
        msg[0] = (byte) hsType;
        msg[1] = (byte) (body.length >>> 16);
        msg[2] = (byte) (body.length >>> 8);
        msg[3] = (byte) body.length;
        System.arraycopy(body, 0, msg, 4, body.length);
        appendTranscript(msg);
        writeRecord(CT_HANDSHAKE, msg);
    }

    /** One write() per record: on a phone socket every flush is a packet, and splitting
     *  a 5-byte header from its fragment invites a middlebox to see a malformed record. */
    private void writeRecord(int type, byte[] frag) throws IOException {
        byte[] r = new byte[5 + frag.length];
        r[0] = (byte) type;
        r[1] = (byte) VER_HI;
        r[2] = (byte) VER_LO;
        r[3] = (byte) (frag.length >>> 8);
        r[4] = (byte) frag.length;
        System.arraycopy(frag, 0, r, 5, frag.length);
        out.write(r, 0, r.length);
        out.flush();
    }

    /** Reads one record, sets lastType, and returns its fragment (undecrypted). */
    private byte[] readRecord() throws IOException {
        byte[] hdr = readFully(5);
        int type = hdr[0] & 0xff;
        if ((hdr[1] & 0xff) != VER_HI) {
            throw new TlsException("TLS: record with major version " + (hdr[1] & 0xff));
        }
        int minor = hdr[2] & 0xff;
        // Before ServerHello a server may still echo 03 01 in the record layer (the
        // record version is advisory until the version is negotiated). After it, the
        // version is fixed and anything else is a downgrade attempt.
        if (versionFixed ? (minor != VER_LO) : (minor < 1 || minor > VER_LO)) {
            throw new TlsException("TLS: record with version 3." + minor);
        }
        int len = ((hdr[3] & 0xff) << 8) | (hdr[4] & 0xff);
        if (len > MAX_FRAGMENT) {
            throw new TlsException("TLS: record fragment of " + len + " bytes");
        }
        lastType = type;
        return readFully(len);
    }

    /**
     * Reads exactly n bytes. InputStream.read is allowed to return fewer bytes than
     * asked for and a real socket does exactly that as soon as a record spans two TCP
     * segments, so a single read() here would work in the emulator and fail
     * intermittently on the phone.
     */
    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) {
                throw new TlsException("TLS: connection closed mid-record");
            }
            got += r;
        }
        return buf;
    }

    /** Reads the next handshake message, appends it to the transcript, sets lastType
     *  and returns its body. */
    private byte[] nextHandshake() throws IOException {
        ensure(4);
        int type = pending[pendingOff] & 0xff;
        int len = u24(pending, pendingOff + 1);
        if (len > MAX_HANDSHAKE_MSG) {
            throw new TlsException("TLS: handshake message of " + len + " bytes");
        }
        ensure(4 + len);
        byte[] msg = new byte[4 + len];
        System.arraycopy(pending, pendingOff, msg, 0, 4 + len);
        pendingOff += 4 + len;
        lastType = type;
        appendTranscript(msg);
        byte[] body = new byte[len];
        System.arraycopy(msg, 4, body, 0, len);
        return body;
    }

    private byte[] expect(int hsType) throws IOException {
        byte[] body = nextHandshake();
        if (lastType != hsType) {
            throw new TlsException("TLS: expected handshake message " + hsType
                    + ", got " + lastType);
        }
        return body;
    }

    /** Pulls plaintext handshake records until at least n unread bytes are buffered. */
    private void ensure(int n) throws IOException {
        while (pending.length - pendingOff < n) {
            byte[] frag = readRecord();
            if (lastType == CT_ALERT) {
                throwAlert(frag);
            }
            if (lastType != CT_HANDSHAKE) {
                throw new TlsException("TLS: expected a handshake record, got type "
                        + lastType);
            }
            // RFC 5246 6.2.1 forbids zero-length handshake fragments; without this the
            // loop would spin forever on a server that sends nothing but empty records.
            if (frag.length == 0) {
                throw new TlsException("TLS: zero-length handshake record");
            }
            int rest = pending.length - pendingOff;
            byte[] merged = new byte[rest + frag.length];
            System.arraycopy(pending, pendingOff, merged, 0, rest);
            System.arraycopy(frag, 0, merged, rest, frag.length);
            pending = merged;
            pendingOff = 0;
        }
    }

    private void appendTranscript(byte[] msg) {
        byte[] merged = new byte[transcript.length + msg.length];
        System.arraycopy(transcript, 0, merged, 0, transcript.length);
        System.arraycopy(msg, 0, merged, transcript.length, msg.length);
        transcript = merged;
    }

    /**
     * Every alert ends the connection here, warnings included. The only warning worth
     * tolerating mid-handshake would be one this client can act on, and there is none:
     * it offers a single suite, so "try something else" is not an option. read()
     * handles close_notify separately, before this is reached.
     */
    private void throwAlert(byte[] frag) throws TlsException {
        if (frag.length < 2) {
            throw new TlsException("TLS: malformed alert");
        }
        throw new TlsException("TLS: alert level " + (frag[0] & 0xff)
                + " description " + (frag[1] & 0xff));
    }

    // ---- small helpers -----------------------------------------------------

    private static int u24(byte[] a, int off) {
        return ((a[off] & 0xff) << 16) | ((a[off + 1] & 0xff) << 8) | (a[off + 2] & 0xff);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** No difference in running time between a match and a mismatch, and none between
     *  mismatches at different offsets. */
    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            diff |= a[i] ^ b[i];
        }
        return diff == 0;
    }

    /** The SNI hostname, which RFC 6066 says is ASCII. A non-ASCII host would need
     *  punycode, which this client does not do, so it is refused rather than mangled. */
    private static byte[] asciiBytes(String s) throws TlsException {
        if (s.length() == 0) {
            throw new TlsException("TLS: empty host name");
        }
        byte[] out = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 0 || c > 0x7f) {
                throw new TlsException("TLS: host name is not ASCII");
            }
            out[i] = (byte) c;
        }
        return out;
    }
}
