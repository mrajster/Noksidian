import nok.core.Entropy;
import nok.core.Hmac;
import nok.core.Sha256;

/**
 * Desktop test main for nok.core.Entropy (Java 1.3 syntax).
 *
 * There is no oracle for "is this random" -- unlike BigInt/Sha1/AesCbc/Prf,
 * nothing in the JDK can certify a hand-rolled entropy pool. So this suite
 * checks what CAN be checked mechanically: the output-length contract, that
 * the pool state visibly advances on every extraction and on stir()/feed(),
 * that the HMAC extraction math matches a hand-computed value byte-for-byte
 * for a known pool (the one thing that IS fully deterministic and provable),
 * and a crude "not obviously broken" distribution smoke test. None of this
 * proves the real device yields enough entropy -- only a live device gate
 * (this plan's Task 0/12 checkpoints) can speak to that.
 *
 * No JUnit. test.sh compiles nok/core/** plus test/** with tools/jdk8 javac at
 * -source 1.3 and runs each Test class as a plain main, so check() throws on
 * the first mismatch and test.sh's `set -e` turns the nonzero exit into an
 * aborted run.
 */
public final class TestEntropy {

    private static int count = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException(name);
        }
        count++;
    }

    static boolean allZero(byte[] b) {
        for (int i = 0; i < b.length; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    static boolean equalBytes(byte[] a, byte[] b) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    /** Same 8-byte big-endian encoding Entropy.java documents for its internal counter. */
    static byte[] longToBytes8(long v) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) {
            b[i] = (byte) v;
            v >>>= 8;
        }
        return b;
    }

    /**
     * Output-length contract: exact byte count for a multiple of the 32-byte
     * block (48), the zero case, and a non-multiple (100, forcing a partial
     * final block); plus the base "not visibly broken" checks -- non-zero and
     * non-repeating across calls, since a constant-counter or XOR-only bug
     * would produce either an all-zero block or the same block twice.
     */
    static int suiteBasic() {
        int before = count;
        byte[] r1 = Entropy.random(48);
        check(r1.length == 48, "random(48) length");
        check(!allZero(r1), "random(48) not all-zero");
        byte[] r2 = Entropy.random(48);
        check(r2.length == 48, "random(48) second call length");
        check(!equalBytes(r1, r2), "successive random(48) calls differ (counter advances)");
        byte[] r0 = Entropy.random(0);
        check(r0.length == 0, "random(0) returns empty array");
        byte[] r100 = Entropy.random(100);
        check(r100.length == 100, "random(100) exact length across a partial final block");
        return count - before;
    }

    /**
     * Proves the pool is not static: stir() and feed() must each perturb the
     * state so that output straddling either call differs. This is the
     * mechanical half of "hedged" -- it cannot prove the perturbation carries
     * real entropy, only that it is not a no-op.
     */
    static int suiteStateAdvances() {
        int before = count;
        byte[] beforeStir = Entropy.random(32);
        Entropy.stir(1000);
        byte[] afterStir = Entropy.random(32);
        check(!equalBytes(beforeStir, afterStir), "stir(1000) changes subsequent output");

        byte[] beforeFeed = Entropy.random(32);
        Entropy.feed(0x1234567890abcdefL);
        byte[] afterFeed = Entropy.random(32);
        check(!equalBytes(beforeFeed, afterFeed), "feed() changes subsequent output");
        return count - before;
    }

    /**
     * Pins the extraction math itself: with the pool forced to a known state
     * via the test-only resetPoolForTests hook (which also resets the output
     * counter to 0), the first output block must equal a hand-computed
     * HMAC-SHA256(knownPool, counterBytes(0)) using this file's own
     * independent counter encoding. counterBytes(0) is all-zero regardless of
     * byte order, so a second block is also checked: it must equal
     * HMAC-SHA256(reabsorbedPool, counterBytes(1)), where reabsorbedPool is
     * hand-computed as SHA256(knownPool || block0) per Entropy's documented
     * re-absorption step. That pins both the non-zero counter encoding AND
     * the re-absorb step in one assertion, independent of Entropy's own code.
     */
    static int suiteDeterministicExtraction() {
        int before = count;
        byte[] knownPool = new byte[32];
        for (int i = 0; i < 32; i++) {
            knownPool[i] = (byte) i;
        }
        Entropy.resetPoolForTests(knownPool);

        byte[] expectBlock0 = Hmac.sha256(knownPool, longToBytes8(0L));
        byte[] block0 = Entropy.random(32);
        check(equalBytes(block0, expectBlock0), "block0 == HMAC(knownPool, counter=0)");

        byte[] cat = new byte[32 + 32];
        System.arraycopy(knownPool, 0, cat, 0, 32);
        System.arraycopy(expectBlock0, 0, cat, 32, 32);
        byte[] reabsorbedPool = Sha256.hash(cat);
        byte[] expectBlock1 = Hmac.sha256(reabsorbedPool, longToBytes8(1L));
        byte[] block1 = Entropy.random(32);
        check(equalBytes(block1, expectBlock1), "block1 == HMAC(reabsorbedPool, counter=1)");
        return count - before;
    }

    /**
     * Crude smoke test over 4096 extracted bytes, NOT a statistical proof of
     * entropy: flags only a badly broken generator (a short cycle, a stuck
     * byte, a generator that degenerates to a constant). 5% of 4096 is ~205;
     * a genuinely HMAC-driven stream should see every byte value close to the
     * ~16-count expectation, so this threshold is generous on purpose.
     */
    static int suiteDistribution() {
        int before = count;
        byte[] sample = Entropy.random(4096);
        int[] hist = new int[256];
        boolean allSame = true;
        int first = sample[0] & 0xff;
        for (int i = 0; i < sample.length; i++) {
            int v = sample[i] & 0xff;
            hist[v]++;
            if (v != first) {
                allSame = false;
            }
        }
        check(!allSame, "4096-byte sample is not a single repeated byte value");
        int maxCount = 0;
        for (int i = 0; i < 256; i++) {
            if (hist[i] > maxCount) {
                maxCount = hist[i];
            }
        }
        check(maxCount <= (sample.length * 5) / 100, "no single byte value exceeds 5% of the 4096-byte sample");
        return count - before;
    }

    public static void main(String[] args) {
        int nBasic = suiteBasic();
        int nAdvance = suiteStateAdvances();
        int nDet = suiteDeterministicExtraction();
        int nDist = suiteDistribution();
        System.out.println("basic: " + nBasic);
        System.out.println("state-advances: " + nAdvance);
        System.out.println("deterministic-extraction: " + nDet);
        System.out.println("distribution: " + nDist);
        System.out.println("ALL PASS " + count);
    }
}
