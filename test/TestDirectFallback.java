import java.io.IOException;

import nok.core.Fallback;

/**
 * Desktop tests for nok.core.Fallback - the direct-TLS / bridge transport
 * decision that nok.sync.GitHub routes every API request through. Java 1.3
 * syntax, CLDC-safe APIs only, mirroring the house conventions in
 * test/TestPrf.java.
 *
 * What is being pinned here is a security property. The bridge carries
 * "Authorization: token <PAT>" over plain http in every real deployment, so
 * every question this file asks is really the same question: can anything
 * other than an explicit, informed setting put that token on the wire in the
 * clear? Three rules answer it, and each has its own suite below:
 *
 *   strict by default - a failed direct attempt is an error, not a silent
 *     retry over cleartext. Without this, an attacker who can only DROP
 *     PACKETS moves 100% of traffic onto the transport they can read.
 *   interference is not connectivity - a certificate that does not verify
 *     refuses the bridge even when fallback is allowed, because "the chain
 *     did not verify" is the one failure that says someone is already there.
 *   the token guard - an armed guard refuses a plain-http destination
 *     outright rather than sending, or than stripping the header and sending
 *     a request that can only come back 401.
 *
 * The older half of the file still pins the property it always did: the wide
 * catch. The direct path is a hand-rolled TLS 1.2 client, so "fails" covers
 * far more than IOException - a bad certificate can come back as
 * ArrayIndexOutOfBoundsException and a large handshake on a phone heap can
 * come back as OutOfMemoryError. Each gets its own case, because a catch
 * narrowed to IOException would pass every other test here and still take the
 * settings screen down on device.
 *
 * The stub Leg records which branches ran, which is the only way to assert the
 * half of the contract that is about what did NOT happen: a refusal that still
 * ran the bridge leg would return the right exception and leak anyway.
 *
 * No network, no sockets, no nok.sys: test.sh compiles nok/core plus test/
 * only, which is exactly why the decision lives in nok.core and the transport
 * does not.
 */
public final class TestDirectFallback {

    static int count = 0;

