package nok.core.tls;

import nok.core.AesCbc;
import nok.core.Hmac;

/**
 * TLS 1.2 record layer for TLS_RSA_WITH_AES_128_CBC_SHA (RFC 5246 6.2.3.2):
 * MAC-then-encrypt with an explicit per-record IV.
 *
 * One instance holds both directions of one connection - the four keys the PRF derived
 * (client/server HMAC-SHA1 keys and client/server AES-128 keys) plus the two 64-bit
 * sequence numbers. seal() always writes with the CLIENT keys and open() always reads
 * with the SERVER keys; a server-side view of the same connection is simply an instance
 * constructed with the two key pairs swapped, which is how the tests drive both ends.
 *
 * Only the record FRAGMENT is handled here. The 5-byte header (type || 0x03 0x03 ||
 * uint16 length) is written and parsed by TlsClient, because framing needs the socket
 * and this class must stay free of javax.microedition.io - and because the header's
 * length field counts the ENCRYPTED fragment while the length under the MAC counts the
 * PLAINTEXT. Those two numbers differ by the IV, MAC and padding, and conflating them is
 * the classic way to produce a record that every self-test accepts and no server does.
 *
 * Both sequence numbers start at 0 and step once per successfully processed record.
 * They are never reset here: this object is constructed only AFTER ChangeCipherSpec has
 * been exchanged, and every handshake record before CCS travels in plaintext and never
 * reaches this class (TlsClient frames those itself). A failed open() does NOT advance
 * seqIn - the connection is dead at that point anyway (a bad record is a fatal
 * bad_record_mac alert, not something to resynchronise from), and leaving the counter
 * alone keeps the failure free of any state side effect.
 *
 * Java 1.3 / CLDC 1.1 safe: no javax imports, no generics, arrays and longs only.
 *
 * Side channels. The padding and MAC checks in open() are the Lucky-13 / padding-oracle
 * surface: an attacker who can tell "padding was malformed" apart from "padding was fine
 * but the MAC failed" can decrypt traffic byte by byte. So open() checks all 256
 * possible padding positions with a fixed iteration count and no early exit, folds the
 * result into one accumulator, recomputes and compares the MAC even when the padding is
 * already known bad, and throws ONE exception with ONE message for both. Measured on the
 * desktop JDK over 200k iterations, two records of identical length and identical claimed
 * padLen - one with valid padding, one with a single pad byte corrupted - differ by -39ns
 * out of ~14us, i.e. by nothing.
 *
 * The residual leak is the number of SHA-1 compression blocks in the recomputed HMAC,
 * which still tracks the claimed padding length: across the widest possible span (padLen
 * 16 vs 256 in the same 304-byte buffer, so 268 vs 28 MACed bytes) that is ~1.5us of
 * ~13us. Closing it needs a constant-block-count HMAC that nok.core.Hmac does not offer.
 * It is left open deliberately: the first bad record kills the connection, so an attacker
 * gets one measurement per full RSA handshake over GPRS, and both the link's jitter and
 * the phone's own scheduling dwarf a signal that small.
 *
 * Covered by test/TestTlsRecord.java, which pins seal() byte for byte against a
 * javax.crypto (HmacSHA1 + AES/CBC/NoPadding) rebuild of the RFC construction.
 */
public final class TlsRecord {

    /** HMAC-SHA1 output, and therefore the record MAC size for this suite. */
    private static final int MAC_LEN = 20;

    /** AES block size: the explicit IV length, and the padding alignment. */
    private static final int BLOCK = 16;

    /** TLSPlaintext.fragment maximum, RFC 5246 6.2.1. */
    private static final int MAX_PLAIN = 16384;

    /** TLSCiphertext.fragment maximum, RFC 5246 6.2.3: 2^14 + 2048. A longer record is
     *  rejected on its length alone, before a single block is decrypted. */
    private static final int MAX_FRAGMENT = 18432;

    /** Shortest possible padded content: 0 bytes of plaintext + 20 MAC + 12 padding. */
    private static final int MIN_PADDED = 32;

    private final byte[] clientMacKey;
    private final byte[] serverMacKey;
    private final AesCbc clientCipher;
    private final AesCbc serverCipher;

    /** Record sequence numbers, one per direction. 64-bit and never reset; at one record
     *  per byte they would still need centuries to wrap, so there is no overflow path. */
    private long seqOut;
    private long seqIn;

