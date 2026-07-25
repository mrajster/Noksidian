import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import nok.core.Entropy;
import nok.core.tls.TlsClient;
import nok.core.tls.TlsException;
import nok.core.tls.TlsRecord;

/**
 * Desktop tests for nok.core.tls.TlsClient (the TLS 1.2 handshake state machine for
 * TLS_RSA_WITH_AES_128_CBC_SHA).
 *
 * Compiled at -source 1.3 alongside nok/core, so this file is held to the same phone
 * dialect as the class under test (no generics, no for-each, no autoboxing, no
 * varargs) even though it runs on the desktop JDK and is free to use java.security /
 * javax.crypto as ORACLES.
 *
 * The centrepiece is a COMPLETE OFFLINE HANDSHAKE against a scripted server (the
 * Server class below), not a set of isolated unit checks. That is deliberate: nearly
 * every way to get this class wrong -- a mislabelled PRF, the two randoms in the wrong
 * order in one of the two derivations, a transcript that includes a record header or
 * omits the client Finished, a premaster that is not what was actually encrypted --
 * produces a client that is perfectly self-consistent and still fails against
 * api.github.com with an unexplainable bad_record_mac. So the server here is built
 * entirely out of INDEPENDENT primitives: javax.crypto HmacSHA256 re-implements the
 * TLS PRF from RFC 5246 5, java.security decrypts the ClientKeyExchange with the real
 * RSA private key, and MessageDigest hashes the transcript. Nothing the client
 * computes is checked against the client's own building blocks.
 *
 * The scripted server also verifies the CLIENT's Finished before answering, so a wrong
 * client transcript fails inside the handshake rather than silently later.
 *
 * Server extends InputStream and answers lazily: each flight is generated only when
 * the client has actually drained the previous one, and the server derives its
 * response from the bytes the client has written so far. That keeps everything
 * single-threaded (no pipes, no test that can hang) while still being genuinely
 * interactive -- a static byte script cannot produce a valid Finished, because
 * Finished covers a transcript containing the client's own random and premaster.
 *
 * Server.read(byte[],int,int) deliberately returns at most 7 bytes per call. A real
 * socket splits reads at arbitrary points; a readFully loop that trusts one read() to
 * fill the buffer works perfectly against a ByteArrayInputStream and then fails
 * intermittently on the phone. Dribbling makes that bug deterministic here.
 *
 * Certificates come from TestX509's DER writer (same unnamed package, already proven
 * against the real github chain there) rather than a second copy of it here.
 *
 * Suites:
 *  - ClientHello wire format: headers, version, the two offered suites, null
 *    compression, SNI, signature_algorithms, and a random that starts with a
 *    plausible gmt_unix_time
 *  - freshness: two clients never emit the same random, and never the same premaster
 *  - key derivation against the javax.crypto PRF oracle, pinning both labels AND the
 *    reversed random order between master secret and key expansion
 *  - PKCS#1 v1.5: EM structure recovered under RSA/ECB/NoPadding, plaintext recovered
 *    under PKCS1Padding, and two encryptions of one message differ
 *  - full handshake + application data both ways + close_notify
 *  - protocol errors: wrong suite, wrong version, alert, ServerKeyExchange,
 *    CertificateRequest, untrusted chain, forged server Finished, malformed records
 *  - entropy: that every jitter harvest happens BEFORE the ClientHello publishes
 *    28 bytes of pool output (the ordering an audit broke), that a device with no
 *    measurable jitter and no device secret is refused before a single byte goes
 *    on the wire, and that a successful handshake rolls the persisted seed forward
 */
public final class TestTlsClient {

    static int n = 0;

