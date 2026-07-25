import java.math.BigInteger;
import java.util.Random;

import nok.core.BigInt;

/**
 * Desktop test main for nok.core.BigInt (Java 1.3 syntax).
 *
 * BigInt exists only because CLDC 1.1 has no java.math.BigInteger, and its one
 * job -- modPow -- is what RSA certificate verification and the TLS premaster
 * encryption are made of. A wrong limb there does not fail loudly: it produces a
 * plausible-looking number that makes a signature check reject a valid chain, or
 * (far worse) makes a ClientKeyExchange the server cannot decrypt. Neither bug is
 * visible without a second implementation to compare against.
 *
 * So the entire correctness strategy of this file is ORACLE COMPARISON against
 * java.math.BigInteger, which the desktop JDK does have. Every fuzz iteration is
 * a differential test: if BigInt and BigInteger disagree on any operand pair,
 * BigInt is wrong. Do not relax an assertion here to make a run go green.
 *
 * Values are compared as FIXED-LENGTH big-endian byte arrays (BigInt.toBytes vs
 * a hand-rolled toFixed of BigInteger.toByteArray) rather than via toString,
 * because fixed-length big-endian bytes are exactly the form TLS consumes -- an
 * RSA signature and a padded EM block are both "k bytes, left-zero-padded" -- so
 * the comparison pins the representation the callers actually use, not just the
 * numeric value.
 *
 * No JUnit: a plain main that throws on the first mismatch, so test.sh's `set -e`
 * turns the nonzero exit into an aborted run.
 */
public final class TestBigInt {

    /** Assertions passed so far, across every suite. */
    private static int count = 0;

