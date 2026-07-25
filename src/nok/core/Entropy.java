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
 *  3. MEASURED JITTER HARVESTING. stir(wantTicks) counts millisecond
 *     tick-overs instead of loop iterations and keeps spinning until it has
 *     seen the number asked for, so "stir harvested nothing" is no longer a
 *     silent, routine outcome. It also MEASURES the harvest rather than
 *     counting it: see point 6.
 *  4. HMAC-based ("hedged") extraction. random() never hands out the pool
 *     bytes directly; it derives each output block as
 *     HMAC-SHA256(pool, label || counterBytes(i)) for a strictly increasing
 *     64-bit counter, then immediately re-absorbs that same block back into
 *     the pool. Even a caller that can see every output block cannot invert
 *     HMAC to recover the pool, so past output never reveals future output.
 *  5. RE-ABSORPTION advances the pool forward on every extraction, so the
 *     pool after any random() call is not the pool before it: rewinding a
 *     captured device state cannot reproduce output already handed out
 *     (forward secrecy of the pool state, the direct fix for the Firefox
 *     VM-snapshot case above).
 *
 * A SECOND audit then broke the first fix's arithmetic without breaking any
 * of its primitives, and points 6 and 7 are the answer to that:
 *
 *  6. TWO DOMAIN-SEPARATED STREAMS. Some of what this pool produces is
 *     PUBLISHED the moment it is drawn -- the 28 ClientHello.random bytes and
 *     every explicit CBC record IV go out in the clear -- and some of it must
 *     stay secret forever (the premaster, the PKCS#1 padding). random() serves
 *     the second kind and randomPublic() the first, and the two differ by a
 *     domain-separation label inside the HMAC message, so under HMAC-SHA256's
 *     PRF assumption an adversary holding ARBITRARILY MUCH public-stream output
 *     learns nothing about any secret-stream block. Without the label the two
 *     streams are still separated only "by accident" (different counter
 *     values); a future refactor that reset or re-used a counter would collide
 *     them into the same block, and the label makes that impossible by
 *     construction rather than by bookkeeping.
 *
 *     What the label does NOT do, and this is the important honesty: given a
 *     GUESSED pool state, every stream is computable, so published output is
 *     always an offline oracle for confirming a guess. The second audit turned
 *     that into a break -- it confirmed the pre-ClientHello pool state from the
 *     28 published bytes and then searched only the entropy added afterwards,
 *     paying 2^a + 2^b instead of 2^(a+b): a 2^32 joint space fell in 61,880
 *     guesses. The structural fix is on the CALLER's side and is stated as a
 *     contract here because this class cannot enforce it: every deliberate
 *     harvest for an operation must land in the pool BEFORE that operation
 *     publishes anything, so the confirmation oracle costs the whole harvest at
 *     once instead of one instalment at a time. TlsClient.sendClientHello does
 *     all of its stirring before the first byte reaches the wire for exactly
 *     this reason.
 *  7. HARVEST QUALITY IS MEASURED, NOT ASSUMED. Counting tick-overs answers
 *     "did the clock change value", which is not the question. On a device
 *     where one loop iteration takes >= 1ms the spin trace is exactly
 *     1,2,3,...,N: stir() sees N tick-overs, reports a full harvest, and has
 *     absorbed ZERO unpredictability. stir now records the GAP between
 *     consecutive tick-overs (iterations spent between them) and reports how
 *     many distinct gap values it saw; a near-constant trace is that degenerate
 *     regime and is reported as such (stirJitter(), lastStirGaps(),
 *     MIN_JITTER_GAPS) so the caller can fail closed. Likewise isSeeded() now
 *     means "seeded with material that could plausibly carry entropy" -- a
 *     one-byte or all-equal seed no longer latches it.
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

    /** Bytes in a persisted pool seed. Exported so the javax-side caller that
     *  reads rng.seed back out of RMS can reject a record of any other length
     *  instead of feeding a mangled short one to seed(). */
    public static final int SEED_LEN = 32;

    /**
     * Domain-separation tags for the two output streams (class comment point 6).
     * They are prefixed to the HMAC message, so a secret block and a public block
     * are HMAC-SHA256 of the same key under two messages that can never be equal
     * -- the label bytes differ in their first differing position regardless of
     * what counter follows. Distinct lengths would also do it, but distinct
     * CONTENT at a fixed offset is the property that survives someone appending
     * a third stream later.
     *
     * SECRET: values that must never be recoverable -- the TLS premaster and the
     * PKCS#1 v1.5 padding that wraps it.
     * PUBLIC: values this app deliberately hands to someone else -- the 28
     * ClientHello.random bytes and every explicit CBC record IV go out in the
     * clear, and the persisted rng.seed goes into RMS, which is device storage
     * and not a secret against anyone holding the phone. "Public" describes where
     * the output ENDS UP, not how predictable it is: a public-stream block is
     * still HMAC under an unknown pool and is just as unpredictable to an
     * attacker beforehand, which is what an explicit CBC IV needs to be (BEAST).
     */
    private static final byte[] LABEL_SECRET = asciiLabel("nok/entropy/secret/v1");
    private static final byte[] LABEL_PUBLIC = asciiLabel("nok/entropy/public/v1");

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
     * How many DISTINCT gaps between consecutive tick-overs a stir() has to see
     * before its harvest counts as carrying jitter at all (class comment point 7).
     *
     * The gap is the number of loop iterations spent between one observed
     * millisecond tick-over and the next, so it is the quantity that actually
     * varies with scheduler and interrupt load. The failure this threshold
     * exists to catch is the regime where one iteration costs >= 1ms: the trace
     * is then exactly 1,2,3,...,N, every gap is 1, the tick COUNT is a full N,
     * and nothing unpredictable was absorbed. Measured on the desktop JVM a
     * 64-tick harvest sees gaps in the tens of thousands and nearly all of them
     * are distinct; the degenerate regime sees exactly one distinct value.
     *
     * 4 is deliberately close to that floor rather than close to the desktop's
     * ceiling, because the cost of getting it wrong is asymmetric and the E71's
     * KVM has NOT been measured here: too high a bar refuses to connect on a
     * slow-but-honest handset, and the fallback when this check fails is not a
     * weaker connection but no connection at all. A device that clears 4 has
     * seen at least a few bits; one that cannot is in the regime where the
     * harvest is a constant, and a premaster drawn from it is a published one.
     */
    public static final int MIN_JITTER_GAPS = 4;

    /**
     * Shortest seed() material that may set the seeded flag. isSeeded() is a
     * SAFETY condition -- TlsClient refuses to build a premaster without either
     * it or measured jitter -- so it must mean "material that could plausibly
     * carry entropy", not "something non-empty arrived". A one-byte value or a
     * truncated RMS record satisfies the second and not the first.
     */
    private static final int MIN_SEED_LEN = 8;

    /**
     * Distinct byte values a seed must contain before it counts. 32 zero bytes
     * (a blank or restored RMS record), a run of 0xff (erased flash) and a
     * repeated ASCII character all decode to something non-empty and are worth
     * nothing; each has exactly one distinct value. 4 clears any real token or
     * base64-decoded 32-byte seed by an enormous margin -- 32 uniform bytes hold
     * fewer than 4 distinct values with probability about 2^-40 -- while
     * rejecting every degenerate case above.
     */
    private static final int MIN_SEED_DISTINCT = 4;

    /** stir() behaves normally. */
    public static final int STIR_MODE_REAL = 0;
    /** TEST-ONLY stir() mode: the clock is never observed to move (0 tick-overs). */
    public static final int STIR_MODE_STARVED = 1;
    /**
     * TEST-ONLY stir() mode: the clock ticks over on every single iteration, so
     * the spin trace is exactly 1,2,3,...,N. This is the regime a device whose
     * loop iteration costs >= 1ms is in, it is what the second audit's ProbeStir
     * B2 measured, and it is unreachable on a desktop JVM by any real stir --
     * which is precisely why the fail-closed path it drives could not otherwise
     * be tested.
     */
    public static final int STIR_MODE_NO_JITTER = 2;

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

    /** Distinct tick-over gaps the last stir() saw; -1 until stir() has ever run. */
    private static int lastGaps = -1;

    /** How many stir() calls have ended with zero tick-overs. Never reset. */
    private static int starved;

    /** Total stir() calls since class load. Never reset; see stirCount(). */
    private static int stirs;

    /** Current stir() mode; only a test ever changes it. See STIR_MODE_*. */
    private static int stirMode = STIR_MODE_REAL;

    /** True once seed() has absorbed material that could plausibly carry entropy. */
    private static boolean seeded;

    /** Where persistSeed() writes; null until the javax side registers one. */
    private static SeedStore store;

    private Entropy() {
    }

    /**
     * The javax-free half of "roll the persisted seed forward". nok.core cannot
     * import javax.* (CONTRACTS.md) and the seed lives in an RMS record behind
     * nok.sys.Config, so the storage side registers one of these at startup and
     * persistSeed() calls it whenever real entropy has just been gathered.
     *
     * Implementations must never throw and must be cheap enough to run once per
     * successful TLS handshake -- on this app that is a whole-table RMS rewrite,
     * which is fine at that rate and would not be per record or per request.
     */
    public interface SeedStore {
        /** Persists these bytes as the seed for the NEXT run of the app. */
        void save(byte[] seed);
    }

    /** ASCII string to bytes for the domain-separation labels. Not Utf8/getBytes:
     *  nok.core.Utf8 is a heavier codec than two compile-time constants need, and
     *  CLDC's String.getBytes() encoding is platform-dependent, which would make
     *  the label -- and therefore every derived key -- differ between the desktop
     *  suite and the phone. */
    private static byte[] asciiLabel(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            b[i] = (byte) s.charAt(i);
        }
        return b;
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
     *
     * Material that is non-empty but IMPLAUSIBLE is still mixed (more input can
     * never make a hash chain worse) and still does not set the flag. The second
     * audit's finding was that the flag latched on anything at all: seed(one
     * byte) and seed(32 zero bytes) both set it, and because the startup path
     * writes rng.seed on EVERY launch, from the second launch onward a corrupt
     * or blank record was enough to make isSeeded() permanently true and the
     * fail-closed guard downstream unreachable. plausible() is what closes that.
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
        if (plausible(material)) {
            seeded = true;
        }
    }

    /**
     * Whether material is long enough and varied enough to be worth calling a
     * seed. Deliberately a floor and not an entropy estimate -- there is no way
     * to measure the entropy of a byte string, and pretending otherwise is how
     * the first fix ended up with a guard that could not fire. It rejects the
     * cases that are provably worth nothing: too short to hold anything, and a
     * run of one repeated byte (a blank RMS record, erased flash, a placeholder).
     */
    private static boolean plausible(byte[] material) {
        if (material.length < MIN_SEED_LEN) {
            return false;
        }
        boolean[] seen = new boolean[256];
        int distinct = 0;
        for (int i = 0; i < material.length; i++) {
            int v = material[i] & 0xff;
            if (!seen[v]) {
                seen[v] = true;
                distinct++;
                if (distinct >= MIN_SEED_DISTINCT) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * True when at least one PLAUSIBLE seed() has landed this run (see seed()).
     * TlsClient consults this before drawing a premaster: a pool with neither a
     * device secret nor a measurably jittery harvest holds nothing an on-path
     * observer cannot reconstruct, and sending a premaster derived from it is
     * worse than failing the connection. Because it is a safety condition, the
     * bar is "could plausibly carry entropy", not "was non-empty".
     */
    public static synchronized boolean isSeeded() {
        return seeded;
    }

    /** Registers where persistSeed() writes. Called once, from the javax side, at
     *  startup; a null store simply disables persistence. */
    public static synchronized void setSeedStore(SeedStore s) {
        store = s;
    }

    /** Locked read of the store, so persistSeed() can call out to RMS WITHOUT
     *  holding this class's lock -- an RMS write takes tens of milliseconds on
     *  the phone and the UI thread calls feedEvent() on that same lock. */
    private static synchronized SeedStore seedStore() {
        return store;
    }

    /**
     * Rolls the persisted pool seed forward: draws SEED_LEN bytes and hands them
     * to the registered SeedStore, so the NEXT run of the app starts from a state
     * that depends on everything this run gathered.
     *
     * Called at the points where real entropy has just been added -- startup, and
     * after each successful TLS handshake. That granularity is the point: the
     * second audit's finding was that the seed was written ~30ms into startup,
     * BEFORE any handshake stir, any key press or any network timing, and nothing
     * ever rewrote it, so every bit a session collected was discarded at exit and
     * the run-to-run chain grew by exactly one startup stir per launch. A battery
     * pull or a kill still loses whatever came after the last call, which is why
     * this is called at natural checkpoints rather than only at shutdown -- there
     * is no shutdown hook on this platform that can be relied on.
     *
     * Drawn from the PUBLIC stream: the bytes are about to be written to device
     * storage, so they leave this process, and by the rule in the LABEL_* comment
     * that puts them on the published side. Never throws: a store that cannot
     * write must degrade to "less entropy next launch", never to a failed
     * handshake.
     */
    public static void persistSeed() {
        SeedStore s = seedStore();
        if (s == null) {
            return;
        }
        try {
            s.save(randomPublic(SEED_LEN));
        } catch (Throwable t) {
            // Persistence is best effort; the caller's operation already succeeded.
        }
    }

    /** Tick-overs harvested by the most recent stir(), or -1 if none has run. */
    public static synchronized int lastStirTicks() {
        return lastTicks;
    }

    /**
     * Distinct tick-over GAPS the most recent stir() saw, or -1 if none has run.
     * This, not lastStirTicks(), is the measurement of whether anything
     * unpredictable was absorbed; compare it against MIN_JITTER_GAPS.
     */
    public static synchronized int lastStirGaps() {
        return lastGaps;
    }

    /** How many stir() calls have run since class load. Exists so a test can pin
     *  WHEN a caller stirs relative to what it puts on the wire -- the ordering
     *  that class comment point 6 makes load-bearing. */
    public static synchronized int stirCount() {
        return stirs;
    }

    /** TEST-ONLY. Forces stir() into one of the STIR_MODE_* regimes so the
     *  fail-closed paths that only a real handset can reach become testable.
     *  Production code never calls this; STIR_MODE_REAL restores normal
     *  behaviour and every suite that sets a mode must restore it. */
    public static synchronized void setStirModeForTests(int mode) {
        stirMode = mode;
    }

    /** Locked read of the stir mode, so stirBounded can branch on it without
     *  holding the lock across its spin loop. */
    private static synchronized int stirMode() {
        return stirMode;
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
        return stirBounded(wantTicks, FIRST_TICK_SPINS)[0];
    }

    /**
     * stir() for callers that need to know whether the harvest was WORTH
     * anything: runs one stir and returns the number of distinct gaps between
     * consecutive tick-overs, which is the measurement described in class comment
     * point 7. Compare against MIN_JITTER_GAPS.
     *
     * The result comes back through stirBounded's return rather than through
     * lastStirGaps() so that two threads stirring at once (startup seeding and a
     * handshake, in principle) cannot hand each other the other's measurement --
     * lastStirGaps() is a diagnostic, this is a decision input.
     */
    public static int stirJitter(int wantTicks) {
        return stirBounded(wantTicks, FIRST_TICK_SPINS)[1];
    }

    /**
     * TEST-ONLY. stir() with the caller choosing the first-tick spin ceiling, so
     * a suite can force the starved outcome deterministically: a ceiling of 0
     * cannot observe the clock move even once, which is the outcome the old
     * implementation reached silently and routinely on real hardware and which
     * no test could otherwise reach on demand. Production code calls stir().
     */
    public static int stirForTests(int wantTicks, int firstTickSpins) {
        return stirBounded(wantTicks, firstTickSpins)[0];
    }

    /**
     * The stir loop. NOT synchronized: it spins for tens of milliseconds and the
     * UI thread calls feedEvent() on the same lock, so samples are gathered into
     * a local array and absorbed in one locked step at the end. Two threads
     * stirring at once is harmless -- each absorbs its own samples.
     *
     * Returns { tick-overs harvested, distinct tick-over gaps }. spinsAt[i] is
     * the loop counter at tick-over i, from which absorbStir derives the gaps;
     * the gaps and not the counters are the jitter, because the counters
     * accumulate and would look "varied" even in a perfectly regular trace.
     */
    private static int[] stirBounded(int wantTicks, int firstTickSpins) {
        int want = wantTicks;
        if (want < 1) {
            want = 1;
        }
        if (want > MAX_TICKS) {
            want = MAX_TICKS;
        }
        int mode = stirMode();
        if (mode != STIR_MODE_REAL) {
            return stirSynthetic(mode, want);
        }
        long[] samples = new long[want];
        int[] spinsAt = new int[want];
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
                spinsAt[ticks] = spins;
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
        return absorbStir(samples, spinsAt, ticks, spins, last);
    }

    /**
     * TEST-ONLY harvest shapes (see STIR_MODE_*). Runs the REAL absorb and
     * measurement path over a synthesised trace, so what a test drives is the
     * production quality check and not a second copy of it.
     */
    private static int[] stirSynthetic(int mode, int want) {
        long now = System.currentTimeMillis();
        if (mode == STIR_MODE_STARVED) {
            return absorbStir(new long[0], new int[0], 0, 1, now);
        }
        // STIR_MODE_NO_JITTER: one tick-over per iteration, so spinsAt is
        // 1,2,3,...,want and every gap is exactly 1.
        long[] samples = new long[want];
        int[] spinsAt = new int[want];
        for (int i = 0; i < want; i++) {
            spinsAt[i] = i + 1;
            samples[i] = (((long) (i + 1)) << 32) ^ ((now + i + 1) & 0xffffffffL);
        }
        return absorbStir(samples, spinsAt, want, want, now + want);
    }

    /**
     * Mixes one stir()'s harvest, measures it, and records both. Returns
     * { ticks, distinct gaps }.
     */
    private static synchronized int[] absorbStir(long[] samples, int[] spinsAt,
            int ticks, int spins, long last) {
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
        int gaps = gapVariety(spinsAt, ticks);
        lastTicks = ticks;
        lastGaps = gaps;
        stirs++;
        if (ticks == 0) {
            starved++;
        }
        return new int[] { ticks, gaps };
    }

    /**
     * Number of DISTINCT gaps in a spin trace: gap 0 is spinsAt[0] (iterations
     * spent reaching the first tick-over) and gap k is spinsAt[k]-spinsAt[k-1].
     *
     * Public because it is the one part of the quality check that is a pure
     * function, so a test can hand it the exact degenerate trace a >=1ms-per-
     * iteration device produces (1,2,3,...,N) and pin that it scores 1 -- a
     * regime no desktop JVM can reach by actually spinning.
     *
     * O(ticks^2) with ticks bounded by MAX_TICKS (256), so at most ~32k byte
     * comparisons, once per stir. A sort would be asymptotically better and is
     * not worth the allocation at this size on a KVM.
     */
    public static int gapVariety(int[] spinsAt, int ticks) {
        if (ticks <= 0) {
            return 0;
        }
        int[] gaps = new int[ticks];
        gaps[0] = spinsAt[0];
        for (int i = 1; i < ticks; i++) {
            gaps[i] = spinsAt[i] - spinsAt[i - 1];
        }
        int distinct = 0;
        for (int i = 0; i < ticks; i++) {
            boolean seenBefore = false;
            for (int j = 0; j < i; j++) {
                if (gaps[j] == gaps[i]) {
                    seenBefore = true;
                    break;
                }
            }
            if (!seenBefore) {
                distinct++;
            }
        }
        return distinct;
    }

    /**
     * Returns n bytes from the SECRET stream: values that must never become
     * recoverable, i.e. the TLS premaster secret and the PKCS#1 v1.5 padding
     * around it. Anything whose bytes are going to be published, sent in the
     * clear or written to device storage must use randomPublic() instead -- see
     * class comment point 6 for why that separation is not cosmetic.
     */
    public static byte[] random(int n) {
        return extract(n, LABEL_SECRET);
    }

    /**
     * Returns n bytes from the PUBLIC stream: output this app deliberately hands
     * to someone else. The 28 ClientHello.random bytes, every explicit CBC record
     * IV, and the rng.seed record written to RMS all come from here.
     *
     * These bytes are exactly as unpredictable as the secret stream's -- both are
     * HMAC-SHA256 under the same unknown pool, which is what an explicit CBC IV
     * requires -- and the difference is what an adversary is ASSUMED to end up
     * holding. Because the two streams differ by a label inside the HMAC message,
     * observing any amount of this stream's output tells an adversary nothing
     * about any block of the secret stream, under HMAC's PRF assumption.
     *
     * That does not make publishing free, and the class comment says so: given a
     * GUESSED pool state both streams are computable, so published bytes always
     * confirm a guess. What the caller must do about that is order its work so
     * everything it harvested is in the pool before it publishes anything.
     */
    public static byte[] randomPublic(int n) {
        return extract(n, LABEL_PUBLIC);
    }

    /**
     * The one extraction path, shared by both streams. Output is produced in
     * 32-byte HMAC-SHA256(pool, label || counterBytes(i)) blocks for the current
     * pool and a strictly increasing counter, truncating the final block if n is
     * not a multiple of 32; n <= 0 returns a zero-length array without touching
     * the counter. Each produced block is immediately re-absorbed into the pool
     * via mix() BEFORE being handed to the caller, so the pool that produced
     * block i is never the pool that produces block i+1 -- rewinding output
     * already returned is not possible from the post-call state, and because the
     * counter never repeats for a given pool lineage, no two calls ever hand out
     * the same block twice.
     *
     * The counter is shared between the streams rather than one per stream, so
     * the (pool, message) pair is unique GLOBALLY and not merely within a stream.
     * The label makes the two streams disjoint even if a future change broke that
     * uniqueness; the shared counter makes a repeat impossible in the first place.
     * Belt and braces, because a repeated block here is a repeated premaster.
     */
    private static synchronized byte[] extract(int n, byte[] label) {
        if (n <= 0) {
            return new byte[0];
        }
        flushStage();
        byte[] out = new byte[n];
        byte[] msg = new byte[label.length + CTR_LEN];
        System.arraycopy(label, 0, msg, 0, label.length);
        int done = 0;
        while (done < n) {
            putLong(msg, label.length, counterOut);
            counterOut++;
            byte[] block = Hmac.sha256(pool, msg);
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
