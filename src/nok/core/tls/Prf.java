package nok.core.tls;

import nok.core.Hmac;

/**
 * The TLS 1.2 pseudo-random function (RFC 5246 section 5). TLS 1.2 dropped the
 * TLS 1.0/1.1 MD5-xor-SHA1 split PRF entirely in favor of a single PRF built on
 * one hash, and pinned that hash to SHA-256 for every cipher suite that does
 * not itself specify a different one -- which includes the one suite this
 * client speaks, TLS_RSA_WITH_AES_128_CBC_SHA. So PRF(secret,label,seed) here
 * is simply P_SHA256(secret, label||seed); there is no suite-negotiated hash
 * to plumb through.
 *
 * P_hash is HMAC used as a stream cipher over a chained "A" value:
 *   A(0) = seed
 *   A(i) = HMAC(secret, A(i-1))
 *   P_hash(secret, seed) = HMAC(secret, A(1)||seed) || HMAC(secret, A(2)||seed) || ...
 * concatenated until there are at least outLen bytes, then truncated. Every
 * TLS handshake value this client needs -- the master secret, the key_block,
 * and both Finished verify_data values -- is just this function called with a
 * different label/seed/outLen (TlsClient, Task 11).
 *
 * label is passed as a String and converted to its raw ASCII bytes here (TLS
 * labels are ASCII literals like "master secret") with NO trailing NUL --
 * unlike a C string, the label contributes only its own bytes to the input.
 */
public final class Prf {

    private Prf() {
    }

    /** PRF(secret, label, seed) truncated/extended to exactly outLen bytes. */
    public static byte[] prf(byte[] secret, String label, byte[] seed, int outLen) {
        byte[] lbl = ascii(label);
        byte[] seedFull = new byte[lbl.length + seed.length];
        System.arraycopy(lbl, 0, seedFull, 0, lbl.length);
        System.arraycopy(seed, 0, seedFull, lbl.length, seed.length);
        return pHashSha256(secret, seedFull, outLen);
    }

    /**
     * P_hash with HMAC-SHA256. a starts as A(0)=s and is replaced by A(i) each
     * iteration; each block HMAC(secret, A(i)||s) is copied into out until
     * outLen bytes are filled, with the final block truncated as needed. Every
     * HMAC call goes through Hmac.sha256, so this class adds no cryptographic
     * primitive of its own -- it only sequences an existing one.
     */
    private static byte[] pHashSha256(byte[] secret, byte[] s, int outLen) {
        byte[] out = new byte[outLen];
        int filled = 0;
        byte[] a = s;
        while (filled < outLen) {
            a = Hmac.sha256(secret, a);
            byte[] aAndS = new byte[a.length + s.length];
            System.arraycopy(a, 0, aAndS, 0, a.length);
            System.arraycopy(s, 0, aAndS, a.length, s.length);
            byte[] block = Hmac.sha256(secret, aAndS);
            int n = block.length;
            if (filled + n > outLen) {
                n = outLen - filled;
            }
            System.arraycopy(block, 0, out, filled, n);
            filled += n;
        }
        return out;
    }

    /**
     * Raw ASCII bytes of a label literal, no trailing NUL. Every caller passes
     * a fixed ASCII string constant (e.g. "master secret"), so the truncating
     * cast is exact -- there is no need for CLDC's absent String.getBytes(cs).
     */
    private static byte[] ascii(String label) {
        byte[] b = new byte[label.length()];
        for (int i = 0; i < label.length(); i++) {
            b[i] = (byte) label.charAt(i);
        }
        return b;
    }
}
