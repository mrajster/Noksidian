# Native TLS 1.2 Client Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give Noksidian a built-in TLS 1.2 client so a stock Nokia E71 can talk directly to `https://api.github.com`, with automatic fallback to the existing LAN bridge when the direct handshake fails.

**Architecture:** A hand-rolled TLS 1.2 client for exactly one cipher suite — `TLS_RSA_WITH_AES_128_CBC_SHA` (0x00,0x2F) — built on new hand-rolled crypto primitives (big-integer modular exponentiation, SHA-1, HMAC-SHA1, AES-128-CBC, the TLS PRF) plus the AES/SHA-256/HMAC-SHA256 the app already ships. It runs over a raw `socket://api.github.com:443` `SocketConnection`, verifies the server certificate chain up to a JAR-bundled pinned root, and exposes byte streams that the existing HTTP request framing writes to and reads from. Sync tries the direct client first and falls back to the configured bridge URL on any TLS failure, so nothing a user relies on can break.

**Tech Stack:** Java 1.3 source, CLDC 1.1 / MIDP 2.0 (`javax.microedition.io.SocketConnection`), no external libraries. Desktop tests run on the vendored JDK 8 via `./test.sh`; the device build is `./build.sh`.

## Global Constraints

- **Language:** Java 1.3 source / CLDC 1.1 API only. NO generics, for-each, autoboxing, varargs, enums, annotations, static imports, `StringBuilder` (use `StringBuffer`), `java.util` collections beyond `Vector`/`Stack`/`Hashtable`/`Enumeration`, `String.split`/`replaceAll`/`matches`/regex, `java.text`, exception chaining, `Character.codePointAt`/`isWhitespace`, **`java.math.BigInteger`** (does not exist on CLDC — this is the whole reason Task 1 exists). `System.arraycopy`, `Math.min/max/abs` DO exist.
- **`nok.core.*` must not import `javax.*`** (enforced by `test.sh` compiling core against the desktop JDK). All new pure-crypto classes go in `nok.core` or a new `nok.core.tls`; anything importing `javax.microedition.io` (the socket) goes in a `javax`-permitted package (`nok.sys`).
- **Tests run on desktop JDK 8**, so tests MAY use `java.math.BigInteger`, `javax.crypto`, `java.security.MessageDigest` as ORACLES to check the hand-rolled code — this is the primary correctness strategy. Each suite is a class with `main()` that throws `RuntimeException` on any failed assertion and prints `ALL PASS <n>` (n = assertion count) at the end. Add each new suite to the explicit for-loop in `test.sh`. Mirror `test/TestSha.java` and `test/TestAes.java` for structure.
- **Source files ASCII-only.** Every method under ~150 lines. Package root `src/`.
- **Build:** `./build.sh` (JDK 8, `-source/-target 1.3`, ProGuard `-microedition` preverify, bootclasspath = CLDC+MIDP+JSR-75 stubs). `./test.sh` compiles only `nok.core.*` + `test/*` against the desktop JDK and runs the suites.
- **Match the codebase style:** flat final classes, dense comments that state constraints and reasons (see `src/nok/core/Aes.java`, `Sha256.java`, `Path.java`), no narration comments.
- **Cipher suite is fixed:** `TLS_RSA_WITH_AES_128_CBC_SHA` = bytes `0x00 0x2F`. Protocol version is TLS 1.2 = `0x03 0x03`. Do not implement any other suite or version.
- **Never remove or weaken the bridge.** The direct path is additive and defaults OFF.

---

## File Structure

- `src/nok/core/BigInt.java` — unsigned big-endian arbitrary-precision integer: compare, add, sub, shiftLeft, multiply, mod, modPow (small public exponent). (Task 1)
- `src/nok/core/Sha1.java` — SHA-1 digest, mirrors `Sha256.java`. (Task 2)
- `src/nok/core/Hmac.java` — MODIFY: add `sha1(key,msg)` beside the existing `sha256`. (Task 3)
- `src/nok/core/AesCbc.java` — AES-128 key schedule + block encrypt/decrypt + CBC wrap. (Task 4)
- `src/nok/core/tls/Prf.java` — TLS 1.2 PRF (P_SHA256). (Task 5)
- `src/nok/core/Entropy.java` — entropy pool (timing jitter + fed events) with HMAC-SHA256 extraction. (Task 6)
- `src/nok/core/tls/Asn1.java` — minimal DER reader (tag/length/value walking). (Task 7)
- `src/nok/core/tls/X509.java` — parse one certificate; PKCS#1 v1.5 RSA-SHA256 signature verify; wildcard hostname match; chain verify to a pinned root. (Task 8)
- `res/tls/usertrust-rsa-root.der` — bundled pinned root certificate (asset). (Task 9)
- `src/nok/core/tls/TlsRecord.java` — record layer: framing, CBC encrypt/decrypt, MAC-then-encrypt, sequence numbers, padding. (Task 10)
- `src/nok/core/tls/TlsClient.java` — handshake state machine + app-data read/write over an in/out stream pair. (Task 11)
- `src/nok/sys/TlsSocket.java` — opens `socket://host:443` (SocketConnection), drives `TlsClient`, exposes plaintext `InputStream`/`OutputStream`. (Task 12)
- `src/nok/sys/Http.java` — MODIFY: when direct-TLS is enabled and the URL is `https://`, transport over `TlsSocket` instead of `Connector.open`. (Task 13)
- `src/nok/sync/Sync.java` / `GitHub.java` — MODIFY: try direct, fall back to configured bridge on `TlsException`. (Task 13)
- `src/nok/ui/Settings.java` — MODIFY: add the "Direct GitHub (beta)" toggle. (Task 13)
- Tests: one `test/Test*.java` per core task; docs in Task 14.

