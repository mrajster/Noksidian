package nok.core.tls;

import java.util.Vector;

import nok.core.BigInt;
import nok.core.Sha256;
import nok.core.Sha384;
import nok.core.Utf8;

/**
 * One X.509v3 certificate: DER parse, PKCS#1 v1.5 RSA signature verification,
 * RFC 6125 hostname matching, and path validation up to a JAR-bundled pinned
 * root. This is the only thing between the app and a forged certificate, so
 * everything below is written to fail closed.
 *
 * WHAT IS ENFORCED (verifyChain):
 *   - the leaf's name matches the host being contacted (SAN dNSName only when
 *     a subjectAltName extension is present at all, subject CN otherwise);
 *   - every certificate is signed by the next one, and the last presented
 *     certificate is signed by (or IS) the pinned root - a chain reaching any
 *     other CA, however genuine, is rejected, which is the entire point of
 *     pinning;
 *   - every signature is sha256WithRSA or sha384WithRSA; SHA-1 is refused
 *     outright (see verifiedBy);
 *   - every issuer carries basicConstraints CA:TRUE and, if it states a
 *     keyUsage at all, keyCertSign, and its pathLenConstraint covers the
 *     number of intermediates below it;
 *   - the whole chain is inside its validity window at `now`, unless the
 *     device clock is unset (see the clockSkippedOut overload of verifyChain);
 *   - the chain is at most MAX_CHAIN long, every modulus is at most
 *     MAX_MODULUS octets and every public exponent is exactly 3 or 65537 (see
 *     publicKey), so a hostile peer cannot bill us for unbounded modexps.
 *
 * The CA:TRUE check is not decoration. Without it, anyone holding ANY
 * end-entity certificate issued under the pinned root - trivially purchased -
 * could sign a certificate for api.github.com with their own key and present
 * [forged-leaf, their-own-leaf, ...]. Every signature in that chain verifies
 * and it terminates at the pinned root; basicConstraints is the only thing
 * that stops it. TestX509 mounts exactly that attack.
 *
 * WHAT IS DELIBERATELY NOT ENFORCED: revocation (no CRL/OCSP fetch is
 * possible or affordable here), name constraints, certificate policies, and
 * unrecognised critical extensions - which RFC 5280 says to reject, but doing
 * so would make a future GitHub certificate rotation break the direct path for
 * a reason unrelated to trust. The pinned root has no name constraints, so the
 * residual risk is a policy one, not an authentication one. Extended key usage
 * and the leaf's own keyUsage are left to the handshake layer.
 *
 * Java 1.3 / CLDC 1.1: no BigInteger (nok.core.BigInt does the modexp), no
 * javax imports, no generics.
 */
public final class X509 {

    /**
     * Longest certificate list this will look at, presented chain only.
     *
     * Five, not ten: every certificate in the list costs one unauthenticated
     * modexp (see publicKey), so this number multiplies the worst case a peer
     * can bill us for. GitHub presents three - leaf, two Sectigo
     * intermediates - and the pinned root is not presented at all, so five
     * leaves two spare links for a rotation that adds depth while halving the
     * ceiling. Also the bound TlsClient parses the Certificate message
     * against, so a longer list is refused before it is even split up.
     */
    public static final int MAX_CHAIN = 5;

    /**
     * Ceiling on an RSA modulus, in octets (4096-bit). A cost bound, not a
     * correctness one - see publicKey. There is ZERO headroom in it: GitHub's
     * leaf, the second intermediate and the pinned root are all exactly 512
     * octets, so it must never be lowered, and TestX509 fails loudly if a
     * fixture ever reaches it (which is what a GitHub rotation to a larger key
     * would look like from here).
     */
    public static final int MAX_MODULUS = 512;

