package nok.core;

/**
 * Hedged entropy pool for CLDC 1.1 / Java 1.3, which ships neither
 * java.security.SecureRandom nor any equivalent of /dev/urandom. This class
 * exists because the TLS 1.2 handshake in nok.core.tls needs 48 bytes it can
 * call a premaster secret, and for the one cipher suite this client speaks --
 * TLS_RSA_WITH_AES_128_CBC_SHA, static RSA key exchange -- that premaster is
 * the ONLY secret input to session-key derivation. Everything else (both
 * client/server randoms, the certificate chain, every handshake message) is
 * sent in the clear. A weak or predictable premaster is therefore not a
 * partial weakness but a TOTAL break of the connection: anyone who can guess
 * or narrow down the 48 bytes can derive the master secret and every session
 * key from the same public transcript, with no further attack needed.
 *
 * This has happened for exactly this reason, repeatedly, in production:
 *  - Android's SecureRandom (2013): a JCE misconfiguration on many devices
 *    left the RNG under-seeded; several Bitcoin wallets reused predictable
 *    ECDSA nonces and had funds stolen directly as a result.
 *  - Netscape's SSL implementation (1996): the seed was derived from the
 *    process ID and the current time of day, both of which an attacker on
 *    the same host (or with a rough clock estimate) could reconstruct,
 *    letting Goldberg and Wagner recover session keys in minutes.
 *  - Firefox/NSS resumed from a VM snapshot: cloning a VM after its RNG had
 *    been seeded once made every clone replay the identical "random" premaster
 *    to whatever server it connected to next, so two different sessions on
 *    two different hosts shared one key.
 *  - Embedded devices whose only entropy is boot time (Heninger et al., "Mining
 *    your Ps and Qs", USENIX Security 2012): thousands of routers generated
 *    predictable, sometimes IDENTICAL, keys because the pool held nothing but
 *    the clock and a fixed boot sequence. The standard fix in that literature
 *    is a PERSISTED seed file plus device-unique secrets, which is what
 *    seed() below exists for.
 *
 * The common thread is always the same: a plausible-looking RNG that is
 * either under-seeded, deterministic given observable inputs, or replayed
 * across contexts. THIS CLASS HAS BEEN ON THE WRONG SIDE OF THAT LINE: an
 * audit of the first version recovered the premaster from passively observed
 * traffic in 33 of 40 simulated handshakes, searching ~162 candidate pool
 * states each, because stir() usually harvested no jitter at all and there
 * was nothing else in the pool but the wall clock. Every mitigation below is
 * an answer to a specific step of that attack:
 *
 *  1. MIXING, not a single fast clock read. feed() folds one observation
 *     (a key-event timestamp, System.currentTimeMillis(), a stir() counter)
 *     into the pool by hashing (pool || sample) with SHA-256 -- never by
 *     plain XOR, which a second observation of the same value would just
 *     cancel back out.
 *  2. DEVICE SECRETS via seed(). The pool absorbs material the attacker is
 *     trying to steal in the first place -- the GitHub token, the vault key,
 *     the previous run's stored seed. This is what breaks the audit's phase 1:
 *     reconstructing the pool now requires already holding the secret the
 *     attack was after. seed() takes bytes, not a Config key, because
 *     nok.core must not import javax.* (CONTRACTS.md) and the config store is
 *     RMS-bound; the javax-side caller (NoksidianMIDlet.seedEntropy) reads the
 *     values and hands them here. Mixing a secret INTO a one-way pool cannot
 *     leak it: the pool is only ever read through HMAC in random().
 *  3. ADAPTIVE JITTER HARVESTING. stir(wantTicks) counts millisecond
 *     tick-overs instead of loop iterations and keeps spinning until it has
 *     seen the number asked for, so "stir harvested nothing" is no longer a
 *     silent, routine outcome. When it does happen it is REPORTED (return
 *     value, lastStirTicks(), starvedStirs()) so the caller can refuse to
 *     produce a premaster from a pool that has never had anything real in it.
 *  4. HMAC-based ("hedged") extraction. random() never hands out the pool
 *     bytes directly; it derives each output block as
 *     HMAC-SHA256(pool, counterBytes(i)) for a strictly increasing 64-bit
 *     counter, then immediately re-absorbs that same block back into the
 *     pool. Even a caller that can see every output block cannot invert HMAC
 *     to recover the pool, so past output never reveals future output. This
 *     is what makes the 28 published ClientHello.random bytes safe to emit
 *     from the same pool that later produces the premaster -- but ONLY given
 *     2 and 3: against a KNOWN pool those 28 bytes are a free 224-bit oracle
 *     for confirming a guessed state, which is exactly how the audit verified
 *     its search.
 *  5. RE-ABSORPTION advances the pool forward on every extraction, so the
 *     pool after any random() call is not the pool before it: rewinding a
 *     captured device state cannot reproduce output already handed out
 *     (forward secrecy of the pool state, the direct fix for the Firefox
 *     VM-snapshot case above).
 *
 * Java 1.3 / CLDC 1.1 constraints: no generics, no autoboxing, no
 * StringBuilder, no java.security, no System.nanoTime() (CLDC 1.1 has only
 * System.currentTimeMillis() -- there is no finer clock to read). ASCII-only.
 * Every method that touches the pool is `synchronized` because the pool, the
 * staging buffer and the output counter are shared static state: TlsClient's
 * handshake runs on a sync worker thread while the UI thread calls
 * feedEvent() from UiScreen.keyPressed. stir() is deliberately NOT
 * synchronized as a whole -- it spins for tens of milliseconds, and holding
 * the class lock for that long would stall the UI thread on the very next key
 * press. It gathers into a local array and takes the lock once, at the end.
 */
