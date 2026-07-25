import nok.core.AesCbc;

import java.util.Random;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Desktop tests for nok.core.AesCbc (AES-128 block encrypt/decrypt + CBC mode).
 *
 * Run by test.sh as a plain main(), compiled by the repo-pinned tools/jdk8 javac at
 * -source 1.3 alongside nok/core itself, so the class under test is held to the phone
 * dialect. Failure is a thrown RuntimeException, which exits non-zero and trips
 * `set -e` in test.sh, so the first bad vector stops the run instead of scrolling past.
 *
 * The test itself runs on the desktop JDK and is therefore allowed the two things the
 * phone code can never have: javax.crypto and java.util.Random. javax.crypto.Cipher
 * with "AES/CBC/NoPadding" is the primary correctness oracle here - the published KATs
 * below only pin two keys and three blocks, which a subtly wrong key schedule or a
 * mis-rotated inverse ShiftRows can still satisfy by accident, whereas 500 random
 * key/IV/length triples cannot. If AesCbc and the oracle disagree, AesCbc is wrong.
 *
 * Vectors:
 *  - FIPS-197 C.1 AES-128 single block, both directions
 *  - NIST SP 800-38A F.2.1 (CBC-AES128 encrypt) / F.2.2 (decrypt), first two blocks
 *  - 500-iteration fixed-seed fuzz against javax.crypto, both directions, 16..512 bytes
 *  - ECB block fuzz at nonzero offsets, both directions
 *  - decrypt(encrypt(x)) == x, and rejection of bad key/IV/length arguments
 *
 * The seed is fixed (new Random(7)) so a fuzz failure is replayable byte-for-byte on
 * the next run instead of vanishing.
 */
public class TestAesCbc {

    // Assertion counter, shared by every suite and never reset; each suite prints
    // (n - start), so a block that stops running shows up as a shrunken count rather
    // than as a silent pass.
    static int n = 0;

    /**
     * Fail-fast assert. Throwing beats accumulating an error count here because a
     * half-broken cipher makes every later vector meaningless noise.
     */
    static void check(boolean cond, String name) {
        if (!cond) throw new RuntimeException("FAIL: " + name);
        n++;
    }

    /**
     * Array-equality assert that dumps both operands as hex on failure. With a block
     * cipher the position of the first differing byte is most of the diagnosis - a
     * botched final round, a wrong key-schedule word and a mis-chained CBC block each
     * corrupt a different span - and there is no assertion library here to print it.
     */
    static void checkEq(byte[] got, byte[] want, String name) {
        boolean ok = got != null && want != null && got.length == want.length;
        if (ok) {
            for (int i = 0; i < got.length; i++) {
                if (got[i] != want[i]) { ok = false; break; }
            }
        }
        if (!ok) {
            throw new RuntimeException("FAIL: " + name + " got=" + hex(got) + " want=" + hex(want));
        }
        n++;
    }

