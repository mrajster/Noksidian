package nok.core;

import java.io.IOException;

/**
 * The direct-then-bridge transport decision, and nothing else.
 *
 * nok.sync.GitHub can reach api.github.com two ways: over the app's own TLS
 * 1.2 client (Http.requestDirect, opt-in via Config "gh.direct") or over the
 * LAN-side bridge the app has always used (Http.request + GitHub.apiBase).
 * In every real deployment that bridge is PLAIN http, and every request the
 * app makes carries "Authorization: token <PAT>" - so which transport runs is
 * the difference between a secret staying inside a TLS record and a secret
 * crossing the LAN in the clear. That is why the rule lives here, in the
 * javax-free half of the tree, where test/TestDirectFallback.java can exercise
 * it on a desktop JVM with no network and no emulator. Everything around it
 * (URL building, sockets, HTTP framing) stays in nok.sys/nok.sync, which
 * test.sh does not compile.
 *
 * Three settings feed it, and every one of them fails CLOSED:
 *
 *   gh.direct     "1" -> try the direct TLS leg first. Default "0".
 *   gh.fallback   "1" -> a FAILED direct leg may be reissued over the bridge.
 *                 Default "0" (strict): the failure is an error the user
 *                 sees, not a silent downgrade to cleartext. This used to be
 *                 unconditional, and unconditional it was an attacker's
 *                 switch - anyone able to drop packets on the path could make
 *                 100% of requests take the cleartext leg, token and all,
 *                 just by breaking the encrypted one.
 *   gh.tokenguard "1" (default) -> a request carrying the token may only ride
 *                 a transport that encrypts it. A plain-http destination is
 *                 REFUSED rather than sent, and refused rather than sent with
 *                 the header quietly removed: a stripped header just produces
 *                 a 401 that explains nothing, while the user's actual
 *                 question ("why is sync broken?") has an answer worth
 *                 printing.
 *
 * The refusals are IOExceptions with user-facing text, because that is what
 * Sync puts in the status line verbatim. They name what to change, since the
 * token guard breaks every existing plain-http bridge setup on upgrade - that
 * is the point of it, but a dead sync with no explanation would not be.
 *
 * The response type is Object because nok.core may not see nok.sys.HttpResp
 * (CONTRACTS.md: nok.core imports no javax.*, and HttpResp's neighbours do).
 * The one caller casts; the one test does not care what the object is.
 */
public final class Fallback {

    /**
     * Marker for the one direct-leg failure that means someone is INTERFERING
     * rather than that the network is down: nok.core.tls.TlsClient throws
     * TlsException("TLS: certificate chain not trusted for <host>") when the
     * server's chain does not verify against the pinned root. A connection
     * that was refused, timed out or was reset says nothing about an
     * adversary; a chain that does not verify says either the pinned root
     * expired or someone is answering for api.github.com. Falling back to
     * cleartext in the second case hands that same someone the token, so this
     * one failure never falls back, even when fallback is allowed.
     *
     * Matched on the message rather than on the type because nok.core does not
     * import nok.core.tls and because nok.sys.Http may hand the failure up
     * wrapped; the message survives both. It is a string coupling and it is
     * spelled out here so grep finds it from either end - see the throw at
     * nok/core/tls/TlsClient.java. The safe direction of a miss is the
     * conservative one: an unrecognised failure is treated as ordinary
     * connectivity, which still obeys gh.fallback.
     */
    private static final String NOT_TRUSTED = "certificate chain not trusted";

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
     * Runs the direct leg when tryDirect is set, then the bridge leg if and
     * only if the direct leg was skipped entirely or failed in a way
     * allowFallback permits.
     *
     * @param tryDirect     Config gh.direct - attempt the direct TLS leg.
     * @param allowFallback Config gh.fallback - a failed direct leg may be
     *                      reissued over the bridge. Ignored when tryDirect is
     *                      false, where the bridge is not a fallback but the
     *                      only configured transport.
     * @param guardToken    this request carries a secret (the PAT) AND
     *                      Config gh.tokenguard is armed, so the bridge may
     *                      only carry it under an encrypted scheme.
     * @param bridgeUrl     where the bridge leg would send it, for that check.
     *
     * Throwable, not IOException, around the direct leg: it drives a
     * hand-rolled TLS stack (BigInt modpow, ASN.1/X.509 parsing, record
     * framing) whose failures are not all checked - a malformed certificate
     * can surface as ArrayIndexOutOfBoundsException, and a big handshake on a
     * ~2MB heap can surface as OutOfMemoryError. What changed is what happens
     * next: the failure is no longer dropped on the floor. Either it is
     * reported (strict, the default) or it is weighed against NOT_TRUSTED
     * before the bridge is allowed to rescue it.
     *
     * The null check is defensive rather than expected. A Leg that returns
     * null has not produced a response, and handing null back to a caller
     * that is about to cast it would turn a transport miss into a
     * NullPointerException two frames away from the cause. It is treated
     * exactly like a thrown failure, strict mode included.
     */
    public static Object run(boolean tryDirect, boolean allowFallback,
            boolean guardToken, String bridgeUrl, Leg leg) throws IOException {
        if (leg == null) {
            throw new IOException("no transport");
        }
        if (tryDirect) {
            Throwable failed = null;
            try {
                Object r = leg.run(true);
                if (r != null) {
                    return r;
                }
            } catch (Throwable t) {
                failed = t;
            }
            // Interference first: it is the one failure whose message is worth
            // more than "fallback is off", and it refuses whatever gh.fallback
            // says.
            if (interference(failed)) {
                throw new IOException("direct GitHub: " + NOT_TRUSTED
                        + " - someone may be intercepting this connection."
                        + " Not retrying over the bridge.");
            }
            if (!allowFallback) {
                throw new IOException("direct GitHub failed: " + reason(failed)
                        + ". Bridge fallback is off (Settings).");
            }
        }
        String refusal = tokenRefusal(guardToken, bridgeUrl);
        if (refusal != null) {
            throw new IOException(refusal);
        }
        return leg.run(false);
    }