    // AlgorithmIdentifier OIDs, DER contents only (no 06 xx tag/length).
    // sha1WithRSAEncryption (1.2.840.113549.1.1.5) is deliberately absent; see
    // verifiedBy.
    private static final byte[] OID_SHA256_RSA = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b };
    private static final byte[] OID_SHA384_RSA = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0c };
    private static final byte[] OID_RSA_ENC = {
        0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01 };

    // Attribute/extension OIDs under joint-iso-ccitt(2) ds(5): 55 04 03 is
    // id-at-commonName, 55 1d xx the id-ce extensions.
    private static final byte[] OID_CN = { 0x55, 0x04, 0x03 };
    private static final byte[] OID_KEY_USAGE = { 0x55, 0x1d, 0x0f };
    private static final byte[] OID_SAN = { 0x55, 0x1d, 0x11 };
    private static final byte[] OID_BASIC = { 0x55, 0x1d, 0x13 };

    // The DigestInfo DER that precedes the raw hash inside a PKCS#1 v1.5
    // block. These are constants, not something to assemble at runtime: the
    // whole security of encode-and-compare rests on reproducing the signed
    // block byte for byte.
    private static final byte[] PRE_SHA256 = {
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01,
        0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20 };
    private static final byte[] PRE_SHA384 = {
        0x30, 0x41, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01,
        0x65, 0x03, 0x04, 0x02, 0x02, 0x05, 0x00, 0x04, 0x30 };

    private static final String[] NO_NAMES = new String[0];

    /** BOOLEAN; not in Asn1's tag list because only extensions use it. */
    private static final int TAG_BOOLEAN = 0x01;
    /** [2] IMPLICIT IA5String inside a GeneralName - a dNSName SAN. */
    private static final int TAG_SAN_DNS = 0x82;

    /** tbsCertificate verbatim, tag and length included: the exact bytes the
     *  issuer hashed. Never re-encoded from the parsed fields. */
    public byte[] tbs;
    /** Signature algorithm OID contents, one of the OID_* above. */
    public byte[] sigAlgOid;
    /** signatureValue, BIT STRING payload with the unused-bits byte removed. */
    public byte[] signature;
    /** RSA modulus, leading zero bytes stripped, so its length is the PKCS#1
     *  octet length k of this key. */
    public byte[] modulus;
    /** RSA public exponent, leading zero bytes stripped. */
    public byte[] pubExp;
    /** Subject commonName, or null when the subject has none. */
    public String subjectCN;
    /** dNSName entries of the subjectAltName extension; never null, empty
     *  when the extension is absent. */
    public String[] sanDns = NO_NAMES;
    /** True when a subjectAltName extension was present, whatever it held.
     *  Tracked separately from sanDns because a SAN carrying only iPAddress or
     *  otherName entries leaves sanDns empty yet still suppresses the CN
     *  fallback (RFC 6125 6.4.4) - see hostMatches. */
    public boolean sanPresent;
    /** Validity window as epoch milliseconds, UTC. */
    public long notBefore;
    public long notAfter;
    /** Subject/issuer Name TLVs verbatim; kept so a caller can compare or
     *  display them without re-walking the certificate. */
    public byte[] subjectDN;
    public byte[] issuerDN;
    /** basicConstraints cA. */
    public boolean isCa;
    /** basicConstraints pathLenConstraint, -1 when absent (unconstrained). */
    public int pathLen = -1;
    /** keyUsage keyCertSign. True when the extension is absent, since an
     *  omitted keyUsage constrains nothing (RFC 5280 4.2.1.3). */
    public boolean keyCertSign = true;

    private X509() {
    }

    /**
     * Parses one DER Certificate. Throws on anything malformed rather than
     * guessing: these bytes arrive from the network before any signature has
     * been checked, so "parse what you can" is how a forgery gets in.
     *
     * Certificate ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }
     */
    public static X509 parse(byte[] der) throws TlsException {
        if (der == null || der.length == 0) {
            throw new TlsException("X509: empty certificate");
        }
        X509 c = new X509();
        Asn1 cert = new Asn1(der, 0, der.length).readSeq();
        c.tbs = cert.readAny();
        c.sigAlgOid = algOid(cert.readSeq());
        c.signature = bitString(cert.readValue(Asn1.TAG_BIT_STRING));
        if (c.signature.length == 0) {
            throw new TlsException("X509: empty signature");
        }
        c.parseTbs();
        return c;
    }

    /**
     * TBSCertificate ::= SEQUENCE { [0] version DEFAULT v1, serialNumber,
     * signature, issuer, validity, subject, subjectPublicKeyInfo,
     * [1] issuerUniqueID OPT, [2] subjectUniqueID OPT, [3] extensions OPT }
     */
    private void parseTbs() throws TlsException {
        Asn1 t = new Asn1(tbs, 0, tbs.length).readSeq();
        if (t.tag() == Asn1.TAG_CTX0) {
            t.skip();
        }
        t.readValue(Asn1.TAG_INTEGER);
        // RFC 5280 4.1.1.2: this inner AlgorithmIdentifier is the one the
        // issuer actually signed; the outer one is unauthenticated and MUST
        // repeat it. Disagreement means the outer copy has been rewritten, so
        // refuse rather than pick a winner.
        if (!eq(algOid(t.readSeq()), sigAlgOid)) {
            throw new TlsException("X509: signature algorithm mismatch");
        }
        issuerDN = t.readAny();
        Asn1 validity = t.readSeq();
        notBefore = time(validity);
        notAfter = time(validity);
        subjectDN = t.readAny();
        subjectCN = commonName(subjectDN);
        publicKey(t.readSeq());
        // issuerUniqueID [1] / subjectUniqueID [2] are ancient and ignored;
        // anything else before [3] is skipped the same way.
        while (t.hasMore() && t.tag() != Asn1.TAG_CTX3) {
            t.skip();
        }
        if (t.hasMore()) {
            extensions(t.readSeqOf(Asn1.TAG_CTX3).readSeq());
        }
    }

    /** AlgorithmIdentifier ::= SEQUENCE { algorithm OID, parameters ANY OPT }.
     *  The parameters (a NULL for every RSA OID here) carry no information
     *  this code acts on and are dropped. */
    private static byte[] algOid(Asn1 seq) throws TlsException {
        return seq.readValue(Asn1.TAG_OID);
    }

    /** Strips a BIT STRING's leading unused-bit count. Every BIT STRING in a
     *  certificate this app accepts is whole-byte, so a nonzero count means
     *  the certificate is malformed. */
    private static byte[] bitString(byte[] v) throws TlsException {
        if (v.length < 1 || v[0] != 0) {
            throw new TlsException("X509: bad BIT STRING padding");
        }
        byte[] out = new byte[v.length - 1];
        System.arraycopy(v, 1, out, 0, out.length);
        return out;
    }

    /**
     * SubjectPublicKeyInfo ::= SEQUENCE { AlgorithmIdentifier, BIT STRING }
     * wrapping RSAPublicKey ::= SEQUENCE { modulus INTEGER, exponent INTEGER }.
     * Only rsaEncryption is accepted - an EC key parsed as if it were RSA
     * would produce a nonsense modulus that every later verify would silently
     * fail against, which is a confusing way to say "unsupported".
     */
    private void publicKey(Asn1 spki) throws TlsException {
        if (!eq(algOid(spki.readSeq()), OID_RSA_ENC)) {
            throw new TlsException("X509: public key is not RSA");
        }
        byte[] key = bitString(spki.readValue(Asn1.TAG_BIT_STRING));
        Asn1 rsa = new Asn1(key, 0, key.length).readSeq();
        modulus = positive(rsa.readValue(Asn1.TAG_INTEGER), "modulus");
        pubExp = positive(rsa.readValue(Asn1.TAG_INTEGER), "exponent");
        // 512 bits is already far below anything usable; this only rejects the
        // degenerate keys (0, 1, a few bytes) that would make the PKCS#1
        // length arithmetic in verifiedBy meaningless.
        if (modulus.length < 64) {
            throw new TlsException("X509: RSA modulus too small");
        }
        // The upper bounds are a DENIAL-OF-SERVICE guard, not a correctness
        // one, and they are the only one there is: verifiedBy runs a modexp on
        // a chain that is still entirely unauthenticated (verifyChain calls
        // c[0].verifiedBy(c[1]) with c[1] straight off the wire), and modexp
        // costs O(exponent bits * modulus bits^2). A certificate declaring a
        // 16384-bit modulus and a 16384-bit exponent - under 7KB of DER, well
        // inside MAX_HANDSHAKE_MSG - measured 157 SECONDS on a desktop JVM, so
        // on the E71 it would pin the CPU and the radio until the battery gave
        // out. There is no timeout anywhere below this line to stop it.
        if (modulus.length > MAX_MODULUS) {
            throw new TlsException("X509: RSA modulus too large");
        }
        // The exponent is bounded by VALUE, not by length, and that is the
        // whole point. Bounding the length at 4 octets still admits
        // e = 0xFFFFFFFF, which is 32 set bits where 65537 has 2: measured on a
        // desktop JVM, one modexp against a 4096-bit modulus costs 72 ms at
        // e = 0xFFFFFFFF against 20 ms at e = 65537, and a MAX_CHAIN-long list
        // of such keys - all of them signed by an attacker who simply generated
        // them, so every link verifies and none short-circuits - billed 676 ms
        // for 12KB on the wire, i.e. about 68 SECONDS of E71 CPU with the radio
        // up per TCP connection. A length cap cannot fix that; a value cap can.
        //
        // 3 and 65537 are not a guess at what is reasonable, they are the whole
        // population: GitHub's leaf, both Sectigo intermediates and the pinned
        // USERTrust root all carry 0x010001, and 3 is the only other exponent
        // the CA/Browser Forum baseline requirements have ever permitted. The
        // whitelist also subsumes two checks it replaces - an even exponent
        // (not invertible mod phi(n), so not an RSA public exponent at all) and
        // e < 3, where e = 1 makes the "signature" the encoded block itself, so
        // anyone can mint one (see unitExponentForgery in TestX509).
        //
        // If a future GitHub certificate ever carries something else, the
        // direct path fails closed and falls back to the bridge; TestX509
        // asserts the live chain against this, so the break would show up in a
        // test run rather than on the phone.
        if (!allowedExponent(pubExp)) {
            throw new TlsException("X509: RSA exponent is not 3 or 65537");
        }
    }

    /** True for exactly e = 3 and e = 65537. pubExp has already had any
     *  leading zero octets stripped by positive(), so those two values have
     *  exactly one encoding each here. */
    private static boolean allowedExponent(byte[] e) {
        if (e.length == 1) {
            return e[0] == 3;
        }
        return e.length == 3 && e[0] == 0x01 && e[1] == 0x00 && e[2] == 0x01;
    }

    /** DER INTEGER contents as an unsigned big-endian magnitude. A leading
     *  0x00 pad is dropped (so modulus.length is the true octet length k);
     *  a genuinely negative INTEGER is malformed for both fields that use
     *  this. */
    private static byte[] positive(byte[] v, String what) throws TlsException {
        if (v.length == 0) {
            throw new TlsException("X509: empty " + what);
        }
        if ((v[0] & 0x80) != 0) {
            throw new TlsException("X509: negative " + what);
        }
        int off = 0;
        while (off < v.length - 1 && v[off] == 0) {
            off++;
        }
        byte[] out = new byte[v.length - off];
        System.arraycopy(v, off, out, 0, out.length);
        return out;
    }

    /**
     * Last commonName in an RDNSequence: SEQUENCE OF SET OF SEQUENCE
     * { type OID, value ANY }. Returns null when there is none, which is
     * normal for a modern certificate and simply means hostMatches must rely
     * on the SANs.
     */
    private static String commonName(byte[] name) throws TlsException {
        Asn1 rdns = new Asn1(name, 0, name.length).readSeq();
        String cn = null;
        while (rdns.hasMore()) {
            Asn1 rdn = rdns.readSeqOf(Asn1.TAG_SET);
            while (rdn.hasMore()) {
                Asn1 atv = rdn.readSeq();
                byte[] type = atv.readValue(Asn1.TAG_OID);
                if (!atv.hasMore()) {
                    continue;
                }
                int tg = atv.tag();
                byte[] val = atv.readValue(tg);
                // UTF8String / PrintableString / IA5String / T61String /
                // VisibleString. All are UTF-8-compatible for the ASCII a
                // hostname can contain, which is the only use this value has;
                // BMPString and friends are left alone rather than mangled.
                if (eq(type, OID_CN) && (tg == 0x0c || tg == 0x13 || tg == 0x16
                        || tg == 0x14 || tg == 0x1a)) {
                    cn = Utf8.decode(val);
                }
            }
        }
        return cn;
    }

    /** Extensions ::= SEQUENCE OF SEQUENCE { OID, critical BOOLEAN DEFAULT
     *  FALSE, extnValue OCTET STRING }. */
    private void extensions(Asn1 list) throws TlsException {
        while (list.hasMore()) {
            Asn1 e = list.readSeq();
            byte[] oid = e.readValue(Asn1.TAG_OID);
            if (e.tag() == TAG_BOOLEAN) {
                e.skip();
            }
            byte[] v = e.readValue(Asn1.TAG_OCTET_STRING);
            if (eq(oid, OID_SAN)) {
                // Set before parsing, so a SAN this code cannot make anything
                // of still counts as present and still suppresses the CN.
                sanPresent = true;
                subjectAltName(v);
            } else if (eq(oid, OID_BASIC)) {
                basicConstraints(v);
            } else if (eq(oid, OID_KEY_USAGE)) {
                keyUsage(v);
            }
        }
    }

    /** GeneralNames ::= SEQUENCE OF GeneralName; only dNSName ([2] IMPLICIT
     *  IA5String) is collected. Every other form - IP addresses, email,
     *  otherName - is skipped, never folded into the DNS list. */
    private void subjectAltName(byte[] v) throws TlsException {
        Asn1 names = new Asn1(v, 0, v.length).readSeq();
        Vector found = new Vector();
        while (names.hasMore()) {
            int tg = names.tag();
            if (tg == TAG_SAN_DNS) {
                found.addElement(Utf8.decode(names.readValue(TAG_SAN_DNS)));
            } else {
                names.skip();
            }
        }
        sanDns = new String[found.size()];
        for (int i = 0; i < sanDns.length; i++) {
            sanDns[i] = (String) found.elementAt(i);
        }
    }

    /** BasicConstraints ::= SEQUENCE { cA BOOLEAN DEFAULT FALSE,
     *  pathLenConstraint INTEGER OPTIONAL }. An empty SEQUENCE - what a leaf
     *  certificate carries - therefore leaves isCa false. */
    private void basicConstraints(byte[] v) throws TlsException {
        Asn1 b = new Asn1(v, 0, v.length).readSeq();
        if (b.hasMore() && b.tag() == TAG_BOOLEAN) {
            byte[] f = b.readValue(TAG_BOOLEAN);
            isCa = f.length == 1 && f[0] != 0;
        }
        if (b.hasMore() && b.tag() == Asn1.TAG_INTEGER) {
            byte[] p = b.readValue(Asn1.TAG_INTEGER);
            int n = 0;
            for (int i = 0; i < p.length; i++) {
                n = (n << 8) | (p[i] & 0xff);
                // A pathLen wider than a byte is either absurd or an overflow
                // attempt; clamping to "effectively unlimited" is safe because
                // MAX_CHAIN caps the real depth anyway.
                if (i >= 2 || n < 0) {
                    n = MAX_CHAIN;
                    break;
                }
            }
            pathLen = n;
        }
    }

    /** KeyUsage ::= BIT STRING; keyCertSign is bit 5, i.e. 0x04 of the first
     *  value byte (bit 0 is the most significant bit). */
    private void keyUsage(byte[] v) throws TlsException {
        byte[] bits = new Asn1(v, 0, v.length).readValue(Asn1.TAG_BIT_STRING);
        keyCertSign = bits.length >= 2 && (bits[1] & 0x04) != 0;
    }

    // ---- times ------------------------------------------------------------

    /**
     * UTCTime ("YYMMDDHHMMSSZ", 50-99 => 19xx, 00-49 => 20xx per RFC 5280) or
     * GeneralizedTime ("YYYYMMDDHHMMSSZ") to epoch milliseconds. Only the
     * Z-terminated seconds-precision forms DER permits are accepted; the
     * offset and fractional forms BER allows are not legal here.
     */
    private static long time(Asn1 a) throws TlsException {
        int tg = a.tag();
        byte[] s;
        int year;
        int p;
        if (tg == Asn1.TAG_UTC_TIME) {
            s = a.readValue(Asn1.TAG_UTC_TIME);
            if (s.length != 13 || s[12] != 'Z') {
                throw new TlsException("X509: bad UTCTime");
            }
            year = num(s, 0, 2);
            year += (year >= 50) ? 1900 : 2000;
            p = 2;
        } else if (tg == Asn1.TAG_GENERALIZED_TIME) {
            s = a.readValue(Asn1.TAG_GENERALIZED_TIME);
            if (s.length != 15 || s[14] != 'Z') {
                throw new TlsException("X509: bad GeneralizedTime");
            }
            year = num(s, 0, 4);
            p = 4;
        } else {
            throw new TlsException("X509: unexpected time tag");
        }
        int mo = num(s, p, 2);
        int day = num(s, p + 2, 2);
        int hh = num(s, p + 4, 2);
        int mi = num(s, p + 6, 2);
        int ss = num(s, p + 8, 2);
        // 60 is allowed for a leap second and folded into the next minute by
        // the arithmetic below rather than rejected.
        if (mo < 1 || mo > 12 || day < 1 || day > 31 || hh > 23 || mi > 59 || ss > 60) {
            throw new TlsException("X509: time out of range");
        }
        return (days(year, mo, day) * 86400L + hh * 3600L + mi * 60L + ss) * 1000L;
    }

    /** len ASCII digits at off as an int; anything else is malformed. */
    private static int num(byte[] s, int off, int len) throws TlsException {
        int v = 0;
        for (int i = 0; i < len; i++) {
            int c = s[off + i] - '0';
            if (c < 0 || c > 9) {
                throw new TlsException("X509: non-digit in time");
            }
            v = v * 10 + c;
        }
        return v;
    }

    /**
     * Days from 1970-01-01 to y-m-d (proleptic Gregorian), by Howard
     * Hinnant's days_from_civil: shifting the year to start in March makes the
     * leap day the last day of the year, so the 400-year era arithmetic below
     * needs no leap-year special cases at all. No java.util.Calendar - it
     * exists on CLDC but drags a default TimeZone in, and a certificate date
     * must never depend on the phone's locale settings.
     */
    private static long days(int y, int m, int d) {
        y -= (m <= 2) ? 1 : 0;
        int era = ((y >= 0) ? y : y - 399) / 400;
        int yoe = y - era * 400;
        int doy = (153 * (m + ((m > 2) ? -3 : 9)) + 2) / 5 + d - 1;
        int doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146097L + doe - 719468L;
    }

    // ---- signature verification -------------------------------------------

    /**
     * PKCS#1 v1.5 (RFC 8017 RSASSA-PKCS1-V1_5-VERIFY) of this certificate's
     * signature over its own tbsCertificate, using issuer's public key.
     *
     * Done in the SAFE direction: build the block the issuer MUST have signed
     * and compare all k bytes of it against the RSA result. The tempting
     * alternative - decrypt, scan forward past the 0xFF run, then parse the
     * DigestInfo and compare only the trailing hash - is the Bleichenbacher'06
     * / BERserk forgery hole: with e=3 (and, with sloppier parsing, any e) an
     * attacker can construct a value whose cube merely BEGINS with a valid
     * looking prefix and ends in attacker-chosen garbage the parser ignores.
     * Nothing is parsed out of the RSA result here; it is only ever compared.
     *
     * SHA-256 and SHA-384 only. sha1WithRSAEncryption is NOT accepted: chosen
     * prefix SHA-1 collisions have been practical since 2020, and the classic
     * rogue-CA construction (Sotirov et al., 2008) is exactly a colliding pair
     * of certificates under one CA signature. Nothing in this deployment needs
     * it - GitHub's chain is a sha256 leaf under two sha384 intermediates
     * under the pinned root - so accepting it would buy a forgery avenue and
     * no compatibility at all. nok.core.Sha1 stays in the build regardless:
     * the negotiated cipher suite's record MAC is HMAC-SHA1, which is a
     * separate matter (an HMAC does not rest on collision resistance).
     *
     * Returns false, never throws: an unverifiable certificate is a policy
     * outcome, not an exception, and every caller here treats it as fatal.
     */
    public boolean verifiedBy(X509 issuer) {
        if (issuer == null || issuer.modulus == null || issuer.pubExp == null
                || signature == null || tbs == null || sigAlgOid == null) {
            return false;
        }
        // e < 3 is a broken key: with e = 1 the "signature" is the block
        // itself, so anyone could mint one. publicKey() now refuses such a key
        // at parse time, so this is unreachable for a parsed certificate; it
        // stays because the fields above are public and this method is the one
        // that must not be talked into a forgery.
        if (issuer.pubExp.length == 1 && (issuer.pubExp[0] & 0xff) < 3) {
            return false;
        }
        byte[] prefix;
        byte[] hash;
        if (eq(sigAlgOid, OID_SHA256_RSA)) {
            prefix = PRE_SHA256;
            hash = Sha256.hash(tbs);
        } else if (eq(sigAlgOid, OID_SHA384_RSA)) {
            prefix = PRE_SHA384;
            hash = Sha384.hash(tbs);
        } else {
            return false;
        }
        int k = issuer.modulus.length;
        int tLen = prefix.length + hash.length;
        // RFC 8017 8.2.2: the signature is exactly k octets, and k must leave
        // room for at least 8 padding bytes.
        if (signature.length != k || k < tLen + 11) {
            return false;
        }
        BigInt n = new BigInt(issuer.modulus);
        BigInt s = new BigInt(signature);
        // "signature representative out of range": without this, BigInt.modPow
        // would silently reduce s mod n and accept s + n as well as s.
        if (s.compareTo(n) >= 0) {
            return false;
        }
        byte[] got = s.modPow(new BigInt(issuer.pubExp), n).toBytes(k);

        byte[] want = new byte[k];
        want[0] = 0x00;
        want[1] = 0x01;
        int psEnd = k - tLen - 1;
        for (int i = 2; i < psEnd; i++) {
            want[i] = (byte) 0xff;
        }
        want[psEnd] = 0x00;
        System.arraycopy(prefix, 0, want, psEnd + 1, prefix.length);
        System.arraycopy(hash, 0, want, psEnd + 1 + prefix.length, hash.length);
        return eq(got, want);
    }

    // ---- hostname matching -------------------------------------------------

    /**
     * RFC 6125 style match of host against the leaf's names: the dNSName SANs
     * when a subjectAltName extension is present, otherwise the subject CN. A
     * certificate for one host must not be usable for another just because its
     * CN says so.
     *
     * RFC 6125 6.4.4: a PRESENT subjectAltName is authoritative and the CN
     * must then be ignored - even when the extension carries no dNSName at
     * all. Keying that on sanDns being non-empty instead (which is the easy
     * mistake) would mean a leaf whose SAN holds only an iPAddress falls
     * through to a CN of "api.github.com" and matches. No CA under the pinned
     * root issues such a certificate today, so this is hardening; sanPresent
     * is what makes it hold whatever the SAN contains.
     */
    public static boolean hostMatches(String host, X509 leaf) {
        if (host == null || leaf == null) {
            return false;
        }
        String h = normalize(host);
        if (h.length() == 0) {
            return false;
        }
        if (leaf.sanPresent) {
            if (leaf.sanDns == null) {
                return false;
            }
            for (int i = 0; i < leaf.sanDns.length; i++) {
                if (nameMatches(h, leaf.sanDns[i])) {
                    return true;
                }
            }
            return false;
        }
        return nameMatches(h, leaf.subjectCN);
    }

    /**
     * One presented name against an already-normalized host. A leading "*."
     * matches exactly one label: "*.github.com" covers api.github.com but not
     * a.b.github.com and not bare github.com. Partial wildcards ("w*.a.com"),
     * wildcards outside the leftmost label, and wildcards over a two-label
     * name ("*.com", which would cover every .com) are all refused.
     */
    private static boolean nameMatches(String host, String presented) {
        if (presented == null) {
            return false;
        }
        String p = normalize(presented);
        if (p.length() == 0) {
            return false;
        }
        if (p.indexOf('*') < 0) {
            return host.equals(p);
        }
        if (p.charAt(0) != '*' || p.length() < 3 || p.charAt(1) != '.') {
            return false;
        }
        String rest = p.substring(2);
        if (rest.indexOf('*') >= 0 || rest.indexOf('.') < 0) {
            return false;
        }
        int dot = host.indexOf('.');
        if (dot <= 0) {
            return false;
        }
        return host.substring(dot + 1).equals(rest);
    }

    /**
     * Lowercases ASCII only and drops one trailing root dot. String.toLowerCase
     * is deliberately avoided: it is locale-sensitive, and in a Turkish locale
     * 'I' does not map to 'i', which would silently change which certificate
     * matches which host.
     */
    private static String normalize(String s) {
        int n = s.length();
        if (n > 0 && s.charAt(n - 1) == '.') {
            n--;
        }
        StringBuffer sb = new StringBuffer(n);
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    // ---- path validation ---------------------------------------------------

    /**
     * The gate. derChain is the peer's Certificate list, leaf first, exactly
     * as TLS sends it; pinnedRootDer is the bundled trust anchor; now is epoch
     * milliseconds, or <= 0 when the device clock is unset.
     *
     * Returns true only if every check in the class comment passes. Any
     * TlsException from parsing a hostile certificate is a failed
     * verification, not an error the caller has to handle - fail closed.
     */
    public static boolean verifyChain(byte[][] derChain, byte[] pinnedRootDer,
            String host, long now) {
        return verifyChain(derChain, pinnedRootDer, host, now, null);
    }

    /**
     * As above, but reporting through clockSkippedOut[0] whether the validity
     * windows were checked at all: true means `now` was <= 0, i.e. the device
     * clock is unset and the dates were SKIPPED. Signature and pinning checks
     * are never skipped, so a chain accepted with the flag set is still
     * authenticated - it merely might be expired or not yet valid, which a
     * caller that wants to warn the user has to ask for. The value is only
     * meaningful when this method returned true, and clockSkippedOut may be
     * null (or empty) when the caller does not care.
     *
     * An out-parameter rather than the static field this used to be: a static
     * was only ever correct because one handshake ran at a time, and that
     * assumption already wore thin once Settings' connection test started
     * spawning its own thread beside Sync's worker. Nothing consults it yet -
     * TlsClient calls the four-argument form - so this is a hook, deliberately
     * left in place rather than deleted, for the day the UI surfaces "the
     * certificate could not be date-checked because the phone clock is unset".
     */
    public static boolean verifyChain(byte[][] derChain, byte[] pinnedRootDer,
            String host, long now, boolean[] clockSkippedOut) {
        boolean clockSkipped = now <= 0;
        if (clockSkippedOut != null && clockSkippedOut.length > 0) {
            clockSkippedOut[0] = clockSkipped;
        }
        if (derChain == null || derChain.length == 0 || derChain.length > MAX_CHAIN
                || pinnedRootDer == null) {
            return false;
        }
        try {
            X509[] c = new X509[derChain.length];
            for (int i = 0; i < c.length; i++) {
                c[i] = parse(derChain[i]);
            }
            X509 root = parse(pinnedRootDer);
            if (!hostMatches(host, c[0])) {
                return false;
            }
            if (!clockSkipped) {
                for (int i = 0; i < c.length; i++) {
                    if (now < c[i].notBefore || now > c[i].notAfter) {
                        return false;
                    }
                }
                if (now < root.notBefore || now > root.notAfter) {
                    return false;
                }
            }
            // Each certificate signed by the next. i is also the number of
            // intermediates that would sit below c[i + 1] in the path, which
            // is exactly what pathLenConstraint bounds.
            for (int i = 0; i + 1 < c.length; i++) {
                if (!issuerOk(c[i + 1], i) || !c[i].verifiedBy(c[i + 1])) {
                    return false;
                }
            }
            // A peer that helpfully includes the root itself is fine: the
            // anchor is trusted because it is the pinned bytes, not because
            // its self-signature checks out (nothing verifies a self-signature
            // here - doing so would prove only that it signed itself).
            if (eq(derChain[c.length - 1], pinnedRootDer)) {
                return true;
            }
            return issuerOk(root, c.length - 1)
                    && c[c.length - 1].verifiedBy(root);
        } catch (TlsException e) {
            return false;
        }
    }

    /** A certificate is usable as an issuer only if it says it is a CA, is
     *  allowed to sign certificates, and its pathLenConstraint covers the
     *  `below` intermediates already beneath it. */
    private static boolean issuerOk(X509 ca, int below) {
        return ca.isCa && ca.keyCertSign && (ca.pathLen < 0 || ca.pathLen >= below);
    }

    /** Full-length array equality; scans every byte even after a mismatch so
     *  the cost does not depend on where the first difference is. */
    private static boolean eq(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            diff |= a[i] ^ b[i];
        }
        return diff == 0;
    }
}
