package nok.core;

/**
 * Unsigned arbitrary-precision integer for CLDC 1.1 / Java 1.3, with just enough
 * arithmetic for RSA: multiply, mod, and modular exponentiation.
 *
 * CLDC 1.1 ships no java.math.BigInteger -- that absence is the entire reason this
 * class exists. Everything above it in the TLS stack is RSA and nothing else:
 * X509.verifiedBy raises a signature to the issuer's public exponent modulo the
 * issuer's modulus, and TlsClient encrypts the 48-byte premaster to the leaf's
 * public key the same way. Both are one modPow call with a small exponent (65537)
 * and a modulus of up to 512 bytes.
 *
 * Values are NON-NEGATIVE and there is no sign bit anywhere; subtraction exists
 * only as a private step of the division loop, where the result is known in advance
 * to be non-negative. That is not a simplification to be undone later -- RSA never
 * needs a negative number, and leaving signs out removes the whole class of
 * borrow/sign-extension bugs that a general implementation has to defend against.
 *
 * Instances are IMMUTABLE: mag is final and no method writes into it, so a BigInt
 * can be handed to the record layer and the certificate verifier at the same time,
 * and mod() can return `this` unchanged when the value is already reduced.
 *
 * Algorithms are chosen for being obviously right rather than fast. multiply is
 * schoolbook O(n*m), mod is bit-by-bit shift-and-subtract long division, modPow is
 * left-to-right square-and-multiply reducing after every step. No Montgomery, no
 * Barrett, no Karatsuba: those need an inverse, a precomputed reciprocal or a
 * recursion that all have to be right for the code to produce anything but noise,
 * and there is no room here for a subtle bug -- a wrong modPow does not crash, it
 * silently makes a valid certificate look forged or produces a premaster the server
 * cannot decrypt. Cost is bounded anyway: a 4096-bit modPow with e=65537 is 18
 * modular reductions, not the thousands a full-size private-key operation needs.
 * Byte-exactness is pinned by differential fuzzing against java.math.BigInteger in
 * test/TestBigInt.java, which is the only real check this code has.
 *
 * NOT constant-time. It does not need to be: every number it touches -- signatures,
 * public moduli, public exponents -- is public. The one secret in the handshake,
 * the premaster, is only ever the *message* of an encryption to a public key, and
 * the timing of that operation leaks nothing an attacker cannot compute themselves.
 */
public final class BigInt {

    /**
     * Magnitude in base 2^32, LITTLE-endian limb order: mag[0] is the least
     * significant 32 bits. Canonical form -- no zero limb above the most significant
     * nonzero one -- so length is the limb count and zero is length 0. Every method
     * that builds a magnitude ends in trim() to restore that invariant, which is what
     * lets compare() decide on length alone before it looks at any limb.
     *
     * Little-endian internally while the public byte API is big-endian: the limb
     * order that makes carries propagate upward through increasing indices is the
     * opposite of the network byte order TLS speaks, so the reversal happens once, in
     * the constructor and in toBytes, and nowhere else.
     */
    private final int[] mag;

    /**
     * From unsigned big-endian bytes. Leading zero bytes are ignored, which is not a
     * convenience: a DER INTEGER carries a mandatory 0x00 in front whenever its top
     * bit is set, so certificate moduli and signatures arrive padded and must compare
     * equal to the same value without the pad.
     */
    public BigInt(byte[] beUnsigned) {
        int n = beUnsigned.length;
        int off = 0;
        while (off < n && beUnsigned[off] == 0) {
            off++;
        }
        int nb = n - off;
        // The top byte is nonzero by construction above, so the top limb is nonzero
        // and the result is already canonical -- no trim() needed here.
        int[] m = new int[(nb + 3) >> 2];
        for (int i = 0; i < nb; i++) {
            m[i >> 2] |= (beUnsigned[n - 1 - i] & 0xff) << ((i & 3) << 3);
        }
        mag = m;
    }

    /** Wraps an already-canonical magnitude; the array must not be touched after. */
    private BigInt(int[] canonicalMag) {
        mag = canonicalMag;
    }