    /**
     * Takes the four key blocks the TLS PRF produced, in key_block order. MAC keys are 20
     * bytes (SHA-1) and encryption keys 16 (AES-128); anything else is a key-derivation
     * bug that must not be allowed to become a silent interop failure later.
     */
    public TlsRecord(byte[] clientMacKey, byte[] serverMacKey, byte[] clientKey, byte[] serverKey) {
        checkKey(clientMacKey, MAC_LEN, "client MAC key");
        checkKey(serverMacKey, MAC_LEN, "server MAC key");
        checkKey(clientKey, BLOCK, "client write key");
        checkKey(serverKey, BLOCK, "server write key");
        this.clientMacKey = new byte[MAC_LEN];
        System.arraycopy(clientMacKey, 0, this.clientMacKey, 0, MAC_LEN);
        this.serverMacKey = new byte[MAC_LEN];
        System.arraycopy(serverMacKey, 0, this.serverMacKey, 0, MAC_LEN);
        // The key schedules are built once here rather than per record: a handshake plus
        // a sync run is thousands of records, and each schedule is 44 words of work.
        this.clientCipher = new AesCbc(clientKey);
        this.serverCipher = new AesCbc(serverKey);
        this.seqOut = 0L;
        this.seqIn = 0L;
    }

    private static void checkKey(byte[] k, int len, String what) {
        if (k == null || k.length != len) {
            throw new IllegalArgumentException(what + " must be " + len + " bytes");
        }
    }

    /**
     * Builds one outgoing TLSCiphertext fragment: iv16 || AES-CBC(plain || MAC || padding).
     * The 5-byte record header is the caller's job; contentType and the TLS 1.2 version
     * are parameters here only because the MAC covers them.
     *
     * iv16 must be freshly random per record (nok.core.Entropy), and is returned in the
     * clear as the leading 16 bytes - that is what "explicit IV" means in TLS 1.2, and it
     * is what makes CBC here immune to the BEAST chained-IV attack that killed TLS 1.0.
     * Reusing an IV across records would put that back.
     *
     * Caller bugs (null buffers, a wrong-sized IV, an oversize fragment) are
     * IllegalArgumentException rather than TlsException: nothing a peer can send makes
     * them happen, so they are never a protocol outcome to fall back from.
     */
    public byte[] seal(int contentType, byte[] plain, byte[] iv16) {
        if (plain == null) {
            throw new IllegalArgumentException("plaintext must not be null");
        }
        if (plain.length > MAX_PLAIN) {
            throw new IllegalArgumentException("TLS fragment over 2^14 bytes must be split by the caller");
        }
        if (iv16 == null || iv16.length != BLOCK) {
            throw new IllegalArgumentException("explicit IV must be 16 bytes");
        }
        if ((contentType & ~0xff) != 0) {
            throw new IllegalArgumentException("content type must fit one byte");
        }

        byte[] mac = Hmac.sha1(clientMacKey, macInput(seqOut, contentType, plain, plain.length));

        int content = plain.length + MAC_LEN;
        // padLen lands in 1..16 and is NEVER 0: the length byte is itself part of the
        // padding, so content that is already block-aligned takes a whole extra block.
        int padLen = BLOCK - (content & (BLOCK - 1));
        byte[] padded = new byte[content + padLen];
        System.arraycopy(plain, 0, padded, 0, plain.length);
        System.arraycopy(mac, 0, padded, plain.length, MAC_LEN);
        byte padValue = (byte) (padLen - 1);
        for (int i = content; i < padded.length; i++) {
            padded[i] = padValue;
        }

        byte[] cipher = clientCipher.encrypt(iv16, padded);
        byte[] out = new byte[BLOCK + cipher.length];
        System.arraycopy(iv16, 0, out, 0, BLOCK);
        System.arraycopy(cipher, 0, out, BLOCK, cipher.length);
        seqOut++;
        return out;
    }

