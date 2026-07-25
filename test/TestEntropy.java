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
 * <p>Three of the suites below exist because of a specific, demonstrated
 * break: an audit recovered the TLS premaster secret from passively observed
 * traffic in 33 of 40 simulated handshakes, because stir() usually harvested
 * no clock jitter at all, said nothing about it, and there was nothing else in
 * the pool that an on-path observer could not reconstruct. suiteStirReports,
 * suiteSeedSeparation and suiteEventStaging pin the three things that fix:
 * a harvest that is REPORTED (and a starved harvest that is detectable), a
 * seed() seam that provably carries device secrets into the pool, and a
 * staged UI sample that is never stranded outside it. All three fail to even
 * compile against the pre-fix Entropy, which is the point.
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
        // 2 tick-overs, not 2 loop iterations: stir()'s argument counts observed
        // millisecond ticks now, so this costs ~2ms rather than being over before
        // the clock has moved. Kept small because this suite only asks whether
        // stir() perturbs the pool at all; suiteStirReports checks the harvest.
        Entropy.stir(2);
        byte[] afterStir = Entropy.random(32);
        check(!equalBytes(beforeStir, afterStir), "stir(2) changes subsequent output");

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

    /** ASCII string to bytes; CLDC has no getBytes(String) worth relying on. */
    static byte[] bytes(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            b[i] = (byte) s.charAt(i);
        }
        return b;
    }

    /**
     * REGRESSION (audit finding 1 + 3c). stir() must report what it actually
     * harvested, and a harvest of nothing must be detectable rather than
     * indistinguishable from success.
     *
     * The pre-fix stir() was void and bounded by loop iterations: measured on
     * this JVM, stir(4096) -- the value the handshake used -- observed no clock
     * tick in 17 of 20 calls, contributing only a compile-time constant XOR the
     * wall clock, and no caller could tell. Nothing in this method compiles
     * against that version.
     *
     * The starved case is forced through stirForTests with a first-tick ceiling
     * of 0 iterations: the loop then cannot observe the clock move even once, so
     * the outcome is deterministic instead of depending on how fast the host is.
     */
    static int suiteStirReports() {
        int before = count;
        int ticks = Entropy.stir(8);
        check(ticks > 0, "stir(8) harvests at least one clock tick-over");
        check(ticks <= 8, "stir(8) stops at the tick budget it was given");
        check(Entropy.lastStirTicks() == ticks, "lastStirTicks() reports that same harvest");

        int starvedBefore = Entropy.starvedStirs();
        int none = Entropy.stirForTests(8, 0);
        check(none == 0, "a stir that cannot observe the clock returns 0, not silence");
        check(Entropy.lastStirTicks() == 0, "lastStirTicks() reports the starved run");
        check(Entropy.starvedStirs() == starvedBefore + 1,
                "starvedStirs() counts a harvest of nothing");

        // A starved stir still advances the pool (it mixes its spin/clock pair),
        // so "the pool changed" can never be used as evidence that it worked --
        // which is exactly why the return value has to be checked instead.
        byte[] a = Entropy.random(32);
        Entropy.stirForTests(8, 0);
        byte[] b = Entropy.random(32);
        check(!equalBytes(a, b), "even a starved stir perturbs the pool");

        // Out-of-range budgets must not hang or throw: <1 is clamped up, and a
        // caller passing the OLD iteration-style argument (4096) must be clamped
        // down to a bounded number of milliseconds rather than spinning for
        // four seconds. 4096 ticks would be ~4s; the cap keeps it well under.
        long t0 = System.currentTimeMillis();
        check(Entropy.stir(0) >= 0, "stir(0) is clamped, not an error");
        check(Entropy.stir(4096) > 0, "an oversized tick budget still harvests");
        long spent = System.currentTimeMillis() - t0;
        check(spent < 3000L, "an oversized tick budget is capped (took " + spent + "ms)");
        return count - before;
    }

    /**
     * REGRESSION (audit finding 2 + fix (a)/(b)). The seed() seam is what puts
     * something in the pool that an on-path observer cannot reconstruct: the
     * previous run's stored seed, the GitHub token, the vault key. Two pools
     * that start from the IDENTICAL state must diverge once different secrets
     * are seeded into them, and must NOT diverge otherwise -- the second half
     * matters because it proves the divergence came from seed() rather than
     * from an unrelated source of variation.
     */
    static int suiteSeedSeparation() {
        int before = count;
        byte[] known = new byte[32];
        for (int i = 0; i < 32; i++) {
            known[i] = (byte) (0x5a ^ i);
        }

        Entropy.resetPoolForTests(known);
        check(!Entropy.isSeeded(), "a freshly reset pool reports itself unseeded");
        Entropy.seed(bytes("ghp_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
        check(Entropy.isSeeded(), "seed() with real material sets the seeded flag");
        byte[] outA = Entropy.random(32);

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("ghp_BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"));
        byte[] outB = Entropy.random(32);
        check(!equalBytes(outA, outB),
                "identical pools seeded with DIFFERENT secrets produce different output");

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("ghp_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
        byte[] outA2 = Entropy.random(32);
        check(equalBytes(outA, outA2),
                "identical pools seeded with the SAME secret agree (the divergence is seed()'s)");

        // Degrade safely: a phone with no token, no vault key and a corrupt
        // rng.seed hands seed() nothing. That must be a no-op on the pool AND
        // must leave isSeeded() false, or TlsClient's fail-closed check would
        // wave through a pool that holds nothing but the clock.
        Entropy.resetPoolForTests(known);
        Entropy.seed(null);
        Entropy.seed(new byte[0]);
        check(!Entropy.isSeeded(), "null/empty seed material does not claim to have seeded");
        byte[] outEmpty = Entropy.random(32);
        Entropy.resetPoolForTests(known);
        byte[] outPlain = Entropy.random(32);
        check(equalBytes(outEmpty, outPlain), "null/empty seed material is a no-op on the pool");

        // Length framing: without it, seed("ab") then seed("c") would hash the
        // same byte stream as seed("a") then seed("bc"), so a token and a vault
        // key could collide into one pool state.
        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("ab"));
        Entropy.seed(bytes("c"));
        byte[] split1 = Entropy.random(32);
        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("a"));
        Entropy.seed(bytes("bc"));
        byte[] split2 = Entropy.random(32);
        check(!equalBytes(split1, split2), "seed() length-frames its material");
        return count - before;
    }

    /**
     * REGRESSION (audit finding 3 + fix (d)). feed() had no call site outside
     * TlsClient; key-press timings, the one genuinely user-driven source this
     * app has, were never wired in. UiScreen.keyPressed now calls feedEvent(),
     * which STAGES samples and hashes once per 8 to stay off the UI thread's
     * critical path -- so the thing to pin is that a staged sample is never
     * stranded: it must reach the pool before the next extraction and before
     * the next stir, whether or not the staging buffer ever filled.
     */
    static int suiteEventStaging() {
        int before = count;
        byte[] known = new byte[32];
        for (int i = 0; i < 32; i++) {
            known[i] = (byte) (0xa5 ^ i);
        }

        Entropy.resetPoolForTests(known);
        byte[] plain = Entropy.random(32);

        Entropy.resetPoolForTests(known);
        Entropy.feedEvent(0x0102030405060708L);
        byte[] withEvent = Entropy.random(32);
        check(!equalBytes(plain, withEvent),
                "ONE staged key event reaches the pool before the next random()");

        // Different press timings must give different pools; identical ones the
        // same pool. Same argument as the seed suite: the second half is what
        // proves the first is measuring feedEvent and not noise.
        Entropy.resetPoolForTests(known);
        Entropy.feedEvent(0x0102030405060709L);
        byte[] otherEvent = Entropy.random(32);
        check(!equalBytes(withEvent, otherEvent),
                "different key-press timings give different output");
        Entropy.resetPoolForTests(known);
        Entropy.feedEvent(0x0102030405060708L);
        byte[] sameEvent = Entropy.random(32);
        check(equalBytes(withEvent, sameEvent), "the same staged event is deterministic");

        // A partial stage must survive into a stir(), not sit there while the
        // handshake draws its premaster from a pool that never saw it.
        Entropy.resetPoolForTests(known);
        Entropy.stirForTests(1, 0);
        byte[] stirOnly = Entropy.random(32);
        Entropy.resetPoolForTests(known);
        Entropy.feedEvent(0x1122334455667788L);
        Entropy.stirForTests(1, 0);
        byte[] stirAfterEvent = Entropy.random(32);
        check(!equalBytes(stirOnly, stirAfterEvent),
                "a staged event is flushed by stir(), not stranded");

        // Overfilling the stage (9 events into an 8-slot buffer) must absorb the
        // full nine, not silently drop or overwrite one.
        Entropy.resetPoolForTests(known);
        for (int i = 0; i < 9; i++) {
            Entropy.feedEvent(1000L + i);
        }
        byte[] nine = Entropy.random(32);
        Entropy.resetPoolForTests(known);
        for (int i = 0; i < 8; i++) {
            Entropy.feedEvent(1000L + i);
        }
        byte[] eight = Entropy.random(32);
        check(!equalBytes(nine, eight), "the 9th staged event is absorbed, not dropped");
        return count - before;
    }

    public static void main(String[] args) {
        int nBasic = suiteBasic();
        int nAdvance = suiteStateAdvances();
        int nDet = suiteDeterministicExtraction();
        int nDist = suiteDistribution();
        int nStir = suiteStirReports();
        int nSeed = suiteSeedSeparation();
        int nEvent = suiteEventStaging();
        System.out.println("basic: " + nBasic);
        System.out.println("state-advances: " + nAdvance);
        System.out.println("deterministic-extraction: " + nDet);
        System.out.println("distribution: " + nDist);
        System.out.println("stir-reports: " + nStir);
        System.out.println("seed-separation: " + nSeed);
        System.out.println("event-staging: " + nEvent);
        System.out.println("ALL PASS " + count);
    }
}