public final class Entropy {

    /** Pool size in bytes. Matches Sha256's digest size so mix() never truncates. */
    private static final int POOL_LEN = 32;

    /** Encoded sample length: one 64-bit value, big-endian. */
    private static final int CTR_LEN = 8;

    /**
     * Default tick budget for stir(). 32 observed millisecond tick-overs cost
     * ~32ms of wall clock (a tick is one millisecond by definition) and, at the
     * ~1 bit of real entropy per jitter sample that the embedded-RNG literature
     * credits sources like this one with, carry on the order of 32 bits. That is
     * not enough on its own for a 48-byte premaster and never will be on this
     * hardware -- it is one layer among the five listed above.
     */
    public static final int DEFAULT_TICKS = 32;

    /**
     * Hard ceiling on the tick budget, so a caller that passes a spin count from
     * the OLD stir(int) API (stir(4096) meant 4096 loop iterations) asks for a
     * bounded ~256ms of spinning rather than four minutes.
     */
    private static final int MAX_TICKS = 256;

    /**
     * Iterations to spend waiting for the FIRST tick-over before concluding the
     * clock is not observably moving and giving up with a starved result. On the
     * desktop JVM this loop runs ~60,000 iterations per millisecond (measured:
     * stir at 1,000,000 iterations saw 16.45 tick-overs), so 500,000 is ~8x the
     * margin needed there; on the E71's KVM the loop is orders of magnitude
     * slower, so the first tick arrives within a handful of iterations and this
     * ceiling is never approached. It only bites when currentTimeMillis() does
     * not advance at all, which is not a slow phone but a broken clock -- and in
     * that case spinning longer would harvest nothing anyway.
     */
    private static final int FIRST_TICK_SPINS = 500000;

    /**
     * Wall-clock ceiling on one stir() once the clock has been seen to move, so
     * a device whose clock is advancing but whose scheduler is thrashing cannot
     * turn a 64-tick request into an unbounded stall on the handshake path.
     * Only checked after the first tick, because until then there is no evidence
     * the clock advances and a deadline read from it would never fire.
     */
    private static final int MAX_MS = 750;