    /** Records a passing assertion, or aborts the run naming the failed case. */
    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException(name);
        }
        count++;
    }

    /**
     * The oracle's answer rendered the way BigInt.toBytes(len) must render it:
     * big-endian magnitude, left-zero-padded to len, or truncated to the LOW len
     * bytes when it does not fit. BigInteger.toByteArray() is two's complement and
     * prepends a 0x00 sign byte whenever the top magnitude bit is set, so that byte
     * has to be stripped before padding or every comparison would be off by one.
     */
    static byte[] toFixed(BigInteger j, int len) {
        byte[] raw = j.toByteArray();
        int off = 0;
        while (off < raw.length - 1 && raw[off] == 0) {
            off++;
        }
        int n = raw.length - off;
        byte[] out = new byte[len];
        int copy = n < len ? n : len;
        System.arraycopy(raw, off + n - copy, out, len - copy, copy);
        return out;
    }

    /** Asserts a BigInt result equals the BigInteger oracle over len fixed bytes. */
    static void eq(BigInteger want, BigInt got, int len, String name) {
        byte[] w = toFixed(want, len);
        byte[] g = got.toBytes(len);
        if (g.length != len) {
            throw new RuntimeException(name + ": toBytes returned " + g.length + " want " + len);
        }
        for (int i = 0; i < len; i++) {
            if (w[i] != g[i]) {
                throw new RuntimeException(name + ": byte " + i + " got "
                    + (g[i] & 0xff) + " want " + (w[i] & 0xff));
            }
        }
        count++;
    }

    /**
     * Oracle value -> BigInt. toByteArray() of a non-negative BigInteger is exactly
     * the unsigned big-endian form the constructor takes, except for the possible
     * leading 0x00 sign byte -- which is deliberately NOT stripped here, so that
     * every one of the 2000 fuzz iterations doubles as a leading-zero-input test.
     */
    static BigInt of(BigInteger j) {
        return new BigInt(j.toByteArray());
    }

    /** Big-endian bytes of a small non-negative int, minimal length. */
    static BigInt small(int v) {
        if (v == 0) {
            return new BigInt(new byte[0]);
        }
        int n = 0;
        int t = v;
        while (t != 0) {
            n++;
            t >>>= 8;
        }
        byte[] b = new byte[n];
        for (int i = n - 1; i >= 0; i--) {
            b[i] = (byte) v;
            v >>>= 8;
        }
        return new BigInt(b);
    }

    /**
     * The textbook square-and-multiply vector (Wikipedia / HAC 14.85): 4^13 mod 497
     * = 445. Small enough to check by hand, and it is the one case in this file
     * where a human can confirm the oracle itself is being used correctly.
     */
    static int suiteKnown() {
        int before = count;
        BigInt r = small(4).modPow(small(13), small(497));
        byte[] b = r.toBytes(2);
        check((b[0] & 0xff) == 0x01 && (b[1] & 0xff) == 0xbd, "4^13 mod 497 == 445");
        // Same vector through the oracle, to prove toFixed/eq agree with the hand check.
        eq(BigInteger.valueOf(4).modPow(BigInteger.valueOf(13), BigInteger.valueOf(497)),
            r, 2, "4^13 mod 497 vs oracle");
        return count - before;
    }

    /**
     * Differential fuzz against BigInteger: 2000 iterations, FIXED seed 42 so a
     * failure is reproducible verbatim rather than "it fails sometimes".
     *
     * Operand sizes are drawn LOG-uniformly (a size class of 8..1024 bits, then a
     * uniform length inside it) rather than uniformly up to 2048. Uniform sampling
     * would make almost every iteration a near-maximal operand, and since mod is
     * bit-by-bit long division the suite would cost minutes while testing the small
     * and awkward sizes -- 1-bit values, single-limb values, lengths that land
     * exactly on a 32-bit limb boundary -- barely at all. Those are where the limb
     * bookkeeping actually breaks. The genuine worst case (4096 bits) is asserted
     * explicitly in suite4096 instead of being hoped for out of a random draw.
     *
     * The modulus is `random + 1` so m == 1 turns up regularly: x mod 1 and
     * x^e mod 1 are both 0, the one result whose magnitude is empty.
     */
    static int suiteFuzz() {
        int before = count;
        Random r = new Random(42);
        BigInteger e = BigInteger.valueOf(65537);
        BigInt be = of(e);
        for (int i = 0; i < 2000; i++) {
            int max = 8 << r.nextInt(8);
            BigInteger x = new BigInteger(1 + r.nextInt(max), r);
            BigInteger m = new BigInteger(2 + r.nextInt(max), r).add(BigInteger.ONE);
            BigInt bx = of(x);
            BigInt bm = of(m);
            // Product width is bounded by the sum of the operand bit lengths; +2 bytes
            // of slack means a too-wide result would show up as a nonzero pad byte
            // rather than being silently truncated away by the comparison length.
            int pl = (x.bitLength() + m.bitLength()) / 8 + 2;
            eq(x.multiply(m), bx.multiply(bm), pl, "fuzz multiply " + i);
            int ml = m.bitLength() / 8 + 2;
            eq(x.mod(m), bx.mod(bm), ml, "fuzz mod " + i);
            eq(x.modPow(e, m), bx.modPow(be, bm), ml, "fuzz modPow " + i);
            int cj = x.compareTo(m);
            int cb = bx.compareTo(bm);
            check(cj < 0 ? cb == -1 : (cj == 0 ? cb == 0 : cb == 1), "fuzz compareTo " + i);
            check(bx.equals(of(x)), "fuzz equals " + i);
        }
        return count - before;
    }

    /**
     * The real-world worst case, asserted explicitly rather than left to the fuzzer:
     * GitHub's leaf key is 4096-bit RSA, so every certificate signature check and the
     * ClientKeyExchange encryption run a modPow with a 512-byte modulus and e=65537.
     * If this is wrong the feature cannot work at all, and if it is unbearably slow
     * the feature cannot ship on a 369MHz phone -- hence the printed timing, which is
     * the input to that go/no-go call.
     *
     * The modulus has its top and bottom bits set so it is a full 4096 bits and odd,
     * like a real RSA modulus. The first base is also 4096 bits and may exceed the
     * modulus, which forces modPow to reduce before it starts squaring; the second is
     * comfortably smaller, the shape a real signature has.
     */
    static int suite4096() {
        int before = count;
        Random r = new Random(4096);
        BigInteger m = new BigInteger(4096, r).setBit(4095).setBit(0);
        BigInteger e = BigInteger.valueOf(65537);
        BigInteger x = new BigInteger(4096, r).setBit(4095);
        BigInt bm = of(m);
        BigInt be = of(e);
        BigInt bx = of(x);
        long t0 = System.currentTimeMillis();
        BigInt got = bx.modPow(be, bm);
        long ms = System.currentTimeMillis() - t0;
        eq(x.modPow(e, m), got, 512, "4096-bit modPow base>m");
        BigInteger x2 = new BigInteger(4000, r);
        eq(x2.modPow(e, m), of(x2).modPow(be, bm), 512, "4096-bit modPow base<m");
        // A 4096-bit square-and-reduce on its own, the single most expensive step.
        eq(x2.multiply(x2).mod(m), of(x2).multiply(of(x2)).mod(bm), 512, "4096-bit square mod");
        System.out.println("TIMING 4096-bit modPow(65537): " + ms + " ms");
        return count - before;
    }

    /**
     * The boundary cases no random draw reliably produces: zero and one in every
     * operand position, inputs padded with leading zero bytes, a value wider than the
     * modulus, and toBytes on both sides of the requested length. These are the
     * shapes TLS actually hands the class -- a DER INTEGER carries a leading 0x00
     * whenever its top bit is set, and toBytes(k) is how the RSA output is forced to
     * exactly the modulus length.
     */
    static int suiteEdges() {
        int before = count;
        BigInt zero = new BigInt(new byte[0]);
        BigInt zeroPadded = new BigInt(new byte[] { 0, 0, 0 });
        BigInt one = new BigInt(new byte[] { 1 });
        BigInt onePadded = new BigInt(new byte[] { 0, 0, 0, 1 });
        check(zero.equals(zeroPadded), "zero from empty == zero from zero bytes");
        check(zero.compareTo(zeroPadded) == 0, "zero compareTo zero");
        check(one.equals(onePadded), "leading zero bytes ignored");
        check(one.compareTo(zero) == 1, "one > zero");
        check(zero.compareTo(one) == -1, "zero < one");
        check(!one.equals(zero), "one != zero");
        check(!one.equals("1"), "equals rejects a foreign type");
        check(!one.equals(null), "equals rejects null");
        check(one.hashCode() == onePadded.hashCode(), "equal values hash equal");
        byte[] z4 = zero.toBytes(4);
        check(z4.length == 4 && z4[0] == 0 && z4[1] == 0 && z4[2] == 0 && z4[3] == 0, "zero toBytes(4)");
        check(zero.toBytes(0).length == 0, "zero toBytes(0)");
        // toBytes must left-pad when the value is shorter than len and keep the LOW
        // bytes when it is longer; the truncating direction is the one an off-by-one
        // in the loop silently reverses.
        BigInt v = new BigInt(new byte[] { 1, 2, 3, 4, 5 });
        byte[] pad = v.toBytes(8);
        check(pad.length == 8 && pad[0] == 0 && pad[1] == 0 && pad[2] == 0
            && pad[3] == 1 && pad[4] == 2 && pad[5] == 3 && pad[6] == 4 && pad[7] == 5,
            "toBytes pads on the left");
        byte[] cut = v.toBytes(3);
        check(cut.length == 3 && cut[0] == 3 && cut[1] == 4 && cut[2] == 5,
            "toBytes truncates to the low bytes");
        // Identities with 0 and 1 in each position.
        eq(BigInteger.ZERO, zero.multiply(v), 8, "0 * v");
        eq(BigInteger.ZERO, v.multiply(zero), 8, "v * 0");
        eq(new BigInteger(1, new byte[] { 1, 2, 3, 4, 5 }), one.multiply(v), 8, "1 * v");
        eq(BigInteger.ZERO, zero.mod(v), 8, "0 mod v");
        eq(BigInteger.ZERO, v.mod(one), 8, "v mod 1");
        eq(BigInteger.ZERO, v.modPow(small(65537), one), 8, "v^e mod 1");
        eq(BigInteger.ONE, v.modPow(zero, small(97)), 4, "v^0 mod 97");
        eq(BigInteger.ONE, zero.modPow(zero, small(97)), 4, "0^0 mod 97 == 1");
        eq(BigInteger.ZERO, zero.modPow(small(65537), small(97)), 4, "0^e mod 97");
        eq(BigInteger.ONE, one.modPow(small(65537), small(97)), 4, "1^e mod 97");
        // Operand strictly larger than the modulus: mod must reduce, not return the
        // input, and modPow must reduce the base before the first squaring.
        BigInteger big = BigInteger.ONE.shiftLeft(600).add(BigInteger.valueOf(12345));
        BigInteger m97 = BigInteger.valueOf(97);
        eq(big.mod(m97), of(big).mod(small(97)), 4, "big mod small");
        eq(big.modPow(BigInteger.valueOf(65537), m97), of(big).modPow(small(65537), small(97)),
            4, "big^e mod small");
        // Operand smaller than the modulus: mod is the identity here, and returning a
        // wrongly-trimmed copy would still have to pass toBytes comparison.
        eq(m97, of(m97).mod(of(big)), 80, "small mod big");
        // Exactly on a limb boundary: 2^32 and 2^32-1 straddle the 32-bit limb edge
        // where a carry either propagates into a new limb or must not.
        BigInteger lim = BigInteger.ONE.shiftLeft(32);
        eq(lim.multiply(lim), of(lim).multiply(of(lim)), 16, "2^32 * 2^32");
        BigInteger limM1 = lim.subtract(BigInteger.ONE);
        eq(limM1.multiply(limM1), of(limM1).multiply(of(limM1)), 16, "(2^32-1)^2");
        eq(limM1.multiply(limM1).mod(lim), of(limM1).multiply(of(limM1)).mod(of(lim)),
            16, "(2^32-1)^2 mod 2^32");
        // A zero modulus is a caller bug, not a value: it must throw rather than loop
        // forever or return garbage.
        boolean threw = false;
        try {
            v.mod(zero);
        } catch (ArithmeticException ex) {
            threw = true;
        }
        check(threw, "mod by zero throws");
        threw = false;
        try {
            v.modPow(one, zero);
        } catch (ArithmeticException ex) {
            threw = true;
        }
        check(threw, "modPow by zero modulus throws");
        return count - before;
    }

    /**
     * Entry point for test.sh. Per-suite counts are printed so a suite that stopped
     * asserting is visible in the log instead of hiding behind a still-green total.
     */
    public static void main(String[] args) {
        int nKnown = suiteKnown();
        int nEdges = suiteEdges();
        int nFuzz = suiteFuzz();
        int n4096 = suite4096();
        System.out.println("known: " + nKnown);
        System.out.println("edges: " + nEdges);
        System.out.println("fuzz: " + nFuzz);
        System.out.println("4096: " + n4096);
        System.out.println("ALL PASS " + count);
    }
}
