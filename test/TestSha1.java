import java.security.MessageDigest;
import java.util.Random;
import nok.core.Sha1;

/**
 * Desktop test main for nok.core.Sha1 (Java 1.3 syntax).
 * Suites: FIPS 180 known-answer vectors, incremental-vs-oneshot equality across
 * odd chunk sizes, and a 500-iteration fuzz cross-check against the JDK's own
 * java.security.MessageDigest("SHA-1") oracle.
 *
 * Sha1 exists for exactly one reason: TLS_RSA_WITH_AES_128_CBC_SHA's record MAC
 * is HMAC-SHA1, and the ClientHello signature_algorithms list also offers
 * rsa_pkcs1_sha1 for the certificate chain. It sits beside, not instead of,
 * Sha256 -- the vault crypto stack keeps using SHA-256 untouched.
 *
 * No JUnit. test.sh compiles nok/core/** plus test/** with tools/jdk8 javac at
 * -source 1.3 and runs each Test class as a plain main, so check() throws on the
 * first mismatch and test.sh's `set -e` turns the nonzero exit into an aborted run.
 *
 * Desktop-only by construction: nothing here touches MIDP, and the class under
 * test is pure integer arithmetic, so its behaviour on CLDC 1.1 is identical.
 * The fuzz suite is the primary correctness strategy per the TLS plan's Global
 * Constraints: if Sha1 ever disagrees with MessageDigest on any iteration, Sha1
 * is wrong -- the test is never weakened to match it.
 */
public final class TestSha1 {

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

    /**
     * SHA-1 against the three FIPS 180 vectors the native-TLS plan mandates:
     * empty input (padding is nothing but the terminator and length), a
     * single-block message ("abc"), and the 56-byte two-block-boundary string
     * that forces digest() to flush an extra all-padding block.
     */
    static int suiteKat() {
        int before = count;
        check(hex(Sha1.hash(new byte[0])).equals(
            "da39a3ee5e6b4b0d3255bfef95601890afd80709"),
            "sha1 empty");
        check(hex(Sha1.hash(ascii("abc"))).equals(
            "a9993e364706816aba3e25717850c26c9cd0d89d"),
            "sha1 abc");
        check(hex(Sha1.hash(ascii(
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))).equals(
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1"),
            "sha1 two-block");
        return count - before;
    }

    /**
     * Proves update() is a genuine streaming API: any chunking of the same bytes
     * has to produce the one-shot digest, across chunk sizes that hit every
     * buffering phase (see TestSha.java's suiteIncremental for the rationale).
     */
    static int suiteIncremental() {
        int before = count;
        byte[] msg = new byte[1537];
        int seed = 0x1234567;
        for (int i = 0; i < msg.length; i++) {
            seed = seed * 1103515245 + 12345;
            msg[i] = (byte) (seed >>> 16);
        }
        String oneshot = hex(Sha1.hash(msg));
        int[] chunks = { 1, 2, 3, 5, 7, 11, 13, 17, 31, 33, 63, 64, 65, 127, 129, 511, 997, 1536 };
        for (int c = 0; c < chunks.length; c++) {
            int step = chunks[c];
            Sha1 s = new Sha1();
            int off = 0;
            while (off < msg.length) {
                int n = msg.length - off;
                if (n > step) {
                    n = step;
                }
                s.update(msg, off, n);
                off += n;
            }
            check(hex(s.digest()).equals(oneshot), "incremental chunk=" + step);
        }
        return count - before;
    }

    /**
     * 500-iteration fuzz oracle against java.security.MessageDigest("SHA-1"),
     * the JDK's own reference implementation, over random-length random content
     * (0..999 bytes). This is the primary correctness strategy per the TLS plan:
     * the fixed KAT strings above never exercise most block-length/offset
     * combinations, but a fresh random length nearly every iteration does.
     */
    static int suiteFuzz() throws Exception {
        int before = count;
        Random r = new Random(20260725L);
        MessageDigest oracle = MessageDigest.getInstance("SHA-1");
        for (int i = 0; i < 500; i++) {
            byte[] data = new byte[r.nextInt(1000)];
            r.nextBytes(data);
            String want = hex(oracle.digest(data));
            String got = hex(Sha1.hash(data));
            check(got.equals(want), "fuzz " + i + " len=" + data.length);
        }
        return count - before;
    }

    public static void main(String[] args) throws Exception {
        int nKat = suiteKat();
        int nInc = suiteIncremental();
        int nFuzz = suiteFuzz();
        System.out.println("kat: " + nKat);
        System.out.println("incremental: " + nInc);
        System.out.println("fuzz: " + nFuzz);
        System.out.println("ALL PASS " + count);
    }
}