    /**
     * Parses an even-length hex string into bytes. The vectors are kept as hex string
     * literals rather than byte arrays so they stay character-for-character diffable
     * against the published FIPS-197 / SP 800-38A text.
     */
    static byte[] fromHex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16);
            int lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) throw new RuntimeException("bad hex: " + s);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Bytes to lowercase hex for failure messages. StringBuffer because 1.3 has no StringBuilder. */
    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuffer sb = new StringBuffer(b.length * 2);
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            sb.append(Character.forDigit(v >> 4, 16));
            sb.append(Character.forDigit(v & 15, 16));
        }
        return sb.toString();
    }

    /** Copy of src[off..off+len). */
    static byte[] slice(byte[] src, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(src, off, out, 0, len);
        return out;
    }

    /** The oracle: the platform AES in the exact mode AesCbc claims to implement. */
    static byte[] jca(String mode, int dir, byte[] key, byte[] iv, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance(mode);
        if (iv == null) {
            c.init(dir, new SecretKeySpec(key, "AES"));
        } else {
            c.init(dir, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        }
        return c.doFinal(data);
    }

    // ---- NIST SP 800-38A F.2 common material (CBC-AES128) ----
    // F.2.1 is the encryption example and F.2.2 the decryption one; both use this key,
    // this IV and this plaintext/ciphertext pair, so one set of constants drives both.
    static final String KEY_F2 = "2b7e151628aed2a6abf7158809cf4f3c";
    static final String IV_F2 = "000102030405060708090a0b0c0d0e0f";
    static final String PT_F2 =
        "6bc1bee22e409f96e93d7e117393172a" +
        "ae2d8a571e03ac9c9eb76fac45af8e51";
    static final String CT_F2 =
        "7649abac8119b246cee98e9b12e9197d" +
        "5086cb9b507219ee95db113a917678b2";

    /**
     * Proves the raw block cipher in both directions before anything chains it. After
     * the C.1 known answer come the properties the javadoc promises and CBC leans on:
     * one instance stays valid across calls (the key schedule is written in the
     * constructor and only read afterwards), independent in/out offsets work, and
     * in == out at the same offset is safe because both block methods load all sixteen
     * input bytes into locals before writing any output - which is exactly how the CBC
     * encrypt loop uses them, encrypting its chaining buffer in place.
     *
     * The rejected key lengths pin AES-128-only: 32 bytes must NOT silently work, or a
     * caller could hand this class an AES-256 key and get a cipher that reads four words
     * of key and ignores the rest.
     */
    static void testBlockFips197() {
        int start = n;
        // FIPS-197 Appendix C.1: AES-128 example vector
        byte[] key = fromHex("000102030405060708090a0b0c0d0e0f");
        byte[] pt = fromHex("00112233445566778899aabbccddeeff");
        byte[] want = fromHex("69c4e0d86a7b0430d8cdb78070b4c55a");

        AesCbc aes = new AesCbc(key);
        byte[] ct = new byte[16];
        aes.encryptBlock(pt, 0, ct, 0);
        checkEq(ct, want, "FIPS-197 C.1 block encrypt");

        byte[] back = new byte[16];
        aes.decryptBlock(want, 0, back, 0);
        checkEq(back, pt, "FIPS-197 C.1 block decrypt");

        // same instance is reusable in both directions (key schedule not consumed)
        aes.encryptBlock(pt, 0, ct, 0);
        checkEq(ct, want, "FIPS-197 C.1 block encrypt repeat");
        aes.decryptBlock(want, 0, back, 0);
        checkEq(back, pt, "FIPS-197 C.1 block decrypt repeat");

        // offsets: in at 3, out at 5
        byte[] inBuf = new byte[32];
        System.arraycopy(pt, 0, inBuf, 3, 16);
        byte[] outBuf = new byte[32];
        aes.encryptBlock(inBuf, 3, outBuf, 5);
        checkEq(slice(outBuf, 5, 16), want, "block encrypt with offsets");

        byte[] inBuf2 = new byte[32];
        System.arraycopy(want, 0, inBuf2, 11, 16);
        byte[] outBuf2 = new byte[32];
        aes.decryptBlock(inBuf2, 11, outBuf2, 1);
        checkEq(slice(outBuf2, 1, 16), pt, "block decrypt with offsets");

        // in-place: in == out, same offset
        byte[] buf = slice(pt, 0, 16);
        aes.encryptBlock(buf, 0, buf, 0);
        checkEq(buf, want, "block encrypt in-place");
        aes.decryptBlock(buf, 0, buf, 0);
        checkEq(buf, pt, "block decrypt in-place");

        System.out.println("block suite: " + (n - start) + " pass");
    }

    /**
     * The CBC vector the plan mandates, asserted whole and then block by block so a
     * failure names the chaining step that broke rather than reporting "32 bytes
     * differ". Block 2 is the one that matters: block 1 alone only proves the IV is
     * XORed in, while block 2 is the first that has to feed the previous CIPHERTEXT
     * forward - a decrypt that chained the previous plaintext instead would still pass
     * block 1.
     *
     * The last two assertions pin the "IV is not prepended" and "inputs are pure inputs"
     * halves of the contract: the record layer (Task 10) writes the explicit IV into the
     * record header itself and would not otherwise notice a method that prepended it,
     * and it reuses its plaintext buffer after the call.
     */
    static void testCbcNist() {
        int start = n;
        byte[] key = fromHex(KEY_F2);
        byte[] iv = fromHex(IV_F2);
        byte[] pt = fromHex(PT_F2);
        byte[] ct = fromHex(CT_F2);

        AesCbc aes = new AesCbc(key);

        byte[] got = aes.encrypt(iv, pt);
        check(got.length == pt.length, "CBC encrypt does not prepend the IV");
        checkEq(got, ct, "SP800-38A F.2.1 encrypt (2 blocks)");
        checkEq(slice(got, 0, 16), slice(ct, 0, 16), "SP800-38A F.2.1 block 1");
        checkEq(slice(got, 16, 16), slice(ct, 16, 16), "SP800-38A F.2.1 block 2");

        byte[] back = aes.decrypt(iv, ct);
        checkEq(back, pt, "SP800-38A F.2.2 decrypt (2 blocks)");
        checkEq(slice(back, 0, 16), slice(pt, 0, 16), "SP800-38A F.2.2 block 1");
        checkEq(slice(back, 16, 16), slice(pt, 16, 16), "SP800-38A F.2.2 block 2");

        // inputs must survive both calls untouched
        checkEq(iv, fromHex(IV_F2), "CBC leaves iv16 untouched");
        checkEq(pt, fromHex(PT_F2), "CBC encrypt leaves plaintext untouched");
        checkEq(ct, fromHex(CT_F2), "CBC decrypt leaves ciphertext untouched");

        System.out.println("cbc-nist suite: " + (n - start) + " pass");
    }

    /**
     * 500 random (key, IV, length) triples checked against javax.crypto in both
     * directions. This is what actually establishes correctness: the KATs above exercise
     * two keys, and a key schedule that is right for those two rcon chains but wrong at,
     * say, the 0x1b/0x36 rounds only shows up under random keys. Lengths are 1..32
     * blocks so the chaining loop runs long enough for a drifting "previous block" to
     * diverge visibly.
     */
    static void testFuzzCbcVsJca() throws Exception {
        int start = n;
        Random r = new Random(7);
        for (int it = 0; it < 500; it++) {
            byte[] key = new byte[16];
            byte[] iv = new byte[16];
            r.nextBytes(key);
            r.nextBytes(iv);
            byte[] pt = new byte[16 * (1 + r.nextInt(32))];
            r.nextBytes(pt);

            AesCbc aes = new AesCbc(key);
            byte[] mine = aes.encrypt(iv, pt);
            byte[] want = jca("AES/CBC/NoPadding", Cipher.ENCRYPT_MODE, key, iv, pt);
            checkEq(mine, want, "fuzz encrypt it=" + it + " len=" + pt.length
                    + " key=" + hex(key) + " iv=" + hex(iv));

            byte[] back = aes.decrypt(iv, want);
            checkEq(back, pt, "fuzz decrypt it=" + it + " len=" + pt.length
                    + " key=" + hex(key) + " iv=" + hex(iv));

            // decrypt of an unrelated ciphertext must also match the oracle, not just
            // undo our own encrypt: a pair of mutually-inverse-but-wrong ciphers would
            // pass a pure round trip.
            byte[] rnd = new byte[pt.length];
            r.nextBytes(rnd);
            byte[] mineDec = aes.decrypt(iv, rnd);
            byte[] wantDec = jca("AES/CBC/NoPadding", Cipher.DECRYPT_MODE, key, iv, rnd);
            checkEq(mineDec, wantDec, "fuzz raw decrypt it=" + it + " len=" + rnd.length
                    + " key=" + hex(key) + " iv=" + hex(iv));
        }
        System.out.println("fuzz-cbc suite: " + (n - start) + " pass");
    }

    /**
     * Same oracle at the block level, with in/out offsets inside a larger buffer, so a
     * bug that only shows up when the block methods are called directly (the record
     * layer does this for the padding check) is not hidden behind CBC's own copying.
     * The guard bytes catch a block method that writes outside its sixteen output bytes.
     */
    static void testFuzzBlockVsJca() throws Exception {
        int start = n;
        Random r = new Random(11);
        for (int it = 0; it < 200; it++) {
            byte[] key = new byte[16];
            byte[] blk = new byte[16];
            r.nextBytes(key);
            r.nextBytes(blk);

            AesCbc aes = new AesCbc(key);
            byte[] want = jca("AES/ECB/NoPadding", Cipher.ENCRYPT_MODE, key, null, blk);

            byte[] inBuf = new byte[40];
            byte[] outBuf = new byte[40];
            System.arraycopy(blk, 0, inBuf, 7, 16);
            aes.encryptBlock(inBuf, 7, outBuf, 13);
            checkEq(slice(outBuf, 13, 16), want, "fuzz block encrypt it=" + it + " key=" + hex(key));
            check(outBuf[12] == 0 && outBuf[29] == 0, "block encrypt stays inside 16 bytes it=" + it);

            byte[] inBuf2 = new byte[40];
            byte[] outBuf2 = new byte[40];
            System.arraycopy(want, 0, inBuf2, 5, 16);
            aes.decryptBlock(inBuf2, 5, outBuf2, 21);
            checkEq(slice(outBuf2, 21, 16), blk, "fuzz block decrypt it=" + it + " key=" + hex(key));
            check(outBuf2[20] == 0 && outBuf2[37] == 0, "block decrypt stays inside 16 bytes it=" + it);

            // decrypt of a random block (not one of our own ciphertexts) vs the oracle
            byte[] rnd = new byte[16];
            r.nextBytes(rnd);
            byte[] mineDec = new byte[16];
            aes.decryptBlock(rnd, 0, mineDec, 0);
            checkEq(mineDec, jca("AES/ECB/NoPadding", Cipher.DECRYPT_MODE, key, null, rnd),
                    "fuzz raw block decrypt it=" + it + " key=" + hex(key));
        }
        System.out.println("fuzz-block suite: " + (n - start) + " pass");
    }

    /**
     * Involution across the block-count boundaries the record layer will actually hit,
     * plus the empty input a zero-length record would produce. The "changed" assertion
     * is what makes the round trip mean anything - an encrypt() that returned its input
     * unmodified would satisfy "decrypt undoes encrypt" perfectly while encrypting
     * nothing at all.
     */
    static void testRoundTrip() {
        int start = n;
        byte[] key = fromHex("000102030405060708090a0b0c0d0e0f");
        byte[] iv = fromHex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff");
        AesCbc aes = new AesCbc(key);
        Random r = new Random(13);

        int[] lens = {0, 16, 32, 48, 160, 1024, 4096};
        for (int i = 0; i < lens.length; i++) {
            byte[] pt = new byte[lens[i]];
            r.nextBytes(pt);
            byte[] orig = slice(pt, 0, pt.length);
            byte[] ct = aes.encrypt(iv, pt);
            check(ct.length == pt.length, "round trip length preserved len=" + lens[i]);
            if (lens[i] > 0) {
                boolean changed = false;
                for (int j = 0; j < ct.length; j++) {
                    if (ct[j] != orig[j]) { changed = true; break; }
                }
                check(changed, "encrypt changed data len=" + lens[i]);
            }
            checkEq(aes.decrypt(iv, ct), orig, "round trip len=" + lens[i]);
        }

        // identical plaintext blocks must produce different ciphertext blocks: that is
        // the whole point of chaining, and an ECB-by-accident bug shows up here.
        byte[] same = new byte[32];
        byte[] ct2 = aes.encrypt(iv, same);
        boolean differ = false;
        for (int i = 0; i < 16; i++) {
            if (ct2[i] != ct2[16 + i]) { differ = true; break; }
        }
        check(differ, "equal plaintext blocks chain to different ciphertext blocks");

        // a different IV must change every block of the output
        byte[] iv2 = fromHex("00000000000000000000000000000000");
        byte[] ct3 = aes.encrypt(iv2, same);
        boolean ivMatters = false;
        for (int i = 0; i < ct2.length; i++) {
            if (ct2[i] != ct3[i]) { ivMatters = true; break; }
        }
        check(ivMatters, "IV changes the ciphertext");

        System.out.println("roundtrip suite: " + (n - start) + " pass");
    }

    /**
     * Argument rejection. A silently truncated or zero-padded short final block is the
     * classic way a hand-rolled CBC corrupts data instead of failing, and the TLS record
     * layer only ever hands whole blocks in - so anything else is a caller bug that must
     * surface immediately rather than produce a plausible-looking wrong record.
     */
    static void testRejects() {
        int start = n;
        byte[] key = fromHex(KEY_F2);
        byte[] iv = fromHex(IV_F2);
        AesCbc aes = new AesCbc(key);

        int[] badKeyLens = {0, 15, 17, 24, 32};
        for (int i = 0; i < badKeyLens.length; i++) {
            boolean threw = false;
            try {
                new AesCbc(new byte[badKeyLens[i]]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "key length " + badKeyLens[i] + " rejected");
        }

        boolean threw = false;
        try {
            new AesCbc(null);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "null key rejected");

        int[] badLens = {1, 15, 17, 31, 33};
        for (int i = 0; i < badLens.length; i++) {
            threw = false;
            try {
                aes.encrypt(iv, new byte[badLens[i]]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "encrypt length " + badLens[i] + " rejected");

            threw = false;
            try {
                aes.decrypt(iv, new byte[badLens[i]]);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "decrypt length " + badLens[i] + " rejected");
        }

        threw = false;
        try {
            aes.encrypt(new byte[8], new byte[16]);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "short IV rejected by encrypt");

        threw = false;
        try {
            aes.decrypt(new byte[17], new byte[16]);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "long IV rejected by decrypt");

        System.out.println("reject suite: " + (n - start) + " pass");
    }

    /**
     * Ordered cheapest and most fundamental first: if the block cipher is wrong, every
     * CBC failure below it is a false lead, so the block suite has to run and pass
     * before anything that chains blocks together.
     */
    public static void main(String[] args) throws Exception {
        testBlockFips197();
        testCbcNist();
        testFuzzBlockVsJca();
        testFuzzCbcVsJca();
        testRoundTrip();
        testRejects();
        System.out.println("ALL PASS " + n);
    }
}