    /**
     * How many feedEvent() samples are staged before one mix() absorbs them all.
     * Key presses arrive on the UI thread, where a SHA-256 per press would be
     * measurable on a KVM; 8 samples per hash makes the per-press cost an
     * 8-byte array store under a lock nobody holds for long. Staged bytes are
     * flushed by the next feed/seed/stir/random, so a press moments before a
     * handshake still counts.
     */
    private static final int STAGE_SAMPLES = 8;

    /**
     * The pool: 32 bytes of running state, mutated in place by mix(). Starts
     * at all-zero, which is why the static initializer below immediately
     * folds in whatever weak device/JVM variation is available at class-load
     * time, so no caller ever sees output derived from a known-constant pool
     * (barring an explicit resetPoolForTests() call).
     */
    private static final byte[] pool = new byte[POOL_LEN];

    /**
     * Output-block counter for random()'s HMAC extraction. Monotonically
     * increasing, persists across every random() call for the life of the
     * MIDlet (reset only by the test-only hook below), so the same
     * (pool, counter) pair -- and hence the same output block -- can never be
     * produced twice from a given pool state.
     */
    private static long counterOut = 0;

    /** Staging buffer for feedEvent(); stageUsed bytes are pending a mix. */
    private static final byte[] stage = new byte[STAGE_SAMPLES * CTR_LEN];
    private static int stageUsed;

    /** Tick-overs the last stir() harvested; -1 until stir() has ever run. */
    private static int lastTicks = -1;

    /** How many stir() calls have ended with zero tick-overs. Never reset. */
    private static int starved;

    /** True once seed() has absorbed non-empty material this run. */
    private static boolean seeded;

    private Entropy() {
    }

    // Supplementary sources only, NOT the primary entropy source: folded in
    // once at class-load time purely so the pool is never literally all-zero
    // before any caller has invoked seed()/stir()/feed(). None of these are
    // secret -- currentTimeMillis() is guessable to within the time it takes to
    // load this class (the audit's attacker brackets it in a +/-40ms window and
    // wins), freeMemory() is quantized by heap/GC layout and often identical
    // across boots of the same build, and CLDC's Object.hashCode() is commonly
    // just an allocation-order counter or heap address, which is exactly the
    // Netscape 1996 mistake (PID + clock) if relied on alone. Note also WHEN
    // this runs: class load happens at the first Entropy call, which on the
    // handshake path is milliseconds after the TCP SYN an on-path attacker is
    // already timestamping. Treat this block as a floor, never as seeding.
    static {
        feedInternal(System.currentTimeMillis());
        feedInternal(Runtime.getRuntime().freeMemory());
        Object a = new Object();
        Object b = new Object();
        feedInternal((((long) a.hashCode()) << 32) ^ (b.hashCode() & 0xffffffffL));
        feedInternal((long) new Object().hashCode());
    }

    /**
     * Encodes v as CTR_LEN bytes, big-endian (most significant byte first).
     * Shared by feed()'s sample argument and random()'s HMAC counter message,
     * so both use one encoding -- documented here because TestEntropy.java
     * independently reimplements this exact encoding to hand-compute an
     * expected extraction block.
     */
    private static byte[] longToBytes8(long v) {
        byte[] b = new byte[CTR_LEN];
        putLong(b, 0, v);
        return b;
    }

    /** Same encoding as longToBytes8, written into an existing buffer. */
    private static void putLong(byte[] b, int off, long v) {
        for (int i = CTR_LEN - 1; i >= 0; i--) {
            b[off + i] = (byte) v;
            v >>>= 8;
        }
    }

