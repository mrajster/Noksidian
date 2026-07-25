package nok.core;

/**
 * Pure SHA-384 (FIPS 180-4) for CLDC 1.1 / Java 1.3.
 * Incremental update()/digest() plus a one-shot static hash().
 * Table/long-array based; no per-byte object allocation.
 * The instance is NOT reusable after digest().
 *
 * SHA-384 is the SHA-512 compression function (64-bit words, 128-byte blocks,
 * 80 rounds) run with a different initial chaining state, truncated to the
 * first 48 of the final 64 output bytes (FIPS 180-4 5.3.4). Everything below
 * except H(0) and the truncation in digest() IS the SHA-512 core; there is no
 * separate Sha512 class because nothing else in this app needs one.
 *
 * Late addition to the native-TLS plan (see docs/superpowers/plans/
 * 2026-07-25-native-tls.md): the live GitHub chain was captured and both
 * intermediates (Sectigo CA DV R36 and the pinned USERTrust/Sectigo RSA root)
 * are signed sha384WithRSAEncryption, while only the leaf is sha256. Chain
 * verification up to the pinned root is therefore impossible on SHA-256 alone,
 * so this class sits beside Sha256/Sha1, not instead of them.
 *
 * CLDC 1.1 has no Long.rotateRight (would not arrive until Java 5 even on
 * desktop), so every ROTR(x, n) below is spelled out as (x >>> n) | (x << 64 - n).
 * CLDC 1.1 DOES have the `long` primitive and its full bitwise/shift operator
 * set (>>>, <<, ^, &, ~ all work on long), which is the only reason a 64-bit
 * hash is viable here at all -- there is no BigInteger-style long emulation.
 *
 * NOT thread-safe: h, w and buf are mutable instance state, so each thread
 * needs its own instance, exactly like Sha256 (see that class's header for why
 * every instance here is a method local that never escapes).
 *
 * Byte-exactness is pinned by the FIPS 180-4 vectors in test/TestSha384.java
 * (empty, "abc", a 112-byte multi-block message), plus explicit lengths either
 * side of the 128-byte block boundary (111/112/113/127/128/129), incremental-
 * vs-oneshot equality across chunk sizes, and a 500-iteration fuzz cross-check
 * against java.security.MessageDigest("SHA-384").
 */
public final class Sha384 {

    /**
     * The 80 FIPS 180-4 round constants for the SHA-512 family: the first 64
     * bits of the fractional parts of the cube roots of the first 80 primes.
     * Static and read-only, so a single table is shared by every instance
     * instead of being rebuilt per hash. Spelled as int-int pairs would save
     * nothing here -- CLDC 1.1 has no long literal shortcut other than the L
     * suffix, so these are 80 plain 64-bit hex literals.
     */
    private static final long[] K = {
        0x428a2f98d728ae22L, 0x7137449123ef65cdL, 0xb5c0fbcfec4d3b2fL, 0xe9b5dba58189dbbcL,
        0x3956c25bf348b538L, 0x59f111f1b605d019L, 0x923f82a4af194f9bL, 0xab1c5ed5da6d8118L,
        0xd807aa98a3030242L, 0x12835b0145706fbeL, 0x243185be4ee4b28cL, 0x550c7dc3d5ffb4e2L,
        0x72be5d74f27b896fL, 0x80deb1fe3b1696b1L, 0x9bdc06a725c71235L, 0xc19bf174cf692694L,
        0xe49b69c19ef14ad2L, 0xefbe4786384f25e3L, 0x0fc19dc68b8cd5b5L, 0x240ca1cc77ac9c65L,
        0x2de92c6f592b0275L, 0x4a7484aa6ea6e483L, 0x5cb0a9dcbd41fbd4L, 0x76f988da831153b5L,
        0x983e5152ee66dfabL, 0xa831c66d2db43210L, 0xb00327c898fb213fL, 0xbf597fc7beef0ee4L,
        0xc6e00bf33da88fc2L, 0xd5a79147930aa725L, 0x06ca6351e003826fL, 0x142929670a0e6e70L,
        0x27b70a8546d22ffcL, 0x2e1b21385c26c926L, 0x4d2c6dfc5ac42aedL, 0x53380d139d95b3dfL,
        0x650a73548baf63deL, 0x766a0abb3c77b2a8L, 0x81c2c92e47edaee6L, 0x92722c851482353bL,
        0xa2bfe8a14cf10364L, 0xa81a664bbc423001L, 0xc24b8b70d0f89791L, 0xc76c51a30654be30L,
        0xd192e819d6ef5218L, 0xd69906245565a910L, 0xf40e35855771202aL, 0x106aa07032bbd1b8L,
        0x19a4c116b8d2d0c8L, 0x1e376c085141ab53L, 0x2748774cdf8eeb99L, 0x34b0bcb5e19b48a8L,
        0x391c0cb3c5c95a63L, 0x4ed8aa4ae3418acbL, 0x5b9cca4f7763e373L, 0x682e6ff3d6b2b8a3L,
        0x748f82ee5defb2fcL, 0x78a5636f43172f60L, 0x84c87814a1f0ab72L, 0x8cc702081a6439ecL,
        0x90befffa23631e28L, 0xa4506cebde82bde9L, 0xbef9a3f7b2c67915L, 0xc67178f2e372532bL,
        0xca273eceea26619cL, 0xd186b8c721c0c207L, 0xeada7dd6cde0eb1eL, 0xf57d4f7fee6ed178L,
        0x06f067aa72176fbaL, 0x0a637dc5a2c898a6L, 0x113f9804bef90daeL, 0x1b710b35131c471bL,
        0x28db77f523047d84L, 0x32caab7b40c72493L, 0x3c9ebe0a15c9bebcL, 0x431d67c49c100d4cL,
        0x4cc5d4becb3e42b6L, 0x597f299cfc657e2aL, 0x5fcb6fab3ad6faecL, 0x6c44198c4a475817L
    };

