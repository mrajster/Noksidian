import nok.core.BodyCap;

/**
 * Desktop tests for nok.core.BodyCap - the ceiling every HTTP response body
 * in this app is read under. Java 1.3 syntax, CLDC-safe APIs only, mirroring
 * the house conventions in test/TestDirectFallback.java.
 *
 * This suite exists because of WHERE the limit is enforced. nok.sys.Http reads
 * a whole body into one byte[] on both transports, so the number a server
 * declares - or simply keeps sending - is a heap allocation on a device with
 * about 2MB of it, and the previous limit was 16MB: eight times the heap, so
 * it permitted precisely the allocation it existed to prevent. But Http
 * imports javax.microedition and cannot be compiled by ./test.sh at all, which
 * is how that limit came to be wrong and stay wrong with a green test run. So
 * the decision was moved into the javax-free half - exactly the move
 * nok.core.Fallback is - and this file is the part that must not rot.
 *
 * What test/manual/HttpCaps.java still covers is the WIRING: that all four
 * readers in Http actually ask this predicate, and that an unparseable
 * Content-Length is fatal rather than a fall-through to an uncapped read.
 * That harness needs the MIDP stubs, so it is run by hand; this one is not.
 */
public final class TestBodyCap {

    static int n = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        n++;
    }

    public static void main(String[] args) {
        theNumber();
        boundary();
        hostile();
        theLongForm();
        System.out.println("ALL PASS " + n);
    }

    // ---- 1. the constant itself -------------------------------------------

    /**
     * The value is asserted, not just its behaviour: it is a heap budget, so
     * raising it is a decision about whether the phone survives the read, and
     * it should not be possible to make that decision by accident.
     */
    static void theNumber() {
        check(BodyCap.MAX_BODY == 1048576, "the cap is 1MB");
        // THE FLOOR, and the reason this constant is not free to shrink.
        // GitHub.listTree fetches git/trees?recursive=1, which returns the
        // whole branch in ONE body. Measured against the live API on
        // 2026-07-25: 295 entries in 85,008 bytes, i.e. ~288 bytes per entry.
        // A 912-file vault - the size this app is actually used with - is
        // therefore ~262,700 bytes, which a 262,144 cap missed by a few
        // hundred bytes and would have broken at the FIRST request of every
        // sync pass. Unlike a big note, a user cannot shrink this response.
        // So the cap must clear a realistic listing with room to grow, and
        // this assertion exists so that lowering it fails here, loudly, with
        // the arithmetic in view, rather than silently on someone's phone.
        check(912L * 288 < BodyCap.MAX_BODY, "a 912-file tree listing fits");
        check(3000L * 288 < BodyCap.MAX_BODY, "a 3000-file vault still fits");
        // And it must stay well clear of the int ceiling: readN allocates
        // new byte[n] from it, and nothing here should ever be close to a
        // number that arithmetic could wrap.
        check(BodyCap.MAX_BODY > 0 && BodyCap.MAX_BODY < Integer.MAX_VALUE / 1024,
                "the cap is nowhere near overflowing an int");
        // The dependent constant, stated as arithmetic rather than as prose:
        // nok.sync.Sync.MAX_BLOB gates a FILE size, and the blobs API body
        // carrying that file is the base64 of it (4 bytes out per 3 in) inside
        // a JSON envelope. So the largest fetchable FILE is about 3/4 of this,
        // and a MAX_BLOB above that number is unreachable by either transport.
        check(BodyCap.MAX_BODY / 4 * 3 == 786432, "the largest fetchable file is ~768KB");
    }

    // ---- 2. the boundary ---------------------------------------------------

    /**
     * Inclusive at the cap. Off by one in the accepting direction wastes a
     * byte; off by one in the rejecting direction is a body the app can no
     * longer read, and both are silent, so the edge is pinned from both sides.
     */
    static void boundary() {
        check(BodyCap.accepts(0L), "an empty body is a body");
        check(BodyCap.accepts(1L), "one byte");
        check(BodyCap.accepts(4096L), "a normal API response");
        check(BodyCap.accepts(BodyCap.MAX_BODY - 1), "one under the cap");
        check(BodyCap.accepts(BodyCap.MAX_BODY), "the cap itself is accepted");
        check(!BodyCap.accepts(BodyCap.MAX_BODY + 1), "one over the cap is refused");
        check(!BodyCap.accepts(BodyCap.MAX_BODY * 2), "twice the cap is refused");
    }

    // ---- 3. the numbers a hostile server actually sends ---------------------

    static void hostile() {
        // The demonstrated attack: 45 bytes of response against a 16MB
        // allocation on a 2MB heap, which used to be INSIDE the old limit.
        check(!BodyCap.accepts(16777216L), "16MB - the old limit - is refused");
        check(!BodyCap.accepts(16777215L), "one under the old limit is refused too");
        check(!BodyCap.accepts(1500000L), "1.5MB (the old Sync.MAX_BLOB) is refused");
        check(!BodyCap.accepts(2147483647L), "int max is refused");
        // Negative is refused, NOT treated as "unknown". The old code folded
        // those two together, and that is what handed its uncapped reader to
        // the least trustworthy inputs: a server declaring "-5" got the
        // unbounded read that an honest length never did.
        check(!BodyCap.accepts(-1L), "-1 is refused, not read as 'unknown'");
        check(!BodyCap.accepts(-5L), "the probe's -5 is refused");
        check(!BodyCap.accepts(Long.MIN_VALUE), "the most negative long is refused");
    }

    // ---- 4. why the parameter is a long ------------------------------------

    /**
     * The bridge path asks HttpConnection.getLength(), which answers in a
     * long, and a Content-Length past the int range is a header anyone can
     * send. Taking an int here would mean the caller narrowed first, and
     * 4294967296 narrows to 0 - a number this predicate would have accepted
     * as an empty body while the stack read something else entirely.
     */
    static void theLongForm() {
        check(!BodyCap.accepts(4294967296L), "2^32 is refused, not wrapped to 0");
        check(!BodyCap.accepts(4294967296L + BodyCap.MAX_BODY),
                "2^32 + a legal size is refused, not wrapped to that size");
        check(!BodyCap.accepts(99999999999L), "the probe's 99999999999 is refused");
        check(!BodyCap.accepts(Long.MAX_VALUE), "the largest long is refused");
        check(!BodyCap.accepts(1099511627776L), "a terabyte is refused");
    }
}
