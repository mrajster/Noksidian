package nok.core;

/**
 * Pure SHA-1 (FIPS 180-4) for CLDC 1.1 / Java 1.3.
 * Incremental update()/digest() plus a one-shot static hash().
 * Table/int-array based; no per-byte object allocation.
 * The instance is NOT reusable after digest().
 *
 * This is Sha256.java's twin, added for exactly one reason: the TLS 1.2 cipher
 * suite this app's native-TLS client hard-codes, TLS_RSA_WITH_AES_128_CBC_SHA,
 * MACs every record with HMAC-SHA1 (RFC 5246 6.2.3.2), and the certificate
 * chain's signature_algorithms extension also needs to offer rsa_pkcs1_sha1.
 * The vault crypto stack keeps using Sha256/Hmac.sha256 untouched -- this class
 * changes nothing about it and is additive only.
 *
 * Structure, buffering, and comment style are deliberately copied from
 * Sha256.java rather than reinvented: same update()/digest()/hash() shape, same
 * 64-byte block size and big-endian bit-length trailer, same buf/bufLen/
 * byteCount fields. Only the five 32-bit state words, the 80-word schedule, the
 * four round constants (one per 20 rounds, not one per round), and the
 * three-way round function (rotated through four shapes across the 80 rounds)
 * differ from SHA-256's compression function.
 *
 * Java 1.3 has no Integer.rotateLeft (that arrived in 5.0), so every ROTL(x, n)
 * below is spelled out by hand as (x << n) | (x >>> 32 - n).
 *
 * NOT thread-safe: h, w and buf are mutable instance state, so each thread needs
 * its own instance. Callers get that for free the same way Sha256 users do:
 * every instance here is a method local that never escapes (see Hmac.sha1 and
 * TlsRecord's per-seal/open MAC), so concurrent callers never share one.
 *
 * Byte-exactness is pinned by the FIPS 180 vectors in test/TestSha1.java
 * (empty, "abc", the 56-byte two-block string), a 1537-byte pseudorandom
 * message re-fed in 18 awkward chunk sizes to straddle the block boundary from
 * every offset, and a 500-iteration fuzz cross-check against the JDK's
 * java.security.MessageDigest("SHA-1").
 */
public final class Sha1 {

    /**
     * The 4 FIPS 180-4 round constants, one per 20-round quarter (not one per
     * round the way SHA-256's K[] is): K[0] for rounds 0-19, K[1] for 20-39,
     * K[2] for 40-59, K[3] for 60-79.
     */
    private static final int[] K = {
        0x5a827999, 0x6ed9eba1, 0x8f1bbcdc, 0xca62c1d6
    };

    /** Chaining state H0..H4. */
    private final int[] h = new int[5];
    /** Message schedule scratch (reused across blocks), 80 words vs SHA-256's 64. */
    private final int[] w = new int[80];
    /** Partial-block buffer. */
    private final byte[] buf = new byte[64];
    /**
     * Bytes currently held in buf. Invariant between calls: 0..63 - update() never
     * leaves a full block sitting here, which is what lets digest() append its 0x80
     * terminator with an unchecked buf[bufLen++].
     */
    private int bufLen;
    /** Total bytes absorbed so far; digest() turns it into the big-endian bit length. */
    private long byteCount;

    // H(0): the FIPS 180-4 5.3.1 SHA-1 initial values (these predate SHA-256 and
    // are not derived from square roots of primes the way SHA-256's H(0) is).
    public Sha1() {
        h[0] = 0x67452301;
        h[1] = 0xefcdab89;
        h[2] = 0x98badcfe;
        h[3] = 0x10325476;
        h[4] = 0xc3d2e1f0;
    }

    /** Absorbs len bytes of d starting at off. */
    public void update(byte[] d, int off, int len) {
        if (len <= 0) {
            return;
        }
        byteCount += len;
        // Three phases, in this order: top up any partial block left by the previous
        // call, then compress whole blocks straight out of the caller's array, then
        // stash the remainder. The middle phase is why buf is not a staging area for
        // everything - a bulk update() copies nothing at all.
        if (bufLen > 0) {
            int n = 64 - bufLen;
            if (n > len) {
                n = len;
            }
            System.arraycopy(d, off, buf, bufLen, n);
            bufLen += n;
            off += n;
            len -= n;
            if (bufLen == 64) {
                transform(buf, 0);
                bufLen = 0;
            }
        }
        while (len >= 64) {
            transform(d, off);
            off += 64;
            len -= 64;
        }
        if (len > 0) {
            System.arraycopy(d, off, buf, 0, len);
            bufLen = len;
        }
    }