    static final String HOST = "api.github.com";

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        n++;
    }

    // ---- byte helpers -----------------------------------------------------

    static byte[] cat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static byte[] slice(byte[] a, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(a, off, out, 0, len);
        return out;
    }

    static boolean eq(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    static byte[] ascii(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            out[i] = (byte) s.charAt(i);
        }
        return out;
    }

    static byte[] fill(int len, int start, int step) {
        byte[] out = new byte[len];
        int v = start;
        for (int i = 0; i < len; i++) {
            out[i] = (byte) v;
            v += step;
        }
        return out;
    }

    static int u16(byte[] a, int off) {
        return ((a[off] & 0xff) << 8) | (a[off + 1] & 0xff);
    }

    static int u24(byte[] a, int off) {
        return ((a[off] & 0xff) << 16) | ((a[off + 1] & 0xff) << 8) | (a[off + 2] & 0xff);
    }

    /** TLS record: type || 03 03 || uint16 length || fragment. */
    static byte[] rec(int type, byte[] frag) {
        byte[] out = new byte[5 + frag.length];
        out[0] = (byte) type;
        out[1] = 3;
        out[2] = 3;
        out[3] = (byte) (frag.length >>> 8);
        out[4] = (byte) frag.length;
        System.arraycopy(frag, 0, out, 5, frag.length);
        return out;
    }

    /** Handshake message: type || uint24 length || body. */
    static byte[] hs(int type, byte[] body) {
        byte[] out = new byte[4 + body.length];
        out[0] = (byte) type;
        out[1] = (byte) (body.length >>> 16);
        out[2] = (byte) (body.length >>> 8);
        out[3] = (byte) body.length;
        System.arraycopy(body, 0, out, 4, body.length);
        return out;
    }

    // ---- oracles ----------------------------------------------------------

    /**
     * RFC 5246 5 PRF, built on javax.crypto HmacSHA256 so it shares no code with
     * nok.core.tls.Prf. A(0) = label||seed, A(i) = HMAC(secret, A(i-1)), output blocks
     * are HMAC(secret, A(i)||label||seed).
     */
    static byte[] prfOracle(byte[] secret, String label, byte[] seed, int outLen)
            throws Exception {
        byte[] s = cat(ascii(label), seed);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        byte[] out = new byte[outLen];
        byte[] a = s;
        int filled = 0;
        while (filled < outLen) {
            a = mac.doFinal(a);
            byte[] block = mac.doFinal(cat(a, s));
            int take = Math.min(block.length, outLen - filled);
            System.arraycopy(block, 0, out, filled, take);
            filled += take;
        }
        return out;
    }

    static byte[] sha256(byte[] d) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(d);
    }

    // ---- certificates -----------------------------------------------------

    // A window wide enough that the suite does not start failing on a calendar
    // boundary: X509 checks the chain against the real System.currentTimeMillis(),
    // because that is what TlsClient passes and the point is to test TlsClient.
    static final String NB = "200101000000Z";
    static final String NA = "400101000000Z";

    static KeyPair rootKp;
    static KeyPair leafKp;
    static byte[] rootDer;
    static byte[] leafDer;
    /** Same key and name, but issued by nobody the client trusts. */
    static byte[] untrustedLeafDer;
    /** Correctly issued, wrong host. */
    static byte[] wrongHostLeafDer;

    static void makeCerts() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        rootKp = g.generateKeyPair();
        leafKp = g.generateKeyPair();
        KeyPair rogueKp = g.generateKeyPair();

        rootDer = TestX509.makeCert("Synth Root", null, TestX509.CA_ANY, TestX509.KU_CA,
                rootKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", TestX509.OID_SHA256_RSA, NB, NA);
        leafDer = TestX509.makeCert(HOST, HOST, TestX509.NOT_CA, TestX509.KU_EE,
                leafKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", TestX509.OID_SHA256_RSA, NB, NA);
        untrustedLeafDer = TestX509.makeCert(HOST, HOST, TestX509.NOT_CA, TestX509.KU_EE,
                leafKp.getPublic(), "Rogue Root", rogueKp.getPrivate(),
                "SHA256withRSA", TestX509.OID_SHA256_RSA, NB, NA);
        wrongHostLeafDer = TestX509.makeCert("evil.example", "evil.example",
                TestX509.NOT_CA, TestX509.KU_EE, leafKp.getPublic(), "Synth Root",
                rootKp.getPrivate(), "SHA256withRSA", TestX509.OID_SHA256_RSA, NB, NA);
    }

    // ---- server flight builders (shared by the scripted and the static servers) ----

    static byte[] serverHelloBody(byte[] serverRandom, int verHi, int verLo,
            int suite, boolean withExtensions) {
        byte[] head = new byte[2 + 32 + 1 + 2 + 1];
        head[0] = (byte) verHi;
        head[1] = (byte) verLo;
        System.arraycopy(serverRandom, 0, head, 2, 32);
        head[34] = 0;
        head[35] = (byte) (suite >>> 8);
        head[36] = (byte) suite;
        head[37] = 0;
        if (!withExtensions) {
            return head;
        }
        // renegotiation_info (0xff01), empty: exactly what api.github.com answers the
        // SCSV with, and the thing the client's extension skipping has to walk past.
        byte[] ext = { 0, 5, (byte) 0xff, 1, 0, 1, 0 };
        return cat(head, ext);
    }

    static byte[] certBody(byte[][] chain) {
        byte[] entries = new byte[0];
        for (int i = 0; i < chain.length; i++) {
            byte[] e = new byte[3 + chain[i].length];
            e[0] = (byte) (chain[i].length >>> 16);
            e[1] = (byte) (chain[i].length >>> 8);
            e[2] = (byte) chain[i].length;
            System.arraycopy(chain[i], 0, e, 3, chain[i].length);
            entries = cat(entries, e);
        }
        byte[] out = new byte[3 + entries.length];
        out[0] = (byte) (entries.length >>> 16);
        out[1] = (byte) (entries.length >>> 8);
        out[2] = (byte) entries.length;
        System.arraycopy(entries, 0, out, 3, entries.length);
        return out;
    }

    // ---- the scripted server ----------------------------------------------

    static int ivCounter = 0;

    static byte[] iv16() {
        ivCounter++;
        return fill(16, ivCounter * 7, 3);
    }

    /**
     * A TLS 1.2 server for exactly one handshake, driven by the bytes the client has
     * written into clientOut. Every value it produces comes from an oracle primitive,
     * never from nok.core (except TlsRecord, which has its own oracle-checked suite).
     */
    static final class Server extends InputStream {

        final ByteArrayOutputStream clientOut = new ByteArrayOutputStream();

        byte[] serverRandom = fill(32, 0x40, 5);
        byte[][] chain;
        boolean corruptFinished;
        byte[] appToClient = ascii("hello from the scripted server");

        byte[] clientRandom;
        byte[] preMaster;
        byte[] master;
        byte[] keyBlock;
        TlsRecord srv;
        byte[] transcript = new byte[0];
        boolean clientCcs;
        boolean clientFinishedOk;
        byte[] appFromClient = new byte[0];
        boolean clientClosed;

        private byte[] buf = new byte[0];
        private int pos;
        private int stage;
        private int cursor;

        Server(byte[][] chain) {
            this.chain = chain;
        }

        public int read() throws IOException {
            while (pos >= buf.length) {
                if (!advance()) {
                    return -1;
                }
            }
            return buf[pos++] & 0xff;
        }

        /** At most 7 bytes per call: see the class comment on partial reads. */
        public int read(byte[] b, int off, int len) throws IOException {
            if (len <= 0) {
                return 0;
            }
            while (pos >= buf.length) {
                if (!advance()) {
                    return -1;
                }
            }
            int take = Math.min(Math.min(len, 7), buf.length - pos);
            System.arraycopy(buf, pos, b, off, take);
            pos += take;
            return take;
        }

        private boolean advance() throws IOException {
            try {
                return advance0();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("scripted server: " + e);
            }
        }

        private boolean advance0() throws Exception {
            pump();
            if (stage == 0) {
                serve(flight1());
                stage = 1;
                return true;
            }
            if (stage == 1) {
                if (!clientCcs || !clientFinishedOk) {
                    throw new Exception("client flight incomplete at server flight 2");
                }
                serve(flight2());
                stage = 2;
                return true;
            }
            if (stage == 2) {
                serve(rec(23, srv.seal(23, appToClient, iv16())));
                stage = 3;
                return true;
            }
            if (stage == 3) {
                serve(rec(21, srv.seal(21, new byte[] { 1, 0 }, iv16())));
                stage = 4;
                return true;
            }
            return false;
        }

        private void serve(byte[] flight) {
            buf = flight;
            pos = 0;
        }

        /**
         * ServerHello, Certificate and ServerHelloDone, split across two records at an
         * arbitrary point INSIDE the Certificate message. One handshake message
         * spanning two records is legal and does happen with real chains, so the
         * client's reassembly is exercised here rather than discovered on the phone.
         */
        private byte[] flight1() throws Exception {
            byte[] msgs = cat(cat(hs(2, serverHelloBody(serverRandom, 3, 3, 0x002f, true)),
                    hs(11, certBody(chain))), hs(14, new byte[0]));
            transcript = cat(transcript, msgs);
            int split = 60;
            return cat(rec(22, slice(msgs, 0, split)),
                    rec(22, slice(msgs, split, msgs.length - split)));
        }

        private byte[] flight2() throws Exception {
            byte[] verify = prfOracle(master, "server finished", sha256(transcript), 12);
            if (corruptFinished) {
                verify[0] = (byte) (verify[0] ^ 1);
            }
            byte[] fin = cat(new byte[] { 0x14, 0, 0, 0x0c }, verify);
            return cat(rec(20, new byte[] { 1 }), rec(22, srv.seal(22, fin, iv16())));
        }

        /** Consumes every complete record the client has written since the last call. */
        void pump() throws Exception {
            byte[] all = clientOut.toByteArray();
            while (all.length - cursor >= 5) {
                int type = all[cursor] & 0xff;
                int len = u16(all, cursor + 3);
                if (all.length - cursor - 5 < len) {
                    break;
                }
                byte[] frag = slice(all, cursor + 5, len);
                cursor += 5 + len;
                handle(type, frag);
            }
        }

        private void handle(int type, byte[] frag) throws Exception {
            if (type == 20) {
                clientCcs = true;
                return;
            }
            if (type == 21) {
                byte[] a = srv.open(21, frag);
                clientClosed = a.length == 2 && a[1] == 0;
                return;
            }
            if (type == 23) {
                appFromClient = cat(appFromClient, srv.open(23, frag));
                return;
            }
            if (type != 22) {
                throw new Exception("unexpected client record type " + type);
            }
            if (clientCcs) {
                byte[] msg = srv.open(22, frag);
                byte[] want = cat(new byte[] { 0x14, 0, 0, 0x0c },
                        prfOracle(master, "client finished", sha256(transcript), 12));
                if (!eq(msg, want)) {
                    throw new Exception("client Finished does not match the oracle");
                }
                clientFinishedOk = true;
                transcript = cat(transcript, msg);
                return;
            }
            int p = 0;
            while (p < frag.length) {
                int t = frag[p] & 0xff;
                int l = u24(frag, p + 1);
                byte[] msg = slice(frag, p, 4 + l);
                p += 4 + l;
                transcript = cat(transcript, msg);
                if (t == 1) {
                    clientRandom = slice(msg, 6, 32);
                } else if (t == 16) {
                    onClientKeyExchange(slice(msg, 4, l));
                } else {
                    throw new Exception("unexpected client handshake type " + t);
                }
            }
        }

        private void onClientKeyExchange(byte[] body) throws Exception {
            byte[] enc = slice(body, 2, u16(body, 0));
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.DECRYPT_MODE, leafKp.getPrivate());
            preMaster = c.doFinal(enc);
            master = prfOracle(preMaster, "master secret",
                    cat(clientRandom, serverRandom), 48);
            keyBlock = prfOracle(master, "key expansion",
                    cat(serverRandom, clientRandom), 72);
            // Mirror image of the client's engine: seal with the server keys, open
            // with the client keys.
            srv = new TlsRecord(slice(keyBlock, 20, 20), slice(keyBlock, 0, 20),
                    slice(keyBlock, 56, 16), slice(keyBlock, 40, 16));
        }
    }

    // ---- 1. ClientHello wire format ---------------------------------------

    /** Runs a client against a dead connection and returns the ClientHello record. */
    static byte[] captureHello() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        TlsClient c = new TlsClient(new ByteArrayInputStream(new byte[0]), out,
                HOST, rootDer);
        try {
            c.handshake();
            throw new RuntimeException("FAIL: handshake succeeded against an empty stream");
        } catch (IOException e) {
            // Expected: EOF where ServerHello should be.
        }
        return out.toByteArray();
    }

    static void clientHello() throws Exception {
        byte[] r = captureHello();

        check(r[0] == 22, "ClientHello record type is 22");
        check(r[1] == 3 && r[2] == 3, "ClientHello record version 0303");
        check(u16(r, 3) == r.length - 5, "ClientHello record length matches");
        check((r[5] & 0xff) == 1, "handshake type 1");
        check(u24(r, 6) == r.length - 9, "handshake length matches");

        int p = 9;
        check(r[p] == 3 && r[p + 1] == 3, "client_version 0303");
        p += 2;

        long gmt = ((long) (r[p] & 0xff) << 24) | ((r[p + 1] & 0xff) << 16)
                | ((r[p + 2] & 0xff) << 8) | (r[p + 3] & 0xff);
        long nowSec = System.currentTimeMillis() / 1000L;
        check(gmt > nowSec - 300 && gmt <= nowSec + 5, "random starts with gmt_unix_time");
        byte[] rnd = slice(r, p, 32);
        p += 32;

        int nonZero = 0;
        for (int i = 4; i < 32; i++) {
            if (rnd[i] != 0) {
                nonZero++;
            }
        }
        check(nonZero > 20, "the 28 random bytes are not a run of zeros");

        check(r[p] == 0, "session_id is empty");
        p += 1;
        check(u16(r, p) == 4, "cipher_suites is 4 bytes");
        check(r[p + 2] == 0 && r[p + 3] == 0x2f, "offers TLS_RSA_WITH_AES_128_CBC_SHA");
        check(r[p + 4] == 0 && (r[p + 5] & 0xff) == 0xff, "offers the renegotiation SCSV");
        p += 6;
        check(r[p] == 1 && r[p + 1] == 0, "compression is null only");
        p += 2;

        int extTotal = u16(r, p);
        p += 2;
        check(p + extTotal == r.length, "extensions length matches the message end");

        boolean sniOk = false;
        boolean sigAlgOk = false;
        while (p < r.length) {
            int id = u16(r, p);
            int len = u16(r, p + 2);
            byte[] body = slice(r, p + 4, len);
            p += 4 + len;
            if (id == 0x0000) {
                // ServerNameList: uint16 list length, then type(1) || uint16 len || name
                check(u16(body, 0) == body.length - 2, "SNI list length is consistent");
                check(body[2] == 0, "SNI entry is a host_name");
                check(u16(body, 3) == body.length - 5, "SNI name length is consistent");
                sniOk = eq(slice(body, 5, body.length - 5), ascii(HOST));
            } else if (id == 0x000d) {
                check(u16(body, 0) == body.length - 2, "sigalgs list length is consistent");
                // rsa_pkcs1_sha256 (04 01) and nothing else. rsa_pkcs1_sha1
                // (02 01) used to follow it and was removed: SHA-1 chain
                // signatures are forgeable with a chosen-prefix collision and
                // the real api.github.com chain never needed them.
                sigAlgOk = body.length == 4 && body[2] == 4 && body[3] == 1;
            }
        }
        check(p == r.length, "extension walk lands exactly on the end");
        check(sniOk, "server_name carries the host");
        check(sigAlgOk, "signature_algorithms is rsa_pkcs1_sha256 only (no SHA-1)");
    }

    /**
     * The weak-RNG regression guard. A client whose "random" is a constant, a counter
     * or a bare clock reading passes every other test in this file and hands the whole
     * session to anyone who records it.
     */
    static void helloFreshness() throws Exception {
        byte[] a = captureHello();
        byte[] b = captureHello();
        check(!eq(slice(a, 15, 28), slice(b, 15, 28)),
                "two clients emit different randoms");
        int diff = 0;
        for (int i = 0; i < 28; i++) {
            if (a[15 + i] != b[15 + i]) {
                diff++;
            }
        }
        check(diff > 14, "the randoms differ in most bytes, not just a counter byte");
    }

    // ---- 2. key derivation -------------------------------------------------

    static void keyDerivation() throws Exception {
        byte[] pre = cat(new byte[] { 3, 3 }, fill(46, 0x31, 7));
        byte[] cr = fill(32, 0x01, 3);
        byte[] sr = fill(32, 0x80, 11);

        byte[] wantMaster = prfOracle(pre, "master secret", cat(cr, sr), 48);
        byte[] gotMaster = TlsClient.masterSecret(pre, cr, sr);
        check(eq(gotMaster, wantMaster), "master secret matches the PRF oracle");
        check(gotMaster.length == 48, "master secret is 48 bytes");

        byte[] wantKb = prfOracle(wantMaster, "key expansion", cat(sr, cr), 72);
        byte[] gotKb = TlsClient.keyBlock(wantMaster, cr, sr);
        check(eq(gotKb, wantKb), "key block matches the PRF oracle");
        check(gotKb.length == 72, "key block is 72 bytes");

        // The classic bug this pins: key expansion seeds with serverRandom||clientRandom
        // while master secret seeds with clientRandom||serverRandom. Getting them the
        // same way round yields a client that only ever talks to itself.
        byte[] reversed = prfOracle(wantMaster, "key expansion", cat(cr, sr), 72);
        check(!eq(gotKb, reversed), "key expansion does NOT use clientRandom||serverRandom");
        byte[] masterReversed = prfOracle(pre, "master secret", cat(sr, cr), 48);
        check(!eq(gotMaster, masterReversed),
                "master secret does NOT use serverRandom||clientRandom");

        // Slices, spelled out: 20 || 20 || 16 || 16 = 72, no IV block (TLS 1.2 CBC
        // takes its IV per record, not from the key block).
        check(eq(slice(gotKb, 0, 20), slice(wantKb, 0, 20)), "client MAC key slice");
        check(eq(slice(gotKb, 20, 20), slice(wantKb, 20, 20)), "server MAC key slice");
        check(eq(slice(gotKb, 40, 16), slice(wantKb, 40, 16)), "client write key slice");
        check(eq(slice(gotKb, 56, 16), slice(wantKb, 56, 16)), "server write key slice");
    }

    // ---- 3. PKCS#1 v1.5 ----------------------------------------------------

    static void pkcs1() throws Exception {
        java.security.interfaces.RSAPublicKey pub =
                (java.security.interfaces.RSAPublicKey) leafKp.getPublic();
        byte[] mod = unsigned(pub.getModulus().toByteArray());
        byte[] exp = unsigned(pub.getPublicExponent().toByteArray());
        int k = mod.length;
        check(k == 256, "2048-bit test key is 256 bytes");

        byte[] pre = cat(new byte[] { 3, 3 }, fill(46, 0x5a, 13));
        byte[] enc = TlsClient.rsaEncryptPkcs1(mod, exp, pre);
        check(enc.length == k, "ciphertext is exactly the modulus length");

        Cipher raw = Cipher.getInstance("RSA/ECB/NoPadding");
        raw.init(Cipher.DECRYPT_MODE, leafKp.getPrivate());
        byte[] em = raw.doFinal(enc);
        // NoPadding decrypt returns k bytes with the leading zero preserved by the JCA.
        if (em.length == k - 1) {
            em = cat(new byte[1], em);
        }
        check(em.length == k, "EM is k bytes");
        check(em[0] == 0 && em[1] == 2, "EM starts 00 02");
        int psLen = k - 48 - 3;
        check(psLen >= 8, "PS is at least the 8 bytes PKCS#1 requires");
        check(em[2 + psLen] == 0, "the 00 separator sits exactly before the premaster");
        check(eq(slice(em, 3 + psLen, 48), pre), "EM carries the premaster verbatim");

        Cipher pkcs = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        pkcs.init(Cipher.DECRYPT_MODE, leafKp.getPrivate());
        check(eq(pkcs.doFinal(enc), pre), "JCA recovers the premaster from our ciphertext");

        byte[] enc2 = TlsClient.rsaEncryptPkcs1(mod, exp, pre);
        check(!eq(enc, enc2), "the same premaster encrypts differently twice (random PS)");

        // "PS contains no zero byte" cannot be shown by one sample: with 205 padding
        // bytes a uniform draw is already zero-free 45% of the time, so a single EM
        // proves nothing and an implementation that never rejects zeros would pass half
        // the time. 24 independent draws puts a false pass at roughly 1e-8, and each
        // one also re-checks that the separator lands exactly where the length says.
        for (int t = 0; t < 24; t++) {
            byte[] e = TlsClient.rsaEncryptPkcs1(mod, exp, pre);
            raw.init(Cipher.DECRYPT_MODE, leafKp.getPrivate());
            byte[] m = raw.doFinal(e);
            if (m.length == k - 1) {
                m = cat(new byte[1], m);
            }
            if (m[0] != 0 || m[1] != 2) {
                throw new RuntimeException("FAIL: EM header on draw " + t);
            }
            for (int i = 0; i < psLen; i++) {
                if (m[2 + i] == 0) {
                    throw new RuntimeException("FAIL: zero byte in PS on draw " + t);
                }
            }
            if (m[2 + psLen] != 0 || !eq(slice(m, 3 + psLen, 48), pre)) {
                throw new RuntimeException("FAIL: EM payload on draw " + t);
            }
        }
        n++;

        // A key too small to hold 48 bytes plus the mandatory padding must be refused
        // rather than silently producing a short, unpadded encryption.
        try {
            TlsClient.rsaEncryptPkcs1(fill(50, 0xff, 0), exp, pre);
            throw new RuntimeException("FAIL: undersized modulus accepted");
        } catch (TlsException e) {
            n++;
        }
    }

    /** BigInteger.toByteArray leaves a sign byte; TLS/X509 magnitudes have none. */
    static byte[] unsigned(byte[] a) {
        int off = 0;
        while (off < a.length - 1 && a[off] == 0) {
            off++;
        }
        return slice(a, off, a.length - off);
    }

    // ---- 4. the full handshake --------------------------------------------

    static Server runHandshake(byte[][] chain) throws Exception {
        Server s = new Server(chain);
        TlsClient c = new TlsClient(s, s.clientOut, HOST, rootDer);
        c.handshake();

        byte[] request = ascii("GET /zen HTTP/1.1\r\nHost: api.github.com\r\n\r\n");
        c.write(request);
        s.pump();
        check(eq(s.appFromClient, request), "server decrypts the client's application data");

        check(eq(c.read(), s.appToClient), "client decrypts the server's application data");
        check(c.read() == null, "close_notify from the server reads as a clean EOF");

        c.close();
        s.pump();
        check(s.clientClosed, "close() sends an encrypted close_notify");
        return s;
    }

    static void fullHandshake() throws Exception {
        Server a = runHandshake(new byte[][] { leafDer });
        check(a.clientFinishedOk, "the server accepted the client's Finished");
        check(a.preMaster.length == 48, "premaster is 48 bytes");
        check(a.preMaster[0] == 3 && a.preMaster[1] == 3,
                "premaster starts with the client_version 0303");

        // A second, independent handshake: everything secret must differ between them.
        Server b = runHandshake(new byte[][] { leafDer });
        check(!eq(a.preMaster, b.preMaster), "two handshakes never share a premaster");
        check(!eq(a.clientRandom, b.clientRandom), "two handshakes never share a random");
        check(!eq(a.keyBlock, b.keyBlock), "two handshakes never share a key block");

        // A big write must be split into records the peer can actually accept: the
        // TLSPlaintext cap is 2^14, and TlsRecord.seal throws above it.
        Server c = new Server(new byte[][] { leafDer });
        TlsClient cl = new TlsClient(c, c.clientOut, HOST, rootDer);
        cl.handshake();
        byte[] big = fill(40000, 1, 1);
        cl.write(big);
        c.pump();
        check(eq(c.appFromClient, big), "a 40000-byte write survives record splitting");
    }

    // ---- 5. protocol errors ------------------------------------------------

    /** A server flight built as a fixed byte script, for failures that happen early. */
    static byte[] script(int verHi, int verLo, int suite, byte[][] chain, int extraType) {
        byte[] msgs = hs(2, serverHelloBody(fill(32, 9, 1), verHi, verLo, suite, false));
        if (chain != null) {
            msgs = cat(msgs, hs(11, certBody(chain)));
        }
        if (extraType > 0) {
            msgs = cat(msgs, hs(extraType, fill(8, 1, 1)));
        }
        msgs = cat(msgs, hs(14, new byte[0]));
        return rec(22, msgs);
    }

    /**
     * Asserts the client rejects serverBytes with a TlsException whose message contains
     * needle.
     *
     * The needle is not decoration. Every one of these scripts is truncated after the
     * offending message, so a client that skipped the check entirely would run on and
     * die at end of stream with a DIFFERENT TlsException - and a test that only asked
     * "did it throw" would call that a pass. Deleting the cipher-suite check and the
     * ServerHello version check both survived exactly that weaker assertion.
     */
    static void expectTls(byte[] serverBytes, String needle, String name) {
        TlsClient c = new TlsClient(new ByteArrayInputStream(serverBytes),
                new ByteArrayOutputStream(), HOST, rootDer);
        try {
            c.handshake();
        } catch (TlsException e) {
            String m = e.getMessage();
            if (m == null || m.indexOf(needle) < 0) {
                throw new RuntimeException("FAIL: " + name + " threw the wrong TlsException: "
                        + m + " (wanted \"" + needle + "\")");
            }
            n++;
            return;
        } catch (IOException e) {
            throw new RuntimeException("FAIL: " + name + " threw " + e + ", not TlsException");
        }
        throw new RuntimeException("FAIL: " + name + " did not throw");
    }

    static void protocolErrors() throws Exception {
        byte[][] good = new byte[][] { leafDer };

        expectTls(script(3, 3, 0x0035, good, 0), "cipher suite",
                "ServerHello picking a suite we never offered");
        expectTls(script(3, 1, 0x002f, good, 0), "chose version",
                "ServerHello downgrading to TLS 1.0");
        expectTls(script(3, 4, 0x002f, good, 0), "chose version",
                "ServerHello claiming TLS 1.3");
        expectTls(script(3, 3, 0x002f, good, 12), "unexpected handshake message 12",
                "ServerKeyExchange under static RSA");
        expectTls(script(3, 3, 0x002f, good, 13), "unexpected handshake message 13",
                "CertificateRequest under static RSA");
        expectTls(script(3, 3, 0x002f, null, 0), "expected handshake message 11",
                "ServerHelloDone with no Certificate");
        expectTls(script(3, 3, new byte[][] { untrustedLeafDer }), "not trusted",
                "chain not reaching the pinned root");
        expectTls(script(3, 3, new byte[][] { wrongHostLeafDer }), "not trusted",
                "certificate for another host");

        expectTls(rec(21, new byte[] { 2, 40 }), "description 40",
                "fatal handshake_failure alert");
        expectTls(rec(21, new byte[] { 1, 0 }), "description 0",
                "close_notify during the handshake");

        // Truncation: the header promises 100 bytes and 10 arrive.
        byte[] truncated = new byte[] { 22, 3, 3, 0, 100, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 };
        expectTls(truncated, "mid-record", "record truncated mid-fragment");
        expectTls(new byte[] { 22, 3, 3 }, "mid-record", "record header truncated");
        // 20480 > the 18432 TLSCiphertext cap, and would otherwise be allocated.
        expectTls(new byte[] { 22, 3, 3, 0x50, 0 }, "record fragment of 20480",
                "record length over the cap");
        expectTls(rec(22, new byte[0]), "zero-length handshake record",
                "zero-length handshake record");
        expectTls(new byte[] { 22, 4, 3, 0, 1, 1 }, "major version 4",
                "record with a non-3 major version");
        expectTls(rec(20, new byte[] { 1 }), "expected a handshake record",
                "ChangeCipherSpec where ServerHello belongs");
        expectTls(rec(22, hs(11, certBody(good))), "expected handshake message 2",
                "Certificate before ServerHello");

        // A ServerHello whose session_id runs past the end of the message.
        byte[] badSid = serverHelloBody(fill(32, 9, 1), 3, 3, 0x002f, false);
        badSid[34] = 32;
        expectTls(rec(22, hs(2, badSid)), "session_id",
                "ServerHello with an overlong session_id");
        // A Certificate message whose outer uint24 disagrees with the record.
        byte[] badCert = certBody(good);
        badCert[2] = (byte) (badCert[2] + 1);
        expectTls(cat(rec(22, hs(2, serverHelloBody(fill(32, 9, 1), 3, 3, 0x002f, false))),
                rec(22, hs(11, badCert))), "Certificate length mismatch",
                "Certificate with an inconsistent length");

        // A forged server Finished: everything up to here is valid, so this isolates
        // the one check that proves the server holds the certificate's private key.
        Server s = new Server(good);
        s.corruptFinished = true;
        TlsClient c = new TlsClient(s, s.clientOut, HOST, rootDer);
        try {
            c.handshake();
            throw new RuntimeException("FAIL: forged server Finished accepted");
        } catch (TlsException e) {
            check(e.getMessage().indexOf("Finished did not verify") >= 0,
                    "forged server Finished is rejected by the Finished check itself");
        }
        check(s.clientFinishedOk, "the forged-Finished run got as far as the client Finished");
    }

    /** script() overload for the cert-verification cases. */
    static byte[] script(int verHi, int verLo, byte[][] chain) {
        return script(verHi, verLo, 0x002f, chain, 0);
    }

    // ---- 5b. entropy: harvest ordering, the fail-closed gate, seed rollover --

    /**
     * An OutputStream that snapshots Entropy.stirCount() the first time the
     * client writes anything, then passes every byte through to the real one.
     * The first write IS the ClientHello record, so the snapshot is exactly "how
     * many stirs had happened when the 28 published random bytes went out".
     */
    static final class StirWatcher extends java.io.OutputStream {
        private final ByteArrayOutputStream sink;
        int stirsAtFirstWrite = -1;

        StirWatcher(ByteArrayOutputStream sink) {
            this.sink = sink;
        }

        private void mark() {
            if (stirsAtFirstWrite < 0) {
                stirsAtFirstWrite = Entropy.stirCount();
            }
        }

        public void write(int b) throws IOException {
            mark();
            sink.write(b);
        }

        public void write(byte[] b, int off, int len) throws IOException {
            mark();
            sink.write(b, off, len);
        }
    }

    /** Captures what TlsClient hands Entropy.persistSeed() on success. */
    static final class CaptureStore implements Entropy.SeedStore {
        byte[] last;
        int calls;

        public void save(byte[] seed) {
            last = seed;
            calls++;
        }
    }

    /**
     * REGRESSION (second audit, finding 1). Every deliberate entropy harvest for
     * a handshake must be in the pool BEFORE the ClientHello publishes 28 bytes
     * of pool output.
     *
     * <p>Why the ordering and not the bytes: the 28 published bytes are a 224-bit
     * offline check on the pool state at the instant they are drawn, so whatever
     * is in the pool by then is confirmable on its own. When the harvest was
     * split across the publication the attacker solved the two halves
     * independently and paid 2^a + 2^b instead of 2^(a+b) -- the auditor dropped
     * a 2^32 joint space in 61,880 guesses that way. TestEntropy's
     * suiteStreamSeparation pins the arithmetic; this pins that TlsClient
     * actually calls in the order that arithmetic assumes, which is the half no
     * amount of testing inside Entropy can see.
     */
    static void entropyOrdering() throws Exception {
        Server s = new Server(new byte[][] { leafDer });
        StirWatcher w = new StirWatcher(s.clientOut);
        int stirsBefore = Entropy.stirCount();
        TlsClient c = new TlsClient(s, w, HOST, rootDer);
        c.handshake();
        int stirsAfter = Entropy.stirCount();

        check(w.stirsAtFirstWrite >= 0, "the client did write a ClientHello");
        check(w.stirsAtFirstWrite - stirsBefore >= 2,
                "both handshake stirs happen BEFORE the ClientHello goes out (got "
                        + (w.stirsAtFirstWrite - stirsBefore) + ")");
        check(stirsAfter == w.stirsAtFirstWrite,
                "NOTHING is stirred after the ClientHello: entropy added later is"
                        + " entropy the published bytes do not commit to");
        c.close();
    }

    /**
     * REGRESSION (second audit, finding 2). The gate must measure jitter, not
     * count clock transitions, and must fire BEFORE anything is published.
     *
     * <p>STIR_MODE_NO_JITTER puts Entropy in the regime of a device where one
     * loop iteration costs a millisecond: the spin trace is 1,2,3,...,N, so the
     * old check saw a full 64-tick harvest and waved it through while nothing
     * unpredictable had been absorbed. That regime is unreachable on a desktop
     * JVM by spinning, which is why it is forced.
     */
    static void entropyFailClosed() throws Exception {
        byte[] known = new byte[32];
        for (int i = 0; i < 32; i++) {
            known[i] = (byte) (0x33 ^ i);
        }
        Entropy.setStirModeForTests(Entropy.STIR_MODE_NO_JITTER);
        try {
            // Fresh install: no token, no vault key, no stored seed, and a device
            // whose clock jitter is a constant.
            Entropy.resetPoolForTests(known);
            Server s = new Server(new byte[][] { leafDer });
            TlsClient c = new TlsClient(s, s.clientOut, HOST, rootDer);
            try {
                c.handshake();
                throw new RuntimeException(
                        "FAIL: handshake ran with no jitter and no seed");
            } catch (TlsException e) {
                check(e.getMessage().indexOf("no usable entropy") >= 0,
                        "a zero-jitter, unseeded pool is refused by name, not by accident");
            }
            check(s.clientOut.size() == 0,
                    "the gate fires before ANY byte is published: nothing on the wire");

            // The same device, once it holds a real secret, is allowed through:
            // the seed is what the premaster's unpredictability now rests on, and
            // recovering it requires already holding the token.
            Entropy.resetPoolForTests(known);
            Entropy.seed(ascii("ghp_0123456789abcdefghijABCDEFGHIJklmnop"));
            Server s2 = new Server(new byte[][] { leafDer });
            TlsClient c2 = new TlsClient(s2, s2.clientOut, HOST, rootDer);
            c2.handshake();
            check(s2.clientFinishedOk,
                    "a seeded pool still handshakes on a jitter-free device");
            c2.close();

            // A one-byte or all-equal "seed" must NOT buy that pass. This is the
            // exact latch that made the old guard unreachable from the second
            // launch onward: rng.seed was written on every startup, so any
            // non-empty record set the flag forever.
            Entropy.resetPoolForTests(known);
            Entropy.seed(new byte[32]);
            Server s3 = new Server(new byte[][] { leafDer });
            TlsClient c3 = new TlsClient(s3, s3.clientOut, HOST, rootDer);
            try {
                c3.handshake();
                throw new RuntimeException("FAIL: an all-zero seed unlocked the gate");
            } catch (TlsException e) {
                check(e.getMessage().indexOf("no usable entropy") >= 0,
                        "32 zero bytes do not count as a device secret");
            }
        } finally {
            Entropy.setStirModeForTests(Entropy.STIR_MODE_REAL);
        }
    }

    /**
     * REGRESSION (second audit, finding 4). A successful handshake is where the
     * most real entropy this app ever sees has just been gathered, so the seed
     * carried into the next launch must be rewritten there. It used to be written
     * once, ~30ms into startup, and never again -- so a session's whole harvest
     * was discarded at exit.
     */
    static void entropySeedRollover() throws Exception {
        CaptureStore cap = new CaptureStore();
        Entropy.setSeedStore(cap);
        try {
            Server s = new Server(new byte[][] { leafDer });
            TlsClient c = new TlsClient(s, s.clientOut, HOST, rootDer);
            c.handshake();
            check(cap.calls == 1, "a successful handshake rewrites the persisted seed");
            check(cap.last != null && cap.last.length == Entropy.SEED_LEN,
                    "the rewritten seed is Entropy.SEED_LEN bytes");
            byte[] first = cap.last;
            c.close();
            check(cap.calls == 1, "closing does not write again (once per handshake)");

            Server s2 = new Server(new byte[][] { leafDer });
            TlsClient c2 = new TlsClient(s2, s2.clientOut, HOST, rootDer);
            c2.handshake();
            check(cap.calls == 2 && !eq(first, cap.last),
                    "the next handshake writes a different seed");
            c2.close();

            // A failed handshake must not write one: there is nothing to carry
            // forward, and the write is the last thing after done = true.
            int before = cap.calls;
            Server bad = new Server(new byte[][] { leafDer });
            bad.corruptFinished = true;
            TlsClient c3 = new TlsClient(bad, bad.clientOut, HOST, rootDer);
            try {
                c3.handshake();
                throw new RuntimeException("FAIL: forged Finished accepted");
            } catch (TlsException e) {
                check(cap.calls == before, "a failed handshake does not roll the seed");
            }
        } finally {
            Entropy.setSeedStore(null);
        }
    }

    // ---- 6. use before / after the handshake -------------------------------

    static void lifecycle() throws Exception {
        Server s = new Server(new byte[][] { leafDer });
        TlsClient c = new TlsClient(s, s.clientOut, HOST, rootDer);
        try {
            c.write(ascii("x"));
            throw new RuntimeException("FAIL: write before handshake accepted");
        } catch (TlsException e) {
            n++;
        }
        try {
            c.read();
            throw new RuntimeException("FAIL: read before handshake accepted");
        } catch (TlsException e) {
            n++;
        }
        c.handshake();
        try {
            c.handshake();
            throw new RuntimeException("FAIL: second handshake accepted");
        } catch (TlsException e) {
            n++;
        }
        // close() is best-effort and must never throw, even twice over.
        c.close();
        c.close();
        n++;
    }

    public static void main(String[] args) throws Exception {
        makeCerts();
        clientHello();
        helloFreshness();
        keyDerivation();
        pkcs1();
        fullHandshake();
        protocolErrors();
        entropyOrdering();
        entropyFailClosed();
        entropySeedRollover();
        lifecycle();
        System.out.println("ALL PASS " + n);
    }
}
