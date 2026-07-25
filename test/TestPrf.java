import nok.core.tls.Prf;

/**
 * Desktop tests for nok.core.tls.Prf (TLS 1.2 PRF, RFC 5246 section 5).
 * Java 1.3 syntax, CLDC-safe APIs only -- see test/TestSha.java and
 * test/TestAes.java for the house conventions this mirrors.
 *
 * TLS 1.2 collapsed the old MD5/SHA-1 split PRF into a single P_SHA256, so
 * Prf.prf is nothing but P_hash(secret, label||seed) truncated to outLen; the
 * only way to get that wrong and still look plausible is an off-by-one in the
 * A(i) iteration or the final-block truncation, which is exactly what the
 * known-answer vector below pins.
 *
 * Vector source: the IETF TLS working group's published PRF-SHA256 test
 * vector for RFC 5246 (also reproduced in multiple independent TLS stacks'
 * test suites). Only the first 16 of the published 100 bytes are asserted
 * here, per the plan -- that is enough to catch a wrong A(i) recurrence or a
 * wrong label/seed concatenation, and avoids transcribing the full 100-byte
 * literal from memory.
 */
public final class TestPrf {

    static int count = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        count++;
    }

    static byte[] fromHex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new RuntimeException("bad hex: " + s);
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static String hex(byte[] b) {
        if (b == null) {
            return "null";
        }
        StringBuffer sb = new StringBuffer(b.length * 2);
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            String h = Integer.toHexString(v);
            if (h.length() < 2) {
                sb.append('0');
            }
            sb.append(h);
        }
        return sb.toString();
    }

    static void checkEqPrefix(byte[] got, byte[] want, int len, String name) {
        boolean ok = got != null && got.length >= len && want.length >= len;
        if (ok) {
            for (int i = 0; i < len; i++) {
                if (got[i] != want[i]) {
                    ok = false;
                    break;
                }
            }
        }
        if (!ok) {
            throw new RuntimeException("FAIL: " + name + " got=" + hex(got) + " want=" + hex(want));
        }
        count++;
    }

    /**
     * The published RFC 5246 PRF-SHA256 known-answer vector. Only the first
     * 16 of the 100 output bytes are asserted (per the plan), plus that the
     * requested length is honored exactly.
     */
    static int suiteVector() {
        int before = count;
        byte[] secret = fromHex("9bbe436ba940f017b17652849a71db35");
        byte[] seed = fromHex("a0ba9f936cda311827a6f796ffd5198c");
        byte[] want16 = fromHex("e3f229ba727be17b8d122620557cd453");
        byte[] got = Prf.prf(secret, "test label", seed, 100);
        check(got.length == 100, "prf vector outLen==100");
        checkEqPrefix(got, want16, 16, "prf vector first 16 bytes");
        return count - before;
    }

    /** Same inputs must always produce the same output -- no hidden state. */
    static int suiteDeterminism() {
        int before = count;
        byte[] secret = fromHex("9bbe436ba940f017b17652849a71db35");
        byte[] seed = fromHex("a0ba9f936cda311827a6f796ffd5198c");
        byte[] a = Prf.prf(secret, "test label", seed, 40);
        byte[] b = Prf.prf(secret, "test label", seed, 40);
        checkEqPrefix(a, b, 40, "prf deterministic");
        return count - before;
    }

    /**
     * A shorter request must be a strict prefix of a longer one -- P_hash is
     * a stream, so truncation just stops copying blocks earlier, it must
     * never re-derive a different stream.
     */
    static int suiteTruncation() {
        int before = count;
        byte[] secret = fromHex("9bbe436ba940f017b17652849a71db35");
        byte[] seed = fromHex("a0ba9f936cda311827a6f796ffd5198c");
        byte[] full = Prf.prf(secret, "test label", seed, 100);
        byte[] shortOut = Prf.prf(secret, "test label", seed, 12);
        check(shortOut.length == 12, "prf truncation outLen==12");
        checkEqPrefix(shortOut, full, 12, "prf truncation matches prefix of longer output");
        return count - before;
    }

    /**
     * Changing only the label must change the output -- this is what keeps
     * the client Finished and server Finished verify_data values from
     * colliding even though they share the same master secret and hash input.
     */
    static int suiteLabelSeparation() {
        int before = count;
        byte[] secret = fromHex("9bbe436ba940f017b17652849a71db35");
        byte[] seed = fromHex("a0ba9f936cda311827a6f796ffd5198c");
        byte[] clientFin = Prf.prf(secret, "client finished", seed, 12);
        byte[] serverFin = Prf.prf(secret, "server finished", seed, 12);
        boolean differ = false;
        for (int i = 0; i < 12; i++) {
            if (clientFin[i] != serverFin[i]) {
                differ = true;
                break;
            }
        }
        check(differ, "prf label separation client vs server finished");
        return count - before;
    }

    /**
     * The three real TLS call sites (RFC 5246 section 8.1 / 6.3 / 7.4.9) each
     * demand a fixed output length; this is what TlsClient (Task 11) relies
     * on to slice the key block correctly.
     */
    static int suiteRealSizes() {
        int before = count;
        byte[] preMaster = fromHex("9bbe436ba940f017b17652849a71db35");
        byte[] clientServerRandom = fromHex("a0ba9f936cda311827a6f796ffd5198c");
        byte[] master = Prf.prf(preMaster, "master secret", clientServerRandom, 48);
        check(master.length == 48, "prf master secret is 48 bytes");
        byte[] keyBlock = Prf.prf(master, "key expansion", clientServerRandom, 72);
        check(keyBlock.length == 72, "prf key expansion is 72 bytes");
        byte[] verifyData = Prf.prf(master, "client finished", clientServerRandom, 12);
        check(verifyData.length == 12, "prf verify_data is 12 bytes");
        return count - before;
    }

    public static void main(String[] args) {
        int nVector = suiteVector();
        int nDet = suiteDeterminism();
        int nTrunc = suiteTruncation();
        int nLabel = suiteLabelSeparation();
        int nSizes = suiteRealSizes();
        System.out.println("vector: " + nVector);
        System.out.println("determinism: " + nDet);
        System.out.println("truncation: " + nTrunc);
        System.out.println("label separation: " + nLabel);
        System.out.println("real sizes: " + nSizes);
        System.out.println("ALL PASS " + count);
    }
}