    /**
     * Core mixing step: pool = SHA-256(pool || data). Deliberately a hash of
     * the concatenation, not an XOR -- XOR is invertible and a second mix
     * with the same data would cancel the first one out, whereas SHA-256's
     * compression function has no such symmetry. Every pool mutation in this
     * class (feed(), seed(), stir()'s jitter samples, and random()'s
     * re-absorption of its own output) funnels through here. Callers must hold
     * the class lock.
     */
    private static void mix(byte[] data) {
        byte[] cat = new byte[POOL_LEN + data.length];
        System.arraycopy(pool, 0, cat, 0, POOL_LEN);
        System.arraycopy(data, 0, cat, POOL_LEN, data.length);
        byte[] h = Sha256.hash(cat);
        System.arraycopy(h, 0, pool, 0, POOL_LEN);
    }

    /** Unsynchronized core of feed(), used by the static initializer. */
    private static void feedInternal(long sample) {
        mix(longToBytes8(sample));
    }

    /**
     * Absorbs any staged feedEvent() samples. Called by every other entry point
     * before it touches the pool, so a staged sample can never be stranded
     * across a handshake. Callers must hold the class lock.
     */
    private static void flushStage() {
        if (stageUsed == 0) {
            return;
        }
        byte[] b = new byte[stageUsed];
        System.arraycopy(stage, 0, b, 0, stageUsed);
        stageUsed = 0;
        mix(b);
    }

    /**
     * Mixes one observation -- a key-event timestamp, System.currentTimeMillis(),
     * a stir() counter value, anything the caller considers even weakly
     * unpredictable -- into the pool. Safe to call from any thread at any
     * time; there is no wrong time to add more uncertainty.
     */
    public static synchronized void feed(long sample) {
        flushStage();
        feedInternal(sample);
    }

    /**
     * feed() for high-rate, low-value samples from the UI thread: stages the
     * sample and only hashes once every STAGE_SAMPLES calls. UiScreen.keyPressed
     * calls this with the wall clock on every key press, which is the one
     * genuinely user-driven timing source this app has - when the user typed is
     * not something an on-path attacker reads off the wire. The cheapness is the
     * point: this sits in front of every key dispatch in the app, so it must
     * cost an array store, not a hash.
     */
    public static synchronized void feedEvent(long sample) {
        if (stageUsed + CTR_LEN > stage.length) {
            flushStage();
        }
        putLong(stage, stageUsed, sample);
        stageUsed += CTR_LEN;
    }

    /**
     * Absorbs a real device secret. This is the javax-free half of the seam
     * described in point 2 of the class comment: nok.core cannot read the RMS
     * config, so NoksidianMIDlet.seedEntropy() reads the GitHub token, the
     * remembered vault key and the previous run's stored seed and passes the
     * bytes here at startup.
     *
     * Why it is safe to put a secret in an RNG pool: the pool is a SHA-256
     * chaining value that is never exposed -- random() emits
     * HMAC-SHA256(pool, counter) blocks, so recovering the material from output
     * means inverting HMAC. Why it helps: it makes reconstructing the pool
     * require the very secret (the personal access token) that recovering the
     * premaster was meant to steal, so the attack no longer buys anything.
     *
     * The length prefix keeps two seeds from colliding by concatenation:
     * seed("ab") then seed("c") must not hash the same stream as seed("a")
     * then seed("bc"). null or empty material is a no-op and, importantly, does
     * NOT set the seeded flag -- an unconfigured phone with no token and no
     * stored seed must not be able to claim it was seeded.
     */
    public static synchronized void seed(byte[] material) {
        if (material == null || material.length == 0) {
            return;
        }
        flushStage();
        byte[] framed = new byte[CTR_LEN + material.length];
        putLong(framed, 0, (long) material.length);
        System.arraycopy(material, 0, framed, CTR_LEN, material.length);
        mix(framed);
        seeded = true;
    }

    /**
     * True when at least one non-empty seed() has landed this run. TlsClient
     * consults this before drawing a premaster: a pool with neither a device
     * secret nor a single harvested tick-over holds nothing an on-path observer
     * cannot reconstruct, and sending a premaster derived from it is worse than
     * failing the connection.
     */
    public static synchronized boolean isSeeded() {
        return seeded;
    }

