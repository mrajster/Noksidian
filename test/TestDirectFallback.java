import java.io.IOException;

import nok.core.Fallback;

/**
 * Desktop tests for nok.core.Fallback - the direct-TLS-then-bridge decision
 * that nok.sync.GitHub routes every API request through. Java 1.3 syntax,
 * CLDC-safe APIs only, mirroring the house conventions in test/TestPrf.java.
 *
 * What is being pinned here is a safety property, not an algorithm: a user
 * with a working TLS bridge must keep working no matter how the opt-in direct
 * transport fails. The direct path is a hand-rolled TLS 1.2 client, so
 * "fails" covers far more than IOException - a bad certificate can come back
 * as ArrayIndexOutOfBoundsException and a large handshake on a phone heap can
 * come back as OutOfMemoryError. Each of those gets its own case below,
 * because a catch clause narrowed to IOException would pass every other test
 * in this file and still strand the user on device.
 *
 * The stub Leg records which branches ran, which is the only way to assert
 * the other half of the contract: when the direct attempt SUCCEEDS the bridge
 * must not be touched at all. A test that only checked the returned value
 * would not notice a fallback that fires two requests for every call.
 *
 * No network, no sockets, no nok.sys: test.sh compiles nok/core plus test/
 * only, which is exactly why the decision lives in nok.core and the transport
 * does not.
 */
public final class TestDirectFallback {

    static int count = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        count++;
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

    /** The toggle is off: the direct transport must not even be attempted. */
    static int suiteDisabled() throws IOException {
        int before = count;
        Leg leg = new Leg();
        Object r = Fallback.run(false, leg);
        check("bridge".equals(r), "disabled returns the bridge result");
        check(leg.directCalls == 0, "disabled never attempts direct");
        check(leg.bridgeCalls == 1, "disabled calls the bridge exactly once");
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
        Object r = Fallback.run(true, leg);
        check("direct".equals(r), "direct success is returned verbatim");
        check(leg.directCalls == 1, "direct is attempted once");
        check(leg.bridgeCalls == 0, "a successful direct call skips the bridge");
        check("d".equals(leg.order.toString()), "only the direct branch ran");
        return count - before;
    }

    /**
     * The four ways the direct leg can fail, all of which must reach the
     * bridge. IOException is the expected one (TlsException extends it);
     * the other three are the ones a narrowed catch would let through.
     */
    static int suiteFallsBack() throws IOException {
        int before = count;

        Leg io = new Leg();
        io.directFail = new IOException("tls: handshake failed");
        check("bridge".equals(Fallback.run(true, io)), "IOException falls back");
        check(io.bridgeCalls == 1, "IOException reaches the bridge once");
        check("db".equals(io.order.toString()), "direct is tried before the bridge");

        Leg rt = new Leg();
        rt.directFail = new ArrayIndexOutOfBoundsException("bad der length");
        check("bridge".equals(Fallback.run(true, rt)), "RuntimeException falls back");
        check(rt.bridgeCalls == 1, "RuntimeException reaches the bridge once");

        Leg err = new Leg();
        err.directFail = new OutOfMemoryError();
        check("bridge".equals(Fallback.run(true, err)), "Error falls back");
        check(err.bridgeCalls == 1, "Error reaches the bridge once");

        // A leg that returns nothing has produced no response; treating that
        // as success would hand a null to a caller that is about to cast it.
        Leg nul = new Leg();
        nul.directResult = null;
        check("bridge".equals(Fallback.run(true, nul)), "a null direct result falls back");
        check(nul.bridgeCalls == 1, "a null direct result reaches the bridge once");

        return count - before;
    }

    /**
     * The fallback must not swallow the BRIDGE's failure too. When both legs
     * fail the caller has to see the bridge's IOException - that is the error
     * Sync prints in the status line, and the direct attempt was never the
     * user's configured transport.
     */
    static int suiteBridgeErrorSurfaces() {
        int before = count;
        Leg leg = new Leg();
        leg.directFail = new RuntimeException("tls exploded");
        leg.bridgeFail = new IOException("open http://bridge: connect failed");
        String msg = null;
        try {
            Fallback.run(true, leg);
        } catch (IOException e) {
            msg = e.getMessage();
        }
        check(msg != null, "a failing bridge throws IOException");
        check(msg.indexOf("connect failed") >= 0,
                "the bridge's own message survives, not the direct one");
        check(leg.directCalls == 1 && leg.bridgeCalls == 1, "both legs ran once");

        // Same with direct off: nothing changes about how a bridge error is
        // reported when the feature is not in play at all.
        Leg off = new Leg();
        off.bridgeFail = new IOException("bridge down");
        boolean threw = false;
        try {
            Fallback.run(false, off);
        } catch (IOException e) {
            threw = true;
        }
        check(threw, "a failing bridge throws with direct off too");
        return count - before;
    }

    /** Degenerate input: a null leg is a caller bug, but it must surface as
     *  the checked type every caller already handles, not as an NPE. */
    static int suiteNoLeg() {
        int before = count;
        boolean threw = false;
        try {
            Fallback.run(true, null);
        } catch (IOException e) {
            threw = true;
        }
        check(threw, "a null leg throws IOException");
        threw = false;
        try {
            Fallback.run(false, null);
        } catch (IOException e) {
            threw = true;
        }
        check(threw, "a null leg throws IOException with direct off");
        return count - before;
    }

    /** Repeated calls must be independent - the decision keeps no state, so
     *  a failed direct attempt must not disable direct for the next one. */
    static int suiteNoStickyState() throws IOException {
        int before = count;
        Leg leg = new Leg();
        leg.directFail = new IOException("transient");
        check("bridge".equals(Fallback.run(true, leg)), "first call falls back");
        leg.directFail = null;
        check("direct".equals(Fallback.run(true, leg)), "the next call retries direct");
        check(leg.directCalls == 2, "direct was attempted on both calls");
        check(leg.bridgeCalls == 1, "the bridge was used only for the failing call");
        return count - before;
    }

    public static void main(String[] args) throws IOException {
        int nOff = suiteDisabled();
        int nWin = suiteDirectWins();
        int nBack = suiteFallsBack();
        int nErr = suiteBridgeErrorSurfaces();
        int nNull = suiteNoLeg();
        int nState = suiteNoStickyState();
        System.out.println("disabled: " + nOff);
        System.out.println("direct wins: " + nWin);
        System.out.println("falls back: " + nBack);
        System.out.println("bridge error surfaces: " + nErr);
        System.out.println("no leg: " + nNull);
        System.out.println("no sticky state: " + nState);
        System.out.println("ALL PASS " + count);
    }
}
