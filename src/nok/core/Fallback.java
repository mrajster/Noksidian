package nok.core;

import java.io.IOException;

/**
 * The direct-then-bridge transport decision, and nothing else.
 *
 * nok.sync.GitHub can reach api.github.com two ways: over the app's own TLS
 * 1.2 client (Http.requestDirect, opt-in via Config "gh.direct") or over the
 * LAN-side TLS bridge the app has always used (Http.request + GitHub.apiBase).
 * The bridge is the default and the fallback; direct is additive. The rule
 * connecting them is three lines long, but it is the one piece of the feature
 * that MUST NOT be wrong - a user whose bridge works has to keep working even
 * when the direct attempt fails in a way nobody predicted - so it lives here,
 * in the javax-free half of the tree, where test/TestDirectFallback.java can
 * exercise it on a desktop JVM with no network and no emulator. Everything
 * around it (URL building, sockets, HTTP framing) stays in nok.sys/nok.sync,
 * which test.sh does not compile.
 *
 * The response type is Object because nok.core may not see nok.sys.HttpResp
 * (CONTRACTS.md: nok.core imports no javax.*, and HttpResp's neighbours do).
 * The one caller casts; the one test does not care what the object is.
 */
public final class Fallback {

    /**
     * One attempt at a single HTTP exchange, over one of the two transports.
     * Implemented once, by GitHub, as a two-branch lambda-substitute; the
     * boolean is the whole difference between the branches.
     *
     * Declares IOException rather than Throwable so the bridge attempt's
     * failure propagates to the caller with its ordinary type - only the
     * DIRECT attempt gets the wide catch, and that happens in run() below.
     */
    public interface Leg {
        /** @param direct true for the direct-TLS attempt, false for the bridge. */
        Object run(boolean direct) throws IOException;
    }

    private Fallback() {
    }

    /**
     * Runs the direct leg when tryDirect is set, and the bridge leg whenever
     * the direct leg was skipped, threw, or handed back null.
     *
     * Throwable, not IOException: the direct leg drives a hand-rolled TLS
     * stack (BigInt modpow, ASN.1/X.509 parsing, record framing) whose
     * failures are not all checked - a malformed certificate can surface as
     * ArrayIndexOutOfBoundsException, and a big handshake on a ~2MB heap can
     * surface as OutOfMemoryError. None of those may strand a user who has a
     * perfectly good bridge configured, so every one of them means "try the
     * bridge". The direct failure is deliberately not rethrown or logged: it
     * is not an error yet, it is a transport that did not work out, and the
     * bridge result (success or its own IOException) is the real answer.
     *
     * The null check is defensive rather than expected. A Leg that returns
     * null has not produced a response, and handing null back to a caller
     * that is about to cast it would turn a transport miss into a
     * NullPointerException two frames away from the cause.
     */
    public static Object run(boolean tryDirect, Leg leg) throws IOException {
        if (leg == null) {
            throw new IOException("no transport");
        }
        if (tryDirect) {
            try {
                Object r = leg.run(true);
                if (r != null) {
                    return r;
                }
            } catch (Throwable t) {
                // Fall through to the bridge. See the javadoc above for why
                // this catch is as wide as it is.
            }
        }
        return leg.run(false);
    }
}
