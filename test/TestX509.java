import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;

import nok.core.tls.TlsException;
import nok.core.tls.X509;

/**
 * Desktop tests for nok.core.tls.X509 (Java 1.3 syntax, but free to use the
 * desktop JDK's java.security as an ORACLE, exactly as the plan prescribes).
 *
 * Two independent bodies of evidence, because this class is the only thing
 * standing between the app and a forged certificate:
 *
 * 1. THE REAL CHAIN. test/fixtures/github-chain-{1,2,3}.der is the live
 *    api.github.com chain and res/tls/usertrust-rsa-root.der is the pinned
 *    root; `openssl verify` calls that chain OK, so verifyChain MUST too.
 *    It also pins down the awkward real-world details a synthetic cert would
 *    never reproduce: a UTF8String CN, two dNSName SANs, a 4096-bit key, and
 *    MIXED signature algorithms (leaf sha256WithRSA, both intermediates
 *    sha384WithRSA) - if OID dispatch is wrong, two of these assertions fail.
 *
 * 2. SYNTHETIC CHAINS. Real certificates can only ever prove the accept path
 *    and the crude reject paths (bit flips, wrong issuer). They cannot prove
 *    the check that actually stops the classic attack, because mounting that
 *    attack needs a working signing key: an attacker who legitimately holds
 *    ANY end-entity certificate under the pinned root signs a certificate for
 *    api.github.com with their own key and presents [fake-leaf, their-leaf].
 *    Every signature in that chain verifies and it does terminate at the
 *    pinned root - only basicConstraints CA:FALSE (and keyUsage keyCertSign)
 *    rejects it. So this file builds certificates from scratch with a hand
 *    written DER writer, signs them with java.security.Signature, and asserts
 *    both that the attack fails AND that the same chain with CA:TRUE succeeds
 *    (the control that proves the rejection was the CA bit and not an
 *    unrelated parse failure).
 *
 * Fixture paths are repo-relative: test.sh runs from the repo root.
 */
public final class TestX509 {

    static int n = 0;

    static void check(boolean cond, String name) {
        if (!cond) {
            throw new RuntimeException("FAIL: " + name);
        }
        n++;
    }

    // ---- fixtures ---------------------------------------------------------

