package nok.core;

/**
 * The ceiling on an HTTP response body, and the one predicate that applies it.
 *
 * This is two lines of arithmetic in a class of its own for the same reason
 * nok.core.Fallback is: it is a limit that must not be wrong, and nok.sys.Http
 * - where it is enforced - imports javax.microedition.io and therefore cannot
 * be compiled, let alone run, by ./test.sh. Moving the decision into the
 * javax-free half is what makes it testable on a desktop JVM (TestBodyCap);
 * what stays in Http is only the wiring.
 *
 * WHY THERE IS A CEILING AT ALL. Http reads a whole body into one byte[] on
 * both transports, so the number a server declares - or simply keeps sending -
 * is a heap allocation on a device with about 2MB of it. The previous limit
 * was 16MB, EIGHT TIMES the heap, so it permitted precisely the allocation it
 * existed to prevent: a 45-byte response declaring "Content-Length: 16777216"
 * reached new byte[n] and died with an OutOfMemoryError. Worse, the reader
 * that ran when the declared length was ABSURD - negative, unparseable, past
 * int range - had no ceiling at all. None of this is an authentication bypass:
 * it runs only after the chain has been verified against the pinned root and
 * the host matched. It matters because nok.core.Fallback catches Throwable, so
 * an OutOfMemoryError on the direct path silently becomes a retry over the
 * cleartext bridge, and because on a real KVM a 2MB OOM often takes the MIDlet
 * with it.
 *
 * WHY 256KB. The peak is roughly three times the cap while a body of unknown
 * length is being read (the growing ByteArrayOutputStream, the doubling that
 * grows it, and the final copy out), which is already most of the heap. Bodies
 * larger than this cannot be brought in by either transport - they could not
 * before this constant existed either; they just failed as an OutOfMemoryError
 * instead of an IOException.
 *
 * DEPENDENT CONSTANT: nok.sync.Sync.MAX_BLOB gates a FILE size before any
 * fetch, and the body carrying that file is the GitHub blobs API's JSON with
 * the content base64'd inside it - about 1.37x the file, plus the envelope. So
 * MAX_BODY here bounds MAX_BLOB there at roughly 3/4 of it, and the two have
 * to be read together.
 */
public final class BodyCap {

    /**
     * Largest response body, in bytes, that any reader in nok.sys.Http will
     * accept - allocated up front from a Content-Length, accumulated until
     * EOF, or summed over chunk headers. All three enforce it; a cap that
     * covered only the declared-length path left the uncapped one as the way
     * in, which is exactly how the previous one was defeated.
     */
    public static final int MAX_BODY = 1048576;

    /**
     * Why 1 MB and not the 256 KB this started at: 256 KB broke a path that
     * works today. GitHub.listTree fetches git/trees?recursive=1, whose
     * response is the WHOLE branch in one body, and a measurement against the
     * live API puts it at ~288 bytes per entry. A 912-file vault - the size
     * this app is actually used with - lands at ~262,700 bytes, i.e. a few
     * hundred bytes PAST a 262,144 cap. The listing is also the one response a
     * user cannot shrink by keeping individual notes small, so capping below
     * it would break sync for exactly the vaults with the most to lose, and it
     * would break them at the first request of every pass.
     *
     * 1 MB keeps the property that matters - a hostile or absurd
     * Content-Length is refused before anything is allocated, instead of the
     * old 16 MB ceiling that was eight times the device heap and so permitted
     * precisely the allocation it existed to prevent - while leaving the real
     * listing roughly 4x headroom to grow. It is still a bound the heap can
     * refuse to honour: a body near the cap may OOM on a ~2 MB heap, and that
     * is by design, because an OOM the reader can attribute beats an OOM in
     * the middle of a parse. Sizing this from Runtime.freeMemory() was
     * considered and rejected: it would make the failure depend on whatever
     * else the phone was doing, so the same vault would sync or not at random.
     */

    private BodyCap() {
    }

    /**
     * True when n bytes is a body this heap will take on.
     *
     * long, not int, because the bridge path asks HttpConnection.getLength(),
     * which answers in a long: a declared 4294967296 must be refused, not
     * silently truncated into a plausible-looking int. Negative is refused
     * rather than treated as "unknown" - a caller that means "unknown" must
     * not ask this question at all, and folding the two together is what made
     * the old code hand its uncapped reader to the least trustworthy inputs.
     *
     * The same predicate answers for a running total, where negative cannot
     * arise and the cap is the whole point.
     */
    public static boolean accepts(long n) {
        return n >= 0 && n <= MAX_BODY;
    }
}