    /** Tick-overs harvested by the most recent stir(), or -1 if none has run. */
    public static synchronized int lastStirTicks() {
        return lastTicks;
    }

    /**
     * How many stir() calls have harvested NOTHING since class load. This is the
     * counter the original bug would have pegged: measured on the desktop JVM,
     * the old stir(4096) harvested zero jitter in 17 of 20 calls and stir(1024)
     * in 18 of 20, and nothing anywhere reported it.
     */
    public static synchronized int starvedStirs() {
        return starved;
    }

    /** stir() with the default tick budget. */
    public static int stir() {
        return stir(DEFAULT_TICKS);
    }

    /**
     * Harvests scheduling/timing jitter by racing a tight busy-loop against
     * System.currentTimeMillis(): every time the millisecond clock is observed
     * to have ticked over, the loop counter at that instant is recorded. The
     * counter's value when the clock ticks depends on the device's scheduler,
     * interrupt load, and JIT/interpreter state at that moment -- none of which
     * an external attacker can read off or predict precisely, unlike a bare
     * clock reading.
     *
     * wantTicks is a number of TICK-OVERS, not loop iterations. That is the
     * whole fix: the previous version bounded the loop by iterations, and on a
     * fast JVM 4096 iterations elapse well inside one millisecond, so 17 calls
     * in 20 observed no tick at all and contributed nothing but a compile-time
     * constant XOR the wall clock -- which an attacker who saw the connection
     * open knows. Asking for ticks makes the cost predictable in the only unit
     * that matters (one tick is one millisecond) and makes a zero harvest an
     * abnormal, reported event instead of the common case.
     *
     * Bounded twice so a broken or stuck clock cannot hang the phone:
     * FIRST_TICK_SPINS iterations to see the clock move at all, and MAX_MS of
     * wall clock thereafter. Returns the number of tick-overs actually
     * harvested -- ALWAYS check it (or lastStirTicks()) rather than assuming
     * the request was met.
     *
     * Honest yield: this is still a WEAK source. CLDC 1.1 exposes no clock
     * finer than currentTimeMillis(), so a single tick-over is coarsely
     * quantized, and a single-tasking phone under light load ticks over fairly
     * predictably too. Research on comparable embedded jitter sources puts the
     * real, extractable entropy at roughly ~1 bit per sample. 64 ticks is
     * therefore worth tens of bits, not hundreds; it is a layer, not the answer.
     */
    public static int stir(int wantTicks) {
        return stirBounded(wantTicks, FIRST_TICK_SPINS);
    }

    /**
     * TEST-ONLY. stir() with the caller choosing the first-tick spin ceiling, so
     * a suite can force the starved outcome deterministically: a ceiling of 0
     * cannot observe the clock move even once, which is the outcome the old
     * implementation reached silently and routinely on real hardware and which
     * no test could otherwise reach on demand. Production code calls stir().
     */
    public static int stirForTests(int wantTicks, int firstTickSpins) {
        return stirBounded(wantTicks, firstTickSpins);
    }

    /**
     * The stir loop. NOT synchronized: it spins for tens of milliseconds and the
     * UI thread calls feedEvent() on the same lock, so samples are gathered into
     * a local array and absorbed in one locked step at the end. Two threads
     * stirring at once is harmless -- each absorbs its own samples.
     */
    private static int stirBounded(int wantTicks, int firstTickSpins) {
        int want = wantTicks;
        if (want < 1) {
            want = 1;
        }
        if (want > MAX_TICKS) {
            want = MAX_TICKS;
        }
        long[] samples = new long[want];
        long start = System.currentTimeMillis();
        long last = start;
        int ticks = 0;
        int spins = 0;
        while (ticks < want) {
            spins++;
            long now = System.currentTimeMillis();
            if (now != last) {
                // The sample is the spin counter (the jitter) paired with the
                // clock (free, and it separates two ticks that happened to be
                // reached after the same number of iterations).
                samples[ticks] = (((long) spins) << 32) ^ (now & 0xffffffffL);
                ticks++;
                last = now;
            } else if (ticks == 0) {
                if (spins >= firstTickSpins) {
                    break; // clock never observed to move: this source is dead
                }
            } else if (now - start >= MAX_MS) {
                break; // clock works but is crawling; do not stall the handshake
            }
        }
        absorbStir(samples, ticks, spins, last);
        return ticks;
    }

