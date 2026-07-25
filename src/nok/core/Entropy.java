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
 * The common thread is always the same: a plausible-looking RNG that is
 * either under-seeded, deterministic given observable inputs, or replayed
 * across contexts. Mitigations baked into this design, in the same order:
 *
 *  1. MIXING, not a single fast clock read. feed() folds one observation
 *     (a key-event timestamp, System.currentTimeMillis(), a stir() counter)
 *     into the pool by hashing (pool || sample) with SHA-256 -- never by
 *     plain XOR, which a second observation of the same value would just
 *     cancel back out. stir() additionally harvests genuine scheduling
 *     jitter (see below), which is the only source here that is not, in
 *     principle, guessable by an attacker who knows the device's clock.
 *  2. HMAC-based ("hedged") extraction. random() never hands out the pool
 *     bytes directly; it derives each output block as
 *     HMAC-SHA256(pool, counterBytes(i)) for a strictly increasing 64-bit
 *     counter, then immediately re-absorbs that same block back into the
 *     pool. Even a caller that can see every output block cannot invert HMAC
 *     to recover the pool, so past output never reveals future output.
 *  3. RE-ABSORPTION advances the pool forward on every extraction, so the
 *     pool after any random() call is not the pool before it: rewinding a
 *     captured device state cannot reproduce output already handed out
 *     (forward secrecy of the pool state, the direct fix for the Firefox
 *     VM-snapshot case above -- a second reseed from the same starting pool
 *     would still diverge after the first block if the two clones ever
 *     called random() a different number of times, though it is Entropy's
 *     CALLER's job to also feed enough fresh jitter/UI events per boot that
 *     two freshly-flashed, never-yet-called devices do not start identically).
 *
 * The caller (TlsClient, Task 11) MUST call stir() generously -- the plan
 * calls for stir(4096) -- and feed() with whatever UI/key-event timestamps
 * are available, before ever requesting the premaster secret. See stir()'s
 * own comment for why the spin count needs to be large: timing jitter on a
 * slow, largely single-tasking device like the E71 is a weak source, and
 * this class cannot manufacture entropy that was never gathered.
 *
 * Java 1.3 / CLDC 1.1 constraints: no generics, no autoboxing, no
 * StringBuilder, no java.security, no System.nanoTime() (CLDC 1.1 has only
 * System.currentTimeMillis() -- there is no finer clock to read). ASCII-only.
 * All three public entry points are `synchronized` because the pool and the
 * output counter are shared static state: TlsClient's handshake and any UI
 * thread calling feed() with a key-event timestamp may run concurrently.
 */
public final class Entropy {

    /** Pool size in bytes. Matches Sha256's digest size so mix() never truncates. */
    private static final int POOL_LEN = 32;

    /** Encoded counter length: one 64-bit value, big-endian, matching feed()'s sample encoding. */
    private static final int CTR_LEN = 8;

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

    private Entropy() {
    }