    /**
     * Inverse of seal() for the server direction: takes the fragment (iv16 || ciphertext,
     * no 5-byte header) and returns the plaintext, or throws.
     *
     * contentType is the type from the header the caller already parsed. It is not
     * returned or inferred - it is an INPUT to the MAC, so a record replayed under a
     * different type fails here rather than being accepted as the wrong message kind.
     *
     * Malformed lengths are rejected up front with their own message: the fragment length
     * is public (it is in the cleartext record header, the attacker chose it), so
     * distinguishing that case leaks nothing. Everything downstream of the decryption -
     * padding shape, padding bytes, MAC - is one indistinguishable failure.
     */
    public byte[] open(int contentType, byte[] record) throws TlsException {
        if ((contentType & ~0xff) != 0) {
            throw new IllegalArgumentException("content type must fit one byte");
        }
        if (record == null || record.length > MAX_FRAGMENT) {
            throw new TlsException("TLS record: bad fragment length");
        }
        int bodyLen = record.length - BLOCK;
        // Needs the explicit IV, then at least one AES block of body, and the body must
        // be block-aligned. MIN_PADDED rules out a body too small to hold a 20-byte MAC
        // plus one padding byte, which would make the constant-time pass below index
        // outside the buffer.
        if (bodyLen < MIN_PADDED || (bodyLen & (BLOCK - 1)) != 0) {
            throw new TlsException("TLS record: bad fragment length");
        }

        byte[] iv = new byte[BLOCK];
        System.arraycopy(record, 0, iv, 0, BLOCK);
        byte[] body = new byte[bodyLen];
        System.arraycopy(record, BLOCK, body, 0, bodyLen);
        byte[] padded = serverCipher.decrypt(iv, body);
        int len = padded.length;

        // --- constant-time padding check -------------------------------------------
        // Lucky-13: if "bad padding" and "bad MAC" are distinguishable by result OR by
        // timing, the record layer becomes a decryption oracle. So: a FIXED 256
        // iterations (the largest padLen a byte can claim), no early exit, no branch on
        // anything derived from the decrypted bytes, and every finding folded into one
        // accumulator that is not consulted until after the MAC has also been checked.
        int last = padded[len - 1] & 0xff;
        int padLen = last + 1;
        int bad = 0;
        for (int i = 0; i < 256; i++) {
            int idx = len - 1 - i;
            int idxOk = (~idx) >>> 31;              // 1 while idx >= 0; depends only on len
            int inPad = (i - padLen) >>> 31;        // 1 while i < padLen; secret-dependent
            int b = padded[idx & ~(idx >> 31)] & 0xff;   // idx clamped to 0, never branched on
            bad |= (b ^ last) & (-(inPad & idxOk));      // claimed padding byte with a wrong value
            bad |= inPad & (1 - idxOk);                  // claimed padding running off the front
        }
        // The MAC must also fit in what is left. room < 0 means it cannot; clamp so the
        // MAC below is still computed over a well-defined region (and so the failure is
        // reported at the same place as every other one) instead of returning early.
        int room = len - MAC_LEN - padLen;
        bad |= -(room >>> 31);
        int plainLen = room & ~(room >> 31);        // max(room, 0)

        // --- MAC, always computed, compared in constant time -------------------------
        byte[] want = Hmac.sha1(serverMacKey, macInput(seqIn, contentType, padded, plainLen));
        for (int i = 0; i < MAC_LEN; i++) {
            bad |= (padded[plainLen + i] ^ want[i]) & 0xff;
        }

        if (bad != 0) {
            throw new TlsException("TLS record: bad MAC");
        }
        // Post-authentication, so this check cannot be probed: only a peer holding the
        // MAC key can reach it.
        if (plainLen > MAX_PLAIN) {
            throw new TlsException("TLS record: plaintext over 2^14 bytes");
        }

        byte[] plain = new byte[plainLen];
        System.arraycopy(padded, 0, plain, 0, plainLen);
        seqIn++;
        return plain;
    }

    /**
     * The MAC input of RFC 5246 6.2.3.1:
     *   seq_num(8) || type(1) || version(2) || length(2) || fragment
     * where length and fragment are the PLAINTEXT's, not the record's. data[0..len) is
     * the fragment, which lets open() pass the padded buffer straight in - the plaintext
     * always sits at its front.
     */
    private static byte[] macInput(long seq, int contentType, byte[] data, int len) {
        byte[] m = new byte[13 + len];
        m[0] = (byte) (seq >>> 56);
        m[1] = (byte) (seq >>> 48);
        m[2] = (byte) (seq >>> 40);
        m[3] = (byte) (seq >>> 32);
        m[4] = (byte) (seq >>> 24);
        m[5] = (byte) (seq >>> 16);
        m[6] = (byte) (seq >>> 8);
        m[7] = (byte) seq;
        m[8] = (byte) contentType;
        m[9] = 3;                                   // TLS 1.2 major
        m[10] = 3;                                  // TLS 1.2 minor
        m[11] = (byte) (len >>> 8);
        m[12] = (byte) len;
        System.arraycopy(data, 0, m, 13, len);
        return m;
    }
}