    /**
     * Big-endian bytes, left-zero-padded to len, or truncated to the LOW len bytes if
     * the value is wider. Both directions are load-bearing: RSA output must be exactly
     * the modulus length (padding), and no TLS caller relies on truncation, but making
     * it total rather than throwing keeps the method usable as a plain formatter.
     */
    public byte[] toBytes(int len) {
        byte[] out = new byte[len];
        // Walk from the least significant byte outward so index arithmetic is the same
        // shift-and-mask as the constructor, just reversed.
        for (int i = 0; i < len; i++) {
            int limb = i >> 2;
            if (limb >= mag.length) {
                break;
            }
            out[len - 1 - i] = (byte) (mag[limb] >>> ((i & 3) << 3));
        }
        return out;
    }

    /** Schoolbook product. */
    public BigInt multiply(BigInt o) {
        int[] a = mag;
        int[] b = o.mag;
        if (a.length == 0 || b.length == 0) {
            return new BigInt(new int[0]);
        }
        int[] p = new int[a.length + b.length];
        for (int i = 0; i < a.length; i++) {
            long ai = a[i] & 0xFFFFFFFFL;
            long carry = 0;
            for (int j = 0; j < b.length; j++) {
                // The & 0xFFFFFFFFL on EVERY int widened to long is the whole trick.
                // Java sign-extends int->long, so a limb with its top bit set would
                // become a negative long and poison the product, the accumulator and
                // the carry. The masked form cannot overflow: the largest possible
                // value here is (2^32-1)^2 + 2*(2^32-1) = 2^64-1, which is exactly the
                // unsigned 64-bit range, and >>> 32 reads the carry out of it without
                // caring about the sign bit.
                long t = ai * (b[j] & 0xFFFFFFFFL) + (p[i + j] & 0xFFFFFFFFL) + carry;
                p[i + j] = (int) t;
                carry = t >>> 32;
            }
            // Row i cannot carry past limb i + b.length, so this stores rather than
            // adds -- that slot has not been written by any earlier row.
            p[i + b.length] = (int) carry;
        }
        return new BigInt(trim(p));
    }

    /** Remainder of this divided by m. m must be nonzero. */
    public BigInt mod(BigInt m) {
        if (m.mag.length == 0) {
            throw new ArithmeticException("mod 0");
        }
        if (compare(mag, m.mag) < 0) {
            // Already reduced. Safe to alias because instances are immutable.
            return this;
        }
        return new BigInt(divRem(mag, m.mag));
    }

    /**
     * this^exp mod m, left-to-right square-and-multiply. m must be nonzero.
     *
     * Reduces after every square and every multiply, so no intermediate ever exceeds
     * twice the modulus width -- with a 4096-bit modulus the widest value in flight is
     * 8192 bits, which bounds both memory and the length of the division loop. The
     * exponents this class sees are RSA public exponents (65537 = 17 bits, two of them
     * set), so the cost is 16 squarings plus one multiply plus their reductions.
     */
    public BigInt modPow(BigInt exp, BigInt m) {
        if (m.mag.length == 0) {
            throw new ArithmeticException("mod 0");
        }
        int bits = bitLen(exp.mag);
        BigInt one = new BigInt(new int[] { 1 });
        if (bits == 0) {
            // x^0 == 1, but still reduced: mod 1 makes it 0, and the caller is entitled
            // to a value in [0, m).
            return one.mod(m);
        }
        BigInt base = this.mod(m);
        // The top exponent bit is 1 by definition of bitLen, so the first iteration
        // would be square-of-one then multiply-by-base: start at base and skip it.
        BigInt r = base;
        for (int i = bits - 2; i >= 0; i--) {
            r = r.multiply(r).mod(m);
            if (((exp.mag[i >> 5] >>> (i & 31)) & 1) != 0) {
                r = r.multiply(base).mod(m);
            }
        }
        return r;
    }

    /** -1, 0 or 1 as this is less than, equal to or greater than o. */
    public int compareTo(BigInt o) {
        return compare(mag, o.mag);
    }

    public boolean equals(Object o) {
        if (!(o instanceof BigInt)) {
            return false;
        }
        return compare(mag, ((BigInt) o).mag) == 0;
    }

