package nok.core.tls;

/**
 * Minimal cursor-style reader for DER-encoded ASN.1 (X.690), enough to walk
 * an X.509 certificate: tag/length/value (TLV) framing only, no support for
 * BER's indefinite-length form and no decoding of tag-specific content -
 * callers interpret the returned bytes (an INTEGER's two's-complement bytes,
 * an OID's arc encoding, a UTCTime string) themselves.
 *
 * An instance is a read-only view over a slice [off, off+len) of a caller-
 * owned byte[]; it never copies the backing array, only the bytes handed
 * back by readValue/readAny. Entering a constructed value (readSeq /
 * readSeqOf) yields a fresh Asn1 scoped to exactly that value's contents,
 * so a sub-reader can never walk past its parent's boundary into a sibling
 * TLV - which is what makes readSeq() both "enter" and "bounds" at once.
 *
 * ROBUSTNESS IS SECURITY HERE: every byte this class parses arrives over
 * the network before any signature has been checked (X509.verifiedBy runs
 * after the tbsCertificate has already been walked once to capture it
 * verbatim via readAny). Every read therefore bounds-checks against the
 * slice before touching the array and throws TlsException instead of
 * letting an ArrayIndexOutOfBoundsException escape, on: a truncated tag (no
 * bytes left), a truncated length (tag present but no length byte, or a
 * long-form length whose count byte promises more length bytes than
 * remain), a length that runs past the end of the slice, a negative or
 * 32-bit-overflowing long-form length, and BER's indefinite length (0x80),
 * which DER forbids outright.
 *
 * Java 1.3 / CLDC 1.1 only. No javax imports.
 */
public final class Asn1 {

    /** SEQUENCE (and SEQUENCE OF). */
    public static final int TAG_SEQUENCE = 0x30;
    /** SET (and SET OF); appears in X.509 RDNs (subject/issuer DN). */
    public static final int TAG_SET = 0x31;
    public static final int TAG_INTEGER = 0x02;
    public static final int TAG_BIT_STRING = 0x03;
    public static final int TAG_OCTET_STRING = 0x04;
    public static final int TAG_NULL = 0x05;
    public static final int TAG_OID = 0x06;
    public static final int TAG_PRINTABLE_STRING = 0x13;
    public static final int TAG_IA5_STRING = 0x16;
    public static final int TAG_UTC_TIME = 0x17;
    public static final int TAG_GENERALIZED_TIME = 0x18;
    /** Context-specific constructed [0], e.g. a certificate's version field. */
    public static final int TAG_CTX0 = 0xa0;
    /** Context-specific constructed [3], e.g. a certificate's extensions field. */
    public static final int TAG_CTX3 = 0xa3;

    // Backing array is shared with the caller (and with every sub-reader cut
    // from it via readSeq/readSeqOf) - never copied, never mutated. pos is the
    // only mutable field: the read cursor. end is the exclusive boundary of
    // this reader's slice; no read may look at or past buf[end].
    private final byte[] buf;
    private int pos;
    private final int end;

    /**
     * Views buf[off, off+len). off/len are clamped into buf's own bounds
     * rather than throwing, since this constructor has no throws clause in
     * the required API: a caller-side mistake here degrades to an empty or
     * shorter slice, which the read methods then report as a normal
     * truncated-input TlsException instead of a raw AIOOBE escaping a
     * constructor.
     */
    public Asn1(byte[] buf, int off, int len) {
        this.buf = buf;
        int arrLen = (buf == null) ? 0 : buf.length;
        if (off < 0) {
            off = 0;
        }
        if (off > arrLen) {
            off = arrLen;
        }
        int e = off + len;
        if (len < 0 || e < off || e > arrLen) {
            e = arrLen;
        }
        this.pos = off;
        this.end = e;
    }

    /** True while at least one more TLV can be read in this slice. */
    public boolean hasMore() {
        return pos < end;
    }

    /**
     * Tag byte of the next TLV (0-255), without advancing the cursor;
     * -1 if the slice is exhausted. Deliberately does not validate that a
     * length byte follows - callers that only need to dispatch on the tag
     * (e.g. "is this an OID or a NULL") can do so before committing to a
     * read that would throw on a truncated length.
     */
    public int tag() {
        if (pos >= end) {
            return -1;
        }
        return buf[pos] & 0xff;
    }

    /** Enters the next SEQUENCE (0x30): sub-reader over its contents, cursor
     *  advances past the whole TLV. Shorthand for readSeqOf(TAG_SEQUENCE). */
    public Asn1 readSeq() throws TlsException {
        return readSeqOf(TAG_SEQUENCE);
    }

    /**
     * Enters the next TLV, asserting its tag equals expectedTag (any
     * constructed tag: SEQUENCE 0x30, SET 0x31, a context-specific
     * constructed field like 0xa0/0xa3). Returns a fresh Asn1 scoped to
     * exactly the value's contents; the cursor of this reader advances past
     * the whole TLV (tag + length + contents).
     */
    public Asn1 readSeqOf(int expectedTag) throws TlsException {
        int[] tlv = peekTlv();
        if (tlv[0] != expectedTag) {
            throw new TlsException("Asn1: expected tag " + hex(expectedTag)
                    + " got " + hex(tlv[0]));
        }
        Asn1 sub = new Asn1(buf, tlv[1], tlv[2]);
        pos = tlv[3];
        return sub;
    }

