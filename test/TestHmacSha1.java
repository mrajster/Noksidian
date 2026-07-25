import java.util.Random;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import nok.core.Hmac;

/**
 * Desktop test main for nok.core.Hmac.sha1 (Java 1.3 syntax).
 * Suites: RFC 2202 known-answer vectors, the long-key (>64 bytes) and
 * empty-key edges those fixed vectors never reach, and a 500-iteration fuzz
 * cross-check against the JDK's own javax.crypto.Mac("HmacSHA1") oracle.
 *
 * Hmac.sha1 is the TLS 1.2 CBC record MAC for TLS_RSA_WITH_AES_128_CBC_SHA
 * (RFC 5246 6.2.3.2): every application-data and handshake-Finished record
 * that TlsRecord seals or opens is authenticated with this, keyed by the
 * client/server MAC keys the PRF derives. It lives beside Hmac.sha256, which
 * the vault crypto stack keeps using untouched.
 *
 * No JUnit. test.sh compiles nok/core/** plus test/** with tools/jdk8 javac at
 * -source 1.3 and runs each Test class as a plain main, so check() throws on
 * the first mismatch and test.sh's `set -e` turns the nonzero exit into an
 * aborted run.
 *
 * Desktop-only by construction: nothing here touches MIDP, and the classes
 * under test are pure integer arithmetic, so their behaviour on CLDC 1.1 is
 * identical. The fuzz suite is the primary correctness strategy per the TLS
 * plan's Global Constraints: if Hmac.sha1 ever disagrees with the JCA Mac
 * oracle on any iteration, Hmac.sha1 is wrong -- the test is never weakened to
 * match it.
 */
public final class TestHmacSha1 {

    /** Assertions passed so far, across every suite. */
    private static int count = 0;

    /** Records a passing assertion, or aborts the run naming the failed vector. */
    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException(name);
        }
        count++;
    }

    /** Lowercase hex digits, same table as TestSha.java. */
    private static final char[] HEXC = {
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    };

    static String hex(byte[] b) {
        StringBuffer sb = new StringBuffer(b.length * 2);
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            sb.append(HEXC[v >>> 4]);
            sb.append(HEXC[v & 15]);
        }
        return sb.toString();
    }

    /** One byte per char; every message in this file is pure ASCII. */
    static byte[] ascii(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            b[i] = (byte) s.charAt(i);
        }
        return b;
    }

    /** len copies of value. Takes an int so callers can write 0xaa without a cast. */
    static byte[] fill(int len, int value) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) {
            b[i] = (byte) value;
        }
        return b;
    }

    static void hmacCase(byte[] key, byte[] msg, String expected, String name) {
        check(hex(Hmac.sha1(key, msg)).equals(expected), name);
    }

    /**
     * HMAC-SHA1 against RFC 2202's first three test cases: a 20-byte key, a key
     * shorter than the block size ("Jefe"), and a 20-byte key with a 50-byte
     * message. These are the exact vectors the native-TLS plan mandates.
     */
    static int suiteKat() {
        int before = count;
        hmacCase(fill(20, 0x0b), ascii("Hi There"),
            "b617318655057264e28bc0b6fb378c8ef146be00",
            "hmac-sha1 rfc2202 case1");
        hmacCase(ascii("Jefe"), ascii("what do ya want for nothing?"),
            "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79",
            "hmac-sha1 rfc2202 case2");
        hmacCase(fill(20, 0xaa), fill(50, 0xdd),
            "125d7342b9ac11cd91a39af48aa17b4f63f175d3",
            "hmac-sha1 rfc2202 case3");
        return count - before;
    }

    /**
     * Edges the three RFC vectors above never reach: a key longer than the
     * 64-byte SHA-1 block size (Hmac must hash it down with Sha1 first before
     * padding) and a zero-length key (the ipad/opad become pure 0x36/0x5c
     * repetition with no key bytes mixed in at all).
     */
    static int suiteEdges() throws Exception {
        int before = count;
        byte[] longKey = fill(100, 0x5a);
        byte[] msg = ascii("long key exercises the hash-key-first branch");
        Mac oracle = Mac.getInstance("HmacSHA1");
        oracle.init(new SecretKeySpec(longKey, "HmacSHA1"));
        check(hex(Hmac.sha1(longKey, msg)).equals(hex(oracle.doFinal(msg))),
            "hmac-sha1 long key vs oracle");

        // javax.crypto.spec.SecretKeySpec throws IllegalArgumentException on a
        // zero-length key (a JCA restriction, not an HMAC one), so it cannot be
        // the oracle directly. A 64-byte all-zero key is a valid stand-in: RFC
        // 2104 zero-pads any key shorter than the block size up to B, so an
        // empty key and a key of B zero bytes produce byte-identical ipad/opad
        // and therefore the same tag -- this does not weaken what is being
        // checked, since Hmac.sha1 is still called with the real empty array.
        byte[] emptyKey = new byte[0];
        Mac oracle2 = Mac.getInstance("HmacSHA1");
        oracle2.init(new SecretKeySpec(fill(64, 0), "HmacSHA1"));
        check(hex(Hmac.sha1(emptyKey, msg)).equals(hex(oracle2.doFinal(msg))),
            "hmac-sha1 empty key vs oracle");
        return count - before;
    }

    /**
     * 500-iteration fuzz oracle against javax.crypto.Mac("HmacSHA1"), covering
     * random key lengths (0..99 bytes, so both the short-key and hash-the-key
     * branches get exercised) and random message lengths (0..999 bytes).
     */
    static int suiteFuzz() throws Exception {
        int before = count;
        Random r = new Random(20260725L);
        for (int i = 0; i < 500; i++) {
            byte[] key = new byte[r.nextInt(100)];
            r.nextBytes(key);
            byte[] msg = new byte[r.nextInt(1000)];
            r.nextBytes(msg);
            // javax.crypto.spec.SecretKeySpec rejects a zero-length key, but
            // Hmac.sha1 must still accept one (RFC 2104 places no lower bound
            // on key length) -- fold that edge into the deterministic case
            // above instead of the fuzz loop, and skip it here.
            if (key.length == 0) {
                continue;
            }
            Mac oracle = Mac.getInstance("HmacSHA1");
            oracle.init(new SecretKeySpec(key, "HmacSHA1"));
            String want = hex(oracle.doFinal(msg));
            String got = hex(Hmac.sha1(key, msg));
            check(got.equals(want), "fuzz " + i + " keylen=" + key.length + " msglen=" + msg.length);
        }
        return count - before;
    }

    public static void main(String[] args) throws Exception {
        int nKat = suiteKat();
        int nEdges = suiteEdges();
        int nFuzz = suiteFuzz();
        System.out.println("kat: " + nKat);
        System.out.println("edges: " + nEdges);
        System.out.println("fuzz: " + nFuzz);
        System.out.println("ALL PASS " + count);
    }
}