    /** Finalizes and returns the 20-byte digest. Instance not reusable after. */
    // Padding is FIPS 180-4 5.1.1: a single 0x80 byte, zeros, then the message length
    // in bits as a 64-bit big-endian value in the last 8 bytes of the final block.
    // Identical padding rule to Sha256.java; only the output size differs.
    public byte[] digest() {
        long bits = byteCount << 3;
        buf[bufLen++] = (byte) 0x80;
        // The length needs the 8 bytes at 56..63. If the terminator pushed us past
        // byte 56 there is no room left, so flush a zero-filled block and put the
        // length in the next one. bufLen == 56 exactly still fits and needs no flush.
        if (bufLen > 56) {
            while (bufLen < 64) {
                buf[bufLen++] = 0;
            }
            transform(buf, 0);
            bufLen = 0;
        }
        while (bufLen < 56) {
            buf[bufLen++] = 0;
        }
        // Big-endian 64-bit bit length into buf[56..63], filled from the last byte
        // backwards so each pass can just take the low 8 bits and shift down.
        for (int i = 7; i >= 0; i--) {
            buf[56 + i] = (byte) bits;
            bits >>>= 8;
        }
        transform(buf, 0);
        // Serialize H0..H4 big-endian; this is the only allocation digest() makes.
        byte[] out = new byte[20];
        for (int i = 0; i < 5; i++) {
            int v = h[i];
            int j = i << 2;
            out[j] = (byte) (v >>> 24);
            out[j + 1] = (byte) (v >>> 16);
            out[j + 2] = (byte) (v >>> 8);
            out[j + 3] = (byte) v;
        }
        return out;
    }

    /** One-shot SHA-1 of the whole array. */
    public static byte[] hash(byte[] data) {
        Sha1 s = new Sha1();
        s.update(data, 0, data.length);
        return s.digest();
    }

    /** Compression function: one 64-byte block at p[off..off+64). */
    // Called with p == buf for buffered and padding blocks, and with the caller's own
    // array for the bulk path in update() - hence the explicit offset.
    private void transform(byte[] p, int off) {
        // Local alias for the field: one getfield instead of 80+ in the loops below.
        int[] ww = w;
        // W[0..15]: the block read as big-endian 32-bit words. The & 0xff undoes
        // Java's sign extension of byte.
        for (int i = 0; i < 16; i++) {
            ww[i] = ((p[off] & 0xff) << 24) | ((p[off + 1] & 0xff) << 16)
                  | ((p[off + 2] & 0xff) << 8) | (p[off + 3] & 0xff);
            off += 4;
        }
        // W[16..79]: message schedule expansion. Unlike SHA-256's sigma-mixed
        // expansion, SHA-1's is a plain XOR of four earlier words rotated left by 1.
        for (int i = 16; i < 80; i++) {
            int x = ww[i - 3] ^ ww[i - 8] ^ ww[i - 14] ^ ww[i - 16];
            ww[i] = (x << 1) | (x >>> 31);
        }
        // The five working variables stay in locals for the whole round loop; h[] is
        // read once here and written once at the end.
        int a = h[0];
        int b = h[1];
        int c = h[2];
        int d = h[3];
        int e = h[4];
        // 80 rounds in four 20-round quarters, each with its own round function
        // (Ch/Parity/Maj/Parity, in that order) and round constant, fully inlined
        // rather than split into helpers since this loop is the entire cost of
        // MACing a TLS record. All adds are mod 2^32 via int overflow.
        for (int i = 0; i < 80; i++) {
            int f;
            int k;
            if (i < 20) {
                f = (b & c) | (~b & d);
                k = K[0];
            } else if (i < 40) {
                f = b ^ c ^ d;
                k = K[1];
            } else if (i < 60) {
                f = (b & c) | (b & d) | (c & d);
                k = K[2];
            } else {
                f = b ^ c ^ d;
                k = K[3];
            }
            int rotA = (a << 5) | (a >>> 27);
            int t = rotA + f + e + k + ww[i];
            // Shift the register file down one slot; only e and a take new values.
            // b's new value is c rotated left by 30, not a copy of c itself - this
            // is the step most transcriptions of SHA-1 get wrong.
            e = d;
            d = c;
            c = (b << 30) | (b >>> 2);
            b = a;
            a = t;
        }
        // Davies-Meyer feed-forward: add the round output back into the chaining state.
        h[0] += a;
        h[1] += b;
        h[2] += c;
        h[3] += d;
        h[4] += e;
    }
}
