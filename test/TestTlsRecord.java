import nok.core.tls.TlsRecord;
import nok.core.tls.TlsException;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Desktop tests for nok.core.tls.TlsRecord (TLS 1.2 CBC record layer for
 * TLS_RSA_WITH_AES_128_CBC_SHA: MAC-then-encrypt, explicit per-record IV).
 *
 * Compiled by tools/jdk8 javac at -source 1.3 alongside nok/core, so this file is held
 * to the same phone dialect as the class under test (no generics, no for-each, no
 * autoboxing, no varargs) even though it runs on the desktop JDK. Failure is a thrown
 * RuntimeException, which exits non-zero and trips `set -e` in test.sh.
 *
 * A round trip on its own proves nothing about the WIRE format: a record layer that
 * MACs the wrong fields, orders plaintext and MAC the other way round or pads with the
 * wrong value is perfectly self-consistent and would still open everything it sealed,
 * then fail against api.github.com with an unexplainable bad_record_mac. So the primary
 * oracle here is javax.crypto (Mac "HmacSHA1" + Cipher "AES/CBC/NoPadding") rebuilding
 * the record byte for byte straight out of RFC 5246 6.2.3.2, and seal() is compared
 * against THAT. The round trips, sequence-number and tamper suites then cover what the
 * oracle cannot: state that advances across records, and rejection behaviour.
 *
 * Two TlsRecord instances are used everywhere, constructed with the client and server
 * key pairs swapped - that is exactly the relationship between the two ends of a
 * connection, so what `client` seals `server` opens, each using its own sequence number.
 *
 * Suites:
 *  - wire format vs javax.crypto, several lengths, across advancing sequence numbers
 *  - round trip at 0, 1, 15, 16, 17, 20, 100, 1000 and 16384 (2^14, the TLSPlaintext cap)
 *  - sequence numbers advance, and out-of-order / replayed records fail
 *  - padding is never zero-length: a full 16-byte block when the content already aligns
 *  - fragment length is exactly 16 + roundUp16(plainLen + 20)
 *  - tamper: ciphertext bit flip, IV bit flip, truncation, ragged length, empty record
 *  - content-type binding: sealed as 23, opened as 22, must fail
 */
public class TestTlsRecord {

    // Assertion counter, never reset; each suite prints (n - start) so a block that
    // stops running shows up as a shrunken count rather than as a silent pass.
    static int n = 0;

    static final int CT_HANDSHAKE = 22;
    static final int CT_APPDATA = 23;

    // Fixed keys. Distinct byte patterns per key so a swapped-argument bug in the
    // constructor (client MAC key used for the server direction, say) cannot pass.
    static final byte[] C_MAC = fill(20, 0x11, 1);
    static final byte[] S_MAC = fill(20, 0x71, 3);
    static final byte[] C_KEY = fill(16, 0x21, 5);
    static final byte[] S_KEY = fill(16, 0x91, 7);

    static void check(boolean cond, String name) {
        if (!cond) throw new RuntimeException("FAIL: " + name);
        n++;
    }