    /** An encrypted bridge base - unusual in practice (the bridge exists
     *  because the phone cannot do modern TLS) but it is what the token guard
     *  is asking about, so it has to be representable. */
    static final String HTTPS = "https://api.github.com";
    /** What gh.api actually holds on a real install: the LAN bridge, plain. */
    static final String PLAIN = "http://192.168.1.50:8180";

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        count++;
    }

    /**
     * Fallback.run with the token guard disarmed over an encrypted bridge -
     * i.e. the transport question on its own. The suites that are about the
     * direct/bridge decision call this so the guard cannot mask a fallback bug
     * by refusing first.
     */
    static Object run(boolean tryDirect, boolean allowFallback, Leg leg)
            throws IOException {
        return Fallback.run(tryDirect, allowFallback, false, HTTPS, leg);
    }

    /**
     * Scriptable stand-in for GitHub's two-transport leg. Each branch either
     * returns its tag or throws whatever the test planted, and both branches
     * count their invocations so "the bridge was never called" is assertable.
     *
     * directFail is a Throwable rather than an Exception on purpose: the
     * Error and RuntimeException cases below are the whole point of the wide
     * catch in Fallback.run.
     */
    static final class Leg implements Fallback.Leg {
        Object directResult = "direct";
        Object bridgeResult = "bridge";
        Throwable directFail;
        Throwable bridgeFail;
        int directCalls;
        int bridgeCalls;
        // Records the order the branches ran in ("d" / "b" appended), so a
        // fallback that somehow called the bridge first would be caught.
        StringBuffer order = new StringBuffer();

        public Object run(boolean direct) throws IOException {
            if (direct) {
                directCalls++;
                order.append('d');
                rethrow(directFail);
                return directResult;
            }
            bridgeCalls++;
            order.append('b');
            rethrow(bridgeFail);
            return bridgeResult;
        }

        /** Java 1.3 has no generic throw of a Throwable, so the three
         *  concrete shapes are dispatched by hand. */
        private static void rethrow(Throwable t) throws IOException {
            if (t == null) {
                return;
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            if (t instanceof RuntimeException) {
                throw (RuntimeException) t;
            }
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new IOException("unplanned: " + t.toString());
        }
    }

    /** Runs leg under the given policy and returns the IOException message,
     *  or null when the call returned instead of throwing. */
    static String fails(boolean tryDirect, boolean allowFallback,
            boolean guardToken, String bridgeUrl, Leg leg) {
        try {
            Fallback.run(tryDirect, allowFallback, guardToken, bridgeUrl, leg);
            return null;
        } catch (IOException e) {
            String m = e.getMessage();
            return (m == null) ? "" : m;
        }
    }

    /**
     * The toggle is off: the direct transport must not even be attempted, and
     * the whole call must be what it was before any of this existed - one
     * bridge request, whatever gh.fallback says, since with no direct leg
     * there is nothing to fall back FROM.
     */
    static int suiteDisabled() throws IOException {
        int before = count;
        Leg leg = new Leg();
        Object r = run(false, false, leg);
        check("bridge".equals(r), "disabled returns the bridge result");
        check(leg.directCalls == 0, "disabled never attempts direct");
        check(leg.bridgeCalls == 1, "disabled calls the bridge exactly once");
        check("b".equals(leg.order.toString()), "only the bridge branch ran");

        // The strict default must not be readable as "the bridge is off".
        // Every existing install has gh.direct off and gh.fallback absent, and
        // this is the assertion that says their sync is untouched.
        Leg strict = new Leg();
        check("bridge".equals(Fallback.run(false, false, false, PLAIN, strict)),
                "direct off + strict still uses the plain bridge");
        check(strict.bridgeCalls == 1 && strict.directCalls == 0,
                "direct off + strict is one bridge call and nothing else");

        Leg allowed = new Leg();
        check("bridge".equals(run(false, true, allowed)),
                "allowing fallback changes nothing with direct off");
        check(allowed.bridgeCalls == 1, "one bridge call either way");
        return count - before;
    }

    /** The toggle is on and direct works: the bridge must stay untouched. */
    static int suiteDirectWins() throws IOException {
        int before = count;
        Leg leg = new Leg();
        // Armed to blow up if it is ever reached, so "the bridge was not
        // called" is proved twice over - by the counter and by the fact that
        // this call returned at all.
        leg.bridgeFail = new IOException("bridge must not be used");
        Object r = run(true, false, leg);
        check("direct".equals(r), "direct success is returned verbatim");
        check(leg.directCalls == 1, "direct is attempted once");
        check(leg.bridgeCalls == 0, "a successful direct call skips the bridge");
        check("d".equals(leg.order.toString()), "only the direct branch ran");

        // A successful direct leg is never subject to the token guard: the
        // request went out inside a TLS record, which is the point of it.
        Leg guarded = new Leg();
        guarded.bridgeFail = new IOException("bridge must not be used");
        check("direct".equals(Fallback.run(true, false, true, PLAIN, guarded)),
                "an armed guard does not block the encrypted direct leg");
        check(guarded.bridgeCalls == 0, "and still never reaches the bridge");
        return count - before;
    }

    /**
     * THE default. Every way the direct leg can fail must surface as an error
     * with the bridge untouched, because a bridge rescue here is a downgrade
     * to cleartext that anyone able to break the direct connection can trigger
     * at will.
     */
    static int suiteStrictRefusesFallback() {
        int before = count;

        Leg io = new Leg();
        io.directFail = new IOException("tls: handshake failed");
        String msg = fails(true, false, false, HTTPS, io);
        check(msg != null, "a failed direct leg throws when fallback is off");
        check(io.bridgeCalls == 0, "strict mode never touches the bridge");
        check("d".equals(io.order.toString()), "only the direct branch ran");
        // The message has to carry the reason: this is now the ONLY place a
        // direct-mode failure is visible outside the settings screen.
        check(msg.indexOf("handshake failed") >= 0,
                "the strict error names the direct failure");
        check(msg.indexOf("fallback") >= 0,
                "the strict error names the setting that would change it");

        Leg rt = new Leg();
        rt.directFail = new ArrayIndexOutOfBoundsException("bad der length");
        check(fails(true, false, false, HTTPS, rt) != null,
                "a RuntimeException from direct throws in strict mode");
        check(rt.bridgeCalls == 0, "and does not reach the bridge");

        Leg err = new Leg();
        err.directFail = new OutOfMemoryError();
        String em = fails(true, false, false, HTTPS, err);
        check(em != null, "an Error from direct throws in strict mode");
        check(err.bridgeCalls == 0, "and does not reach the bridge");
        check(em.indexOf("OutOfMemoryError") >= 0,
                "a message-less Error is still named by its class");

        // A leg that returns nothing has produced no response; in strict mode
        // that is an error like any other, not a free pass to the bridge.
        Leg nul = new Leg();
        nul.directResult = null;
        check(fails(true, false, false, HTTPS, nul) != null,
                "a null direct result throws in strict mode");
        check(nul.bridgeCalls == 0, "a null direct result does not fall back");
        return count - before;
    }

    /**
     * The same four failures with gh.fallback explicitly on: the old
     * behaviour, now reachable only by consent. IOException is the expected
     * one (TlsException extends it); the other three are what a catch
     * narrowed to IOException would let through.
     */
    static int suiteFallsBackWhenAllowed() throws IOException {
        int before = count;

        Leg io = new Leg();
        io.directFail = new IOException("tls: handshake failed");
        check("bridge".equals(run(true, true, io)), "IOException falls back");
        check(io.bridgeCalls == 1, "IOException reaches the bridge once");
        check("db".equals(io.order.toString()), "direct is tried before the bridge");

        Leg rt = new Leg();
        rt.directFail = new ArrayIndexOutOfBoundsException("bad der length");
        check("bridge".equals(run(true, true, rt)), "RuntimeException falls back");
        check(rt.bridgeCalls == 1, "RuntimeException reaches the bridge once");

        Leg err = new Leg();
        err.directFail = new OutOfMemoryError();
        check("bridge".equals(run(true, true, err)), "Error falls back");
        check(err.bridgeCalls == 1, "Error reaches the bridge once");

        Leg nul = new Leg();
        nul.directResult = null;
        check("bridge".equals(run(true, true, nul)),
                "a null direct result falls back");
        check(nul.bridgeCalls == 1, "a null direct result reaches the bridge once");
        return count - before;
    }

    /**
     * Interference is not connectivity. "The chain did not verify" means
     * either the pinned root expired or somebody is answering for
     * api.github.com; retrying over cleartext in the second case hands that
     * somebody the token. So this one failure refuses the bridge even with
     * fallback explicitly allowed - and the very next case proves the refusal
     * is about THAT failure and not about fallback being broken.
     */
    static int suiteInterference() throws IOException {
        int before = count;

        Leg mitm = new Leg();
        mitm.directFail = new IOException(
                "TLS: certificate chain not trusted for api.github.com");
        String msg = fails(true, true, false, HTTPS, mitm);
        check(msg != null, "an unverifiable chain throws even with fallback on");
        check(mitm.bridgeCalls == 0,
                "an unverifiable chain never reaches the bridge");
        check(msg.indexOf("intercept") >= 0,
                "the message says what an unverifiable chain means");

        // Same policy, ordinary failure: falls back. Without this the suite
        // above would pass just as well if fallback were broken outright.
        Leg down = new Leg();
        down.directFail = new IOException("connect: connection refused");
        check("bridge".equals(run(true, true, down)),
                "a connection error with the same policy still falls back");
        check(down.bridgeCalls == 1, "connectivity failures reach the bridge");

        // The verdict survives nok.sys.Http folding the failure into a wider
        // message, which is why it is matched on text rather than on type.
        Leg wrapped = new Leg();
        wrapped.directFail = new IOException("GET https://api.github.com: "
                + "TLS: certificate chain not trusted for api.github.com");
        check(fails(true, true, false, HTTPS, wrapped) != null,
                "a wrapped unverifiable chain is still refused");
        check(wrapped.bridgeCalls == 0, "and still never reaches the bridge");

        // Strict mode reaches the same refusal by a different door.
        Leg strict = new Leg();
        strict.directFail = new IOException(
                "TLS: certificate chain not trusted for api.github.com");
        check(fails(true, false, false, HTTPS, strict) != null,
                "an unverifiable chain throws in strict mode too");
        check(strict.bridgeCalls == 0, "and does not reach the bridge");

        // The classifier is public because Settings' Test asks it the same
        // question about its own kept Throwable.
        check(Fallback.interference(new IOException(
                        "TLS: certificate chain not trusted for x")),
                "interference recognises the verification failure");
        check(!Fallback.interference(new IOException("connect timed out")),
                "interference does not fire on connectivity");
        check(!Fallback.interference(new OutOfMemoryError()),
                "interference tolerates a message-less Throwable");
        check(!Fallback.interference(null), "interference tolerates null");
        return count - before;
    }

    /**
     * The token guard: a request carrying the PAT may only ride a transport
     * that encrypts it. The refusal must happen BEFORE the leg runs - a guard
     * that threw after the request went out would be decoration - and it must
     * name both ways forward, because it breaks every existing plain-http
     * bridge install the moment they upgrade.
     */
    static int suiteTokenGuard() throws IOException {
        int before = count;

        Leg plain = new Leg();
        String msg = fails(false, false, true, PLAIN, plain);
        check(msg != null, "the guard refuses a plain-http bridge");
        check(plain.bridgeCalls == 0,
                "the refusal happens before the request goes out");
        check(msg.indexOf("Direct GitHub") >= 0,
                "the refusal names the first remedy");
        check(msg.indexOf("Send token unencrypted") >= 0,
                "the refusal names the second remedy");

        // The three ways it must NOT fire.
        Leg enc = new Leg();
        check("bridge".equals(Fallback.run(false, false, true, HTTPS, enc)),
                "the guard permits an https bridge");
        check(enc.bridgeCalls == 1, "and lets the request through");

        Leg off = new Leg();
        check("bridge".equals(Fallback.run(false, false, false, PLAIN, off)),
                "a disarmed guard permits plain http");
        check(off.bridgeCalls == 1, "and lets the request through");

        // GitHub.send passes guardToken as "the guard is armed AND this
        // request actually carries an Authorization header", so an
        // unauthenticated request arrives here as false: nothing to leak,
        // nothing to refuse, including down the fallback path.
        Leg anon = new Leg();
        anon.directFail = new IOException("connect: connection refused");
        check("bridge".equals(Fallback.run(true, true, false, PLAIN, anon)),
                "an unauthenticated request is not refused");
        check(anon.bridgeCalls == 1, "and reaches the bridge as before");

        // The guard also covers the fallback path, which is where the token
        // ends up on cleartext by accident rather than by configuration.
        Leg rescue = new Leg();
        rescue.directFail = new IOException("connect: connection refused");
        check(fails(true, true, true, PLAIN, rescue) != null,
                "the guard refuses the bridge on the fallback path too");
        check(rescue.directCalls == 1 && rescue.bridgeCalls == 0,
                "direct was tried, the cleartext rescue was not");

        // Scheme parsing, all fail-closed.
        check(Fallback.encrypted("https://api.github.com"), "https is encrypted");
        check(Fallback.encrypted("HTTPS://API.GITHUB.COM"),
                "the scheme compare is case-insensitive");
        check(!Fallback.encrypted("http://192.168.1.50:8180"),
                "http is not encrypted");
        check(!Fallback.encrypted("httpsx://host"),
                "a scheme that merely starts with https is not encrypted");
        check(!Fallback.encrypted("192.168.1.50:8180"),
                "a bare host is treated as unencrypted");
        check(!Fallback.encrypted(""), "an empty url is treated as unencrypted");
        check(!Fallback.encrypted(null), "a null url is treated as unencrypted");
        check(Fallback.tokenRefusal(true, null) != null,
                "a null bridge url is refused by an armed guard");
        check(Fallback.tokenRefusal(false, PLAIN) == null,
                "a disarmed guard refuses nothing");
        check(Fallback.tokenRefusal(true, HTTPS) == null,
                "an armed guard passes an encrypted destination");
        return count - before;
    }

    /**
     * The fallback must not swallow the BRIDGE's failure. When both legs fail
     * the caller has to see the bridge's IOException - that is the error Sync
     * prints in the status line, and the direct attempt was never the user's
     * configured transport.
     */
    static int suiteBridgeErrorSurfaces() {
        int before = count;
        Leg leg = new Leg();
        leg.directFail = new RuntimeException("tls exploded");
        leg.bridgeFail = new IOException("open http://bridge: connect failed");
        String msg = fails(true, true, false, HTTPS, leg);
        check(msg != null, "a failing bridge throws IOException");
        check(msg.indexOf("connect failed") >= 0,
                "the bridge's own message survives, not the direct one");
        check(leg.directCalls == 1 && leg.bridgeCalls == 1, "both legs ran once");

        // Same with direct off: nothing changes about how a bridge error is
        // reported when the feature is not in play at all.
        Leg off = new Leg();
        off.bridgeFail = new IOException("bridge down");
        String om = fails(false, false, false, HTTPS, off);
        check(om != null, "a failing bridge throws with direct off too");
        check(om.indexOf("bridge down") >= 0, "verbatim, unwrapped");
        return count - before;
    }

    /** Degenerate input: a null leg is a caller bug, but it must surface as
     *  the checked type every caller already handles, not as an NPE. It is
     *  also checked before the policy, so no combination of settings can turn
     *  it into a different exception. */
    static int suiteNoLeg() {
        int before = count;
        check(fails(true, false, false, HTTPS, null) != null,
                "a null leg throws IOException");
        check(fails(false, false, false, HTTPS, null) != null,
                "a null leg throws IOException with direct off");
        check(fails(false, false, true, PLAIN, null) != null,
                "a null leg throws IOException under an armed guard");
        return count - before;
    }

    /** Repeated calls must be independent - the decision keeps no state, so
     *  a failed direct attempt must not disable direct for the next one. */
    static int suiteNoStickyState() throws IOException {
        int before = count;
        Leg leg = new Leg();
        leg.directFail = new IOException("transient");
        check("bridge".equals(run(true, true, leg)), "first call falls back");
        leg.directFail = null;
        check("direct".equals(run(true, true, leg)), "the next call retries direct");
        check(leg.directCalls == 2, "direct was attempted on both calls");
        check(leg.bridgeCalls == 1, "the bridge was used only for the failing call");

        // A refusal is equally stateless: the same leg succeeds on the next
        // call once the policy allows it.
        Leg strict = new Leg();
        strict.directFail = new IOException("transient");
        check(fails(true, false, false, HTTPS, strict) != null,
                "strict refuses the first call");
        check("bridge".equals(run(true, true, strict)),
                "the same leg falls back when the next call allows it");
        return count - before;
    }

    public static void main(String[] args) throws IOException {
        int nOff = suiteDisabled();
        int nWin = suiteDirectWins();
        int nStrict = suiteStrictRefusesFallback();
        int nBack = suiteFallsBackWhenAllowed();
        int nMitm = suiteInterference();
        int nGuard = suiteTokenGuard();
        int nErr = suiteBridgeErrorSurfaces();
        int nNull = suiteNoLeg();
        int nState = suiteNoStickyState();
        System.out.println("disabled: " + nOff);
        System.out.println("direct wins: " + nWin);
        System.out.println("strict refuses fallback: " + nStrict);
        System.out.println("falls back when allowed: " + nBack);
        System.out.println("interference: " + nMitm);
        System.out.println("token guard: " + nGuard);
        System.out.println("bridge error surfaces: " + nErr);
        System.out.println("no leg: " + nNull);
        System.out.println("no sticky state: " + nState);
        System.out.println("ALL PASS " + count);
    }
}