    /**
     * Overridden alongside equals so equal values agree in a Hashtable; nothing in the
     * TLS path hashes a BigInt today, but an equals without a matching hashCode is a
     * trap left for whoever does it next.
     */
    public int hashCode() {
        int h = 1;
        for (int i = 0; i < mag.length; i++) {
            h = h * 31 + mag[i];
        }
        return h;
    }

    /**
     * Binary long division: walk the dividend from its top bit down, shifting each bit
     * into a running remainder and subtracting the modulus whenever the remainder
     * reaches it. Returns the remainder only -- no caller here wants the quotient.
     *
     * One bit per iteration is slow (a 4096-bit modulus means 8192 iterations for a
     * squared operand) and that is the accepted price. Every alternative needs a
     * quotient-digit estimate with a correction step, and getting that subtly wrong
     * yields a result that is right for most inputs and wrong for a few -- precisely
     * the failure mode that survives casual testing and breaks in the field.
     */
    private static int[] divRem(int[] a, int[] m) {
        int L = m.length;
        // The remainder stays below m, so L limbs hold it -- but the shift-in step
        // computes 2*r+1 before the subtraction brings it back down, and that needs one
        // bit more than m. Hence L+1 limbs, with m widened to match so compare and
        // subtract can both assume equal lengths and skip any length bookkeeping.
        int[] mm = new int[L + 1];
        System.arraycopy(m, 0, mm, 0, L);
        int[] r = new int[L + 1];
        for (int i = bitLen(a) - 1; i >= 0; i--) {
            // r = (r << 1) | bit i of a. The carry out of the top limb is always 0
            // because r < m <= 2^(32L), so 2r+1 < 2^(32L+1) and still fits in L+1 limbs.
            int carry = (a[i >> 5] >>> (i & 31)) & 1;
            for (int k = 0; k <= L; k++) {
                int v = r[k];
                r[k] = (v << 1) | carry;
                carry = v >>> 31;
            }
            if (compareSame(r, mm) >= 0) {
                // r -= mm, known non-negative by the test above. The borrow is carried
                // as a long so the widened limbs stay unsigned, same reason as multiply.
                long borrow = 0;
                for (int k = 0; k <= L; k++) {
                    long d = (r[k] & 0xFFFFFFFFL) - (mm[k] & 0xFFFFFFFFL) - borrow;
                    r[k] = (int) d;
                    borrow = (d >> 32) & 1;
                }
            }
        }
        return trim(r);
    }

    /** Drops zero limbs above the most significant nonzero one. */
    private static int[] trim(int[] a) {
        int n = a.length;
        while (n > 0 && a[n - 1] == 0) {
            n--;
        }
        if (n == a.length) {
            return a;
        }
        int[] t = new int[n];
        System.arraycopy(a, 0, t, 0, n);
        return t;
    }

    /**
     * Bit position of the most significant set bit, plus one; 0 for zero. Java 1.3 has
     * no Integer.numberOfLeadingZeros (that arrived in 5.0), so the top limb is shifted
     * down a bit at a time -- at most 32 steps, and this runs once per division, not
     * once per bit of it.
     */
    private static int bitLen(int[] a) {
        if (a.length == 0) {
            return 0;
        }
        int top = a[a.length - 1];
        int n = 0;
        while (top != 0) {
            n++;
            top >>>= 1;
        }
        return ((a.length - 1) << 5) + n;
    }

    /** Compares two canonical magnitudes of any length. */
    private static int compare(int[] a, int[] b) {
        // Canonical form means the longer array is the larger number, with no limbs to
        // inspect at all.
        if (a.length != b.length) {
            return a.length < b.length ? -1 : 1;
        }
        return compareSame(a, b);
    }

    /** Compares two magnitudes of EQUAL array length, canonical or not. */
    private static int compareSame(int[] a, int[] b) {
        for (int i = a.length - 1; i >= 0; i--) {
            if (a[i] != b[i]) {
                // Unsigned comparison: as signed ints, 0x80000000 would read as less
                // than 1. The xor flips the sign bit of both so the signed compare
                // orders them as unsigned.
                return (a[i] ^ 0x80000000) < (b[i] ^ 0x80000000) ? -1 : 1;
            }
        }
        return 0;
    }
}