    // Supplementary sources only, NOT the primary entropy source: folded in
    // once at class-load time purely so the pool is never literally all-zero
    // before any caller has invoked stir()/feed(). None of these are secret --
    // currentTimeMillis() is guessable to within the time it takes to load
    // this class, freeMemory() is quantized by heap/GC layout and often
    // identical across boots of the same build, and CLDC's Object.hashCode()
    // is commonly just an allocation-order counter or heap address, which is
    // exactly the Netscape 1996 mistake (PID + clock) if relied on alone.
    // Mixing several weak, independent, free sources costs nothing and can
    // only help; it is never a substitute for stir()'s timing jitter.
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
        for (int i = CTR_LEN - 1; i >= 0; i--) {
            b[i] = (byte) v;
            v >>>= 8;
        }
        return b;
    }

    /**
     * Core mixing step: pool = SHA-256(pool || data). Deliberately a hash of
     * the concatenation, not an XOR -- XOR is invertible and a second mix
     * with the same data would cancel the first one out, whereas SHA-256's
     * compression function has no such symmetry. Every pool mutation in this
     * class (feed(), stir()'s jitter samples, and random()'s re-absorption of
     * its own output) funnels through here.
     */
    private static void mix(byte[] data) {
        byte[] cat = new byte[POOL_LEN + data.length];
        System.arraycopy(pool, 0, cat, 0, POOL_LEN);
        System.arraycopy(data, 0, cat, POOL_LEN, data.length);
        byte[] h = Sha256.hash(cat);
        System.arraycopy(h, 0, pool, 0, POOL_LEN);
    }

    /** Unsynchronized core of feed(), used by the static initializer and by stir(). */
    private static void feedInternal(long sample) {
        mix(longToBytes8(sample));
    }

    /**
     * Mixes one observation -- a key-event timestamp, System.currentTimeMillis(),
     * a stir() counter value, anything the caller considers even weakly
     * unpredictable -- into the pool. Safe to call from any thread at any
     * time; there is no wrong time to add more uncertainty.
     */
    public static synchronized void feed(long sample) {
        feedInternal(sample);
    }

    /**
     * Harvests scheduling/timing jitter by racing a tight busy-loop against
     * System.currentTimeMillis(): every time the millisecond clock is
     * observed to have ticked over, the current loop counter is fed into the
     * pool. The counter's value at the exact instant the clock ticks depends
     * on the device's scheduler, interrupt load, and JIT/interpreter state at
     * that moment -- none of which an external attacker can read off or
     * predict precisely, unlike a bare clock reading.
     *
     * Honest yield: this is a WEAK source. CLDC 1.1 exposes no clock finer
     * than currentTimeMillis(), so a single tick-over is coarsely quantized,
     * and a single-tasking phone under light load ticks over fairly
     * predictably too. Research on comparable embedded jitter sources puts
     * the real, extractable entropy at roughly ~1 bit per byte gathered --
     * i.e. harvesting 32 bytes' worth of jitter samples might carry on the
     * order of 32 bits of real unpredictability, not 256. That is why callers
     * MUST stir generously: the handshake calls stir(4096), not stir(32).
     * spins bounds the number of busy-loop iterations, not the number of
     * tick-overs observed (a slow interpreter may see very few ticks even
     * for a large spins; that is fine, more spins still means more chances).
     */
    public static synchronized void stir(int spins) {
        long lastMillis = System.currentTimeMillis();
        int counter = 0;
        for (int i = 0; i < spins; i++) {
            counter++;
            long now = System.currentTimeMillis();
            if (now != lastMillis) {
                lastMillis = now;
                feedInternal((long) counter);
            }
        }
        // Always mix in the final counter/clock pair too, even when spins was
        // too small for the device's clock granularity to tick over even
        // once (so the loop above fed nothing): this carries far less real
        // entropy than a genuine tick-over, but it is free and can never make
        // the pool worse.
        feedInternal((((long) counter) << 32) ^ (lastMillis & 0xffffffffL));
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
     * TEST-ONLY. Overwrites the pool with an exact 32-byte state and resets
     * the output counter to 0, so a test can hand-compute the very next
     * extraction block as HMAC-SHA256(pool32, counterBytes(0)). Destroys
     * whatever real entropy had been gathered so far -- production code
     * (TlsClient, the UI feed() call sites) must never call this. There is no
     * package-private alternative because the desktop test suite lives in
     * Java's unnamed package (test/TestEntropy.java has no package
     * declaration, matching every other test/Test*.java in this repo), which
     * cannot see package-private members of nok.core; the name and this
     * comment are the only guard against accidental production use.
     */
    public static synchronized void resetPoolForTests(byte[] pool32) {
        if (pool32.length != POOL_LEN) {
            throw new RuntimeException("Entropy.resetPoolForTests: pool must be " + POOL_LEN + " bytes");
        }
        System.arraycopy(pool32, 0, pool, 0, POOL_LEN);
        counterOut = 0;
    }
}
