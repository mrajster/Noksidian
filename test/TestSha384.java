import java.security.MessageDigest;
import java.util.Random;
import nok.core.Sha384;

/**
 * Desktop test main for nok.core.Sha384 (Java 1.3 syntax).
 * Suites: FIPS 180-4 known-answer vectors, block-boundary lengths around the
 * 128-byte SHA-512-family block size, incremental-vs-oneshot equality across
 * odd chunk sizes, and a 500-iteration fuzz cross-check against the JDK's own
 * java.security.MessageDigest("SHA-384") oracle.
 *
 * Sha384 is a late addition to the native-TLS plan: the live GitHub chain was
 * captured and both intermediates (Sectigo CA DV R36 and the pinned Sectigo/
 * USERTrust RSA root) turned out to be signed sha384WithRSAEncryption, not
 * sha256WithRSAEncryption like the leaf. Chain verification up to the pinned
 * root is therefore impossible without a SHA-384 digest, so this class exists
 * beside Sha256/Sha1, not instead of them.
 *
 * No JUnit. test.sh compiles nok/core/** plus test/** with tools/jdk8 javac at
 * -source 1.3 and runs each Test class as a plain main, so check() throws on
 * the first mismatch and test.sh's `set -e` turns the nonzero exit into an
 * aborted run.
 *
 * Desktop-only by construction: nothing here touches MIDP, and the class under
 * test is pure integer (long) arithmetic, so its behaviour on CLDC 1.1 is
 * identical. The fuzz suite is the primary correctness strategy per the TLS
 * plan's Global Constraints: if Sha384 ever disagrees with MessageDigest on
 * any iteration, Sha384 is wrong -- the test is never weakened to match it.
 */
public final class TestSha384 {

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

    /** One byte per char; every fixed message in this file is pure ASCII. */
    static byte[] ascii(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            b[i] = (byte) s.charAt(i);
        }
        return b;
    }

    /**
     * SHA-384 against the three FIPS 180-4 vectors the teammate spec mandates:
     * empty input (padding is nothing but the terminator and length), a
     * single-block message ("abc"), and the 112-byte multi-block message that
     * forces two full 128-byte compressions.
     */
    static int suiteKat() {
        int before = count;
        check(hex(Sha384.hash(new byte[0])).equals(
            "38b060a751ac96384cd9327eb1b1e36a21fdb71114be07434c0cc7bf63f6e1d"
            + "a274edebfe76f65fbd51ad2f14898b95b"),
            "sha384 empty");
        check(hex(Sha384.hash(ascii("abc"))).equals(
            "cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5be"
            + "d8086072ba1e7cc2358baeca134c825a7"),
            "sha384 abc");
        check(hex(Sha384.hash(ascii(
            "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmno"
            + "ijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu"))).equals(
            "09330c33f71147e83d192fc782cd1b4753111b173b3b05d22fa08086e3b0f71"
            + "2fcc7c71a557e2db966c3e9fa91746039"),
            "sha384 112byte multiblock");
        return count - before;
    }

    /**
     * Lengths that straddle the 128-byte block / 16-byte length-field boundary
     * digest() itself has to navigate: 111 and 112 are the two bytes either
     * side of "0x80 terminator still fits before byte 112" (111 fits, 112
     * forces the length field to spill into a second block since 112+1 > 112);
     * 127/128/129 are the same test one block later. Content does not need to
     * be a published vector here -- only the length matters -- so a fixed LCG
     * fills each buffer and the JDK oracle is the check.
     */
    static int suiteBoundary() throws Exception {
        int before = count;
        MessageDigest oracle = MessageDigest.getInstance("SHA-384");
        int[] lens = { 111, 112, 113, 127, 128, 129 };
        int seed = 0x2468ace;
        for (int i = 0; i < lens.length; i++) {
            byte[] data = new byte[lens[i]];
            for (int j = 0; j < data.length; j++) {
                seed = seed * 1103515245 + 12345;
                data[j] = (byte) (seed >>> 16);
            }
            String want = hex(oracle.digest(data));
            String got = hex(Sha384.hash(data));
            check(got.equals(want), "boundary len=" + lens[i]);
        }
        return count - before;
    }

    /**
     * Proves update() is a genuine streaming API: any chunking of the same
     * bytes has to produce the one-shot digest, across chunk sizes that hit
     * every buffering phase (see TestSha.java's suiteIncremental for the
     * rationale). The message length (1537) is unrelated to the 128-byte
     * SHA-512-family block size on purpose -- it is inherited from the other
     * Test*.java files so the pseudo-random content generator matches, and it
     * already straddles enough 128-byte boundaries at every chunk size below.
     */
    static int suiteIncremental() {
        int before = count;
        byte[] msg = new byte[1537];
        int seed = 0x1234567;
        for (int i = 0; i < msg.length; i++) {
            seed = seed * 1103515245 + 12345;
            msg[i] = (byte) (seed >>> 16);
        }
        String oneshot = hex(Sha384.hash(msg));
        int[] chunks = { 1, 2, 3, 5, 7, 11, 13, 17, 31, 33, 63, 64, 65, 127, 128,
            129, 511, 997, 1536 };
        for (int c = 0; c < chunks.length; c++) {
            int step = chunks[c];
            Sha384 s = new Sha384();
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
     * 500-iteration fuzz oracle against java.security.MessageDigest("SHA-384"),
     * the JDK's own reference implementation, over random-length random content
     * (0..4999 bytes). This is the primary correctness strategy per the TLS
     * plan: the fixed KAT strings above never exercise most block-length/offset
     * combinations, but a fresh random length nearly every iteration does.
     */
    static int suiteFuzz() throws Exception {
        int before = count;
        Random r = new Random(11L);
        MessageDigest oracle = MessageDigest.getInstance("SHA-384");
        for (int i = 0; i < 500; i++) {
            byte[] data = new byte[r.nextInt(5001)];
            r.nextBytes(data);
            String want = hex(oracle.digest(data));
            String got = hex(Sha384.hash(data));
            check(got.equals(want), "fuzz " + i + " len=" + data.length);
        }
        return count - before;
    }

    public static void main(String[] args) throws Exception {
        int nKat = suiteKat();
        int nBoundary = suiteBoundary();
        int nInc = suiteIncremental();
        int nFuzz = suiteFuzz();
        System.out.println("kat: " + nKat);
        System.out.println("boundary: " + nBoundary);
        System.out.println("incremental: " + nInc);
        System.out.println("fuzz: " + nFuzz);
        System.out.println("ALL PASS " + count);
    }
}
