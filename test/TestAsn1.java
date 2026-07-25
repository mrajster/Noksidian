import nok.core.tls.Asn1;
import nok.core.tls.TlsException;

/**
 * Desktop tests for nok.core.tls.Asn1 (Java 1.3 syntax, CLDC-safe APIs only).
 *
 * Run by test.sh as a plain main(), compiled by the repo-pinned tools/jdk8
 * javac at -source 1.3 alongside nok/core itself, same as every other
 * suite. No JUnit, no ASN.1/BER library anywhere: every DER byte array
 * below is assembled by hand with a tiny cat() splice helper, since the
 * whole point of Asn1 is to be the one place in this app that understands
 * TLV framing.
 *
 * Asn1 sits underneath X509 (Task 8), which will point it at bytes read
 * straight off a TLS socket before any certificate signature has been
 * checked - so alongside the "happy path" walks (flat SEQUENCE, long-form
 * length, nesting, readAny, skip) this file spends about half its
 * assertions proving that malformed input throws TlsException and never
 * ArrayIndexOutOfBoundsException: truncated tag, truncated length, a
 * length that overruns the slice, an unrepresentable long-form length, and
 * BER's indefinite length (0x80), which DER forbids.
 */
public final class TestAsn1 {

    static int n = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        n++;
    }

    /** Array-equality assert that dumps both operands as hex on failure,
     *  mirroring TestAes.checkEq / TestAesCbc.checkEq. */
    static void checkEq(byte[] got, byte[] want, String name) {
        boolean ok = got != null && want != null && got.length == want.length;
        if (ok) {
            for (int i = 0; i < got.length; i++) {
                if (got[i] != want[i]) {
                    ok = false;
                    break;
                }
            }
        }
        if (!ok) {
            throw new RuntimeException("FAIL: " + name
                    + " got=" + hex(got) + " want=" + hex(want));
        }
        n++;
    }

    private static final char[] HEXC = {
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    };

    static String hex(byte[] b) {
        if (b == null) {
            return "null";
        }
        StringBuffer sb = new StringBuffer(b.length * 2);
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            sb.append(HEXC[v >>> 4]);
            sb.append(HEXC[v & 15]);
        }
        return sb.toString();
    }

    /** Splices two byte arrays end to end - the only "encoder" this file
     *  allows itself, used to build a TLV's bytes as tag+length then
     *  content, or a SEQUENCE's contents as one child TLV then the next. */
    static byte[] cat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Deterministic filler content for the long-form length cases; the
     *  exact values never matter, only that what comes back out matches
     *  what went in. */
    static byte[] pattern(int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) ((i * 89 + 41) & 0xff);
        }
        return b;
    }

    // ------------------------------------------------------------------
    // SEQUENCE of two INTEGERs, and hasMore() going false at the end.
    // ------------------------------------------------------------------
    static int suiteBasicSequence() {
        int before = n;
        byte[] intA = { 0x02, 0x01, 0x01 };
        byte[] intB = { 0x02, 0x01, 0x02 };
        byte[] seqContents = cat(intA, intB);
        byte[] seq = cat(new byte[] { 0x30, (byte) seqContents.length }, seqContents);

        Asn1 top = new Asn1(seq, 0, seq.length);
        check(top.tag() == 0x30, "top tag is SEQUENCE");
        check(top.hasMore(), "top hasMore before readSeq");
        Asn1 inner;
        try {
            inner = top.readSeq();
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: readSeq threw: " + e);
        }
        check(!top.hasMore(), "top exhausted after readSeq consumes the one TLV");

        try {
            check(inner.hasMore(), "inner hasMore before any reads");
            check(inner.tag() == 0x02, "inner first tag is INTEGER");
            checkEq(inner.readValue(0x02), new byte[] { 0x01 }, "first INTEGER value");
            check(inner.hasMore(), "inner hasMore between the two INTEGERs");
            checkEq(inner.readValue(0x02), new byte[] { 0x02 }, "second INTEGER value");
            check(!inner.hasMore(), "inner exhausted after both INTEGERs");
            check(inner.tag() == -1, "tag() is -1 once exhausted");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw: " + e);
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // Long-form lengths: 0x81 (200-byte) and 0x82 (300-byte) OCTET STRINGs,
    // plus a direct check of the static Asn1.len() decoder.
    // ------------------------------------------------------------------
    static int suiteLongForm() {
        int before = n;
        byte[] content200 = pattern(200);
        byte[] tlv200 = cat(new byte[] { 0x04, (byte) 0x81, (byte) 0xc8 }, content200);
        try {
            Asn1 r = new Asn1(tlv200, 0, tlv200.length);
            check(r.tag() == 0x04, "200-byte OCTET STRING tag");
            checkEq(r.readValue(0x04), content200, "200-byte OCTET STRING content");
            check(!r.hasMore(), "200-byte case exhausted after read");

            int[] off = new int[1];
            int declLen = Asn1.len(tlv200, 1, off);
            check(declLen == 200, "Asn1.len decodes 0x81 0xc8 as 200");
            check(off[0] == 3, "Asn1.len content offset for one length byte");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw (200-byte): " + e);
        }

        byte[] content300 = pattern(300);
        // 300 = 0x012c
        byte[] tlv300 = cat(new byte[] { 0x04, (byte) 0x82, 0x01, 0x2c }, content300);
        try {
            Asn1 r = new Asn1(tlv300, 0, tlv300.length);
            check(r.tag() == 0x04, "300-byte OCTET STRING tag");
            checkEq(r.readValue(0x04), content300, "300-byte OCTET STRING content");
            check(!r.hasMore(), "300-byte case exhausted after read");

            int[] off = new int[1];
            int declLen = Asn1.len(tlv300, 1, off);
            check(declLen == 300, "Asn1.len decodes 0x82 0x01 0x2c as 300");
            check(off[0] == 4, "Asn1.len content offset for two length bytes");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw (300-byte): " + e);
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // readAny(): full TLV (tag+length+contents), byte-for-byte, with its
    // length equal to the TLV's total encoded size.
    // ------------------------------------------------------------------
    static int suiteReadAny() {
        int before = n;
        byte[] intA = { 0x02, 0x01, 0x01 };
        byte[] intB = { 0x02, 0x01, 0x02 };
        byte[] seqContents = cat(intA, intB);
        try {
            Asn1 r = new Asn1(seqContents, 0, seqContents.length);
            byte[] any1 = r.readAny();
            checkEq(any1, intA, "readAny returns full first TLV (tag+len+value)");
            check(any1.length == 3, "readAny length equals encoded TLV size (short form)");
            byte[] any2 = r.readAny();
            checkEq(any2, intB, "readAny returns full second TLV");
            check(!r.hasMore(), "exhausted after both readAny calls");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw: " + e);
        }

        // Same check against a long-form-length TLV, where "total encoded
        // size" includes the multi-byte length field.
        byte[] content300 = pattern(300);
        byte[] tlv300 = cat(new byte[] { 0x04, (byte) 0x82, 0x01, 0x2c }, content300);
        try {
            Asn1 r = new Asn1(tlv300, 0, tlv300.length);
            byte[] any = r.readAny();
            checkEq(any, tlv300, "readAny matches full long-form TLV bytes");
            check(any.length == tlv300.length, "readAny length matches long-form TLV size");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw (long-form readAny): " + e);
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // Nesting: SEQUENCE inside SEQUENCE, walked with two readSeq() calls;
    // and readSeqOf() asserting an arbitrary constructed tag (context [0]).
    // ------------------------------------------------------------------
    static int suiteNesting() {
        int before = n;
        byte[] innerInt = { 0x02, 0x01, 0x05 };
        byte[] innerSeq = cat(new byte[] { 0x30, (byte) innerInt.length }, innerInt);
        byte[] outerSeq = cat(new byte[] { 0x30, (byte) innerSeq.length }, innerSeq);

        try {
            Asn1 outer = new Asn1(outerSeq, 0, outerSeq.length);
            Asn1 mid = outer.readSeq();
            check(!outer.hasMore(), "outer exhausted after entering it once");
            check(mid.tag() == 0x30, "mid's next TLV is the inner SEQUENCE");
            Asn1 innermost = mid.readSeq();
            check(!mid.hasMore(), "mid exhausted after entering the inner SEQUENCE");
            checkEq(innermost.readValue(0x02), new byte[] { 0x05 }, "nested INTEGER value");
            check(!innermost.hasMore(), "innermost exhausted");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw: " + e);
        }

        // readSeqOf against a context-specific constructed tag [0] (0xa0),
        // as X509 will need for a certificate's version field.
        byte[] ctxContent = { 0x02, 0x01, 0x09 };
        byte[] ctxTlv = cat(new byte[] { (byte) 0xa0, (byte) ctxContent.length }, ctxContent);
        try {
            Asn1 good = new Asn1(ctxTlv, 0, ctxTlv.length);
            Asn1 sub = good.readSeqOf(Asn1.TAG_CTX0);
            checkEq(sub.readValue(0x02), new byte[] { 0x09 }, "value inside [0]-tagged TLV");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw (readSeqOf 0xa0): " + e);
        }
        try {
            Asn1 bad = new Asn1(ctxTlv, 0, ctxTlv.length);
            bad.readSeqOf(Asn1.TAG_CTX3);
            check(false, "readSeqOf with the wrong constructed tag should throw");
        } catch (TlsException e) {
            n++;
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // readValue() with a wrong expected tag throws TlsException.
    // ------------------------------------------------------------------
    static int suiteWrongTag() {
        int before = n;
        byte[] intA = { 0x02, 0x01, 0x01 };
        try {
            Asn1 r = new Asn1(intA, 0, intA.length);
            r.readValue(0x03); // it is an INTEGER (0x02), not a BIT STRING (0x03)
            check(false, "readValue with wrong expected tag should throw");
        } catch (TlsException e) {
            n++;
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // skip(): advances exactly one TLV, leaving the next one intact.
    // ------------------------------------------------------------------
    static int suiteSkip() {
        int before = n;
        byte[] intA = { 0x02, 0x01, 0x01 };
        byte[] intB = { 0x02, 0x01, 0x02 };
        byte[] seqContents = cat(intA, intB);
        try {
            Asn1 r = new Asn1(seqContents, 0, seqContents.length);
            r.skip();
            check(r.hasMore(), "one TLV remains after skipping the first");
            checkEq(r.readValue(0x02), new byte[] { 0x02 }, "second INTEGER survives the skip");
            check(!r.hasMore(), "exhausted after reading the surviving TLV");
        } catch (TlsException e) {
            throw new RuntimeException("FAIL: unexpected throw: " + e);
        }
        return n - before;
    }

    // ------------------------------------------------------------------
    // Malformed input: every case throws TlsException, never AIOOBE.
    // ------------------------------------------------------------------
    static int suiteMalformed() {
        int before = n;

        // Empty buffer: no tag at all.
        byte[] empty = new byte[0];
        Asn1 rEmpty = new Asn1(empty, 0, 0);
        check(rEmpty.tag() == -1, "empty buffer: tag() is -1, not a throw");
        check(!rEmpty.hasMore(), "empty buffer: hasMore is false");
        try {
            rEmpty.skip();
            check(false, "empty buffer: skip() should throw");
        } catch (TlsException e) {
            n++;
        }

        // Tag present, but no length byte follows.
        byte[] tagOnly = { 0x30 };
        try {
            new Asn1(tagOnly, 0, tagOnly.length).skip();
            check(false, "tag with no length byte should throw");
        } catch (TlsException e) {
            n++;
        }

        // Length field claims more content bytes than actually remain.
        byte[] overrun = { 0x02, 0x05, 0x01, 0x02 }; // INTEGER, declared len 5, only 2 present
        try {
            new Asn1(overrun, 0, overrun.length).readValue(0x02);
            check(false, "length running past the end of the slice should throw");
        } catch (TlsException e) {
            n++;
        }

        // BER indefinite length (0x80) is not legal DER.
        byte[] indefinite = { 0x30, (byte) 0x80, 0x00, 0x00 };
        try {
            new Asn1(indefinite, 0, indefinite.length).skip();
            check(false, "indefinite length 0x80 should throw");
        } catch (TlsException e) {
            n++;
        }
        try {
            Asn1.len(indefinite, 1, new int[1]);
            check(false, "Asn1.len on 0x80 directly should throw");
        } catch (TlsException e) {
            n++;
        }

        // Long-form length-of-length too large to be legitimate (>4 bytes).
        byte[] hugeLenOfLen = { (byte) 0x85, 1, 2, 3, 4, 5 };
        try {
            Asn1.len(hugeLenOfLen, 0, new int[1]);
            check(false, "length-of-length > 4 should throw");
        } catch (TlsException e) {
            n++;
        }

        // Long-form length that overflows a signed 32-bit int (sign bit set).
        byte[] overflow = { (byte) 0x84, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff };
        try {
            Asn1.len(overflow, 0, new int[1]);
            check(false, "length overflow into negative should throw");
        } catch (TlsException e) {
            n++;
        }

        // len() itself, called past the end of the array.
        try {
            Asn1.len(new byte[0], 0, new int[1]);
            check(false, "Asn1.len at off >= b.length should throw");
        } catch (TlsException e) {
            n++;
        }

        return n - before;
    }

    public static void main(String[] args) throws Exception {
        int nBasic = suiteBasicSequence();
        int nLong = suiteLongForm();
        int nAny = suiteReadAny();
        int nNest = suiteNesting();
        int nWrong = suiteWrongTag();
        int nSkip = suiteSkip();
        int nMalformed = suiteMalformed();
        System.out.println("basic-sequence: " + nBasic);
        System.out.println("long-form: " + nLong);
        System.out.println("read-any: " + nAny);
        System.out.println("nesting: " + nNest);
        System.out.println("wrong-tag: " + nWrong);
        System.out.println("skip: " + nSkip);
        System.out.println("malformed: " + nMalformed);
        System.out.println("ALL PASS " + n);
    }
}