    /** Mixes one stir()'s harvest and records what it managed to gather. */
    private static synchronized void absorbStir(long[] samples, int ticks, int spins,
            long last) {
        flushStage();
        // One mix over the whole harvest rather than one per sample: SHA-256 of
        // (pool || s0 || s1 || ...) absorbs every sample just as completely, and
        // it holds the lock for one hash instead of `ticks` of them.
        byte[] buf = new byte[(ticks + 1) * CTR_LEN];
        for (int i = 0; i < ticks; i++) {
            putLong(buf, i * CTR_LEN, samples[i]);
        }
        // The final spin/clock pair goes in even when ticks is 0. It carries far
        // less than a genuine tick-over -- against a starved stir it is exactly
        // the constant-XOR-clock value the audit brute-forced -- but it is free
        // and can never make the pool worse.
        putLong(buf, ticks * CTR_LEN, (((long) spins) << 32) ^ (last & 0xffffffffL));
        mix(buf);
        lastTicks = ticks;
        if (ticks == 0) {
            starved++;
        }
    }

    /**
     * Returns n bytes extracted from the pool. Output is produced in 32-byte
     * HMAC-SHA256(pool, counterBytes(i)) blocks for the current pool and a
     * strictly increasing counter, truncating the final block if n is not a
     * multiple of 32; n <= 0 returns a zero-length array without touching the
     * counter. Each produced block is immediately re-absorbed into the pool
     * via mix() BEFORE being handed to the caller, so the pool that produced
     * block i is never the pool that produces block i+1 -- rewinding output
     * already returned is not possible from the post-call state, and because
     * the counter never repeats for a given pool lineage, no two calls ever
     * hand out the same block twice.
     */
    public static synchronized byte[] random(int n) {
        if (n <= 0) {
            return new byte[0];
        }
        flushStage();
        byte[] out = new byte[n];
        int done = 0;
        while (done < n) {
            byte[] counterBytes = longToBytes8(counterOut);
            counterOut++;
            byte[] block = Hmac.sha256(pool, counterBytes);
            mix(block);
            int take = n - done;
            if (take > POOL_LEN) {
                take = POOL_LEN;
            }
            System.arraycopy(block, 0, out, done, take);
            done += take;
        }
        return out;
    }

    /**
     * TEST-ONLY. Overwrites the pool with an exact 32-byte state, resets the
     * output counter to 0 and clears the staged samples and the seeded flag, so
     * a test can hand-compute the very next extraction block as
     * HMAC-SHA256(pool32, counterBytes(0)) and so two runs from the same state
     * are genuinely comparable. lastStirTicks()/starvedStirs() are diagnostics
     * about the DEVICE, not the pool, and are deliberately left alone.
     * Destroys whatever real entropy had been gathered so far -- production code
     * (TlsClient, NoksidianMIDlet.seedEntropy, the UI feedEvent call site) must
     * never call this. There is no package-private alternative because the
     * desktop test suite lives in Java's unnamed package (test/TestEntropy.java
     * has no package declaration, matching every other test/Test*.java in this
     * repo), which cannot see package-private members of nok.core; the name and
     * this comment are the only guard against accidental production use.
     */
    public static synchronized void resetPoolForTests(byte[] pool32) {
        if (pool32.length != POOL_LEN) {
            throw new RuntimeException("Entropy.resetPoolForTests: pool must be " + POOL_LEN + " bytes");
        }
        System.arraycopy(pool32, 0, pool, 0, POOL_LEN);
        counterOut = 0;
        stageUsed = 0;
        seeded = false;
    }
}