    /** Chaining state H0..H7 (64-bit; only the first 48 bytes are ever emitted). */
    private final long[] h = new long[8];
    /** Message schedule scratch (reused across blocks). */
    // Held as a field rather than a transform() local purely to avoid a
    // 640-byte allocation per block, same rationale as Sha256.w.
    private final long[] w = new long[80];
    /** Partial-block buffer; 128 bytes, twice Sha256's, since the block is 1024 bits. */
    private final byte[] buf = new byte[128];
    /**
     * Bytes currently held in buf. Invariant between calls: 0..127 - update()
     * never leaves a full block sitting here, which is what lets digest()
     * append its 0x80 terminator with an unchecked buf[bufLen++].
     */
    private int bufLen;
    /**
     * Total bytes absorbed so far. The true FIPS 180-4 length field is 128
     * bits (16 bytes) so SHA-512-family messages up to 2^128 bits are
     * addressable, but byteCount is a plain 64-bit long: no message this app
     * will ever hash (a phone-side TLS certificate chain) comes remotely close
     * to 2^61 bytes, so the high 64 bits of the length field are always
     * written as zero in digest() rather than tracked here.
     */
    private long byteCount;

    // H(0) for SHA-384 specifically (FIPS 180-4 5.3.4): the first 64 bits of the
    // fractional parts of the square roots of the 9th through 16th primes. This
    // is the ONLY difference between this class and a hypothetical Sha512 --
    // everything else, including the round function and padding, is identical.
    public Sha384() {
        h[0] = 0xcbbb9d5dc1059ed8L;
        h[1] = 0x629a292a367cd507L;
        h[2] = 0x9159015a3070dd17L;
        h[3] = 0x152fecd8f70e5939L;
        h[4] = 0x67332667ffc00b31L;
        h[5] = 0x8eb44a8768581511L;
        h[6] = 0xdb0c2e0d64f98fa7L;
        h[7] = 0x47b5481dbefa4fa4L;
    }

    /** Absorbs len bytes of d starting at off. */
    public void update(byte[] d, int off, int len) {
        if (len <= 0) {
            return;
        }
        byteCount += len;
        // Three phases, in this order: top up any partial block left by the
        // previous call, then compress whole blocks straight out of the
        // caller's array, then stash the remainder. Identical structure to
        // Sha256.update, just with a 128-byte block instead of 64.
        if (bufLen > 0) {
            int n = 128 - bufLen;
            if (n > len) {
                n = len;
            }
            System.arraycopy(d, off, buf, bufLen, n);
            bufLen += n;
            off += n;
            len -= n;
            if (bufLen == 128) {
                transform(buf, 0);
                bufLen = 0;
            }
        }
        while (len >= 128) {
            transform(d, off);
            off += 128;
            len -= 128;
        }
        if (len > 0) {
            System.arraycopy(d, off, buf, 0, len);
            bufLen = len;
        }
    }

    /** Finalizes and returns the 48-byte SHA-384 digest. Instance not reusable after. */
    // Padding is FIPS 180-4 5.1.2: a single 0x80 byte, zeros, then the message
    // length in bits as a 128-bit big-endian value in the last 16 bytes of the
    // final block. Nothing here resets state, so a second digest() would
    // silently return a wrong answer - construct a fresh instance instead.
    public byte[] digest() {
        long bits = byteCount << 3;
        buf[bufLen++] = (byte) 0x80;
        // The length needs the 16 bytes at 112..127. If the terminator pushed
        // us past byte 112 there is no room left, so flush a zero-filled block
        // and put the length in the next one. bufLen == 112 exactly still fits
        // and needs no flush (same off-by-one shape as Sha256, just at 112
        // instead of 56 since the length field is twice as wide).
        if (bufLen > 112) {
            while (bufLen < 128) {
                buf[bufLen++] = 0;
            }
            transform(buf, 0);
            bufLen = 0;
        }
        while (bufLen < 112) {
            buf[bufLen++] = 0;
        }
        // High 64 bits of the 128-bit bit-length field: always zero (see the
        // byteCount field comment). Written explicitly rather than skipped so
        // the buffer layout stays self-evidently a 128-bit field.
        for (int i = 0; i < 8; i++) {
            buf[112 + i] = 0;
        }
        // Low 64 bits, big-endian into buf[120..127], filled from the last
        // byte backwards so each pass can just take the low 8 bits and shift
        // down (identical trick to Sha256.digest).
        for (int i = 7; i >= 0; i--) {
            buf[120 + i] = (byte) bits;
            bits >>>= 8;
        }
        transform(buf, 0);
        // Serialize H0..H5 big-endian and stop: SHA-384 truncates the 64-byte
        // SHA-512 state to its first 48 bytes (FIPS 180-4 5.3.4). H6 and H7
        // are computed above like any other round but are simply never read.
        byte[] out = new byte[48];
        for (int i = 0; i < 6; i++) {
            long v = h[i];
            int j = i << 3;
            out[j] = (byte) (v >>> 56);
            out[j + 1] = (byte) (v >>> 48);
            out[j + 2] = (byte) (v >>> 40);
            out[j + 3] = (byte) (v >>> 32);
            out[j + 4] = (byte) (v >>> 24);
            out[j + 5] = (byte) (v >>> 16);
            out[j + 6] = (byte) (v >>> 8);
            out[j + 7] = (byte) v;
        }
        return out;
    }