Tasks 1–8 are pure `nok.core` and fully desktop-testable against oracles — the safe, high-confidence core. Tasks 9–13 are wire-format and integration. Task 0 is a human device gate that MUST pass first.

---

## Task 0: Device gate — unsigned socket to port 443

**This is a HUMAN checkpoint. Do not start Task 1 until the user confirms it passed.** The entire feature is dead on a stock phone if an unsigned MIDlet cannot open a socket to :443. Research says it should prompt (not block), but only a device test is authoritative.

**Files:**
- Create: `tools/socket-probe/Probe.java` (a throwaway standalone MIDlet, NOT part of the app)
- Create: `tools/socket-probe/build.sh` (copy `build.sh`'s javac+ProGuard+jar pipeline, single class)

- [ ] **Step 1: Write the probe MIDlet**

```java
import javax.microedition.midlet.MIDlet;
import javax.microedition.lcdui.*;
import javax.microedition.io.*;
import java.io.*;

public class Probe extends MIDlet {
    public void startApp() {
        Form f = new Form("Socket probe");
        Display.getDisplay(this).setCurrent(f);
        try {
            SocketConnection sc = (SocketConnection)
                Connector.open("socket://api.github.com:443");
            OutputStream os = sc.openOutputStream();
            os.write(new byte[]{0}); // one byte, just to force the connect
            InputStream is = sc.openInputStream();
            f.append("OPENED :443 OK (prompt appeared? note it)");
            os.close(); is.close(); sc.close();
        } catch (Throwable t) {
            f.append("FAILED: " + t.toString());
        }
    }
    public void pauseApp() {}
    public void destroyApp(boolean u) {}
}
```

- [ ] **Step 2: Build it** — adapt `build.sh` for this one class; produce a `.jar`+`.jad`.
- [ ] **Step 3: HUMAN — install on the E71 and run.** Record: (a) did a permission prompt appear, (b) does it say OPENED or FAILED, (c) the exact FAILED text if any.
- [ ] **Step 4: Gate decision.** OPENED (even after a prompt) => proceed. FAILED with a security/permission exception => STOP; the direct path is not viable on this device and the rest of this plan should not be built. Report to the user either way.

---

## Task 1: BigInt — big-integer modular exponentiation

**Files:**
- Create: `src/nok/core/BigInt.java`
- Test: `test/TestBigInt.java`

**Interfaces:**
- Produces:
  - `public BigInt(byte[] beUnsigned)` — construct from big-endian unsigned bytes.
  - `public byte[] toBytes(int len)` — big-endian, left-zero-padded/truncated to `len` bytes.
  - `public BigInt multiply(BigInt o)`
  - `public BigInt mod(BigInt m)`
  - `public BigInt modPow(BigInt exp, BigInt m)` — square-and-multiply; correctness must hold for a full-size (17-bit) exponent and a 512-byte (4096-bit) modulus.
  - `public int compareTo(BigInt o)` (-1/0/1), `public boolean equals(Object o)`
- Consumes: nothing.

**Approach (state this in comments):** store magnitude as an `int[]` of base-2^32 limbs, little-endian limb order, no sign (all values non-negative). `multiply` = schoolbook O(n·m) into a `long` accumulator. `mod` = binary long division (shift-and-subtract, bit by bit) — slow but simple and hard to get wrong; correctness matters far more than speed here. `modPow` = left-to-right square-and-multiply, reducing with `mod` after every multiply. No Montgomery, no Barrett — keep it obviously correct.

**Test strategy — oracle against `java.math.BigInteger`** (available in desktop tests):

- [ ] **Step 1: Write failing tests** in `test/TestBigInt.java`:

```java
import java.math.BigInteger;
import java.util.Random;
public class TestBigInt {
    static int n = 0;
    static void eq(BigInteger j, nok.core.BigInt b, int len) {
        byte[] want = toFixed(j, len);
        byte[] got = b.toBytes(len);
        for (int i = 0; i < len; i++)
            if (want[i] != got[i]) throw new RuntimeException("mismatch");
        n++;
    }
    static byte[] toFixed(BigInteger j, int len) { /* strip sign byte, left-pad to len */ ... }
    public static void main(String[] a) {
        Random r = new Random(42);
        // small known-answer: 4^13 mod 497 = 445
        // random fuzz: 2000 iterations of multiply and modPow vs BigInteger
        for (int i = 0; i < 2000; i++) {
            BigInteger x = new BigInteger(1 + r.nextInt(2048), r);
            BigInteger m = new BigInteger(2 + r.nextInt(2048), r).add(BigInteger.ONE);
            BigInteger e = BigInteger.valueOf(65537);
            // compare x.multiply(m), x.mod(m), x.modPow(e,m) against BigInt
        }
        System.out.println("ALL PASS " + n);
    }
}
```

- [ ] **Step 2: Run, verify FAIL** — `./test.sh` fails to compile (BigInt missing). Add `TestBigInt` to the `test.sh` for-loop.
- [ ] **Step 3: Implement `BigInt`** per the approach above.
- [ ] **Step 4: Run, verify `ALL PASS`** for TestBigInt and the whole suite via `./test.sh`.
- [ ] **Step 5: Verify device build** — `./build.sh` OK.
- [ ] **Step 6: Commit** — `git commit -m "tls: BigInt modular exponentiation (no java.math.BigInteger on CLDC)"`

---

## Task 2: SHA-1

**Files:**
- Create: `src/nok/core/Sha1.java` (mirror `src/nok/core/Sha256.java`'s class shape exactly — same `update`/`digest`/`static hash` API, 64-byte blocks, big-endian length, but the SHA-1 compression function and a 20-byte output).
- Test: `test/TestSha1.java`

**Interfaces:**
- Produces: `public Sha1()`, `public void update(byte[] d, int off, int len)`, `public byte[] digest()` (20 bytes), `public static byte[] hash(byte[] data)`.

**Known-answer vectors (FIPS 180):**
- `SHA1("")` = `da39a3ee5e6b4b0d3255bfef95601890afd80709`
- `SHA1("abc")` = `a9993e364706816aba3e25717850c26c9cd0d89d`
- `SHA1("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")` = `84983e441c3bd26ebaae4aa1f95129e5e54670f1`

- [ ] **Step 1:** Write `test/TestSha1.java` asserting the three vectors above (hex-compare `Sha1.hash(bytes)`), plus a fuzz oracle against `java.security.MessageDigest.getInstance("SHA-1")` for 500 random inputs. Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `Sha1` (copy `Sha256.java`, swap in the SHA-1 round: 80-word schedule `w[i]=rotl(w[i-3]^w[i-8]^w[i-14]^w[i-16],1)`, five 32-bit state words `h0..h4` init `67452301 efcdab89 98badcfe 10325476 c3d2e1f0`, four round constants `5a827999 6ed9eba1 8f1bbcdc ca62c1d6`).
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: SHA-1 (record MAC dependency)"`

---

## Task 3: HMAC-SHA1

**Files:**
- Modify: `src/nok/core/Hmac.java` (add `sha1` beside `sha256`)
- Test: `test/TestHmacSha1.java`

**Interfaces:**
- Consumes: `Sha1` (Task 2).
- Produces: `public static byte[] sha1(byte[] key, byte[] msg)` — standard HMAC (block size 64, ipad 0x36 / opad 0x5c), 20-byte output.

**Known-answer vectors (RFC 2202):**
- key = 20 bytes of `0x0b`, msg = `"Hi There"` => `b617318655057264e28bc0b6fb378c8ef146be00`
- key = `"Jefe"`, msg = `"what do ya want for nothing?"` => `effcdf6ae5eb2fa2d27416d5f184df9c259a7c79`
- key = 20 bytes of `0xaa`, msg = 50 bytes of `0xdd` => `125d7342b9ac11cd91a39af48aa17b4f63f175d3`

- [ ] **Step 1:** Write `test/TestHmacSha1.java` asserting the three RFC-2202 vectors + a `javax.crypto.Mac.getInstance("HmacSHA1")` fuzz oracle (500 random key/msg). Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `Hmac.sha1` (copy the `sha256` method, swap `Sha256`→`Sha1` and the 32→20 digest length; the block size stays 64).
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: HMAC-SHA1"`

---

## Task 4: AES-128 + CBC (encrypt and decrypt)

**Files:**
- Create: `src/nok/core/AesCbc.java`
- Test: `test/TestAesCbc.java`

**Note:** `src/nok/core/Aes.java` is AES-256-only (32-byte key, 14 rounds) and has no decrypt. Do NOT modify it. Create a fresh `AesCbc` for AES-128 (16-byte key, 10 rounds, 44-word key schedule) with both directions. You may copy `Aes.java`'s `SBOX`/`TE*` tables; you must ADD the inverse S-box and inverse cipher for decryption.

**Interfaces:**
- Produces:
  - `public AesCbc(byte[] key16)` — throws if not 16 bytes.
  - `public byte[] encrypt(byte[] iv16, byte[] plain)` — CBC, plain length must be a multiple of 16, returns ciphertext of same length (IV is NOT prepended here).
  - `public byte[] decrypt(byte[] iv16, byte[] cipher)` — CBC, returns plaintext.
  - `public void encryptBlock(byte[] in,int io,byte[] out,int oo)` / `decryptBlock(...)` — single 16-byte ECB blocks (CBC is built on these).

**Known-answer vectors:**
- Single block (FIPS-197 C.1): key `000102030405060708090a0b0c0d0e0f`, plaintext `00112233445566778899aabbccddeeff` => ciphertext `69c4e0d86a7b0430d8cdb78070b4c55a`; decrypt reverses it.
- CBC (NIST SP800-38A F.2): key `2b7e151628aed2a6abf7158809cf4f3c`, IV `000102030405060708090a0b0c0d0e0f`, plaintext block 1 `6bc1bee22e409f96e93d7e117393172a` => ciphertext block 1 `7649abac8119b246cee98e9b12e9197d`.

- [ ] **Step 1:** Write `test/TestAesCbc.java` asserting both KATs (encrypt AND decrypt directions) + a `javax.crypto.Cipher.getInstance("AES/CBC/NoPadding")` fuzz oracle (500 random 16-byte keys/IVs, multi-block plaintexts, both directions). Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `AesCbc` — AES-128 key schedule (44 words, `rcon` 1..0x36), forward cipher (reuse TE tables), inverse cipher (inverse S-box + TD tables or the plain inverse rounds), CBC chaining (encrypt: XOR prev-cipher/IV into block before encryptBlock; decrypt: decryptBlock then XOR prev-cipher/IV).
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: AES-128-CBC encrypt+decrypt"`

---

## Task 5: TLS 1.2 PRF (P_SHA256)

**Files:**
- Create: `src/nok/core/tls/Prf.java`
- Test: `test/TestPrf.java`

**Interfaces:**
- Consumes: `Hmac.sha256`.
- Produces: `public static byte[] prf(byte[] secret, String label, byte[] seed, int outLen)`.

**Definition (RFC 5246 §5, TLS 1.2 uses P_SHA256 only):**
`PRF(secret, label, seed) = P_hash(secret, label_bytes || seed)` where
`P_hash(secret, s) = HMAC(secret, A(1)||s) || HMAC(secret, A(2)||s) || ...`,
`A(0)=s`, `A(i)=HMAC(secret, A(i-1))`. `label_bytes` = ASCII bytes of `label` (no null). Concatenate output blocks until `outLen` bytes, then truncate.

**Known-answer vector (IETF TLS WG, RFC 5246 PRF-SHA256):**
- secret = `9bbe436ba940f017b17652849a71db35` (16 bytes)
- label = `"test label"`
- seed = `a0ba9f936cda311827a6f796ffd5198c` (16 bytes)
- first 16 bytes of output = `e3 f2 29 ba 72 7b e1 7b 8d 12 26 20 55 7c d4 53`
- (full 100-byte vector is widely published; assert at least the first 16 and total length 100.)

- [ ] **Step 1:** Write `test/TestPrf.java` asserting the vector above. Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `Prf.prf`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: TLS 1.2 PRF (P_SHA256)"`

---

## Task 6: Entropy pool

**Files:**
- Create: `src/nok/core/Entropy.java`
- Test: `test/TestEntropy.java`

**Interfaces:**
- Consumes: `Hmac.sha256`.
- Produces:
  - `public static synchronized void feed(long sample)` — mix one sample (a key event time, `System.currentTimeMillis()`, a nanosecond-ish counter) into the pool.
  - `public static synchronized void stir(int spins)` — run `spins` tight timing-jitter loops, feeding the low bits of a free-running counter each iteration (research: ~1 bit/byte, so use a high spin count, e.g. 4096).
  - `public static synchronized byte[] random(int n)` — return `n` bytes by HMAC-SHA256 extraction: `out = HMAC(pool, counter)` blocks, incrementing a 64-bit counter, and re-absorbing each output back into the pool (forward secrecy of the pool). Never returns all-zero; never returns the same block twice for the same call.

**Design rationale (state in comments):** MIDP has no `SecureRandom`. The premaster secret is the ONLY secret in a static-RSA handshake, so a weak RNG is a total break (documented real-world breaks: Android 2013, Netscape 1996). Mitigations baked in: (1) mix timing jitter + fed UI events, (2) HMAC-based extraction ("hedged"), (3) re-absorb output so state advances. The caller (Task 11) MUST call `stir` and `feed` generously before requesting the premaster.

- [ ] **Step 1:** Write `test/TestEntropy.java`: assert `random(48)` returns 48 bytes; two successive `random(48)` calls differ; output is not all-zero; after `stir(1000)` the pool state changed (two `random` calls straddling a `stir` differ); a fixed-pool extraction matches a hand-computed `HMAC-SHA256(pool, counterBytes)` for one block (make the pool deterministic via a test-only seed hook if needed). Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `Entropy`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: hedged entropy pool for premaster generation"`

---

## Task 7: ASN.1/DER reader

**Files:**
- Create: `src/nok/core/tls/TlsException.java` (`public class TlsException extends java.io.IOException`; construct with a message; NO exception chaining — fold any cause's text into the message. Created here because it is the first `nok.core.tls` file and every later TLS class throws it.)
- Create: `src/nok/core/tls/Asn1.java`
- Test: `test/TestAsn1.java`

**Interfaces:**
- Produces a cursor-style reader over a `byte[]`:
  - `public Asn1(byte[] buf, int off, int len)`
  - `public int tag()` — the next TLV's tag byte (does not advance).
  - `public Asn1 readSeq()` / `readSeqOf(int tag)` — enter a constructed TLV, returns a sub-reader over its contents, advances past it.
  - `public byte[] readValue(int expectedTag)` — return the raw contents bytes of the next TLV, advance.
  - `public byte[] readAny()` — return the full TLV (tag+len+value) of the next element, advance (needed to grab `tbsCertificate` bytes verbatim).
  - `public boolean hasMore()`
  - Static helpers: `public static int len(byte[] b, int off, int[] outContentOff)` — decode short/long-form length.

**Rules to implement:** DER length is short-form (`0x00–0x7f` = the length) or long-form (`0x81 xx`, `0x82 xx xx`, `0x83 xx xx xx` = number of following length bytes then big-endian length). Tags used: SEQUENCE `0x30`, INTEGER `0x02`, BIT STRING `0x03`, OCTET STRING `0x04`, OID `0x06`, UTCTime `0x17`, GeneralizedTime `0x18`, context `[0]`=`0xa0` etc.

- [ ] **Step 1:** Write `test/TestAsn1.java`: hand-encode a small SEQUENCE of two INTEGERs and a long-form (0x82) length case; assert the reader walks them; assert `readAny` returns tag+len+value length-consistent bytes. Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `Asn1`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: minimal DER/ASN.1 reader"`

---

## Task 8: X.509 parse + RSA-SHA256 verify + chain-to-pinned-root

**Files:**
- Create: `src/nok/core/tls/X509.java`
- Test: `test/TestX509.java`

**Interfaces:**
- Consumes: `Asn1`, `BigInt`, `Sha256`, `Sha1`.
- Produces:
  - `public static X509 parse(byte[] der)` — fills fields below; throws `TlsException` (Task 10) on malformed input.
  - fields (public): `byte[] tbs` (raw tbsCertificate TLV), `byte[] sigAlgOid`, `byte[] signature`, `byte[] modulus`, `byte[] pubExp`, `String subjectCN`, `String[] sanDns`, `long notBefore`, `long notAfter`, `byte[] subjectDN`, `byte[] issuerDN`.
  - `public boolean verifiedBy(X509 issuer)` — PKCS#1 v1.5 RSA verify of `this.signature` over `this.tbs` using `issuer`'s pubkey, for `sha256WithRSAEncryption` (and accept `sha1WithRSAEncryption` too). Steps: `m = BigInt(signature).modPow(issuer.pubExp, issuer.modulus)`; check the decoded block is `0x00 0x01 [0xFF...] 0x00 [DigestInfo]`; extract the trailing hash; compare to `Sha256.hash(this.tbs)` (or SHA-1). Return true only on full match.
  - `public static boolean hostMatches(String host, X509 leaf)` — check `host` against `sanDns` (preferred) then `subjectCN`, with left-most `*.` wildcard matching exactly one label (`*.github.com` matches `api.github.com`, not `a.b.github.com`, not bare `github.com`).
  - `public static boolean verifyChain(byte[][] derChain, byte[] pinnedRootDer, String host, long now)` — the top-level gate:
    1. parse chain[0] (leaf) .. chain[k];
    2. `hostMatches(host, leaf)` must be true;
    3. each cert must be `verifiedBy` the next; the last presented cert must be `verifiedBy` the pinned root (parse `pinnedRootDer`), OR equal to it;
    4. `now` within every cert's `[notBefore,notAfter]` — but if `now <= 0` (device clock clearly unset) SKIP the date check and set a flag the caller can surface, rather than hard-fail;
    5. return true only if all pass.

**PKCS#1 v1.5 DigestInfo prefixes (prepend to the raw hash inside the padded block):**
- SHA-256: `30 31 30 0d 06 09 60 86 48 01 65 03 04 02 01 05 00 04 20` + 32-byte hash
- **SHA-384: `30 41 30 0d 06 09 60 86 48 01 65 03 04 02 02 05 00 04 30` + 48-byte hash**
- SHA-1: `30 21 30 09 06 05 2b 0e 03 02 1a 05 00 04 14` + 20-byte hash

**PLAN CORRECTION (2026-07-25, from measuring the live chain — SHA-384 is REQUIRED, not optional).**
The captured chain is signed with MIXED algorithms: the leaf `*.github.com` is
`sha256WithRSAEncryption`, but BOTH intermediates (Sectigo CA DV R36 and Sectigo Root R46) are
`sha384WithRSAEncryption`. Verifying up to the pinned USERTrust root therefore needs SHA-384, so
`src/nok/core/Sha384.java` (SHA-512 core, SHA-384 IV, truncated to 48 bytes) is an additional
required primitive — added as Task 2b, and `verifiedBy` must dispatch on the signature OID across
sha256/sha384/sha1. Verified with `openssl verify -CAfile <pinned root> -untrusted <intermediates>
<leaf>` => `OK`, so the pin target itself is confirmed correct.
Leaf facts also measured: 4096-bit RSA key; SANs `DNS:*.github.com, DNS:github.com` (so
`hostMatches` must accept `api.github.com` via the wildcard).

**Test strategy — oracle against JCA:** in the desktop test, generate an RSA keypair with `java.security.KeyPairGenerator`, self-sign a tiny certificate-like structure OR (simpler and more faithful) sign a known `tbs` blob with `Signature.getInstance("SHA256withRSA")`, then assert `X509.verifiedBy` accepts the real signature and rejects a bit-flipped one. Additionally, unit-test `hostMatches` with the wildcard cases above. Use the REAL bundled root (after Task 9) plus a captured GitHub chain fixture for an end-to-end `verifyChain` test (store the DER chain under `test/fixtures/`).

- [ ] **Step 1:** Write `test/TestX509.java` (parse a captured GitHub leaf fixture and assert `subjectCN`/`sanDns`/dates; `verifiedBy` accept-real/reject-flipped via JCA-signed blob; `hostMatches` wildcard matrix; `verifyChain` true for the real captured chain+pinned root, false when the root is swapped for a random one). Add to `test.sh`. Capture the fixture with: `openssl s_client -connect api.github.com:443 -servername api.github.com -tls1_2 -cipher 'AES128-SHA@SECLEVEL=0' -showcerts` and save each PEM→DER under `test/fixtures/`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `X509`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: X.509 parse, PKCS#1 v1.5 RSA verify, pinned-root chain check"`

---

## Task 9: Bundle the pinned root

**Files:**
- Create: `res/tls/usertrust-rsa-root.der`
- Modify: `build.sh` (package `res/tls` into the JAR, mirroring the `res/emoji` copy line)
- Modify: `src/nok/sys/` loader note (the DER is read via `getResourceAsStream("/tls/usertrust-rsa-root.der")` in Task 12).

**The pin (verified live 2026-07-25):** the static-RSA GitHub chain is `*.github.com` ← Sectigo …CA DV R36 ← Sectigo …Root R46 ← **USERTrust RSA Certification Authority** (root valid to 2038-01-18, SHA-256 fingerprint `E7:93:C9:B0:2F:D8:AA:13:E2:1C:31:22:8A:CC:B0:81:19:64:3B:74:9C:89:89:64:B1:74:6D:46:C3:D4:CB:D2`). Pin THIS root; verify the presented chain up to it; do NOT pin the leaf or intermediates.

- [ ] **Step 1:** Fetch and verify the root DER:

```bash
# extract USERTrust RSA root from the system trust store, verify its fingerprint
for f in /etc/ssl/certs/*.pem; do openssl x509 -noout -subject -in "$f" 2>/dev/null \
  | grep -q 'USERTrust RSA Certification Authority' && cp "$f" /tmp/ut.pem && break; done
openssl x509 -in /tmp/ut.pem -outform DER -out res/tls/usertrust-rsa-root.der
openssl x509 -in res/tls/usertrust-rsa-root.der -inform DER -noout -fingerprint -sha256
# MUST print E7:93:C9:B0:2F:D8:AA:13:E2:1C:31:22:8A:CC:B0:81:19:64:3B:74:9C:89:89:64:B1:74:6D:46:C3:D4:CB:D2
```

- [ ] **Step 2:** Add to `build.sh` packaging step (after the icon/emoji copies): `cp -r res/tls build/pre/tls`.
- [ ] **Step 3:** `./build.sh` OK; verify the JAR contains it: `unzip -l dist/Noksidian.jar | grep tls/`.
- [ ] **Step 4:** Commit — `git commit -m "tls: bundle pinned USERTrust RSA root"`

---

## Task 10: TLS record layer

**Files:**
- Create: `src/nok/core/tls/TlsRecord.java`
- Test: `test/TestTlsRecord.java`
- (`TlsException` already exists from Task 7.)

**Interfaces:**
- Consumes: `AesCbc`, `Hmac.sha1`.
- Produces (a record engine holding the negotiated keys + two 64-bit sequence numbers):
  - `public TlsRecord(byte[] clientMacKey, byte[] serverMacKey, byte[] clientKey, byte[] serverKey)`
  - `public byte[] seal(int contentType, byte[] plain, byte[] iv16)` — build one outgoing TLSCiphertext record body (the fragment only, no 5-byte header): compute `mac = HMAC-SHA1(clientMacKey, seqNumOut(8) || type(1) || 0x03 0x03 || len(2) || plain)`; `padded = plain || mac || padding`, where padding makes the total a multiple of 16 and every padding byte (including the trailing length byte) equals `padLen` (so if `padTotal` bytes are needed, append `padTotal` copies of `(padTotal-1)`); `cipher = AesCbc.encrypt(iv16, padded)`; return `iv16 || cipher`; increment `seqNumOut`.
  - `public byte[] open(int contentType, byte[] record)` — inverse: split explicit `iv16` = first 16 bytes; `padded = AesCbc.decrypt(iv, rest)`; strip and CONSTANT-TIME-check padding; split trailing 20-byte MAC; recompute HMAC with `seqNumIn` + `serverMacKey` and compare; return `plain`; increment `seqNumIn`. Throw `TlsException` on MAC/padding failure.
  - Sequence numbers start at 0 and increment per record; they are NOT reset by ChangeCipherSpec in this design because we create the `TlsRecord` only after CCS (before CCS, handshake records are plaintext — Task 11 handles those directly).

**TLS 1.2 record header (Task 11 prepends/reads it):** `type(1) || 0x03 0x03 || length(2 big-endian) || fragment`. Content types: ChangeCipherSpec=20, Alert=21, Handshake=22, ApplicationData=23.

- [ ] **Step 1:** Write `test/TestTlsRecord.java`: a round-trip test — `seal` then `open` (using a second `TlsRecord` with client/server keys swapped so out-of-one is in-of-other) returns the original plaintext across several lengths (0, 1, 15, 16, 17, 1000 bytes); assert a bit-flip in the sealed record makes `open` throw. Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `TlsRecord` + `TlsException`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: CBC record layer (MAC-then-encrypt, explicit IV)"`

---

## Task 11: TLS handshake client

**Files:**
- Create: `src/nok/core/tls/TlsClient.java`
- Test: `test/TestTlsClient.java` (handshake-math units only; full handshake is exercised live in Task 12)

**Interfaces:**
- Consumes: everything above + `Prf`, `Entropy`, `X509`, `Sha256`.
- Produces:
  - `public TlsClient(java.io.InputStream netIn, java.io.OutputStream netOut, String host, byte[] pinnedRootDer)` — streams are the raw socket streams (Task 12 supplies them; `TlsClient` stays `javax`-free by taking `java.io` streams).
  - `public void handshake()` — runs the full flow; throws `TlsException` on any failure (including a received Alert or cert-verify failure).
  - `public void write(byte[] appData)` / `public byte[] read()` — application-data records after handshake, via the `TlsRecord` engine.
  - `public void close()` — send `close_notify` alert, best-effort.

**Handshake flow (implement exactly; all multi-byte fields big-endian):**

1. **ClientHello** (Handshake type 1), record type 22, plaintext. Body:
   - `client_version` = `03 03`
   - `random` = 32 bytes: `uint32 gmt_unix_time` (from `System.currentTimeMillis()/1000`) ‖ 28 bytes from `Entropy.random(28)`. (Call `Entropy.stir(4096)` first.) SAVE these 32 bytes as `clientRandom`.
   - `session_id` length `00`
   - `cipher_suites` length `00 04`, suites `00 2F` (our suite) then `00 FF` (TLS_EMPTY_RENEGOTIATION_INFO_SCSV)
   - `compression_methods` = `01 00` (null only)
   - `extensions`:
     - `server_name` (0x0000): host as a HostName SNI entry.
     - `signature_algorithms` (0x000d): list `04 01` (rsa_pkcs1_sha256), `02 01` (rsa_pkcs1_sha1).
   - Frame: Handshake header = `01 || uint24 body_len || body`. Record header = `16 03 03 || uint16 len`. Write to `netOut`. Start accumulating ALL handshake-message bytes (the Handshake-layer bytes, NOT record headers) into a running buffer `hsMsgs` for the Finished hash.
2. **Read ServerHello** (type 2): parse to confirm `server_version 03 03` and `selected cipher == 00 2F` (else `TlsException`). Save `serverRandom` (its 32-byte random). Ignore extensions. Append raw bytes to `hsMsgs`.
3. **Read Certificate** (type 11): a `uint24` total length then a sequence of `uint24-length || DER cert` entries. Collect into `byte[][] chain`. Append to `hsMsgs`.
4. **Read ServerHelloDone** (type 14, empty). Append to `hsMsgs`. (If a `CertificateRequest` (13) or `ServerKeyExchange` (12) arrives instead, it's a protocol error for static-RSA — throw.)
5. **Verify chain:** `if (!X509.verifyChain(chain, pinnedRootDer, host, System.currentTimeMillis())) throw new TlsException("cert");`
6. **Premaster + ClientKeyExchange** (type 16): premaster = `03 03` ‖ `Entropy.random(46)` (48 bytes total). SAVE as `preMaster`. RSA-encrypt with PKCS#1 v1.5 to the leaf's pubkey:
   - `k` = leaf modulus byte length; build `EM = 00 02 || PS || 00 || preMaster` where `PS` = `k - 48 - 3` NON-ZERO random bytes from `Entropy.random` (regenerate any zero byte); `enc = BigInt(EM).modPow(leaf.pubExp, leaf.modulus).toBytes(k)`.
   - ClientKeyExchange body = `uint16 enc.length || enc`. Frame + send. Append to `hsMsgs`.
7. **Derive keys:**
   - `master = Prf.prf(preMaster, "master secret", clientRandom‖serverRandom, 48)`
   - `keyBlock = Prf.prf(master, "key expansion", serverRandom‖clientRandom, 72)`
   - slice: `clientMacKey=kb[0..20]`, `serverMacKey=kb[20..40]`, `clientKey=kb[40..56]`, `serverKey=kb[56..72]`. Construct the `TlsRecord` engine.
8. **ChangeCipherSpec** (record type 20, body `01`), plaintext. Send. (ChangeCipherSpec is NOT a handshake message — do NOT append to `hsMsgs`.)
9. **Finished** (type 20 handshake... note: Finished handshake-type is `0x14`=20; do not confuse with the CCS record type 20): `verifyData = Prf.prf(master, "client finished", Sha256.hash(hsMsgs), 12)`. Build the Finished handshake message `14 || 00 00 0C || verifyData`; append THIS to `hsMsgs` (needed for the server-Finished hash); then `seal` it (content type 22) with a fresh `iv16 = Entropy.random(16)` and send as an encrypted record.
10. **Read server ChangeCipherSpec** (record type 20). Then **read server Finished** (encrypted record type 22): `open` it, verify it is `14 || 00 00 0C || v` where `v == Prf.prf(master, "server finished", Sha256.hash(hsMsgs_up_to_client_finished), 12)`. (Compute the server hash over `hsMsgs` INCLUDING the client Finished but EXCLUDING the server Finished.) Mismatch => `TlsException`.
11. Handshake complete. `write`/`read` now go through `TlsRecord.seal/open` with content type 23, each `seal` using a fresh random 16-byte IV.

**Alerts:** any record of type 21 during the flow is an Alert; decode `level(1) level, desc(1)` and throw `TlsException("alert " + desc)`.

**GROUND TRUTH — captured from a real api.github.com handshake on this exact suite (2026-07-25).**
The observed message sequence is precisely the flow above, and it rules out three things the
implementer would otherwise have to defend against:
```
>>> ClientHello       0x008b        <<< ServerHello       0x003d
<<< Certificate       0x13f6        <<< ServerHelloDone   0x0004
>>> ClientKeyExchange 0x0206        >>> ChangeCipherSpec   0x01
>>> Finished          0x0010        <<< ChangeCipherSpec   0x01
<<< Finished          0x0010
```
- **No ServerKeyExchange and no CertificateRequest** — confirming static RSA; treat either as a
  protocol error exactly as the plan says.
- **No NewSessionTicket, and Session-ID is empty** — so session resumption never has to be handled.
- `ClientKeyExchange` is 0x206 = 4 (handshake header) + 2 (length) + **512** bytes of RSA
  ciphertext, independently confirming the 4096-bit leaf modulus and therefore the modexp cost.
- `Finished` is 0x10 = 4 + **12** bytes of verify_data, confirming the PRF output length.
- Server reports "Secure Renegotiation IS supported" (it honours the SCSV) and `Compression: NONE`.

- [ ] **Step 1:** Write `test/TestTlsClient.java` for the deterministic MATH pieces only (the full socket handshake is Task 12's live test): given fixed `preMaster`, `clientRandom`, `serverRandom`, assert `master`/`keyBlock` slices match a reference computed with the JCA `TlsPrf`-equivalent (or precomputed constants captured from a real handshake via `SSLKEYLOGFILE` on a desktop `openssl`); assert PKCS#1 v1.5 `EM` structure is well-formed (starts `00 02`, has a `00` separator, decrypts back under a JCA RSA private key to the premaster). Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement `TlsClient`.
- [ ] **Step 4:** Run, verify `ALL PASS`.
- [ ] **Step 5:** `./build.sh` OK.
- [ ] **Step 6:** Commit — `git commit -m "tls: TLS 1.2 handshake state machine (static RSA)"`

---

## Task 12: Socket transport + live handshake

**Files:**
- Create: `src/nok/sys/TlsSocket.java` (this package MAY import `javax.microedition.io`)
- Test: manual/desktop harness `test/manual/TlsLive.java` (NOT in the `test.sh` core loop — it needs real sockets/network, which core tests forbid; document how to run it standalone)

**Interfaces:**
- Consumes: `TlsClient`, `getResourceAsStream("/tls/usertrust-rsa-root.der")`.
- Produces:
  - `public TlsSocket(String host, int port)` — `Connector.open("socket://"+host+":"+port)`, sets `SocketConnection` options if available, loads the pinned root, constructs a `TlsClient` over the socket streams, calls `handshake()`. Throws `TlsException`/`IOException` on failure.
  - `public java.io.OutputStream out()` / `public java.io.InputStream in()` — plaintext streams that wrap `TlsClient.write/read` (small adapter streams: `out` buffers and flushes a record per `flush()`; `in` serves bytes from the last `TlsClient.read()` chunk, reading a new record when drained).
  - `public void close()`.

- [ ] **Step 1:** Implement `TlsSocket` (no desktop unit test — it's `javax`-bound). Provide `test/manual/TlsLive.java`: a tiny `main` that (running under desktop JDK with a MIDP stub OR better, a plain-Java transliteration) connects to `api.github.com:443`, sends `GET /zen HTTP/1.1\r\nHost: api.github.com\r\nConnection: close\r\n\r\n`, and prints the response. Because `TlsSocket` needs `javax.microedition`, the practical live test is on the **emulator**: build a throwaway MIDlet that calls `TlsSocket` and shows the `/zen` response on a Form.
- [ ] **Step 2:** Build the throwaway MIDlet and run it under MicroEmulator (`tools/emu`), which has real TCP. Expected: a 200 response body (a short "zen" sentence). Capture a screenshot.
- [ ] **Step 3:** If the emulator handshake succeeds, the crypto/handshake path is proven end-to-end. Commit — `git commit -m "tls: SocketConnection transport + live handshake to api.github.com"`
- [ ] **Step 4: HUMAN checkpoint** — run the same throwaway MIDlet on the real E71 (needs the Task 0 gate passed). Confirm a live GitHub response over native TLS. Report success/failure.

---

## Task 13: Wire into Sync with bridge fallback + Settings toggle

**Files:**
- Modify: `src/nok/sys/Http.java` (add a direct-TLS transport branch)
- Modify: `src/nok/sync/GitHub.java` and/or `src/nok/sync/Sync.java` (try direct, fall back)
- Modify: `src/nok/ui/Settings.java` (the toggle)
- Test: `test/TestGitHubFallback.java` (logic-level, with a stubbed transport)

**Interfaces / behavior:**
- New Config key `gh.direct` (`"1"`/`"0"`, default `"0"`), read via `Config.get`.
- New method `Http.requestDirect(method, url, headers, body)` — for an `https://host[:443]/path` URL, open `TlsSocket(host, 443)`, write the HTTP/1.1 request (reuse the existing request-framing code in `Http`, just over `TlsSocket.out()`/`.in()` instead of `HttpConnection`), parse the response into `HttpResp`. Throw `TlsException` on any TLS-layer failure.
- In `Sync`/`GitHub`, the call site becomes:

```java
HttpResp r = null;
boolean direct = Config.get("gh.direct", "0").equals("1");
if (direct) {
    try {
        r = Http.requestDirect(method, "https://api.github.com" + path, headers, body);
    } catch (Throwable t) {
        // fall through to the bridge; surface a one-time note via SyncListener
        r = null;
    }
}
if (r == null) {
    r = Http.request(method, apiBase() + path, headers, body); // existing bridge path, unchanged
}
```

- `apiBase()` and the whole bridge path stay exactly as they are — they ARE the fallback.
- Settings: add a boolean item "Direct GitHub (beta)" bound to `gh.direct`; a help line noting it needs no bridge but may stop working if GitHub drops the legacy cipher.

- [ ] **Step 1:** Write `test/TestGitHubFallback.java`: inject a stub transport interface so the test can force `requestDirect` to throw and assert the bridge path is taken, and force it to succeed and assert the bridge is NOT called. (Refactor the call site to take a small transport indirection so this is testable without real network.) Add to `test.sh`.
- [ ] **Step 2:** Run, verify FAIL.
- [ ] **Step 3:** Implement the `Http.requestDirect` branch, the Sync fallback, and the Settings toggle.
- [ ] **Step 4:** Run, verify `ALL PASS`; `./build.sh` OK; verify JAR size (expect +30–60 KB for the new classes, well under budget).
- [ ] **Step 5: Live check** — with `gh.direct=1`, run a real Sync in the emulator against GitHub; confirm it works, then set an unreachable state and confirm it falls back to the bridge.
- [ ] **Step 6:** Commit — `git commit -m "tls: opt-in direct GitHub with automatic bridge fallback"`

---

## Task 14: Docs + CONTRACTS

**Files:**
- Modify: `docs/sync.md` (new "Direct connection (beta)" section: what it is, that it needs no bridge, the enable toggle, the longevity caveat that GitHub may drop the legacy cipher — RFC 10015 deprecated static-RSA in July 2026 — at which point it silently falls back to the bridge).
- Modify: `docs/troubleshooting.md` (a "Direct GitHub fails / falls back" entry: causes = device blocks port 443 for unsigned MIDlets, GitHub dropped the cipher, wrong device clock; remedy = leave the bridge configured).
- Modify: `README.md` (mention the optional direct mode near the TLS section, keep the bridge as the recommended default).
- Modify: `CONTRACTS.md` (new sections for `nok.core.BigInt`, `Sha1`, `AesCbc`, `Entropy`, and `nok.core.tls.*`; document the fixed suite, the pinned root, and the entropy caveat).
- ASCII-only additions matching existing doc voice; NO version bump (release is a separate step on the user's word).

- [ ] **Step 1:** Make the doc edits.
- [ ] **Step 2:** Verify: `./test.sh` and `./build.sh` still pass; `grep -rP '[^\x00-\x7F]'` clean on any touched `src`/`test` files.
- [ ] **Step 3:** Commit — `git commit -m "tls: docs + contracts for the native TLS client"`

---

## Self-Review notes (for the executor)

- **Correctness comes from oracles, not reasoning.** Tasks 1–5 and 8 all cross-check against JDK crypto (`BigInteger`, `MessageDigest`, `Mac`, `Cipher`, `Signature`) available in desktop tests. If a hand-rolled result disagrees with the oracle on ANY of the fuzz iterations, the implementation is wrong — do not "adjust the test."
- **The entropy pool is security-critical.** Do not shortcut it to `System.currentTimeMillis()` alone — that is the exact documented break. Feed timing jitter and UI events, extract via HMAC.
- **Do not change `nok.core.Aes.java`** (AES-256 vault crypto depends on it byte-for-byte). AES-128 lives in the new `AesCbc`.
- **The bridge must remain fully functional and default.** Direct mode is opt-in and always falls back.
- **Longevity:** this rests on GitHub continuing to accept `TLS_RSA_WITH_AES_128_CBC_SHA`, which RFC 10015 (July 2026) marks MUST NOT. The fallback is what makes shipping this responsible; keep it.