    static byte[] read(String path) throws Exception {
        InputStream in = new FileInputStream(path);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) > 0) {
            out.write(buf, 0, r);
        }
        in.close();
        return out.toByteArray();
    }

    /** Copy of src with one bit of byte i inverted. */
    static byte[] flip(byte[] src, int i) {
        byte[] out = new byte[src.length];
        System.arraycopy(src, 0, out, 0, src.length);
        out[i] = (byte) (out[i] ^ 0x01);
        return out;
    }

    static byte[] head(byte[] src, int len) {
        byte[] out = new byte[len];
        System.arraycopy(src, 0, out, 0, len);
        return out;
    }

    /**
     * Copy of certDer whose trailing k-byte signature has been replaced by
     * (s + n), which is a DIFFERENT integer that is congruent to s modulo the
     * issuer's modulus - so it raises to exactly the same value and the PKCS#1
     * block still matches. Only the "s must be less than n" range check
     * distinguishes it from the genuine signature. It happens to still fit in
     * k bytes for this particular chain (checked below), which is what makes
     * the forgery expressible at all.
     */
    static byte[] sigPlusModulus(byte[] certDer, byte[] modulus) {
        int k = modulus.length;
        byte[] sig = new byte[k];
        System.arraycopy(certDer, certDer.length - k, sig, 0, k);
        BigInteger t = new BigInteger(1, sig).add(new BigInteger(1, modulus));
        if (t.bitLength() > k * 8) {
            throw new RuntimeException("s+n does not fit in k bytes for this fixture");
        }
        byte[] raw = t.toByteArray();
        byte[] out = new byte[certDer.length];
        System.arraycopy(certDer, 0, out, 0, certDer.length);
        int off = (raw.length > k) ? raw.length - k : 0;
        int len = raw.length - off;
        System.arraycopy(raw, off, out, out.length - len, len);
        return out;
    }

    /**
     * A fixture's key against X509.MAX_MODULUS. Three of the four keys in the
     * live path are EXACTLY at the cap, so "at" has to pass - what must not
     * pass silently is a fixture that has grown PAST it, because from the
     * phone that looks like nothing at all: publicKey() throws, verifyChain
     * returns false, and every request quietly falls back to the bridge with
     * no user-visible reason. Hence a spelled-out failure rather than a bare
     * assertion name.
     */
    static void capHeadroom(X509 c, String what) {
        if (c.modulus.length > X509.MAX_MODULUS) {
            throw new RuntimeException("FAIL: the " + what + " now carries a "
                    + (c.modulus.length * 8) + "-bit RSA key, PAST X509.MAX_MODULUS ("
                    + (X509.MAX_MODULUS * 8) + "-bit). Nothing is wrong with the"
                    + " certificate: the cap is what rejects it, so the direct TLS path"
                    + " will fail closed on every request and fall back to the bridge."
                    + " Raise MAX_MODULUS - and re-measure, since a modexp costs"
                    + " O(exponent bits * modulus bits^2) and there is no timeout in the"
                    + " handshake - or refresh test/fixtures/github-chain-*.der.");
        }
        check(c.modulus.length <= X509.MAX_MODULUS, what + " key within MAX_MODULUS");
    }

    static boolean contains(String[] a, String s) {
        if (a == null) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (s.equals(a[i])) {
                return true;
            }
        }
        return false;
    }

    // ---- a minimal DER writer, for the synthetic certificates -------------

    static byte[] concat(byte[][] parts) {
        int n2 = 0;
        for (int i = 0; i < parts.length; i++) {
            n2 += parts[i].length;
        }
        byte[] out = new byte[n2];
        int p = 0;
        for (int i = 0; i < parts.length; i++) {
            System.arraycopy(parts[i], 0, out, p, parts[i].length);
            p += parts[i].length;
        }
        return out;
    }

    static byte[] tlv(int tag, byte[] c) {
        byte[] len;
        if (c.length < 128) {
            len = new byte[] { (byte) c.length };
        } else if (c.length < 256) {
            len = new byte[] { (byte) 0x81, (byte) c.length };
        } else {
            len = new byte[] { (byte) 0x82, (byte) (c.length >>> 8), (byte) c.length };
        }
        return concat(new byte[][] { new byte[] { (byte) tag }, len, c });
    }

    static byte[] ascii(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            out[i] = (byte) s.charAt(i);
        }
        return out;
    }

    static final byte[] OID_CN = { 0x55, 0x04, 0x03 };
    static final byte[] OID_BASIC = { 0x55, 0x1d, 0x13 };
    static final byte[] OID_KU = { 0x55, 0x1d, 0x0f };
    static final byte[] OID_SAN = { 0x55, 0x1d, 0x11 };
    static final byte[] OID_SHA256_RSA = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b };
    static final byte[] OID_SHA384_RSA = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0c };

    /** RDNSequence carrying a single commonName; enough to be a valid Name. */
    static byte[] dn(String cn) {
        byte[] atv = tlv(0x30, concat(new byte[][] {
            tlv(0x06, OID_CN), tlv(0x0c, ascii(cn)) }));
        return tlv(0x30, tlv(0x31, atv));
    }

    static byte[] extn(byte[] oid, boolean critical, byte[] value) {
        byte[] crit = critical ? new byte[] { 0x01, 0x01, (byte) 0xff } : new byte[0];
        return tlv(0x30, concat(new byte[][] {
            tlv(0x06, oid), crit, tlv(0x04, value) }));
    }

    /** DER BIT STRING holding the single keyUsage byte ku, unused bits
     *  derived from ku's own trailing zeros so the encoding is canonical. */
    static byte[] keyUsage(int ku) {
        int unused = 0;
        while (unused < 8 && ((ku >> unused) & 1) == 0) {
            unused++;
        }
        return tlv(0x03, new byte[] { (byte) unused, (byte) ku });
    }

    // keyUsage bytes: bit 0 digitalSignature, bit 2 keyEncipherment,
    // bit 5 keyCertSign, bit 6 cRLSign.
    static final int KU_CA = 0x86;
    static final int KU_EE = 0xa0;
    /** keyCertSign alone, and cRLSign alone: the two neighbouring bits, so a
     *  parser that reads the wrong one is caught. */
    static final int KU_CERTSIGN_ONLY = 0x04;
    static final int KU_CRLSIGN_ONLY = 0x02;
    /** "omit the keyUsage extension entirely", which per RFC 5280 leaves the
     *  key unconstrained - so only basicConstraints can reject such a cert. */
    static final int KU_NONE = -1;

    // makeCert's ca argument: basicConstraints cA FALSE, or cA TRUE with no
    // pathLenConstraint, or (>= 0) cA TRUE with that pathLenConstraint.
    static final int NOT_CA = -2;
    static final int CA_ANY = -1;

    /**
     * Builds and signs one certificate. sigAlg/sigOid must agree ("SHA256withRSA"
     * with the sha256WithRSAEncryption OID); X509.parse rejects a certificate
     * whose outer and inner AlgorithmIdentifiers disagree, so both copies come
     * from the same argument here.
     */
    static byte[] makeCert(String subjectCn, String sanDns, int ca, int ku,
            PublicKey subjectKey, String issuerCn, PrivateKey issuerKey,
            String sigAlg, byte[] sigOid, String notBefore, String notAfter)
            throws Exception {
        // getEncoded() on an RSA public key is already a SubjectPublicKeyInfo.
        return makeCertRaw(subjectCn, sanDns, ca, ku, subjectKey.getEncoded(),
                issuerCn, issuerKey, sigAlg, sigOid, notBefore, notAfter);
    }

    /** As makeCert, but with the SubjectPublicKeyInfo supplied verbatim, so a
     *  test can hand out a key java.security would never generate. */
    static byte[] makeCertRaw(String subjectCn, String sanDns, int ca, int ku,
            byte[] spki, String issuerCn, PrivateKey issuerKey,
            String sigAlg, byte[] sigOid, String notBefore, String notAfter)
            throws Exception {
        byte[] san = (sanDns == null) ? new byte[0]
                : extn(OID_SAN, false, tlv(0x30, tlv(0x82, ascii(sanDns))));
        return makeCertExt(subjectCn, san, ca, ku, spki, issuerCn, issuerKey,
                sigAlg, sigOid, notBefore, notAfter);
    }

    /** As makeCertRaw, but with the whole subjectAltName EXTENSION supplied
     *  verbatim (empty for "no extension"), so a test can express a SAN
     *  carrying something other than a dNSName - which is the one case the
     *  sanDns String argument above cannot reach. */
    static byte[] makeCertExt(String subjectCn, byte[] san, int ca, int ku,
            byte[] spki, String issuerCn, PrivateKey issuerKey,
            String sigAlg, byte[] sigOid, String notBefore, String notAfter)
            throws Exception {
        byte[] algId = tlv(0x30, concat(new byte[][] {
            tlv(0x06, sigOid), new byte[] { 0x05, 0x00 } }));
        // 13 characters is a UTCTime, 15 a GeneralizedTime; both appear in
        // real certificates and X509 must read either.
        byte[] validity = tlv(0x30, concat(new byte[][] {
            tlv(notBefore.length() == 15 ? 0x18 : 0x17, ascii(notBefore)),
            tlv(notAfter.length() == 15 ? 0x18 : 0x17, ascii(notAfter)) }));
        byte[] bcVal;
        if (ca == NOT_CA) {
            bcVal = tlv(0x30, new byte[0]);
        } else if (ca == CA_ANY) {
            bcVal = tlv(0x30, new byte[] { 0x01, 0x01, (byte) 0xff });
        } else {
            bcVal = tlv(0x30, new byte[] {
                0x01, 0x01, (byte) 0xff, 0x02, 0x01, (byte) ca });
        }
        byte[] bc = extn(OID_BASIC, true, bcVal);
        byte[] kuExt = (ku == KU_NONE) ? new byte[0] : extn(OID_KU, true, keyUsage(ku));
        byte[] exts = tlv(0xa3, tlv(0x30, concat(new byte[][] { bc, kuExt, san })));

        byte[] tbs = tlv(0x30, concat(new byte[][] {
            tlv(0xa0, new byte[] { 0x02, 0x01, 0x02 }),
            new byte[] { 0x02, 0x01, 0x2a },
            algId,
            dn(issuerCn),
            validity,
            dn(subjectCn),
            spki,
            exts }));

        Signature sig = Signature.getInstance(sigAlg);
        sig.initSign(issuerKey);
        sig.update(tbs);
        byte[] s = sig.sign();
        return tlv(0x30, concat(new byte[][] {
            tbs, algId, tlv(0x03, concat(new byte[][] { new byte[] { 0 }, s })) }));
    }

    // ---- times ------------------------------------------------------------

    // 2026-07-25T00:00:00Z: inside the captured leaf's window (2026-06-12 ..
    // 2026-09-09) and inside every synthetic certificate built below.
    static final long NOW = 1784937600000L;
    // The captured leaf's exact notBefore/notAfter, straight from openssl.
    static final long LEAF_NB = 1781222400000L;
    static final long LEAF_NA = 1788998399000L;

    public static void main(String[] args) throws Exception {
        byte[] leafDer = read("test/fixtures/github-chain-1.der");
        byte[] ca1Der = read("test/fixtures/github-chain-2.der");
        byte[] ca2Der = read("test/fixtures/github-chain-3.der");
        byte[] rootDer = read("res/tls/usertrust-rsa-root.der");

        realChain(leafDer, ca1Der, ca2Der, rootDer);
        hostMatching(leafDer);
        malformed(leafDer);
        synthetic();

        System.out.println("ALL PASS " + n);
    }

    // ---- 1. the captured GitHub chain -------------------------------------

    static void realChain(byte[] leafDer, byte[] ca1Der, byte[] ca2Der, byte[] rootDer)
            throws Exception {
        X509 leaf = X509.parse(leafDer);
        X509 ca1 = X509.parse(ca1Der);
        X509 ca2 = X509.parse(ca2Der);
        X509 root = X509.parse(rootDer);

        check("*.github.com".equals(leaf.subjectCN), "leaf CN");
        check(leaf.sanDns != null && leaf.sanDns.length == 2, "leaf SAN count");
        check(contains(leaf.sanDns, "*.github.com"), "leaf SAN wildcard");
        check(contains(leaf.sanDns, "github.com"), "leaf SAN apex");
        check(leaf.notBefore < leaf.notAfter, "leaf notBefore < notAfter");
        check(leaf.notBefore == LEAF_NB, "leaf notBefore epoch");
        check(leaf.notAfter == LEAF_NA, "leaf notAfter epoch");
        check(leaf.modulus.length == 512, "leaf modulus 4096-bit");
        check(leaf.pubExp.length == 3 && leaf.pubExp[0] == 1
                && leaf.pubExp[1] == 0 && leaf.pubExp[2] == 1, "leaf exponent 65537");
        check(!leaf.isCa, "leaf is not a CA");
        check(ca1.isCa && ca2.isCa && root.isCa, "issuers are CAs");
        check(ca1.keyCertSign && ca2.keyCertSign && root.keyCertSign, "issuers may sign certs");
        check(ca1.pathLen == 0, "ca1 pathLen 0");
        check(leaf.tbs.length > 0 && leaf.signature.length == 384, "leaf sig is 3072-bit");
        check(ca2.notAfter > NOW, "root R46 still valid");

        // MAX_MODULUS has ZERO headroom: three of these four keys are exactly
        // at it. That is correct today and the bound must not be lowered, but
        // if GitHub ever rotates to a larger key the direct path would start
        // failing for a reason no error message explains - "X509: RSA modulus
        // too large", from a certificate that is perfectly fine. So the
        // failure is spelled out here instead of being discovered on a phone.
        capHeadroom(leaf, "leaf");
        capHeadroom(ca1, "intermediate 1");
        capHeadroom(ca2, "intermediate 2");
        capHeadroom(root, "pinned root");
        // Same for the exponent whitelist: every certificate in the live path
        // carries 0x010001, which is what makes "3 or 65537" affordable.
        check(leaf.pubExp.length == 3 && ca1.pubExp.length == 3
                && ca2.pubExp.length == 3 && root.pubExp.length == 3,
                "the whole live path is e = 65537");

        // Signature verification, all three OIDs the chain actually uses.
        check(leaf.verifiedBy(ca1), "leaf verifiedBy ca1 (sha256)");
        check(ca1.verifiedBy(ca2), "ca1 verifiedBy ca2 (sha384)");
        check(ca2.verifiedBy(root), "ca2 verifiedBy pinned root (sha384)");

        // Negatives that matter.
        check(!X509.parse(flip(leafDer, leafDer.length - 5)).verifiedBy(ca1),
                "flipped signature rejected");
        // Byte 400 is inside the leaf's RSA modulus, i.e. inside
        // tbsCertificate, so flipping it changes the hashed bytes without
        // disturbing any DER length.
        check(!X509.parse(flip(leafDer, 400)).verifiedBy(ca1), "flipped tbs rejected");
        check(!X509.parse(sigPlusModulus(leafDer, ca1.modulus)).verifiedBy(ca1),
                "signature >= modulus rejected");
        check(!leaf.verifiedBy(root), "leaf against wrong issuer rejected");
        check(!leaf.verifiedBy(ca2), "leaf against wrong issuer 2 rejected");
        check(!ca1.verifiedBy(leaf), "issuer/subject swapped rejected");

        byte[][] chain = new byte[][] { leafDer, ca1Der, ca2Der };
        boolean[] skipped = new boolean[1];
        check(X509.verifyChain(chain, rootDer, "api.github.com", NOW), "real chain verifies");
        check(X509.verifyChain(chain, rootDer, "api.github.com", NOW, skipped),
                "real chain verifies through the reporting overload");
        check(!skipped[0], "clock not skipped when now > 0");
        check(X509.verifyChain(chain, rootDer, "github.com", NOW), "apex host via 2nd SAN");
        check(X509.verifyChain(new byte[][] { leafDer, ca1Der, ca2Der, rootDer },
                rootDer, "api.github.com", NOW), "chain that includes the root itself");

        check(!X509.verifyChain(chain, ca1Der, "api.github.com", NOW), "wrong pinned root");
        check(!X509.verifyChain(chain, rootDer, "evil.com", NOW), "wrong host");
        check(!X509.verifyChain(new byte[][] { leafDer, ca2Der }, rootDer,
                "api.github.com", NOW), "dropped middle cert");
        check(!X509.verifyChain(new byte[][] { leafDer }, rootDer,
                "api.github.com", NOW), "leaf alone");
        check(!X509.verifyChain(chain, rootDer, "api.github.com", LEAF_NB - 1000L),
                "now before notBefore");
        check(!X509.verifyChain(chain, rootDer, "api.github.com", LEAF_NA + 1000L),
                "now after notAfter");
        check(X509.verifyChain(chain, rootDer, "api.github.com", LEAF_NB), "now == notBefore");
        check(X509.verifyChain(chain, rootDer, "api.github.com", LEAF_NA), "now == notAfter");
        check(!X509.verifyChain(null, rootDer, "api.github.com", NOW), "null chain");
        check(!X509.verifyChain(new byte[0][], rootDer, "api.github.com", NOW), "empty chain");
        check(!X509.verifyChain(chain, null, "api.github.com", NOW), "null root");

        byte[][] tooLong = new byte[X509.MAX_CHAIN + 1][];
        for (int i = 0; i < tooLong.length; i++) {
            tooLong[i] = leafDer;
        }
        check(!X509.verifyChain(tooLong, rootDer, "api.github.com", NOW), "chain length cap");
        // The live path is 3 presented certificates (4 when the peer includes
        // the root), so MAX_CHAIN has two links of headroom above reality.
        check(chain.length + 2 <= X509.MAX_CHAIN, "MAX_CHAIN leaves room for a rotation");

        // Unset device clock: dates skipped, signatures never skipped.
        check(X509.verifyChain(chain, rootDer, "api.github.com", 0L), "now == 0 skips dates");
        check(X509.verifyChain(chain, rootDer, "api.github.com", 0L, skipped),
                "now == 0 skips dates (reporting overload)");
        check(skipped[0], "clock skip reported");
        // Per-verification, not a static field left over from the last
        // handshake: the same array must read false again on the next call.
        check(X509.verifyChain(chain, rootDer, "api.github.com", NOW, skipped),
                "verifies again with a real clock");
        check(!skipped[0], "the flag is per-verification, not sticky");
        // Two verifications, two answers, neither overwriting the other -
        // which a static boolean could not promise once Settings' connection
        // test started running beside Sync's worker thread.
        boolean[] a = new boolean[1];
        boolean[] b = new boolean[1];
        X509.verifyChain(chain, rootDer, "api.github.com", 0L, a);
        X509.verifyChain(chain, rootDer, "api.github.com", NOW, b);
        check(a[0] && !b[0], "two verifications keep separate answers");
        // The reporting parameter is optional in both degenerate forms.
        check(X509.verifyChain(chain, rootDer, "api.github.com", NOW, null),
                "null report array is allowed");
        check(X509.verifyChain(chain, rootDer, "api.github.com", NOW, new boolean[0]),
                "empty report array is allowed");
        check(X509.verifyChain(chain, rootDer, "api.github.com", -1L), "now < 0 skips dates");
        byte[][] badSig = new byte[][] { flip(leafDer, leafDer.length - 5), ca1Der, ca2Der };
        check(!X509.verifyChain(badSig, rootDer, "api.github.com", 0L),
                "now == 0 still checks signatures");
        byte[][] badTbs = new byte[][] { flip(leafDer, 400), ca1Der, ca2Der };
        check(!X509.verifyChain(badTbs, rootDer, "api.github.com", 0L),
                "now == 0 still checks tbs");
        // Byte 600 is inside the pinned root's own modulus: a root whose KEY
        // has been altered must stop trusting the chain. (Altering the root's
        // self-signature instead would prove nothing - nothing here ever
        // verifies a trust anchor's own signature.)
        check(!X509.verifyChain(chain, flip(rootDer, 600),
                "api.github.com", NOW), "pinned root with a tampered key");
    }

    // ---- 2. hostname matching --------------------------------------------

    static void hostMatching(byte[] leafDer) throws Exception {
        X509 leaf = X509.parse(leafDer);
        check(X509.hostMatches("api.github.com", leaf), "wildcard matches one label");
        check(X509.hostMatches("API.GITHUB.COM", leaf), "match is case-insensitive");
        check(X509.hostMatches("github.com", leaf), "apex matches the second SAN");
        check(!X509.hostMatches("a.b.github.com", leaf), "wildcard spans only one label");
        check(!X509.hostMatches("evil.com", leaf), "unrelated host");
        check(!X509.hostMatches("github.com.evil.com", leaf), "suffix-splice host");
        check(!X509.hostMatches("notgithub.com", leaf), "substring host");
        check(!X509.hostMatches("", leaf), "empty host");
        check(!X509.hostMatches(null, leaf), "null host");
        check(!X509.hostMatches("api.github.com", null), "null cert");
        check(X509.hostMatches("api.github.com.", leaf), "trailing dot tolerated");
    }

    // ---- 3. malformed input ----------------------------------------------

    static void malformed(byte[] leafDer) {
        checkThrows(new byte[] { 1, 2, 3, 4, 5 }, "garbage is not a SEQUENCE");
        // RFC 5280 4.1.1.2: the outer signatureAlgorithm must repeat the one
        // inside (and signed by) tbsCertificate. Rewriting only the outer copy
        // from sha256 to sha384 must be rejected outright, not quietly
        // verified with whichever of the two the parser happened to keep.
        checkThrows(patchOuterAlg(leafDer), "outer/inner sigAlg mismatch");
        // The signatureValue BIT STRING's unused-bit count sits 385 bytes from
        // the end of this certificate. A nonzero count would mean the
        // signature is not a whole number of bytes, so the value must be
        // rejected rather than sliced as if the count were 0.
        byte[] padded = new byte[leafDer.length];
        System.arraycopy(leafDer, 0, padded, 0, leafDer.length);
        padded[padded.length - 385] = 0x03;
        checkThrows(padded, "nonzero BIT STRING unused-bit count");
        checkThrows(head(leafDer, 100), "truncated certificate");
        checkThrows(head(leafDer, 3), "truncated header");
        checkThrows(new byte[0], "empty input");
        checkThrows(null, "null input");
        // Length byte says 0x82 (two more length bytes) but only one follows.
        checkThrows(new byte[] { 0x30, (byte) 0x82, 0x01 }, "truncated long-form length");
    }

    /** Copy of cert with the LAST sha256WithRSAEncryption OID (the outer
     *  signatureAlgorithm, which follows tbsCertificate) turned into
     *  sha384WithRSAEncryption; tbsCertificate's own copy is left alone. */
    static byte[] patchOuterAlg(byte[] cert) {
        byte[] oid = { 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
                       (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b };
        for (int i = cert.length - oid.length; i >= 0; i--) {
            boolean hit = true;
            for (int j = 0; j < oid.length; j++) {
                if (cert[i + j] != oid[j]) {
                    hit = false;
                    break;
                }
            }
            if (hit) {
                byte[] out = new byte[cert.length];
                System.arraycopy(cert, 0, out, 0, cert.length);
                out[i + oid.length - 1] = 0x0c;
                return out;
            }
        }
        throw new RuntimeException("patchOuterAlg: OID not found");
    }

    static void checkThrows(byte[] der, String name) {
        try {
            X509.parse(der);
        } catch (TlsException e) {
            n++;
            return;
        } catch (Throwable t) {
            throw new RuntimeException("FAIL: " + name + " threw " + t);
        }
        throw new RuntimeException("FAIL: " + name + " did not throw");
    }

    // ---- 4. synthetic chains: the basicConstraints attack ------------------

    static void synthetic() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair rootKp = g.generateKeyPair();
        KeyPair midKp = g.generateKeyPair();
        KeyPair eeKp = g.generateKeyPair();

        String nb = "260101000000Z";
        String na = "270101000000Z";

        byte[] synthRoot = makeCert("Synth Root", null, CA_ANY, KU_CA,
                rootKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] synthLeaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);

        check(X509.verifyChain(new byte[][] { synthLeaf }, synthRoot, "api.github.com", NOW),
                "synthetic leaf under synthetic root");
        check(!X509.verifyChain(new byte[][] { synthLeaf }, synthRoot, "evil.com", NOW),
                "synthetic leaf, wrong host");

        // The attack: a legitimately-issued END-ENTITY certificate (CA:FALSE)
        // is used to sign a certificate for someone else's name. Every
        // signature below verifies and the chain does reach the pinned root.
        byte[] attacker = makeCert("attacker.example", "attacker.example", NOT_CA, KU_EE,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] forged = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "attacker.example", midKp.getPrivate(),
                "SHA384withRSA", OID_SHA384_RSA, nb, na);

        X509 att = X509.parse(attacker);
        check(X509.parse(forged).verifiedBy(att), "forged leaf really is signed by attacker");
        check(att.verifiedBy(X509.parse(synthRoot)), "attacker cert really chains to root");
        check(!X509.verifyChain(new byte[][] { forged, attacker }, synthRoot,
                "api.github.com", NOW), "CA:FALSE cert rejected as an issuer");

        // The same attack with the keyUsage extension omitted altogether. An
        // absent keyUsage constrains nothing, so this chain is stopped by
        // basicConstraints and by nothing else - without the CA:TRUE check it
        // would be accepted.
        byte[] attackerNoKu = makeCert("attacker.example", "attacker.example", NOT_CA, KU_NONE,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.parse(attackerNoKu).keyCertSign, "absent keyUsage does not constrain");
        check(!X509.parse(attackerNoKu).isCa, "absent CA:TRUE parsed as not a CA");
        check(!X509.verifyChain(new byte[][] { forged, attackerNoKu }, synthRoot,
                "api.github.com", NOW), "CA:FALSE rejected even with no keyUsage");

        // Control: the identical chain with CA:TRUE + keyCertSign is accepted,
        // which proves the rejections above were the CA bit and the keyUsage
        // bit, not a parse failure or the SHA-384 dispatch.
        byte[] realCa = makeCert("attacker.example", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.verifyChain(new byte[][] { forged, realCa }, synthRoot,
                "api.github.com", NOW), "same chain with CA:TRUE is accepted");

        // CA:TRUE but keyUsage without keyCertSign: still not a valid issuer.
        byte[] noCertSign = makeCert("attacker.example", null, CA_ANY, KU_EE,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(!X509.verifyChain(new byte[][] { forged, noCertSign }, synthRoot,
                "api.github.com", NOW), "issuer without keyCertSign rejected");

        // keyCertSign (bit 5) and cRLSign (bit 6) are adjacent; reading the
        // wrong one would let a CRL-signing-only key issue certificates.
        byte[] certSignOnly = makeCert("attacker.example", null, CA_ANY, KU_CERTSIGN_ONLY,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.verifyChain(new byte[][] { forged, certSignOnly }, synthRoot,
                "api.github.com", NOW), "keyCertSign alone is enough to issue");
        byte[] crlSignOnly = makeCert("attacker.example", null, CA_ANY, KU_CRLSIGN_ONLY,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(!X509.verifyChain(new byte[][] { forged, crlSignOnly }, synthRoot,
                "api.github.com", NOW), "cRLSign alone cannot issue");

        // SAN precedence. Once a dNSName SAN exists the CN must be ignored
        // entirely, and the CN is only consulted when there is no SAN at all.
        byte[] cnOnly = makeCert("api.github.com", null, NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.hostMatches("api.github.com", X509.parse(cnOnly)),
                "CN is used when there is no SAN");
        byte[] cnLies = makeCert("api.github.com", "other.example", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(!X509.hostMatches("api.github.com", X509.parse(cnLies)),
                "CN ignored once a SAN is present");
        check(X509.hostMatches("other.example", X509.parse(cnLies)), "SAN honoured");
        check(!X509.verifyChain(new byte[][] { cnLies }, synthRoot,
                "api.github.com", NOW), "chain rejected on the CN-vs-SAN rule");

        // A certificate that CLAIMS sha384WithRSA but whose signature is
        // actually SHA-256 must not verify: the digest and the DigestInfo
        // prefix both come from the OID, so the encoded block cannot match.
        byte[] lying = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA384_RSA, nb, na);
        check(!X509.parse(lying).verifiedBy(X509.parse(synthRoot)),
                "sha256 signature labelled sha384 rejected");

        // A genuinely valid sha512WithRSAEncryption signature. The suite is
        // sha256/sha384 only (see sha1Refused for the third OID that used to
        // be here), and an algorithm this code cannot compute must be refused,
        // never treated as some other algorithm.
        byte[] sha512Oid = {
            0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0d };
        byte[] unsupported = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA512withRSA", sha512Oid, nb, na);
        check(!X509.parse(unsupported).verifiedBy(X509.parse(synthRoot)),
                "unsupported signature algorithm rejected");

        // Time encodings. UTCTime's two-digit year pivots at 50 (RFC 5280),
        // and GeneralizedTime carries the century itself. 2100 is the century
        // year that is NOT a leap year, so a day count that forgets the /100
        // rule lands a day out here and nowhere else in this file.
        byte[] oldCert = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, "991231235959Z", "21000301000000Z");
        X509 oc = X509.parse(oldCert);
        check(oc.notBefore == 946684799000L, "UTCTime year 99 is 1999");
        check(oc.notAfter == 4107542400000L, "GeneralizedTime 2100-03-01");

        pathLen(rootKp, midKp, eeKp, synthRoot, nb, na);
        depthCap(rootKp, midKp, eeKp, synthRoot, nb, na);
        lowExponentForgery(eeKp, nb, na);
        unitExponentForgery(rootKp, eeKp, synthRoot, nb, na);
        signatureMalleability(rootKp, eeKp, nb, na);
        badKeys(rootKp, nb, na);
        keyBounds(rootKp, nb, na);
        modexpDos(rootKp, eeKp, synthRoot, nb, na);
        exponentDos(rootKp, eeKp, synthRoot, nb, na);
        sha1Refused(rootKp, midKp, eeKp, synthRoot, nb, na);
        sanWithoutDnsName(rootKp, eeKp, synthRoot, nb, na);
    }

    // ---- 5. key-size bounds: the unauthenticated-modexp DoS ---------------

    /**
     * The ceilings publicKey() puts on a public key. They are not correctness
     * checks - a 8192-bit key is perfectly valid RSA - but cost checks, and
     * the only ones there are: verifiedBy runs a modexp on a certificate that
     * nothing has authenticated yet, and modexp costs O(exponent bits *
     * modulus bits^2).
     *
     * The accept cases matter as much as the reject ones. 512 octets is the
     * live GitHub leaf and the pinned root, so a bound set one byte lower
     * would break the real chain, which is worse than the bug.
     */
    static void keyBounds(KeyPair rootKp, String nb, String na) throws Exception {
        byte[] e = { 0x01, 0x00, 0x01 };
        check(X509.MAX_MODULUS == 512, "modulus bound is 4096-bit");

        check(X509.parse(keyCert(rootKp, modulus(512), e, nb, na)).modulus.length == 512,
                "4096-bit modulus accepted");
        checkThrows(keyCert(rootKp, modulus(513), e, nb, na), "4104-bit modulus rejected");
        checkThrows(keyCert(rootKp, modulus(2048), e, nb, na), "16384-bit modulus rejected");

        byte[] n2048 = modulus(256);
        // The exponent is a WHITELIST of two values, not a length bound, and
        // these are the cases that tell the two apart. A 4-octet exponent used
        // to be accepted because it was inside MAX_EXPONENT = 4 - and
        // 0xFFFFFFFF is 4 octets, 32 set bits, and 3.5x the modexp of the
        // 65537 every real certificate carries (see exponentDos).
        byte[] eMax = { 0x00, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff };
        checkThrows(keyCert(rootKp, n2048, eMax, nb, na), "e = 0xFFFFFFFF rejected");
        byte[] e4 = { 0x01, 0x00, 0x00, 0x01 };
        checkThrows(keyCert(rootKp, n2048, e4, nb, na), "e = 0x01000001 rejected");
        // Three octets, i.e. the same LENGTH as 65537: a length rule cannot
        // tell these two apart and a value rule cannot confuse them.
        byte[] e3max = { 0x00, (byte) 0xff, (byte) 0xff, (byte) 0xff };
        checkThrows(keyCert(rootKp, n2048, e3max, nb, na), "e = 0xFFFFFF rejected");
        byte[] near = { 0x01, 0x00, 0x03 };
        checkThrows(keyCert(rootKp, n2048, near, nb, na), "e = 65539 rejected (one bit off)");
        byte[] below = { 0x00, (byte) 0xff, (byte) 0xff };
        checkThrows(keyCert(rootKp, n2048, below, nb, na), "e = 65535 rejected");
        // 17 and 257 are odd, prime, and were once common; they are still not
        // on the list, because the list is the set of exponents the pinned
        // root's chain actually uses, not a set of reasonable-looking numbers.
        checkThrows(keyCert(rootKp, n2048, new byte[] { 0x11 }, nb, na), "e = 17 rejected");
        checkThrows(keyCert(rootKp, n2048, new byte[] { 0x01, 0x01 }, nb, na),
                "e = 257 rejected");
        byte[] e5 = { 0x01, 0x00, 0x00, 0x00, 0x01 };
        checkThrows(keyCert(rootKp, n2048, e5, nb, na), "5-octet exponent rejected");
        byte[] eHuge = modulus(256);
        checkThrows(keyCert(rootKp, n2048, eHuge, nb, na), "2048-bit exponent rejected");

        // An even exponent is not invertible mod phi(n), so it cannot be an
        // RSA public exponent at all - but it is a perfectly good way to spend
        // the same arithmetic. The whitelist subsumes the old explicit checks
        // for these, so they are kept as the regression they always were.
        byte[] even = { 0x01, 0x00, 0x02 };
        checkThrows(keyCert(rootKp, n2048, even, nb, na), "even exponent rejected");
        checkThrows(keyCert(rootKp, n2048, new byte[] { 0x02 }, nb, na), "e = 2 rejected");
        checkThrows(keyCert(rootKp, n2048, new byte[] { 0x01 }, nb, na), "e = 1 rejected");
        checkThrows(keyCert(rootKp, n2048, new byte[] { 0x00 }, nb, na), "e = 0 rejected");

        // The two that must still work, or the real chain stops verifying.
        // 65537 is what every certificate under the pinned root carries; e = 3
        // is weak but legal and the only other value the CA/Browser Forum
        // baseline requirements have ever permitted.
        check(X509.parse(keyCert(rootKp, n2048, e, nb, na)).pubExp.length == 3,
                "e = 65537 accepted");
        check(X509.parse(keyCert(rootKp, n2048, new byte[] { 0x03 }, nb, na)).pubExp[0] == 3,
                "e = 3 still accepted");
        // A leading 0x00 pad is stripped by positive(), so 65537 written in
        // five octets is the same value and must still be accepted - the check
        // is on the number, not on the encoding it arrived in.
        byte[] padded = { 0x00, 0x00, 0x01, 0x00, 0x01 };
        check(X509.parse(keyCert(rootKp, n2048, padded, nb, na)).pubExp.length == 3,
                "a padded 65537 is still 65537");
        byte[] padded3 = { 0x00, 0x00, 0x03 };
        check(X509.parse(keyCert(rootKp, n2048, padded3, nb, na)).pubExp.length == 1,
                "a padded 3 is still 3");
    }

    /** len octets of DER INTEGER content that read as a positive number with
     *  no leading zeros and an odd low byte: usable as either a modulus or an
     *  exponent, so one helper covers both bounds. */
    static byte[] modulus(int len) {
        byte[] m = new byte[len];
        m[0] = 0x11;
        m[len - 1] = 0x11;
        return m;
    }

    /** A minimal end-entity certificate carrying exactly the (n, e) given. */
    static byte[] keyCert(KeyPair signer, byte[] n2, byte[] e, String nb, String na)
            throws Exception {
        return makeCertRaw("Key", null, NOT_CA, KU_EE, spkiRaw(OID_RSA_ENC, n2, e),
                "Synth Root", signer.getPrivate(), "SHA256withRSA", OID_SHA256_RSA, nb, na);
    }

    /**
     * The measured attack, end to end and on the clock.
     *
     * A certificate declaring a 16384-bit modulus AND a 16384-bit exponent is
     * under 5KB of DER - far inside TlsClient's MAX_HANDSHAKE_MSG - and is
     * reachable before anything has been authenticated, because verifyChain
     * calls c[0].verifiedBy(c[1]) with c[1] straight off the wire and needs
     * only that it asserts CA:TRUE and keyCertSign. On this desktop JVM that
     * single modexp measured 157 SECONDS; the E71 is roughly two orders of
     * magnitude slower, and there is no timeout anywhere in the handshake. So
     * the assertion here is not just "rejected" but "rejected without doing
     * the arithmetic" - a version that still ran the modexp and then refused
     * the answer would fix nothing.
     *
     * The signature is spliced to the hostile modulus length on purpose:
     * verifiedBy returns early unless signature.length == k, so a chain with
     * a normal 256-byte signature would never reach the modexp and would
     * "pass" this test against the unfixed code.
     */
    static void modexpDos(KeyPair rootKp, KeyPair eeKp, byte[] synthRoot, String nb, String na)
            throws Exception {
        byte[] huge = modulus(2048);
        byte[] hugeCa = makeCertRaw("Huge CA", null, CA_ANY, KU_CA,
                spkiRaw(OID_RSA_ENC, huge, huge), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(hugeCa.length < 7000, "the hostile CA really is only a few KB");

        byte[] leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Huge CA", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        // 2048 octets, below the modulus (which starts 0x11) so the "s < n"
        // range check does not short-circuit the modexp either.
        byte[] sig = new byte[2048];
        sig[0] = 0x01;
        for (int i = 1; i < sig.length; i++) {
            sig[i] = (byte) 0xff;
        }
        byte[] forged = spliceSignature(leaf, 256, sig);

        long t0 = System.currentTimeMillis();
        check(!X509.verifyChain(new byte[][] { forged, hugeCa }, synthRoot,
                "api.github.com", NOW), "16384-bit key/exponent chain rejected");
        long dt = System.currentTimeMillis() - t0;
        // Generous by a factor of ~30 against the 157s this used to take: the
        // claim being made is "no modexp ran", not a benchmark.
        check(dt < 5000L, "...and rejected without doing the arithmetic (" + dt + " ms)");
    }

    /**
     * The same attack once the modulus bound has been imposed - and the reason
     * the exponent is bounded by VALUE rather than by length.
     *
     * A 4096-bit modulus is legal and within MAX_MODULUS, so the only remaining
     * dial is the exponent, and a 4-octet cap left e = 0xFFFFFFFF available:
     * 32 set bits where 65537 has 2. Measured fresh from this source tree on a
     * desktop JVM, one such modexp cost 72 ms against 20 ms for 65537, and a
     * chain of ten such certificates - 12290 bytes on the wire, every link
     * genuinely signed by an attacker who simply generated the key, so nothing
     * short-circuits - billed 676 ms, i.e. roughly 68 SECONDS of E71 CPU with
     * the radio up, per TCP connection, with no timeout anywhere to stop it.
     *
     * The whitelist takes that to zero: such a certificate is not a key this
     * class will exponentiate, so it never becomes an X509 at all. The chain
     * below is the full MAX_CHAIN length and is spliced so that, against the
     * OLD code, the leaf's signature length would have matched the hostile
     * modulus and the modexp really would have run - without that splice
     * verifiedBy returns early and the test would pass either way.
     */
    static void exponentDos(KeyPair rootKp, KeyPair eeKp, byte[] synthRoot,
            String nb, String na) throws Exception {
        byte[] n4096 = modulus(512);
        byte[] eMax = { 0x00, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff };
        byte[] hostileCa = makeCertRaw("Hostile CA", null, CA_ANY, KU_CA,
                spkiRaw(OID_RSA_ENC, n4096, eMax), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(hostileCa.length < 1200, "the hostile CA is ~1KB of DER");
        // Rejected at PARSE, which is the whole claim: not "rejected after the
        // arithmetic", which would fix nothing.
        checkThrows(hostileCa, "e = 0xFFFFFFFF CA rejected at parse");
        // Same certificate with the one legal exponent: it parses, is a valid
        // issuer, and costs a fifth as much. This control is what proves the
        // rejection above is the exponent and not the 4096-bit modulus.
        byte[] realCa = makeCertRaw("Hostile CA", null, CA_ANY, KU_CA,
                spkiRaw(OID_RSA_ENC, n4096, new byte[] { 0x01, 0x00, 0x01 }),
                "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        X509 ok = X509.parse(realCa);
        check(ok.isCa && ok.keyCertSign && ok.modulus.length == 512,
                "the same CA with e = 65537 is a valid 4096-bit issuer");

        byte[] leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Hostile CA", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        // 512 octets, below the modulus (which starts 0x11) so the "s < n"
        // range check cannot short-circuit the modexp either.
        byte[] sig = new byte[512];
        sig[0] = 0x0f;
        for (int i = 1; i < sig.length; i++) {
            sig[i] = (byte) 0xff;
        }
        byte[] forged = spliceSignature(leaf, 256, sig);

        byte[][] chain = new byte[X509.MAX_CHAIN][];
        chain[0] = forged;
        for (int i = 1; i < chain.length; i++) {
            chain[i] = hostileCa;
        }
        long t0 = System.currentTimeMillis();
        check(!X509.verifyChain(chain, synthRoot, "api.github.com", NOW),
                "a MAX_CHAIN-long chain of 0xFFFFFFFF-exponent certs is rejected");
        long dt = System.currentTimeMillis() - t0;
        // Loose on purpose: the load-bearing assertion is the parse rejection
        // above, and a bogus-signature chain only ever billed ONE modexp
        // anyway (verifyChain returns on the first failed link). What this
        // bound catches is a regression that puts the arithmetic back in front
        // of the check - the ten-cert version of this chain took 676 ms.
        check(dt < 1000L, "...without doing any of the arithmetic (" + dt + " ms)");
    }

    // ---- 6. SHA-1 is refused for certificate signatures --------------------

    static final byte[] OID_SHA1_RSA = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x05 };

    /**
     * sha1WithRSAEncryption, signed for real by the desktop JDK so that
     * nothing about these certificates is wrong except the algorithm.
     * Chosen-prefix SHA-1 collisions have been practical since 2020 and the
     * classic rogue-CA construction (Sotirov et al., 2008) is exactly a
     * colliding pair of certificates under one CA signature. The live GitHub
     * chain is sha256 + sha384 under the pinned root, so this costs nothing.
     */
    static void sha1Refused(KeyPair rootKp, KeyPair midKp, KeyPair eeKp,
            byte[] synthRoot, String nb, String na) throws Exception {
        byte[] sha1Ca = makeCert("SHA1 CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA1withRSA", OID_SHA1_RSA, nb, na);
        byte[] sha1Leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "SHA1 CA", midKp.getPrivate(),
                "SHA1withRSA", OID_SHA1_RSA, nb, na);

        X509 ca = X509.parse(sha1Ca);
        // Parsing still works - the refusal is a verification policy, not a
        // parse failure, so the assertions below cannot be passing for an
        // unrelated reason.
        check(ca.isCa && ca.keyCertSign, "the sha1 CA is otherwise a valid issuer");
        check(contains(X509.parse(sha1Leaf).sanDns, "api.github.com"), "the sha1 leaf parses");
        check(!X509.parse(sha1Leaf).verifiedBy(ca), "sha1WithRSA signature refused");
        check(!X509.parse(sha1Ca).verifiedBy(X509.parse(synthRoot)),
                "sha1WithRSA refused for an intermediate too");
        check(!X509.verifyChain(new byte[][] { sha1Leaf, sha1Ca }, synthRoot,
                "api.github.com", NOW), "sha1-signed chain rejected");

        // Control: the same subjects, the same keys, sha256 instead. Its
        // acceptance proves the rejections above were the algorithm.
        byte[] ca256 = makeCert("SHA1 CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] leaf256 = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "SHA1 CA", midKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.verifyChain(new byte[][] { leaf256, ca256 }, synthRoot,
                "api.github.com", NOW), "the same chain signed sha256 is accepted");
    }

    // ---- 7. a present SAN suppresses the CN, whatever it carries -----------

    /**
     * RFC 6125 6.4.4: once a subjectAltName extension is present it is
     * authoritative and the CN must be ignored - including when the extension
     * carries no dNSName at all. Keying that on "sanDns is non-empty" instead
     * lets a leaf whose SAN holds only an iPAddress fall through to a CN of
     * api.github.com and match it.
     */
    static void sanWithoutDnsName(KeyPair rootKp, KeyPair eeKp, byte[] synthRoot,
            String nb, String na) throws Exception {
        byte[] spki = eeKp.getPublic().getEncoded();
        // GeneralNames holding one iPAddress ([7] IMPLICIT OCTET STRING).
        byte[] ipSan = extn(OID_SAN, false, tlv(0x30, tlv(0x87, new byte[] { 1, 2, 3, 4 })));
        byte[] cert = makeCertExt("api.github.com", ipSan, NOT_CA, KU_EE, spki,
                "Synth Root", rootKp.getPrivate(), "SHA256withRSA", OID_SHA256_RSA, nb, na);
        X509 c = X509.parse(cert);
        check(c.sanPresent, "SAN extension seen even with no dNSName in it");
        check(c.sanDns != null && c.sanDns.length == 0, "iPAddress is not folded into sanDns");
        check("api.github.com".equals(c.subjectCN), "the CN really does say api.github.com");
        check(!X509.hostMatches("api.github.com", c), "a present SAN suppresses the CN");
        check(!X509.verifyChain(new byte[][] { cert }, synthRoot, "api.github.com", NOW),
                "iPAddress-only-SAN chain rejected");

        // An EMPTY GeneralNames is present too - the check is presence of the
        // extension, not of any particular content.
        byte[] emptySan = extn(OID_SAN, false, tlv(0x30, new byte[0]));
        X509 empty = X509.parse(makeCertExt("api.github.com", emptySan, NOT_CA, KU_EE, spki,
                "Synth Root", rootKp.getPrivate(), "SHA256withRSA", OID_SHA256_RSA, nb, na));
        check(empty.sanPresent && empty.sanDns.length == 0, "an empty SAN is still present");
        check(!X509.hostMatches("api.github.com", empty), "an empty SAN suppresses the CN");

        // Control: strip the extension and the CN is consulted again, which is
        // what proves the two rejections above were the SAN's presence and not
        // something about these certificates.
        byte[] noSan = makeCertExt("api.github.com", new byte[0], NOT_CA, KU_EE, spki,
                "Synth Root", rootKp.getPrivate(), "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(!X509.parse(noSan).sanPresent, "no SAN extension, no sanPresent");
        check(X509.hostMatches("api.github.com", X509.parse(noSan)),
                "the CN is still used when there is no SAN at all");
        check(X509.verifyChain(new byte[][] { noSan }, synthRoot, "api.github.com", NOW),
                "and such a chain still verifies");
    }

    /**
     * The degenerate case of the same attack: a CA certificate whose public
     * exponent is 1. Raising anything to the power 1 is the identity, so the
     * "signature" IS the encoded block - an attacker publishes such a key,
     * writes out the PKCS#1 block for whatever tbsCertificate they like, and
     * every check that only compares block to block agrees with them. No
     * private key and no computation are involved, so refusing e < 3 is the
     * only defence. The CA certificate below is otherwise entirely
     * legitimate: correctly signed by the pinned root, CA:TRUE, keyCertSign.
     */
    static void unitExponentForgery(KeyPair rootKp, KeyPair eeKp, byte[] synthRoot,
            String nb, String na) throws Exception {
        BigInteger n2 = ((java.security.interfaces.RSAPublicKey) rootKp.getPublic())
                .getModulus();
        byte[] weakSpki = rsaSpki(n2, BigInteger.ONE);
        byte[] caE1 = makeCertRaw("Weak CA", null, CA_ANY, KU_CA, weakSpki,
                "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        // publicKey() now refuses e < 3 outright, so such a certificate never
        // becomes an X509 at all - the earliest possible rejection, and one
        // that costs no arithmetic. It is otherwise entirely legitimate:
        // correctly signed by the pinned root, CA:TRUE, keyCertSign.
        checkThrows(caE1, "e = 1 CA rejected at parse");

        byte[] victim = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Weak CA", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        X509 root = X509.parse(synthRoot);
        int k = root.modulus.length;
        check(X509.parse(victim).verifiedBy(root),
                "control: the victim really is signed by that modulus");
        byte[] forged = spliceSignature(victim, k,
                pkcs1Sha256Block(X509.parse(victim).tbs, k));
        // The same degenerate key handed straight to verifiedBy, which is
        // where the forgery is actually stopped. X509's fields are public, so
        // parse is not the only way one can arrive there, and verifiedBy is
        // the method that must not be talked into accepting a block it was
        // handed rather than one it computed.
        X509 weak = X509.parse(synthRoot);
        weak.pubExp = new byte[] { 1 };
        check(!X509.parse(forged).verifiedBy(weak), "e = 1 forgery rejected");
        check(!X509.verifyChain(new byte[][] { forged, caE1 }, synthRoot,
                "api.github.com", NOW), "e = 1 forged chain rejected");
    }

    static final byte[] OID_RSA_ENC = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01 };
    /** id-ecPublicKey, i.e. a key this client cannot use at all. */
    static final byte[] OID_EC_KEY = {
        0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01 };

    /** SubjectPublicKeyInfo for a bare RSA (n, e) pair. toByteArray() is two's
     *  complement, i.e. exactly DER INTEGER form, leading 0x00 pad included
     *  when the top bit is set. */
    static byte[] rsaSpki(BigInteger n2, BigInteger e) {
        return spkiRaw(OID_RSA_ENC, n2.toByteArray(), e.toByteArray());
    }

    /** SubjectPublicKeyInfo built from raw INTEGER contents, so a test can
     *  express key material DER would normally forbid. */
    static byte[] spkiRaw(byte[] algOid, byte[] nInt, byte[] eInt) {
        byte[] algId = tlv(0x30, concat(new byte[][] {
            tlv(0x06, algOid), new byte[] { 0x05, 0x00 } }));
        byte[] key = tlv(0x30, concat(new byte[][] {
            tlv(0x02, nInt), tlv(0x02, eInt) }));
        return tlv(0x30, concat(new byte[][] {
            algId, tlv(0x03, concat(new byte[][] { new byte[] { 0 }, key })) }));
    }

    /** Certificates whose SubjectPublicKeyInfo is unusable must be rejected at
     *  parse time, not carried around as a key that silently fails every
     *  verification later for no stated reason. */
    static void badKeys(KeyPair rootKp, String nb, String na) throws Exception {
        byte[] e = { 0x01, 0x00, 0x01 };
        byte[] big = new byte[257];
        big[1] = 0x01;
        checkThrows(makeCertRaw("Bad", null, NOT_CA, KU_EE,
                spkiRaw(OID_EC_KEY, big, e), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na), "non-RSA public key");
        byte[] tiny = new byte[32];
        tiny[0] = 0x11;
        checkThrows(makeCertRaw("Bad", null, NOT_CA, KU_EE,
                spkiRaw(OID_RSA_ENC, tiny, e), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na), "modulus far too small");
        // Top bit set with no 0x00 pad: a NEGATIVE DER INTEGER, which cannot
        // be a modulus. Read as unsigned it would look like a fine 2048-bit
        // key, so this has to be caught explicitly.
        byte[] negative = new byte[256];
        negative[0] = (byte) 0x80;
        negative[255] = 0x11;
        checkThrows(makeCertRaw("Bad", null, NOT_CA, KU_EE,
                spkiRaw(OID_RSA_ENC, negative, e), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na), "negative modulus");
    }

    /** The k-byte PKCS#1 v1.5 block a SHA-256 signature over tbs must decrypt
     *  to: 00 01 FF..FF 00 DigestInfo hash. */
    static byte[] pkcs1Sha256Block(byte[] tbs, int k) throws Exception {
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(tbs);
        byte[] prefix = {
            0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01,
            0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20 };
        byte[] em = new byte[k];
        em[1] = 0x01;
        int psEnd = k - prefix.length - hash.length - 1;
        for (int i = 2; i < psEnd; i++) {
            em[i] = (byte) 0xff;
        }
        System.arraycopy(prefix, 0, em, psEnd + 1, prefix.length);
        System.arraycopy(hash, 0, em, psEnd + 1 + prefix.length, hash.length);
        return em;
    }

    /**
     * Bleichenbacher's 2006 forgery, the reason verifiedBy must rebuild the
     * whole encoded block instead of picking the hash out of the RSA result.
     *
     * With e = 3 an attacker who signs NOTHING can produce a value whose cube
     * merely BEGINS "00 01 FF FF FF FF FF FF FF FF 00 <DigestInfo> <hash>" and
     * then trails off into whatever the rounding of the cube root leaves
     * behind. A verifier that decrypts, walks forward past the padding, parses
     * the DigestInfo and compares just the hash it finds there accepts this
     * and is completely broken; one that reconstructs all k bytes and compares
     * cannot, because the real block's padding runs all the way to the
     * DigestInfo and leaves no room for the garbage tail.
     *
     * No private key is used anywhere below - that is the whole point.
     */
    static void lowExponentForgery(KeyPair eeKp, String nb, String na) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(new java.security.spec.RSAKeyGenParameterSpec(
                2048, BigInteger.valueOf(3)));
        KeyPair e3 = g.generateKeyPair();

        // The certificate whose public key (e = 3) the forgery targets.
        byte[] caE3 = makeCert("Weak CA", null, CA_ANY, KU_CA,
                e3.getPublic(), "Weak CA", e3.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        X509 ca = X509.parse(caE3);
        check(ca.pubExp.length == 1 && ca.pubExp[0] == 3, "e = 3 key parsed");

        // A genuinely signed victim certificate: the control that proves e = 3
        // keys verify normally, so the rejection below is about the forgery.
        byte[] victim = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Weak CA", e3.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        check(X509.parse(victim).verifiedBy(ca), "e = 3 signature verifies normally");

        int k = ca.modulus.length;
        byte[] tbs = X509.parse(victim).tbs;
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(tbs);
        byte[] prefix = {
            0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01,
            0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20 };
        // 00 01 then the MINIMUM eight 0xFF bytes, 00, DigestInfo, hash - and
        // then nothing, leaving the rest of the block free for garbage.
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(0x00);
        d.write(0x01);
        for (int i = 0; i < 8; i++) {
            d.write(0xff);
        }
        d.write(0x00);
        d.write(prefix, 0, prefix.length);
        d.write(hash, 0, hash.length);
        byte[] head = d.toByteArray();

        int garbage = (k - head.length) * 8;
        BigInteger target = new BigInteger(1, head).shiftLeft(garbage);
        BigInteger s = ceilCbrt(target);
        byte[] cube = toFixed(s.pow(3), k);
        // Sanity: the cube really does start with the block a forward-parsing
        // verifier would accept, or this test is not testing the attack.
        boolean looksValid = true;
        for (int i = 0; i < head.length; i++) {
            if (cube[i] != head[i]) {
                looksValid = false;
            }
        }
        check(looksValid, "forged cube really carries a well-formed PKCS#1 prefix");
        byte[] forgedCert = spliceSignature(victim, k, toFixed(s, k));
        check(!X509.parse(forgedCert).verifiedBy(ca),
                "Bleichenbacher e=3 forgery rejected");
    }

    /** Smallest x with x^3 >= n, by bisection - no floating point anywhere
     *  near a 2048-bit value. */
    static BigInteger ceilCbrt(BigInteger n) {
        BigInteger lo = BigInteger.ZERO;
        BigInteger hi = BigInteger.ONE.shiftLeft(n.bitLength() / 3 + 2);
        while (lo.compareTo(hi) < 0) {
            BigInteger mid = lo.add(hi).shiftRight(1);
            if (mid.pow(3).compareTo(n) < 0) {
                lo = mid.add(BigInteger.ONE);
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** v as exactly len big-endian bytes, left-zero-padded. */
    static byte[] toFixed(BigInteger v, int len) {
        byte[] raw = v.toByteArray();
        byte[] out = new byte[len];
        int off = (raw.length > len) ? raw.length - len : 0;
        int n2 = raw.length - off;
        System.arraycopy(raw, off, out, len - n2, n2);
        return out;
    }

    /**
     * Rebuilds a certificate with a different signatureValue. Relies on the
     * shape makeCert emits for a 2048-bit signer: a 4-byte outer SEQUENCE
     * header and a trailing BIT STRING of 03 82 01 01 00 + 256 bytes, both
     * asserted here so a change in makeCert cannot silently produce a test
     * that splices into the wrong place.
     */
    static byte[] spliceSignature(byte[] cert, int oldSigLen, byte[] newSig) {
        check(cert[0] == 0x30 && (cert[1] & 0xff) == 0x82, "cert has a 4-byte header");
        int bs = cert.length - (oldSigLen + 5);
        check(cert[bs] == 0x03 && cert[bs + 4] == 0x00, "signature BIT STRING located");
        byte[] inner = new byte[bs - 4];
        System.arraycopy(cert, 4, inner, 0, inner.length);
        return tlv(0x30, concat(new byte[][] {
            inner, tlv(0x03, concat(new byte[][] { new byte[] { 0 }, newSig })) }));
    }

    /**
     * The RSA signature must be exactly k octets (RFC 8017 8.2.2). Prefixing a
     * harmless-looking 0x00 yields a DIFFERENT byte string that denotes the
     * SAME integer, so without the length check a signature could be reissued
     * in an unbounded number of forms - and any protocol that hashed or
     * deduplicated certificates by these bytes would disagree with the
     * verifier about what it just accepted.
     */
    static void signatureMalleability(KeyPair rootKp, KeyPair eeKp, String nb, String na)
            throws Exception {
        byte[] root = makeCert("Synth Root", null, CA_ANY, KU_CA,
                rootKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        X509 ca = X509.parse(root);
        check(X509.parse(leaf).verifiedBy(ca), "control: leaf verifies");

        int k = ca.modulus.length;
        byte[] sig = new byte[k];
        System.arraycopy(leaf, leaf.length - k, sig, 0, k);
        byte[] padded = new byte[k + 1];
        System.arraycopy(sig, 0, padded, 1, k);
        check(!X509.parse(spliceSignature(leaf, k, padded)).verifiedBy(ca),
                "zero-padded signature rejected");
    }

    /**
     * pathLenConstraint: a CA that says 0 may not have another CA beneath it.
     * The two chains below differ only in that field, so the rejection cannot
     * be coming from anywhere else.
     */
    static void pathLen(KeyPair rootKp, KeyPair midKp, KeyPair eeKp,
            byte[] synthRoot, String nb, String na) throws Exception {
        byte[] leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth CA", midKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] caMid = makeCert("Synth CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth CA", midKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] caUnlimited = makeCert("Synth CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        byte[] caPath0 = makeCert("Synth CA", null, 0, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);

        check(X509.parse(caPath0).pathLen == 0, "pathLenConstraint 0 parsed");
        check(X509.parse(caUnlimited).pathLen == -1, "absent pathLenConstraint");
        check(X509.verifyChain(new byte[][] { leaf, caPath0 }, synthRoot,
                "api.github.com", NOW), "pathLen 0 allows a leaf directly below");
        check(X509.verifyChain(new byte[][] { leaf, caMid, caUnlimited }, synthRoot,
                "api.github.com", NOW), "no pathLen allows an intermediate below");
        check(!X509.verifyChain(new byte[][] { leaf, caMid, caPath0 }, synthRoot,
                "api.github.com", NOW), "pathLen 0 forbids an intermediate below");
    }

    /**
     * MAX_CHAIN is a denial-of-service bound, so proving it needs a chain that
     * is valid in every other respect - otherwise the rejection could come
     * from anywhere. Every intermediate here carries the same key and is
     * signed by that same key, so each link genuinely verifies; only the count
     * changes between the two assertions.
     *
     * It multiplies the exponent bound: MAX_CHAIN certificates is MAX_CHAIN
     * unauthenticated modexps, all of them billed before the chain is found
     * not to reach the pinned root. Written against X509.MAX_CHAIN rather than
     * a literal so that halving it again needs no edit here.
     */
    static void depthCap(KeyPair rootKp, KeyPair midKp, KeyPair eeKp,
            byte[] synthRoot, String nb, String na) throws Exception {
        byte[] leaf = makeCert("api.github.com", "api.github.com", NOT_CA, KU_EE,
                eeKp.getPublic(), "Synth CA", midKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        // Signed by the pinned root's key; used as the topmost presented cert.
        byte[] caTop = makeCert("Synth CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth Root", rootKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);
        // Self-consistent filler: same subject, same key, signed by that key.
        byte[] caMid = makeCert("Synth CA", null, CA_ANY, KU_CA,
                midKp.getPublic(), "Synth CA", midKp.getPrivate(),
                "SHA256withRSA", OID_SHA256_RSA, nb, na);

        check(X509.MAX_CHAIN == 5, "MAX_CHAIN is 5");

        byte[][] atCap = new byte[X509.MAX_CHAIN][];
        atCap[0] = leaf;
        for (int i = 1; i < atCap.length - 1; i++) {
            atCap[i] = caMid;
        }
        atCap[atCap.length - 1] = caTop;
        check(X509.verifyChain(atCap, synthRoot, "api.github.com", NOW),
                "a MAX_CHAIN-deep chain is accepted");

        byte[][] overCap = new byte[X509.MAX_CHAIN + 1][];
        overCap[0] = leaf;
        for (int i = 1; i < overCap.length - 1; i++) {
            overCap[i] = caMid;
        }
        overCap[overCap.length - 1] = caTop;
        check(!X509.verifyChain(overCap, synthRoot, "api.github.com", NOW),
                "one deeper hits MAX_CHAIN");
    }
}