    /** One-shot SHA-384 of the whole array. */
    public static byte[] hash(byte[] data) {
        Sha384 s = new Sha384();
        s.update(data, 0, data.length);
        return s.digest();
    }

    /** Compression function: one 128-byte block at p[off..off+128). */
    // Called with p == buf for buffered and padding blocks, and with the
    // caller's own array for the bulk path in update() - hence the explicit
    // offset. Structurally identical to Sha256.transform: 64-bit words and a
    // 1024-bit block in place of 32-bit words and a 512-bit block.
    private void transform(byte[] p, int off) {
        // Local alias for the field: one getfield instead of 80+ in the loops below.
        long[] ww = w;
        // W[0..15]: the block read as big-endian 64-bit words. Each & 0xffL
        // undoes Java's sign extension of byte before the value is shifted
        // into its slot; without the mask a negative byte would flip high
        // bits far above its own position once shifted left.
        for (int i = 0; i < 16; i++) {
            ww[i] = ((p[off] & 0xffL) << 56) | ((p[off + 1] & 0xffL) << 48)
                  | ((p[off + 2] & 0xffL) << 40) | ((p[off + 3] & 0xffL) << 32)
                  | ((p[off + 4] & 0xffL) << 24) | ((p[off + 5] & 0xffL) << 16)
                  | ((p[off + 6] & 0xffL) << 8) | (p[off + 7] & 0xffL);
            off += 8;
        }
        // W[16..79]: message schedule expansion. s0 is sigma0 (ROTR1 ^ ROTR8 ^
        // SHR7), s1 is sigma1 (ROTR19 ^ ROTR61 ^ SHR6) - note the last term of
        // each is a plain shift, not a rotate, same shape as SHA-256's but
        // with the SHA-512-family rotate amounts.
        for (int i = 16; i < 80; i++) {
            long x = ww[i - 15];
            long s0 = ((x >>> 1) | (x << 63)) ^ ((x >>> 8) | (x << 56)) ^ (x >>> 7);
            long y = ww[i - 2];
            long s1 = ((y >>> 19) | (y << 45)) ^ ((y >>> 61) | (y << 3)) ^ (y >>> 6);
            ww[i] = ww[i - 16] + s0 + ww[i - 7] + s1;
        }
        // The eight working variables stay in locals for the whole round loop;
        // h[] is read once here and written once at the end, so the 80 rounds
        // do no array access beyond K[i] and ww[i].
        long a = h[0];
        long b = h[1];
        long c = h[2];
        long d = h[3];
        long e = h[4];
        long f = h[5];
        long g = h[6];
        long hh = h[7];
        // 80 rounds, fully inlined rather than split into Ch/Maj/Sigma helpers,
        // mirroring Sha256.transform's rationale: this loop is the whole cost
        // of verifying a certificate chain signature digest. All adds are mod
        // 2^64 via long overflow, which Java guarantees wraps silently.
        for (int i = 0; i < 80; i++) {
            long s1 = ((e >>> 14) | (e << 50)) ^ ((e >>> 18) | (e << 46)) ^ ((e >>> 41) | (e << 23));
            long ch = (e & f) ^ (~e & g);
            long t1 = hh + s1 + ch + K[i] + ww[i];
            long s0 = ((a >>> 28) | (a << 36)) ^ ((a >>> 34) | (a << 30)) ^ ((a >>> 39) | (a << 25));
            long maj = (a & b) ^ (a & c) ^ (b & c);
            long t2 = s0 + maj;
            // Shift the register file down one slot; only e and a take new values.
            hh = g;
            g = f;
            f = e;
            e = d + t1;
            d = c;
            c = b;
            b = a;
            a = t1 + t2;
        }
        // Davies-Meyer feed-forward: add the round output back into the chaining state.
        h[0] += a;
        h[1] += b;
        h[2] += c;
        h[3] += d;
        h[4] += e;
        h[5] += f;
        h[6] += g;
        h[7] += hh;
    }
}