    /**
     * Contents bytes (value only, no tag/length) of the next TLV, asserting
     * its tag equals expectedTag; cursor advances past the whole TLV.
     * Throws TlsException - not ClassCastException-style silent corruption -
     * when the tag differs, since a wrong tag here almost always means the
     * certificate is malformed or lies about its own structure.
     */
    public byte[] readValue(int expectedTag) throws TlsException {
        int[] tlv = peekTlv();
        if (tlv[0] != expectedTag) {
            throw new TlsException("Asn1: expected tag " + hex(expectedTag)
                    + " got " + hex(tlv[0]));
        }
        byte[] out = new byte[tlv[2]];
        System.arraycopy(buf, tlv[1], out, 0, tlv[2]);
        pos = tlv[3];
        return out;
    }

    /**
     * The FULL next TLV - tag byte, length bytes, and contents, verbatim -
     * and advances past it. Exists because tbsCertificate must be re-hashed
     * exactly as it appeared on the wire to verify the certificate's
     * signature (X509.verifiedBy): re-encoding it from parsed fields could
     * silently disagree with a CA that used a non-canonical (but still
     * valid) length or string encoding.
     */
    public byte[] readAny() throws TlsException {
        int start = pos;
        int[] tlv = peekTlv();
        int tlvEnd = tlv[3];
        byte[] out = new byte[tlvEnd - start];
        System.arraycopy(buf, start, out, 0, out.length);
        pos = tlvEnd;
        return out;
    }

    /** Advances past the next TLV, discarding it - e.g. skipping an
     *  extension or algorithm parameter nobody needs to inspect. */
    public void skip() throws TlsException {
        int[] tlv = peekTlv();
        pos = tlv[3];
    }

    /**
     * Decodes the DER length at b[off]: short form (0x00-0x7f, the length
     * itself) or long form (0x81 xx / 0x82 xx xx / 0x83 xx xx xx / 0x84 xx
     * xx xx xx - the low 7 bits of b[off] give how many big-endian length
     * bytes follow). Writes the offset of the content bytes (just past the
     * length field) into outContentOff[0] and returns the content length.
     *
     * Bounds-checks only against b.length, since that is all this static
     * signature is given; Asn1's instance methods additionally re-check the
     * decoded length against their own slice boundary (peekTlv), which is
     * where "length runs past the end of the slice" is actually caught.
     *
     * Rejects: off past the end of b (truncated length byte), a long-form
     * count byte promising more bytes than remain in b, more than 4
     * length-of-length bytes (unrepresentable in a 32-bit int and never
     * legitimate for anything this app parses), a decoded value that
     * overflows into negative (a length >= 2^31), and BER's indefinite
     * length 0x80, which is not legal DER.
     */
    public static int len(byte[] b, int off, int[] outContentOff) throws TlsException {
        if (b == null || off < 0 || off >= b.length) {
            throw new TlsException("Asn1: truncated length");
        }
        int first = b[off] & 0xff;
        if (first < 0x80) {
            outContentOff[0] = off + 1;
            return first;
        }
        if (first == 0x80) {
            throw new TlsException("Asn1: indefinite length is not valid DER");
        }
        int nbytes = first & 0x7f;
        if (nbytes > 4) {
            throw new TlsException("Asn1: length-of-length too large");
        }
        if (off + 1 + nbytes > b.length) {
            throw new TlsException("Asn1: truncated length");
        }
        int val = 0;
        for (int i = 0; i < nbytes; i++) {
            val = (val << 8) | (b[off + 1 + i] & 0xff);
            if (val < 0) {
                throw new TlsException("Asn1: length overflow");
            }
        }
        outContentOff[0] = off + 1 + nbytes;
        return val;
    }

    /**
     * Reads the tag and length of the TLV at the cursor without moving it,
     * and validates the whole TLV fits within this reader's slice. Returns
     * {tagByte, contentOff, contentLen, tlvEndExclusive}; every public read
     * method is built on this one bounds check so the "throw TlsException,
     * never AIOOBE" contract only has to be proven in one place.
     */
    private int[] peekTlv() throws TlsException {
        if (pos >= end) {
            throw new TlsException("Asn1: truncated tag");
        }
        int t = buf[pos] & 0xff;
        int lenOff = pos + 1;
        if (lenOff >= end) {
            throw new TlsException("Asn1: truncated length");
        }
        int[] contentOffHolder = new int[1];
        int contentLen = len(buf, lenOff, contentOffHolder);
        int contentOff = contentOffHolder[0];
        // contentOff is validated against buf.length inside len(); still
        // need the slice-local checks below, since len() knows nothing of
        // "end" (see its own comment).
        if (contentOff > end) {
            throw new TlsException("Asn1: truncated length");
        }
        long tlvEndL = (long) contentOff + (long) contentLen;
        if (tlvEndL > end) {
            throw new TlsException("Asn1: length runs past end of data");
        }
        return new int[] { t, contentOff, contentLen, (int) tlvEndL };
    }

    /** "0xNN" for an error message; not zero-padded beyond one byte since
     *  every tag this class ever sees fits in a byte. */
    private static String hex(int b) {
        String s = Integer.toHexString(b & 0xff);
        if (s.length() < 2) {
            s = "0" + s;
        }
        return "0x" + s;
    }
}
