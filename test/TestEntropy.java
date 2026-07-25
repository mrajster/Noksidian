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
 * <p>A SECOND audit then broke that fix's arithmetic without breaking any of its
 * primitives, and four more suites answer it. suiteStreamSeparation replays the
 * auditor's own attack against the real class -- it shows the PRE-fix call order
 * letting a published draw confirm half the search space on its own (cost A+B)
 * and the POST-fix order refusing the same shortcut across its entire range
 * (cost A*B). suiteHarvestQuality drives the device regime where the clock ticks
 * on every loop iteration, which a desktop JVM cannot reach by spinning and in
 * which the old "did we see a tick" check reported a full harvest of nothing.
 * suiteSeedPlausibility pins that a one-byte or all-equal seed no longer latches
 * isSeeded(), which is what made the fail-closed guard unreachable after the
 * first launch. suiteSeedPersistence pins the seam that carries a session's
 * gathered entropy into the next launch instead of discarding it.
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
     * The two domain-separation labels, spelled out here rather than read from
     * Entropy (they are private there, and a test that imported the constant
     * would pass against a build that had silently dropped the separation).
     * Changing either string in Entropy without changing it here is meant to
     * break this suite: the label is part of the key schedule now, and a phone
     * and a desktop that disagree about it disagree about every derived key.
     */
    static final String LABEL_SECRET = "nok/entropy/secret/v1";
    static final String LABEL_PUBLIC = "nok/entropy/public/v1";

    /** label || counterBytes(ctr), the HMAC message Entropy.extract builds. */
    static byte[] hmacMsg(String label, long ctr) {
        byte[] l = bytes(label);
        byte[] c = longToBytes8(ctr);
        byte[] m = new byte[l.length + c.length];
        System.arraycopy(l, 0, m, 0, l.length);
        System.arraycopy(c, 0, m, l.length, c.length);
        return m;
    }

    /** SHA256(pool || data), Entropy's documented mixing step. */
    static byte[] mix(byte[] pool, byte[] data) {
        byte[] cat = new byte[pool.length + data.length];
        System.arraycopy(pool, 0, cat, 0, pool.length);
        System.arraycopy(data, 0, cat, pool.length, data.length);
        return Sha256.hash(cat);
    }

    /** A 32-byte pool state that is a deterministic function of tag. */
    static byte[] poolFor(int tag) {
        return Sha256.hash(longToBytes8(tag));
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
     * HMAC-SHA256(knownPool, LABEL_SECRET || counterBytes(0)) using this file's
     * own independent label and counter encoding. counterBytes(0) is all-zero
     * regardless of byte order, so a second block is also checked: it must equal
     * HMAC-SHA256(reabsorbedPool, LABEL_SECRET || counterBytes(1)), where
     * reabsorbedPool is hand-computed as SHA256(knownPool || block0) per
     * Entropy's documented re-absorption step. That pins the label, the non-zero
     * counter encoding AND the re-absorb step in one assertion, independent of
     * Entropy's own code.
     */
    static int suiteDeterministicExtraction() {
        int before = count;
        byte[] knownPool = new byte[32];
        for (int i = 0; i < 32; i++) {
            knownPool[i] = (byte) i;
        }
        Entropy.resetPoolForTests(knownPool);

        byte[] expectBlock0 = Hmac.sha256(knownPool, hmacMsg(LABEL_SECRET, 0L));
        byte[] block0 = Entropy.random(32);
        check(equalBytes(block0, expectBlock0),
                "block0 == HMAC(knownPool, secretLabel||counter=0)");

        byte[] reabsorbedPool = mix(knownPool, expectBlock0);
        byte[] expectBlock1 = Hmac.sha256(reabsorbedPool, hmacMsg(LABEL_SECRET, 1L));
        byte[] block1 = Entropy.random(32);
        check(equalBytes(block1, expectBlock1),
                "block1 == HMAC(reabsorbedPool, secretLabel||counter=1)");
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

    /**
     * REGRESSION (second audit, finding 1). The public and secret streams must be
     * cryptographically separated, and the harvest ordering that separation is
     * built on must actually buy the product rather than the sum.
     *
     * <p>Part A pins the separation itself: both streams are HMAC over the same
     * pool and the same shared counter, differing ONLY by the label prefix, so a
     * build that dropped the label would produce identical blocks here.
     *
     * <p>Parts B and C are the auditor's ProbeSplit part 2, run against the real
     * nok.core.Entropy instead of a mirror of it. B replays the PRE-fix call
     * order -- some entropy (X), then the published draw, then the rest (Y), then
     * the secret -- and shows the attacker confirms X on its own without ever
     * guessing Y: cost A+B. C replays the POST-fix order that
     * TlsClient.sendClientHello now uses, with the whole harvest in front of the
     * publication, and shows that the same X-only search confirms NOTHING across
     * its entire range, so the attacker is back to searching A*B jointly.
     *
     * <p>B is not decoration: without it, C would pass just as happily against an
     * oracle that never confirms anything at all, and the suite would be
     * measuring nothing.
     */
    static int suiteStreamSeparation() {
        int before = count;
        byte[] known = poolFor(0x5eed);

        // ---- A. the label is really in the HMAC message ----
        Entropy.resetPoolForTests(known);
        byte[] pub0 = Entropy.randomPublic(32);
        check(equalBytes(pub0, Hmac.sha256(known, hmacMsg(LABEL_PUBLIC, 0L))),
                "randomPublic block0 == HMAC(pool, publicLabel||counter=0)");

        Entropy.resetPoolForTests(known);
        byte[] sec0 = Entropy.random(32);
        check(!equalBytes(pub0, sec0),
                "the two streams give DIFFERENT blocks from the same pool and counter");

        // The counter is shared, not per stream: after a public draw the secret
        // stream continues at counter 1, so no (pool, message) pair is reusable.
        Entropy.resetPoolForTests(known);
        Entropy.randomPublic(32);
        byte[] secAfterPub = Entropy.random(32);
        check(equalBytes(secAfterPub,
                Hmac.sha256(mix(known, pub0), hmacMsg(LABEL_SECRET, 1L))),
                "the output counter is shared across the two streams");

        // ---- B. the PRE-fix order: the published bytes confirm X alone ----
        final int SPACE = 128;
        long trueX = 77;
        long trueY = 41;
        Entropy.resetPoolForTests(known);
        Entropy.feed(trueX);
        byte[] publishedOld = Entropy.randomPublic(28);
        Entropy.feed(trueY);
        byte[] secretOld = Entropy.random(46);

        int confirmedOld = 0;
        byte[] recoveredOld = null;
        for (int x = 0; x < SPACE; x++) {
            Entropy.resetPoolForTests(known);
            Entropy.feed((long) x);
            if (equalBytes(Entropy.randomPublic(28), publishedOld)) {
                confirmedOld++;
                // Stage 2 is now a SEPARATE search over Y only, from the confirmed
                // state -- which is the whole break: A + B, never A * B.
                for (int y = 0; y < SPACE; y++) {
                    Entropy.resetPoolForTests(known);
                    Entropy.feed((long) x);
                    Entropy.randomPublic(28);
                    Entropy.feed((long) y);
                    byte[] cand = Entropy.random(46);
                    if (equalBytes(cand, secretOld)) {
                        recoveredOld = cand;
                        break;
                    }
                }
            }
        }
        check(confirmedOld == 1,
                "PRE-fix order: the published bytes confirm the pre-publish state alone");
        check(recoveredOld != null,
                "PRE-fix order: premaster then falls to a second, independent search");

        // ---- C. the POST-fix order: nothing is confirmable short of the whole ----
        Entropy.resetPoolForTests(known);
        Entropy.feed(trueX);
        Entropy.feed(trueY);
        byte[] publishedNew = Entropy.randomPublic(28);
        byte[] secretNew = Entropy.random(46);

        // The same stage-1 search the attacker won above: guess X, fix Y at a
        // wrong value, ask the 224-bit oracle. Across the ENTIRE X range it must
        // never fire, because the pool the published bytes commit to now contains
        // Y as well.
        int confirmedNew = 0;
        long wrongY = trueY + 1;
        for (int x = 0; x < SPACE; x++) {
            Entropy.resetPoolForTests(known);
            Entropy.feed((long) x);
            Entropy.feed(wrongY);
            if (equalBytes(Entropy.randomPublic(28), publishedNew)) {
                confirmedNew++;
            }
        }
        check(confirmedNew == 0,
                "POST-fix order: no single-variable search confirms the published bytes");

        // And the joint search does find it, so the failure above is the ordering
        // and not a broken comparison.
        int jointHits = 0;
        byte[] recoveredNew = null;
        for (int x = 0; x < SPACE && recoveredNew == null; x++) {
            for (int y = 0; y < SPACE; y++) {
                Entropy.resetPoolForTests(known);
                Entropy.feed((long) x);
                Entropy.feed((long) y);
                if (equalBytes(Entropy.randomPublic(28), publishedNew)) {
                    jointHits++;
                    recoveredNew = Entropy.random(46);
                    break;
                }
            }
        }
        check(jointHits == 1 && recoveredNew != null && equalBytes(recoveredNew, secretNew),
                "POST-fix order: only the JOINT search recovers it (cost A*B, not A+B)");

        // Publishing must not leak the secret stream even when the attacker holds
        // arbitrarily much public output: 8 public blocks from the state that
        // precedes the secret draw must not reproduce the secret block.
        Entropy.resetPoolForTests(known);
        byte[] lots = Entropy.randomPublic(256);
        Entropy.resetPoolForTests(known);
        byte[] secretBlk = Entropy.random(32);
        for (int i = 0; i + 32 <= lots.length; i += 32) {
            byte[] blk = new byte[32];
            System.arraycopy(lots, i, blk, 0, 32);
            check(!equalBytes(blk, secretBlk),
                    "public block " + (i / 32) + " is not the secret stream's block");
        }
        return count - before;
    }

    /**
     * REGRESSION (second audit, finding 2a/2b). A stir must be judged on whether
     * anything unpredictable was observed, not on whether the clock changed value.
     *
     * <p>The regime that breaks the old check cannot be produced on a desktop JVM
     * by actually spinning -- it needs a device where one loop iteration costs a
     * whole millisecond -- so it is reached two ways here: gapVariety() is a pure
     * function and is handed the exact degenerate trace directly, and
     * STIR_MODE_NO_JITTER drives the real absorb-and-measure path with that same
     * trace so the production code is what gets exercised.
     */
    static int suiteHarvestQuality() {
        int before = count;

        // The degenerate trace: one tick-over per iteration, spins 1,2,3,...,64.
        // Every gap is 1, so exactly one distinct value -- and the TICK COUNT is a
        // full 64, which is what the old guard looked at and passed.
        int[] flat = new int[64];
        for (int i = 0; i < 64; i++) {
            flat[i] = i + 1;
        }
        check(Entropy.gapVariety(flat, 64) == 1,
                "a 1,2,3,...,N spin trace scores exactly 1 distinct gap");
        check(1 < Entropy.MIN_JITTER_GAPS,
                "and 1 is below MIN_JITTER_GAPS, so that harvest is rejected");

        // A trace with real jitter: gaps 100,101,...  Distinct by construction.
        int[] jittery = new int[64];
        int acc = 0;
        for (int i = 0; i < 64; i++) {
            acc += 100 + i;
            jittery[i] = acc;
        }
        check(Entropy.gapVariety(jittery, 64) == 64, "64 distinct gaps are all counted");
        check(Entropy.gapVariety(new int[0], 0) == 0, "an empty harvest scores 0");

        // A trace that alternates between two gap values is still near-constant:
        // it is the >=1ms-per-iteration regime with one bit of wobble, and 2 is
        // below the bar on purpose.
        int[] alternating = new int[16];
        acc = 0;
        for (int i = 0; i < 16; i++) {
            acc += (i % 2 == 0) ? 3 : 4;
            alternating[i] = acc;
        }
        check(Entropy.gapVariety(alternating, 16) == 2,
                "an alternating trace scores 2 distinct gaps");
        check(2 < Entropy.MIN_JITTER_GAPS, "and 2 is still below MIN_JITTER_GAPS");

        // Now the same thing through the production path.
        Entropy.setStirModeForTests(Entropy.STIR_MODE_NO_JITTER);
        int gaps = Entropy.stirJitter(64);
        check(gaps == 1, "a zero-jitter stir REPORTS 1 distinct gap");
        check(Entropy.lastStirTicks() == 64,
                "...while the tick count says 64, which is why counting ticks was wrong");
        check(Entropy.lastStirGaps() == 1, "lastStirGaps() reports the measurement");
        check(gaps < Entropy.MIN_JITTER_GAPS, "a zero-jitter harvest fails the bar");

        Entropy.setStirModeForTests(Entropy.STIR_MODE_STARVED);
        check(Entropy.stirJitter(64) == 0, "a starved stir reports 0 distinct gaps");
        check(Entropy.lastStirTicks() == 0, "a starved stir reports 0 ticks");

        Entropy.setStirModeForTests(Entropy.STIR_MODE_REAL);
        // A real stir on any host whose busy-loop is faster than its millisecond
        // clock. If THIS ever fails, the host running the suite is itself in the
        // degenerate regime, which is worth knowing.
        int realGaps = Entropy.stirJitter(32);
        check(realGaps >= Entropy.MIN_JITTER_GAPS,
                "a real stir on this host clears MIN_JITTER_GAPS (got " + realGaps + ")");

        // stirCount() must see every stir, whatever mode produced it: TestTlsClient
        // uses it to pin WHEN the handshake stirs relative to what it publishes.
        int c0 = Entropy.stirCount();
        Entropy.stir(2);
        Entropy.stirForTests(2, 0);
        check(Entropy.stirCount() == c0 + 2, "stirCount() counts every stir");
        return count - before;
    }

    /**
     * REGRESSION (second audit, finding 2c). isSeeded() is a SAFETY condition --
     * TlsClient will build a premaster on a jitter-free device if it is true -- so
     * it has to mean "material that could plausibly carry entropy" and not "some
     * non-empty bytes arrived". It used to mean the latter, and because the
     * startup path writes rng.seed on every launch, that made it permanently true
     * from the second launch onward on every device that had ever run the app.
     */
    static int suiteSeedPlausibility() {
        int before = count;
        byte[] known = poolFor(0xb10c);

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("x"));
        check(!Entropy.isSeeded(), "one byte does not count as seeded");

        Entropy.resetPoolForTests(known);
        Entropy.seed(new byte[32]);
        check(!Entropy.isSeeded(),
                "32 zero bytes (a blank or restored RMS record) do not count as seeded");

        Entropy.resetPoolForTests(known);
        byte[] erased = new byte[32];
        for (int i = 0; i < erased.length; i++) {
            erased[i] = (byte) 0xff;
        }
        Entropy.seed(erased);
        check(!Entropy.isSeeded(), "32 x 0xff (erased flash) does not count as seeded");

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
        check(!Entropy.isSeeded(), "a repeated ASCII character does not count as seeded");

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("abcabca"));
        check(!Entropy.isSeeded(), "7 bytes is below the minimum seed length");

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("abcdefgh"));
        check(Entropy.isSeeded(), "8 varied bytes do count as seeded");

        Entropy.resetPoolForTests(known);
        Entropy.seed(bytes("ghp_0123456789abcdefghijABCDEFGHIJklmnop"));
        check(Entropy.isSeeded(), "a real 40-char GitHub token counts as seeded");

        Entropy.resetPoolForTests(known);
        byte[] threeValues = new byte[32];
        for (int i = 0; i < threeValues.length; i++) {
            threeValues[i] = (byte) ('a' + (i % 3));
        }
        Entropy.seed(threeValues);
        check(!Entropy.isSeeded(), "3 distinct byte values are below the variety floor");

        // Implausible material is still MIXED. Rejecting it from the flag is a
        // statement about what may be relied on, not a reason to throw input away:
        // a hash chain can only get better.
        Entropy.resetPoolForTests(known);
        byte[] noSeed = Entropy.random(32);
        Entropy.resetPoolForTests(known);
        Entropy.seed(new byte[32]);
        byte[] withZeroSeed = Entropy.random(32);
        check(!equalBytes(noSeed, withZeroSeed),
                "implausible material is still absorbed into the pool");
        return count - before;
    }

    /**
     * REGRESSION (second audit, finding 4). The persisted seed used to be written
     * ~30ms into startup and never again, so every bit a session gathered -- both
     * handshake harvests, the network timings, every key press -- was discarded at
     * exit and the run-to-run chain grew by one startup stir per launch.
     * Entropy.persistSeed() is the seam that rewrites it after real entropy has
     * just been gathered; TlsClient calls it on a successful handshake.
     */
    static int suiteSeedPersistence() {
        int before = count;

        // No store registered: a no-op, not a crash. This is the state every other
        // suite in this file runs in.
        Entropy.setSeedStore(null);
        Entropy.persistSeed();
        check(true, "persistSeed() with no store registered is a no-op");

        CaptureStore cap = new CaptureStore();
        Entropy.setSeedStore(cap);
        Entropy.persistSeed();
        check(cap.calls == 1, "persistSeed() reaches the registered store");
        check(cap.last != null && cap.last.length == Entropy.SEED_LEN,
                "the persisted seed is exactly Entropy.SEED_LEN bytes");
        byte[] first = cap.last;
        Entropy.persistSeed();
        check(!equalBytes(first, cap.last),
                "two persisted seeds differ (the pool advanced between them)");

        // A store that throws must not propagate: this runs at the end of a
        // handshake that has already succeeded, and a full flash may not undo it.
        Entropy.setSeedStore(new ThrowingStore());
        Entropy.persistSeed();
        check(true, "a store that throws does not propagate out of persistSeed()");

        Entropy.setSeedStore(null);
        return count - before;
    }

    /** Records what persistSeed() hands it. */
    static final class CaptureStore implements Entropy.SeedStore {
        byte[] last;
        int calls;

        public void save(byte[] seed) {
            last = seed;
            calls++;
        }
    }

    /** Stands in for an RMS store that is full or unwritable. */
    static final class ThrowingStore implements Entropy.SeedStore {
        public void save(byte[] seed) {
            throw new RuntimeException("RMS full");
        }
    }

    public static void main(String[] args) {
        int nBasic = suiteBasic();
        int nAdvance = suiteStateAdvances();
        int nDet = suiteDeterministicExtraction();
        int nDist = suiteDistribution();
        int nStir = suiteStirReports();
        int nSeed = suiteSeedSeparation();
        int nEvent = suiteEventStaging();
        int nStream = suiteStreamSeparation();
        int nQuality = suiteHarvestQuality();
        int nPlaus = suiteSeedPlausibility();
        int nPersist = suiteSeedPersistence();
        System.out.println("basic: " + nBasic);
        System.out.println("state-advances: " + nAdvance);
        System.out.println("deterministic-extraction: " + nDet);
        System.out.println("distribution: " + nDist);
        System.out.println("stir-reports: " + nStir);
        System.out.println("seed-separation: " + nSeed);
        System.out.println("event-staging: " + nEvent);
        System.out.println("stream-separation: " + nStream);
        System.out.println("harvest-quality: " + nQuality);
        System.out.println("seed-plausibility: " + nPlaus);
        System.out.println("seed-persistence: " + nPersist);
        System.out.println("ALL PASS " + count);
    }
}