    static void checkEq(byte[] got, byte[] want, String name) {
        boolean ok = got != null && want != null && got.length == want.length;
        if (ok) {
            for (int i = 0; i < got.length; i++) {
                if (got[i] != want[i]) { ok = false; break; }
            }
        }
        if (!ok) {
            throw new RuntimeException("FAIL: " + name + "\n  got  " + hex(got) + "\n  want " + hex(want));
        }
        n++;
    }

    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuffer sb = new StringBuffer();
        sb.append("len=").append(b.length).append(" ");
        int lim = b.length < 64 ? b.length : 64;
        for (int i = 0; i < lim; i++) {
            int v = b[i] & 0xff;
            sb.append("0123456789abcdef".charAt(v >> 4));
            sb.append("0123456789abcdef".charAt(v & 15));
        }
        if (lim < b.length) sb.append("...");
        return sb.toString();
    }

    static byte[] fill(int len, int seed, int step) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) (seed + i * step);
        return b;
    }

    /** Deterministic plaintext: a length-dependent seed so two different lengths never
     *  share a prefix, which is what makes an off-by-one in the copy visible. */
    static byte[] plainOf(int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) (i * 31 + len * 7 + 5);
        return b;
    }

    static byte[] ivOf(int k) {
        return fill(16, 0xa0 + k, 13);
    }

    static TlsRecord client() {
        return new TlsRecord(C_MAC, S_MAC, C_KEY, S_KEY);
    }

    /** The peer view: what the client writes with its own keys, the server reads with
     *  them, so the two key pairs are handed over swapped. */
    static TlsRecord server() {
        return new TlsRecord(S_MAC, C_MAC, S_KEY, C_KEY);
    }

    // ---------------------------------------------------------------- oracle

    /**
     * RFC 5246 6.2.3.2 rebuilt with the JDK's own primitives: the seq_num || type ||
     * version || length header is MACed with the PLAINTEXT length, the MAC goes after
     * the plaintext, padding fills to the AES block with padLen copies of (padLen-1),
     * and the explicit IV is prepended to the ciphertext rather than fed through it.
     */
    static byte[] oracleSeal(byte[] macKey, byte[] encKey, long seq, int type,
                             byte[] plain, byte[] iv) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        d.writeLong(seq);
        d.writeByte(type);
        d.writeByte(3);
        d.writeByte(3);
        d.writeShort(plain.length);
        d.write(plain);
        d.flush();

        Mac m = Mac.getInstance("HmacSHA1");
        m.init(new SecretKeySpec(macKey, "HmacSHA1"));
        byte[] mac = m.doFinal(bo.toByteArray());

        int content = plain.length + 20;
        int padLen = 16 - (content % 16);          // 1..16, never 0
        byte[] padded = new byte[content + padLen];
        System.arraycopy(plain, 0, padded, 0, plain.length);
        System.arraycopy(mac, 0, padded, plain.length, 20);
        for (int i = content; i < padded.length; i++) padded[i] = (byte) (padLen - 1);

        byte[] ct = oracleEncrypt(encKey, iv, padded);
        byte[] out = new byte[16 + ct.length];
        System.arraycopy(iv, 0, out, 0, 16);
        System.arraycopy(ct, 0, out, 16, ct.length);
        return out;
    }

    static byte[] oracleEncrypt(byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    /** Decrypts a fragment (iv || ciphertext) back to the padded content, so the test can
     *  look at the padding bytes themselves instead of inferring them from a length. */
    static byte[] oracleOpenRaw(byte[] key, byte[] fragment) throws Exception {
        byte[] iv = new byte[16];
        System.arraycopy(fragment, 0, iv, 0, 16);
        byte[] body = new byte[fragment.length - 16];
        System.arraycopy(fragment, 16, body, 0, body.length);
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return c.doFinal(body);
    }

    // ---------------------------------------------------------------- suites

    /**
     * seal() must be byte-identical to the oracle, including across advancing sequence
     * numbers - the same plaintext sealed twice must differ, because seq_num is under
     * the MAC. Both content types are exercised since the type is a MACed field too.
     */
    static void testWireFormatVsJca() throws Exception {
        int start = n;
        int[] lens = {0, 1, 12, 15, 16, 17, 20, 100, 1000};
        TlsRecord c = client();
        long seq = 0;
        for (int i = 0; i < lens.length; i++) {
            byte[] plain = plainOf(lens[i]);
            byte[] iv = ivOf(i);
            int type = (i % 2 == 0) ? CT_APPDATA : CT_HANDSHAKE;
            byte[] got = c.seal(type, plain, iv);
            byte[] want = oracleSeal(C_MAC, C_KEY, seq, type, plain, iv);
            checkEq(got, want, "seal matches RFC 5246 oracle, len " + lens[i] + " seq " + seq);
            seq++;
        }

        // Same plaintext, same IV, same type, later sequence number: the record must
        // change, which is the only direct evidence that seq_num reached the MAC input.
        TlsRecord c2 = client();
        byte[] p = plainOf(64);
        byte[] iv = ivOf(1);
        byte[] r0 = c2.seal(CT_APPDATA, p, iv);
        byte[] r1 = c2.seal(CT_APPDATA, p, iv);
        boolean same = r0.length == r1.length;
        if (same) {
            for (int i = 0; i < r0.length; i++) {
                if (r0[i] != r1[i]) { same = false; break; }
            }
        }
        check(!same, "seq_num changes the record for identical input");
        checkEq(r1, oracleSeal(C_MAC, C_KEY, 1L, CT_APPDATA, p, iv), "second record matches oracle at seq 1");

        System.out.println("wire-format suite: " + (n - start) + " pass");
    }

    /** Round trip through the peer, at every boundary length that the padding maths can
     *  trip over plus the 2^14 TLSPlaintext maximum. */
    static void testRoundTrip() throws Exception {
        int start = n;
        int[] lens = {0, 1, 15, 16, 17, 20, 100, 1000, 16384};
        for (int i = 0; i < lens.length; i++) {
            TlsRecord c = client();
            TlsRecord s = server();
            byte[] plain = plainOf(lens[i]);
            byte[] frag = c.seal(CT_APPDATA, plain, ivOf(i));
            byte[] back = s.open(CT_APPDATA, frag);
            checkEq(back, plain, "round trip len " + lens[i]);
        }

        // Handshake records (Finished, and everything after CCS) go through the same
        // path, so the type must not be special-cased anywhere.
        TlsRecord c = client();
        TlsRecord s = server();
        byte[] fin = plainOf(16);
        checkEq(s.open(CT_HANDSHAKE, c.seal(CT_HANDSHAKE, fin, ivOf(2))), fin, "round trip contentType 22");

        System.out.println("round-trip suite: " + (n - start) + " pass");
    }

    /**
     * The sequence numbers are the only anti-replay/anti-reorder mechanism in the record
     * layer (there is no nonce in the plaintext), so both directions have to advance
     * exactly once per record and a record presented at the wrong position must fail.
     */
    static void testSequenceNumbers() throws Exception {
        int start = n;
        TlsRecord c = client();
        TlsRecord s = server();
        byte[] a = plainOf(30);
        byte[] b = plainOf(31);
        byte[] d = plainOf(32);
        byte[] ra = c.seal(CT_APPDATA, a, ivOf(0));
        byte[] rb = c.seal(CT_APPDATA, b, ivOf(1));
        byte[] rd = c.seal(CT_APPDATA, d, ivOf(2));

        checkEq(s.open(CT_APPDATA, ra), a, "in-order record 0");
        checkEq(s.open(CT_APPDATA, rb), b, "in-order record 1");
        checkEq(s.open(CT_APPDATA, rd), d, "in-order record 2");

        // Replay of a record already consumed: seqIn has moved on, so the MAC input differs.
        TlsRecord s2 = server();
        checkEq(s2.open(CT_APPDATA, ra), a, "record 0 opens at seqIn 0");
        check(opensFail(s2, CT_APPDATA, ra), "replay of record 0 rejected at seqIn 1");

        // Out of order: record 1 offered first.
        TlsRecord s3 = server();
        check(opensFail(s3, CT_APPDATA, rb), "record 1 rejected at seqIn 0");
        check(opensFail(s3, CT_APPDATA, rd), "record 2 rejected at seqIn 0");
        // A failed open must not have consumed a sequence number, or one corrupt record
        // would desynchronise a connection that is about to be torn down anyway.
        checkEq(s3.open(CT_APPDATA, ra), a, "seqIn not advanced by a failed open");

        System.out.println("sequence suite: " + (n - start) + " pass");
    }

    /**
     * TLS padding is never zero bytes: the length byte is itself part of the padding, so
     * content that already lands on a block boundary gets a WHOLE extra block. Getting
     * this wrong is invisible at every other length, and only shows up as a server
     * rejecting one record in sixteen.
     */
    static void testPaddingShape() throws Exception {
        int start = n;
        // plain 12 + mac 20 = 32, already a multiple of 16.
        byte[] plain = plainOf(12);
        TlsRecord c = client();
        byte[] frag = c.seal(CT_APPDATA, plain, ivOf(4));
        check(frag.length == 16 + 32 + 16, "aligned content still gets a full 16-byte pad block");

        byte[] padded = oracleOpenRaw(C_KEY, frag);
        check(padded.length == 48, "padded content is 48 bytes");
        boolean ok = true;
        for (int i = 32; i < 48; i++) {
            if ((padded[i] & 0xff) != 15) ok = false;
        }
        check(ok, "all 16 padding bytes equal padLen-1 (15)");

        // The generic case: 100 + 20 = 120, so 8 bytes of padding, value 7.
        byte[] frag2 = client().seal(CT_APPDATA, plainOf(100), ivOf(5));
        byte[] padded2 = oracleOpenRaw(C_KEY, frag2);
        check(padded2.length == 128, "100-byte plaintext pads to 128");
        boolean ok2 = true;
        for (int i = 120; i < 128; i++) {
            if ((padded2[i] & 0xff) != 7) ok2 = false;
        }
        check(ok2, "8 padding bytes each equal 7");

        System.out.println("padding suite: " + (n - start) + " pass");
    }

    /** Fragment length is exactly 16 (explicit IV) + roundUp16(plainLen + 20). */
    static void testFragmentLength() throws Exception {
        int start = n;
        int[] lens = {0, 12, 16, 17, 100, 1000, 16384};
        for (int i = 0; i < lens.length; i++) {
            int content = lens[i] + 20;
            int padLen = 16 - (content % 16);
            int want = 16 + content + padLen;
            byte[] frag = client().seal(CT_APPDATA, plainOf(lens[i]), ivOf(i));
            check(frag.length == want, "fragment length for plain " + lens[i] + " is " + want);
            check(padLen >= 1 && padLen <= 16, "padLen in 1..16 for plain " + lens[i]);
        }
        System.out.println("fragment-length suite: " + (n - start) + " pass");
    }

    /** Every corruption a network attacker can apply to a fragment must end as a
     *  TlsException and never as a returned plaintext. */
    static void testTamper() throws Exception {
        int start = n;
        byte[] plain = plainOf(200);

        // ciphertext body bit flip, at several positions including the last block
        byte[] frag = client().seal(CT_APPDATA, plain, ivOf(6));
        int[] pos = {16, 40, frag.length - 21, frag.length - 1};
        for (int i = 0; i < pos.length; i++) {
            byte[] t = copy(frag);
            t[pos[i]] ^= 0x01;
            check(opensFail(server(), CT_APPDATA, t), "bit flip at offset " + pos[i] + " rejected");
        }

        // explicit IV bit flip: only the first plaintext block changes, but that block is
        // under the MAC, so it must still be caught.
        byte[] tiv = copy(frag);
        tiv[0] ^= 0x80;
        check(opensFail(server(), CT_APPDATA, tiv), "bit flip in the explicit IV rejected");

        // truncation, by a whole block (still block-aligned) and by a ragged amount
        check(opensFail(server(), CT_APPDATA, head(frag, frag.length - 16)), "truncated by one block rejected");
        check(opensFail(server(), CT_APPDATA, head(frag, frag.length - 5)), "truncated by 5 bytes rejected");

        // body not a multiple of the AES block size
        byte[] ragged = new byte[16 + 17];
        System.arraycopy(frag, 0, ragged, 0, ragged.length);
        check(opensFail(server(), CT_APPDATA, ragged), "ragged body length rejected");

        // degenerate sizes: nothing at all, IV only, and one block of body (too short to
        // hold a 20-byte MAC plus at least one padding byte)
        check(opensFail(server(), CT_APPDATA, new byte[0]), "empty record rejected");
        check(opensFail(server(), CT_APPDATA, head(frag, 16)), "IV-only record rejected");
        check(opensFail(server(), CT_APPDATA, head(frag, 32)), "single-block body rejected");

        // an all-zero body decrypts to garbage: whatever the last byte claims as padLen,
        // the padding or the MAC has to fail
        byte[] zeros = new byte[16 + 48];
        System.arraycopy(frag, 0, zeros, 0, 16);
        check(opensFail(server(), CT_APPDATA, zeros), "garbage body rejected");

        System.out.println("tamper suite: " + (n - start) + " pass");
    }

    /** The content type is a MACed field, so a record moved from one type to another
     *  (application data replayed as handshake, say) must not verify. */
    static void testContentTypeBinding() throws Exception {
        int start = n;
        byte[] plain = plainOf(48);
        byte[] frag = client().seal(CT_APPDATA, plain, ivOf(7));
        check(opensFail(server(), CT_HANDSHAKE, frag), "type 23 sealed, type 22 opened, rejected");
        checkEq(server().open(CT_APPDATA, frag), plain, "same record opens under its own type");

        byte[] hs = client().seal(CT_HANDSHAKE, plain, ivOf(8));
        check(opensFail(server(), CT_APPDATA, hs), "type 22 sealed, type 23 opened, rejected");
        check(opensFail(server(), 21, hs), "type 22 sealed, alert type 21 opened, rejected");

        System.out.println("content-type suite: " + (n - start) + " pass");
    }

    /**
     * The other half of the oracle: records the JDK built, opened by open(). Round trips
     * only prove seal() and open() agree with EACH OTHER; this proves open() accepts what
     * a conforming server actually sends, which is the direction that decides whether the
     * handshake's Finished message from api.github.com can be read at all.
     */
    static void testOpenAcceptsJcaRecord() throws Exception {
        int start = n;
        // server() reads with C_MAC/C_KEY, so the oracle builds with those.
        int[] lens = {0, 1, 15, 16, 17, 100, 1000};
        for (int i = 0; i < lens.length; i++) {
            byte[] plain = plainOf(lens[i]);
            byte[] frag = oracleSeal(C_MAC, C_KEY, 0L, CT_APPDATA, plain, ivOf(i));
            checkEq(server().open(CT_APPDATA, frag), plain, "opens a JCA-built record, len " + lens[i]);
        }

        // Three consecutive records built at seq 0,1,2 must open in sequence.
        TlsRecord s = server();
        for (int i = 0; i < 3; i++) {
            byte[] plain = plainOf(40 + i);
            byte[] frag = oracleSeal(C_MAC, C_KEY, (long) i, CT_APPDATA, plain, ivOf(i));
            checkEq(s.open(CT_APPDATA, frag), plain, "opens JCA-built record at seq " + i);
        }
        System.out.println("open-vs-JCA suite: " + (n - start) + " pass");
    }

    /**
     * Padding cases a conforming peer may legitimately produce, and ones a hostile one
     * will. Built by encrypting a chosen padded buffer with the read key directly, which
     * is the only way to control what open() sees after decryption.
     */
    static void testCraftedPadding() throws Exception {
        int start = n;

        // RFC 5246 6.2.3.2 permits padding LONGER than the minimum (up to 255 + the
        // length byte) as long as the total stays block-aligned. Nothing common sends it,
        // but a peer that does must not be rejected: 10 + 20 = 30 content, 50 bytes of
        // padding valued 49, total 80.
        byte[] plain = plainOf(10);
        byte[] padded = new byte[80];
        System.arraycopy(plain, 0, padded, 0, 10);
        System.arraycopy(jcaMac(C_MAC, 0L, CT_APPDATA, plain), 0, padded, 10, 20);
        for (int i = 30; i < 80; i++) padded[i] = (byte) 49;
        checkEq(server().open(CT_APPDATA, wrap(C_KEY, ivOf(3), padded)), plain, "50 bytes of legal padding accepted");

        // One padding byte (value 0) is the minimum a peer may send: 43 + 20 = 63, +1 = 64.
        byte[] p2 = plainOf(43);
        byte[] padded2 = new byte[64];
        System.arraycopy(p2, 0, padded2, 0, 43);
        System.arraycopy(jcaMac(C_MAC, 0L, CT_APPDATA, p2), 0, padded2, 43, 20);
        padded2[63] = 0;
        checkEq(server().open(CT_APPDATA, wrap(C_KEY, ivOf(4), padded2)), p2, "single 0x00 padding byte accepted");

        // One padding byte holding the wrong value for its own count is impossible, so
        // the smallest real corruption is one wrong byte inside an otherwise valid pad.
        byte[] padded3 = new byte[80];
        System.arraycopy(padded, 0, padded3, 0, 80);
        padded3[40] = (byte) 48;
        check(opensFail(server(), CT_APPDATA, wrap(C_KEY, ivOf(5), padded3)), "one wrong byte inside the pad rejected");

        // A claimed padLen of 256 in a 48-byte buffer: the padding cannot fit, and neither
        // can the MAC. Must be a TlsException, never an index out of bounds.
        byte[] padded4 = new byte[48];
        for (int i = 0; i < 48; i++) padded4[i] = (byte) 0xff;
        check(opensFail(server(), CT_APPDATA, wrap(C_KEY, ivOf(6), padded4)), "claimed padLen 256 in 48 bytes rejected");

        // Padding perfectly valid, MAC bytes zeroed: the pad-valid/MAC-invalid path, which
        // must be indistinguishable from the pad-invalid one.
        byte[] padded5 = new byte[80];
        System.arraycopy(padded, 0, padded5, 0, 80);
        for (int i = 10; i < 30; i++) padded5[i] = 0;
        check(opensFail(server(), CT_APPDATA, wrap(C_KEY, ivOf(7), padded5)), "valid padding, wrong MAC rejected");

        System.out.println("crafted-padding suite: " + (n - start) + " pass");
    }

    /**
     * Fuzz: random bodies decrypt to random padding claims, sweeping the whole 1..256
     * padLen range and every "the padding runs off the front of the buffer" case. Every
     * one must come back as a TlsException - opensFail rethrows anything else, so an
     * ArrayIndexOutOfBoundsException out of the constant-time loop fails the run. The
     * seed is fixed so a failure is replayable.
     */
    static void testFuzzGarbage() throws Exception {
        int start = n;
        java.util.Random rnd = new java.util.Random(11);
        boolean allRejected = true;
        for (int i = 0; i < 400; i++) {
            int blocks = 2 + rnd.nextInt(8);
            byte[] frag = new byte[16 + blocks * 16];
            rnd.nextBytes(frag);
            if (!opensFail(server(), CT_APPDATA, frag)) allRejected = false;
        }
        check(allRejected, "400 random fragments all rejected, none escaped as plaintext");
        System.out.println("fuzz suite: " + (n - start) + " pass");
    }

    // ---------------------------------------------------------------- helpers

    static byte[] jcaMac(byte[] macKey, long seq, int type, byte[] plain) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        d.writeLong(seq);
        d.writeByte(type);
        d.writeByte(3);
        d.writeByte(3);
        d.writeShort(plain.length);
        d.write(plain);
        d.flush();
        Mac m = Mac.getInstance("HmacSHA1");
        m.init(new SecretKeySpec(macKey, "HmacSHA1"));
        return m.doFinal(bo.toByteArray());
    }

    /** Encrypts a chosen padded buffer under the read key into a fragment, so a test can
     *  dictate exactly what open() sees after decryption. */
    static byte[] wrap(byte[] key, byte[] iv, byte[] padded) throws Exception {
        byte[] ct = oracleEncrypt(key, iv, padded);
        byte[] out = new byte[16 + ct.length];
        System.arraycopy(iv, 0, out, 0, 16);
        System.arraycopy(ct, 0, out, 16, ct.length);
        return out;
    }

    /** True when open() rejects with a TlsException. Any other Throwable propagates:
     *  an ArrayIndexOutOfBoundsException out of a hostile record is a bug, not a pass. */
    static boolean opensFail(TlsRecord r, int type, byte[] record) throws Exception {
        try {
            r.open(type, record);
            return false;
        } catch (TlsException e) {
            return true;
        }
    }

    static byte[] copy(byte[] b) {
        byte[] o = new byte[b.length];
        System.arraycopy(b, 0, o, 0, b.length);
        return o;
    }

    static byte[] head(byte[] b, int len) {
        byte[] o = new byte[len];
        System.arraycopy(b, 0, o, 0, len);
        return o;
    }

    /**
     * Wire format first: if seal() does not match the RFC, every round trip below it is
     * a self-consistent illusion and the tamper results mean nothing.
     */
    public static void main(String[] args) throws Exception {
        testWireFormatVsJca();
        testOpenAcceptsJcaRecord();
        testRoundTrip();
        testSequenceNumbers();
        testPaddingShape();
        testFragmentLength();
        testTamper();
        testCraftedPadding();
        testFuzzGarbage();
        testContentTypeBinding();
        System.out.println("ALL PASS " + n);
    }
}