    /**
     * True when url carries a scheme that encrypts what is written to it.
     * Only "https://" qualifies; anything else - plain http, a bare
     * "host:8180" someone typed into the API URL field, null - is treated as
     * cleartext, because the guard has to be wrong in the safe direction.
     * CLDC 1.1 has no String.regionMatches, hence the substring+toLowerCase.
     */
    public static boolean encrypted(String url) {
        if (url == null || url.length() < 8) {
            return false;
        }
        return url.substring(0, 8).toLowerCase().equals("https://");
    }

    /**
     * The reason the bridge may not carry this request, or null when it may.
     * Split out of run() so both the sync path and Settings' connection test
     * refuse on identical grounds with identical wording - a Test that
     * happily posted the token to a plain-http bridge would leak exactly what
     * the guard exists to keep off the wire, and would report success for a
     * request the app is about to refuse.
     *
     * The URL is deliberately NOT quoted back: a bridge base can carry
     * ghproxy.py's "--secret WORD" path prefix, which is itself a shared
     * secret and has no business on a dialog someone can read over a shoulder.
     */
    public static String tokenRefusal(boolean guardToken, String bridgeUrl) {
        if (!guardToken || encrypted(bridgeUrl)) {
            return null;
        }
        return "refusing to send the GitHub token over plain http."
                + " Turn on Direct GitHub, or set \"Send token unencrypted\""
                + " to Yes in Settings.";
    }

    /**
     * True for the one failure that means an adversary, not a dead link.
     * Public because Settings' connection test has to reach the same verdict
     * from its own copy of the two legs (it keeps the direct failure, which
     * run() cannot hand back), and a second copy of the NOT_TRUSTED string
     * over there would be one more place for the coupling to rot unnoticed.
     */
    public static boolean interference(Throwable t) {
        if (t == null) {
            return false;
        }
        String m = t.getMessage();
        return m != null && m.indexOf(NOT_TRUSTED) >= 0;
    }

    /**
     * One short line naming a failed direct attempt, for an error the user
     * reads on a phone screen: the bare class name when there is no message
     * (an OutOfMemoryError carries none), class name plus message otherwise -
     * an "ArrayIndexOutOfBoundsException: 12" from a malformed certificate
     * says nothing as just "12". Clipped, because Sync's status line and
     * UiDialog both drop what overflows. Mirrors Settings.reason(); kept
     * separate rather than shared because that one is in nok.ui.
     *
     * A null Throwable is the "leg returned null" case, which has no
     * exception to describe.
     */
    private static String reason(Throwable t) {
        if (t == null) {
            return "no response";
        }
        String n = t.getClass().getName();
        int dot = n.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < n.length()) {
            n = n.substring(dot + 1);
        }
        String m = t.getMessage();
        StringBuffer b = new StringBuffer(n);
        if (m != null && m.trim().length() > 0) {
            b.append(": ").append(m.trim());
        }
        String s = b.toString();
        return (s.length() > 60) ? s.substring(0, 60) + "..." : s;
    }
}
