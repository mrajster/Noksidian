# Noksidian — Architecture Contracts

Obsidian-style markdown vault app for Nokia E71 (Symbian S60 3rd FP1) as a J2ME MIDlet.
**MIDP 2.0 + CLDC 1.1 + JSR-75 (FileConnection).** Screen: 320x240 landscape, QWERTY, softkeys.

Every class below MUST be implemented with EXACTLY these public signatures — other agents
compile against them sight-unseen. Private internals are up to the implementer.

## HARD LANGUAGE CONSTRAINTS (Java 1.3 source / CLDC 1.1 API — violations break the build)

FORBIDDEN (do not use, they don't exist on this platform / language level):
- Generics, for-each loops, autoboxing, varargs, enums, annotations, static imports,
  `assert`, try-with-resources, diamond, lambdas, String switch.
- `StringBuilder` → use `StringBuffer`.
- `java.util.List/ArrayList/HashMap/Map/Set/Iterator/Collections/Arrays` → use
  `Vector` (elementAt/addElement/insertElementAt/removeElementAt/setElementAt/size/isEmpty/contains/indexOf),
  `Hashtable` (get/put/remove/keys/containsKey/size), `Stack`, `Enumeration`.
- `String.split / replaceAll / matches / replace(String,String) / format`, all regex → hand-rolled loops.
  `String.replace(char,char)`, `indexOf`, `lastIndexOf`, `substring`, `trim`, `startsWith`, `endsWith`,
  `toLowerCase`, `toUpperCase`, `charAt`, `equalsIgnoreCase`, `compareTo`, `getBytes("UTF-8")`,
  `new String(bytes, off, len, "UTF-8")` ARE available.
- `Character.isWhitespace` does NOT exist → test `c==' '||c=='\t'||c=='\n'||c=='\r'`.
  `Character.isDigit` exists.
- `Integer.parseInt`, `Long.parseLong`, `Double.parseDouble`, `Integer.toString(i)`,
  `Long.toString(l)` exist. NO `Integer.valueOf(int)` → `new Integer(i)`.
- NO `java.text` (no SimpleDateFormat) → format dates by hand with `java.util.Calendar`.
- NO exception chaining (`new IOException(msg, cause)` doesn't exist) → include cause.toString() in message.
- NO `System.arraycopy`? — it EXISTS in CLDC. `Math.min/max/abs` exist.
- Inner classes and anonymous classes ARE allowed (Java 1.1+).
- String concatenation with `+` is fine (javac 1.3 emits StringBuffer).
- Available java.util: Vector, Stack, Hashtable, Enumeration, Date, Calendar, TimeZone, Random, Timer, TimerTask.
- Available java.io: InputStream, OutputStream, DataInputStream, DataOutputStream, ByteArrayInputStream,
  ByteArrayOutputStream, Reader, Writer, InputStreamReader, OutputStreamWriter, IOException.
- MIDP 2.0: javax.microedition.lcdui.*, javax.microedition.rms.*, javax.microedition.midlet.*,
  javax.microedition.io.* (HttpConnection, Connector). JSR-75: javax.microedition.io.file.*.
- Keep every method under ~150 lines (old verifiers choke on huge methods).
- Files must be ASCII-only source. Package root: `src/`.

## Package layout

```
src/nok/NoksidianMIDlet.java      (group G)
src/nok/core/Base64.java          (group A)
src/nok/core/Json.java            (group A)
src/nok/core/Md.java              (group B)
src/nok/core/MdBlock.java         (group B)
src/nok/core/MdList.java          (group B)
src/nok/core/MdSpan.java          (group B)
src/nok/core/Merge.java           (group C)
src/nok/core/MergeResult.java     (group C)
src/nok/core/Path.java            (group C)
src/nok/core/ImageNav.java        (group C)
src/nok/core/NoteIndex.java       (group C)
src/nok/sys/Files.java            (group D)
src/nok/sys/Config.java           (group D)
src/nok/sys/Http.java             (group D)
src/nok/sys/HttpResp.java         (group D)
src/nok/sync/GitHub.java          (group E)
src/nok/sync/GhEntry.java         (group E)
src/nok/sync/Sync.java            (group E)
src/nok/sync/SyncListener.java    (group E)
src/nok/ui/Viewer.java            (group F)
src/nok/ui/ImageView.java         (group F)
src/nok/ui/Library.java           (group G)
src/nok/ui/VaultPicker.java       (group G)
src/nok/ui/Editor.java            (group G)
src/nok/ui/Settings.java          (group G)
test/TestBase64Json.java          (group A)
test/TestMd.java                  (group B)
test/TestMdList.java              (group B)
test/TestMergePath.java           (group C)
test/TestImageNav.java            (group C)
```

`nok.core.*` classes MUST NOT import any `javax.*` — they are unit-tested on desktop JVM.
Test classes: plain `public static void main(String[] args)`, use a local
`static void check(boolean cond, String name)` that throws `RuntimeException(name)` on failure,
print one line per group and "ALL PASS <n>" at the end. Also Java 1.3 syntax.

---

## nok.core.Base64

```java
public final class Base64 {
    public static String encode(byte[] data);           // standard alphabet, with padding, no line breaks
    public static byte[] decode(String s);              // MUST skip \r \n space \t; tolerate missing padding
}
```

## nok.core.Utf8

```java
public final class Utf8 {
    public static String decode(byte[] b);                    // whole array; "" for null/empty
    public static String decode(byte[] b, int off, int len);  // window; "" for len <= 0
    public static byte[] encode(String s);                    // "" for null/empty
}
```
The single note-content, crypto and transport byte<->String codec. Every note
read/write (`NoksidianMIDlet.readText/writeText`, the desktop-index read), the
sync merge and `state.json` paths (`Sync.utf8s/utf8b`), the RMS path cache
(`IndexStore`), the Info byte-count and `%`-escape decoder (`Viewer`), BOTH
key-derivation inputs (`VaultCrypto` path key, `CryptoSetup` passphrase), and
the GitHub HTTP/JSON transport (`HttpResp.bodyText`, and `GitHub.utf8` — which
also encodes the literal note text on `getBlob`'s `encoding=="utf-8"` branch)
route through it instead of `getBytes("UTF-8")` / `new String(b,"UTF-8")`. It
exists because some Symbian CLDC VMs speak CESU-8, so the platform codec cannot
be trusted for astral emoji in either direction — and tree-listing paths are
emoji FILENAMES, which are identity, not cosmetic metadata.

Guarantees:
- **Byte-identical to J2SE** `getBytes("UTF-8")` / `new String(b,"UTF-8")` for
  any WELL-FORMED input — unit-tested against the desktop JDK across a corpus,
  which is what keeps the device interoperable with `tools/nokcrypt.py` and git.
- **CESU-8 tolerant decode**: a 3-byte form whose value lands in U+D800..U+DFFF
  is emitted as that surrogate half unchanged (NOT rejected), so a CESU-8
  high+low pair reassembles into the astral char for free (a Java String is
  UTF-16); re-encoding then yields spec 4-byte UTF-8.
- **Never throws on malformed content.** decode() substitutes U+FFFD for any
  malformed byte (bad or missing continuation, overlong form, value past
  U+10FFFF, 0xF8+ lead, lone continuation) and resyncs at the next lead byte —
  one U+FFFD per bad run (the brief's rule, not Unicode's stricter
  maximal-subpart split). encode() substitutes U+FFFD's bytes (EF BF BD) for an
  unpaired surrogate half (its only divergence from J2SE, and only on ill-formed
  UTF-16). An out-of-range `off`/`len` window handed to `decode` is a caller bug,
  not content, and can still throw ArrayIndexOutOfBounds.
- 4-byte forms above U+FFFF are split into a surrogate pair by hand (no
  `Character.codePointAt`); both directions size their output in one pass.

The one codec left on its own path is `Path.encodeSegment`, which keeps its
inline percent-encoder: it emits a percent triplet per byte as it goes and
never materialises the `byte[]` `Utf8.encode` would return, so routing it
through Utf8 would only add an intermediate array. It shares the
surrogate-pairing arithmetic and must stay in sync.

## nok.core.Json

Values are represented as: `Hashtable` (object), `Vector` (array), `String`, `Long`, `Double`,
`Boolean`, and `Json.NULL` (sentinel, because Hashtable can't hold null).

```java
public final class Json {
    public static final Object NULL;                     // sentinel singleton
    public static Object parse(String s);                // throws IllegalArgumentException on bad input
    public static String write(Object v);                // objects/arrays/strings(escaped)/Long/Double/Boolean/NULL
    // typed helpers (return def / null when key absent or wrong type):
    public static Hashtable obj(Object v);               // v as Hashtable or null
    public static Vector arr(Object v);                  // v as Vector or null
    public static String str(Hashtable o, String key);   // or null
    public static long num(Hashtable o, String key, long def);  // accepts Long or Double values
    public static boolean bool(Hashtable o, String key, boolean def);
}
```
Parser: full JSON incl. nested structures, `\uXXXX` escapes, exponent numbers (parse via
Double.parseDouble; integral numbers without . / e / E become Long). Writer escapes `" \ \n \r \t`
and control chars < 0x20 as `\u00XX`.

## nok.core.MdSpan

```java
public final class MdSpan {
    public static final int T_TEXT = 0, T_LINK = 1, T_WIKILINK = 2, T_TAG = 3, T_IMAGE = 4;
    public static final int B_BOLD = 1, B_ITALIC = 2, B_CODE = 4, B_STRIKE = 8, B_HIGHLIGHT = 16;
    public int kind;        // T_*
    public String text;     // display text (never null)
    public String target;   // href / wikilink target (before # or |) / tag name without # / image src; null for T_TEXT
    public int style;       // bitmask of B_*
    public MdSpan(int kind, String text, String target, int style);
}
```

## nok.core.MdBlock

```java
public final class MdBlock {
    public static final int PARA = 0, HEADING = 1, BULLET = 2, NUMBERED = 3, TASK = 4,
                            QUOTE = 5, CODE = 6, HR = 7, IMAGE = 8, TABLE_ROW = 9,
                            FRONTMATTER = 10, CALLOUT = 11;
    public int type;
    public int level;       // HEADING: 1..6; BULLET/NUMBERED/TASK: indent depth 0..; QUOTE: depth 1..
    public boolean checked; // TASK only
    public String num;      // NUMBERED: display label like "3." else null
    public String text;     // inline-parseable text; CODE: full body (\n-joined); IMAGE: src; TABLE_ROW: raw row; FRONTMATTER: raw yaml
    public String extra;    // CODE: language or ""; IMAGE: alt; CALLOUT: callout type lowercase e.g. "note"
    public MdBlock(int type);
}
```

## nok.core.Md  (parser — the heart; be thorough)

```java
public final class Md {
    public static Vector parse(String text);   // -> Vector of MdBlock, never null
    public static Vector inline(String text);  // -> Vector of MdSpan, never null
}
```
Block rules (Obsidian flavor):
- Frontmatter: if line 0 is `---`, consume until closing `---` → one FRONTMATTER block.
- ATX headings `#`..`######` + space → HEADING level n, text = rest (strip trailing #s).
- Fenced code: ``` or ~~~ opener (optional language word) until matching closer (or EOF) → CODE.
  Content is verbatim, NOT inline-parsed. Indented code (>=4 spaces, outside lists) also CODE.
- HR: line of only 3+ `-` `*` or `_` (with optional spaces) → HR. (Check heading/list first: `- x` is a bullet.)
- Bullets: `- ` `* ` `+ ` (indent: every 2 leading spaces or 1 tab = +1 level) → BULLET.
- Task: `- [ ] ` / `- [x] ` / `- [X] ` → TASK with checked flag.
- Numbered: `12. ` or `12) ` → NUMBERED, num = "12.".
- Quote: one or more leading `>` → QUOTE with depth; `> [!note] Title` (any word) starts CALLOUT
  (extra = word lowercased, text = Title; following `>` lines append to text with \n... simpler:
  each subsequent `>` line becomes its own QUOTE block with same depth — acceptable).
- Table rows: line starting with `|` or containing ` | ` with 2+ cells → TABLE_ROW (raw). Separator
  rows (only `|-: ` chars) are dropped.
- Line that is entirely `![alt](src)` or `![[src]]` (trailing spaces ok) → IMAGE block (src, alt/extra).
- Blank line separates paragraphs. Consecutive plain lines join into one PARA with `\n` kept
  (viewer soft-wraps; treat \n inside PARA as space at render).
- `%% ... %%` Obsidian comments: strip (block form: skip lines between `%%` markers; inline handled in inline()).

Inline rules (must handle nesting and adjacency):
- Escapes: `\` before punctuation emits the char literally.
- `` `code` `` (no inline parsing inside; backticks may be doubled `` ``x`` ``).
- `**bold**`, `__bold__`, `*italic*`, `_italic_`, `***both***`, `~~strike~~`, `==highlight==`.
  Style flags COMBINE (nesting like `**bold *it* bold**` → styles merge in inner span).
- `[text](url)` → T_LINK (text inline-styled; target=url; title-in-quotes after url ignored).
- `![alt](src)` and `![[src]]` inline → T_IMAGE span (text=alt or filename, target=src).
- `[[Target]]`, `[[Target|Display]]`, `[[Target#Heading]]`, `[[Target#Heading|Display]]`
  → T_WIKILINK, target = part before # and |, text = Display or full inner text.
- `#tag` (at start or after whitespace/punct; tag chars: letters digits `-` `_` `/`; must contain
  a non-digit) → T_TAG, target = tag without #, text = "#tag".
- Autolink: `http://` or `https://` run up to whitespace → T_LINK; `<http://x>` too.
- `%%comment%%` → dropped.
- Everything else → T_TEXT spans carrying current style bitmask.

## nok.core.MdList  (list-marker arithmetic for the editor's Enter key)

```java
public final class MdList {
    public static int prefixLen(String line);      // length of indent + quote run + bullet/number
                                                   // + its trailing spaces; 0 if the line opens no item
    public static String nextPrefix(String line);  // marker to open the NEXT line with; "" if none
    public static String nextPrefixAt(String line, int col);  // nextPrefix, gated on col >= prefixLen
    public static boolean isBare(String line);     // line is a marker and nothing else (spaces ok)
}
```
Recognizes exactly what Md.parse() recognizes, so the editor never continues something the viewer
would not render: bullets `- ` `* ` `+ `, tasks `- [ ] ` / `- [x] `, numbers `12. ` / `12) `
(max 9 digits), and a leading `>` quote run (one optional space consumed per level). A space after
the token is required (`-word`, `1.5x` are text) and a thematic break (`---`, `- - -`) is not a
bullet. nextPrefix copies the indent, the quote run and the author's own spacing verbatim, advances
a number by one, and always reopens a task box UNCHECKED. nextPrefixAt adds the caret rule the
editor needs: Enter moves everything right of the caret onto the new line, so with the caret AT or
INSIDE the marker that text already carries one and no continuation may be added ("- milk" at
column 0 would otherwise become "- - milk"); it answers "" there and nextPrefix otherwise.
The rules are LINE-LOCAL — this class sees one line, never the block around it, so a bullet inside
a fenced code block still reads as a bullet and it is the caller that must suppress the
continuation (UiEditor.onSelect does). Pure strings, no javax — tested by test/TestMdList.java.

## nok.core.MergeResult

```java
public final class MergeResult {
    public String text;
    public boolean conflict;   // true if any conflicting hunk was encountered
    public boolean fellBack;   // true if input too large for diff -> strategy fallback applied
    public MergeResult(String text, boolean conflict, boolean fellBack);
}
```

## nok.core.Merge

```java
public final class Merge {
    public static final int KEEP_BOTH = 0, PREFER_LOCAL = 1, PREFER_REMOTE = 2;
    public static MergeResult merge3(String base, String local, String remote, int strategy);
}
```
Line-based 3-way merge: split all three into lines; LCS (dynamic programming) alignment
base↔local and base↔remote; walk chunks: change on one side only → take it; identical change →
take once; different changes to same region → conflict hunk resolved per strategy:
KEEP_BOTH emits git-style markers:
```
<<<<<<< phone
(local lines)
=======
(remote lines)
>>>>>>> github
```
PREFER_LOCAL / PREFER_REMOTE take that side (conflict flag still set).
Guard: if any input > 1500 lines or > 150000 chars, skip diff: return
(strategy==PREFER_REMOTE ? remote : local) with conflict=true, fellBack=true.
Trivial cases: local.equals(remote) → no conflict; base.equals(local) → remote; base.equals(remote) → local.

## nok.core.Path

```java
public final class Path {
    public static String join(String a, String b);        // "a/b", handles empty a
    public static String parent(String p);                // "" if top-level
    public static String name(String p);                  // last segment
    public static String baseName(String p);              // name minus final .ext
    public static String ext(String p);                   // lowercase, no dot, "" if none
    public static boolean isMarkdown(String p);           // md | markdown
    public static boolean isImage(String p);              // png jpg jpeg gif bmp
    public static String normalize(String p);             // strip lead/trail '/', collapse "//", "\" -> "/"
    public static String urlEncodePath(String p);         // %-encode UTF-8 bytes of each segment for URLs; keep '/'; encode space %20, keep unreserved A-Za-z0-9 - _ . ~
}
```

## nok.core.NoteIndex

```java
public final class NoteIndex {
    public NoteIndex();
    public void clear();
    public void add(String relPath);
    public Vector all();                       // sorted Vector of String (all files)
    public Vector markdownFiles();             // sorted, only markdown
    public String resolve(String wikiTarget);  // null if no match
}
```
resolve(): input may still contain `#...` or `|...` → strip them first; try (case-insensitive):
exact relpath match; relpath + ".md"; basename match (target "Foo" matches "dir/Foo.md");
if several basename matches, return shortest path. Sorting: simple case-insensitive compareTo.

---

## nok.core.Emoji  (glyph-pack loader + greedy raw emoji matcher)

```java
public final class Emoji {
    public static final int INVISIBLE = 0xFFFF;      // "consume, draw nothing"
    public static boolean maybe(String s, int i);    // cheap gate; no load, no alloc
    public static int match(String s, int i);        // packed result; see below
    public static boolean available();               // true iff pack loaded (false in no-emoji mode)
    public static int glyphPx();                     // 16 (0 in no-emoji mode)
    public static int perPage();                     // 32
    public static int pageCount();                   // number of strip PNGs
    public static int glyphCount();                  // ids run [0, glyphCount)
    public static int pageOf(int glyph);             // glyph / perPage
    public static int slotOf(int glyph);             // glyph % perPage
}
```

Loads `/emoji/index.bin` (via `Emoji.class.getResourceAsStream`) once, lazily on
the first match/geometry call, synchronized. A missing resource, bad
magic/version, truncated file or OOM leaves the class in a permanent **no-emoji
mode**: match() returns 0 for everything, geometry accessors return 0. Never
throws — the Viewer runs it per character while painting. `maybe()` never loads.
**available()** forces that one-shot load then reports `ready` (true once the
index parsed, false in no-emoji mode); it is the single flag the UI layer
(`nok.ui.EmojiText`) branches on to fall back to plain `Ui.plain`/`Ui.clip`
text so a pack-less build renders rows exactly as the pre-pack release did.

**maybe(s,i)** — true iff `s.charAt(i) >= 0x2000`, OR `charAt(i)` is U+00A9
(copyright) or U+00AE (registered) — the only two sub-0x2000 non-keycap keys in
the pack — OR `charAt(i)` is `#`, `*` or `0`-`9` AND `i+1 < length` AND
`charAt(i+1)` is U+FE0F or U+20E3. A deliberate over-estimate (some >= 0x2000
punctuation passes and match() then returns 0); it must never miss a real emoji
start, or the Viewer gates that glyph out entirely.

**match(s,i)** returns a packed int:
- `0` = no emoji at i; draw `charAt(i)` as text exactly as before the pack.
- else `(unitsConsumed << 16) | glyphField`, where `glyphField` is a glyph id in
  `[0, glyphCount)` to blit, or `INVISIBLE` (0xFFFF) to consume the units and
  draw nothing. The caller always advances by `unitsConsumed`.

Algorithm: greedy LONGEST raw match, no normalization. Sequence keys are tried
from `min(maxUnits, remaining)` down to 2 (first hit wins, so skin-tone/ZWJ
clusters beat their bare base and an RGI family is consumed whole), then the
single-unit table. Both are binary searches over resident primitive arrays with
**zero per-call allocation** — the note and the key blob are compared in place,
never substringed. Aliasing is pre-baked by the generator: a fully-qualified
sequence, its FE0F-stripped/unqualified alias and its bare single all map to the
same glyph id; a non-RGI ZWJ cluster is not a key, so it decomposes into
component glyphs with the joiner falling through to INVISIBLE.

INVISIBLE classification (only when nothing matched) replicates
`Ui.isUndrawable` exactly, plus U+20E3: a well-formed surrogate pair → INVISIBLE,
2 units (unknown astral); a lone/mis-ordered surrogate half → INVISIBLE, 1;
U+200D, U+FE00-FE0F, U+20E3, U+2600-27BF, U+2300-23FF, U+2B00-2BFF, U+2122,
U+2139 → INVISIBLE, 1; everything else (en dash, ellipsis, ASCII, ...) → 0.

Index byte layout: **`tools/gen-emoji.py`'s module docstring is authoritative**
(magic "NKEM", version 1, big-endian, DataInputStream-readable). Resident memory
is primitive arrays only (`char[] blob`, `int[]` offsets, `char[]` gids/singles),
roughly 86 KB, loaded once and never freed.

---

## Native TLS 1.2 client (nok.core / nok.core.tls / nok.sys.TlsSocket)

Crypto primitives, a hand-rolled TLS 1.2 handshake for exactly one cipher
suite, `TLS_RSA_WITH_AES_128_CBC_SHA` (`0x00,0x2F`), and the MIDP socket wiring
that lets the phone talk to `api.github.com` directly, with no LAN bridge.
Shipped as an opt-in beta (Config `gh.direct`, default off; Settings ->
"Direct GitHub (beta)") that falls back to the existing bridge on any failure
— see `nok.core.Fallback` and `nok.sys.TlsSocket` below for the two halves of
that story. `nok.core`/`nok.core.tls` are javax-free (compiled against the
desktop JDK, per the HARD LANGUAGE CONSTRAINTS above); `nok.sys.TlsSocket` is
the one class in this feature that is not desktop-testable, since it is
exactly the javax.microedition.io glue the rest of the stack was written to
avoid.

Proven at four separate layers, each covering what the one below it could not
reach. The handshake/crypto stack end to end against the real server via
`test/manual/TlsLive.java` (a plain `java.net.Socket` harness standing in for
the phone's `SocketConnection`, not part of `./test.sh`): a real handshake with
`api.github.com` completes and returns HTTP 200, and negative controls confirm
the trust decision is real — a Let's Encrypt chain outside the pin is
rejected, and `api.github.com` claimed as `evil.example.com` is rejected.
`nok.sys.TlsSocket` itself under a real MIDP runtime (`tools/tls-probe`,
MicroEmulator, real TCP, the CLDC-preverified classes, the jar resource load
of the pinned root): a live handshake plus HTTP GET completed in 322 ms and
returned the expected body. `Http.requestDirect` — the last link neither the
desktop suite nor `tools/tls-probe` could reach, since `nok.sys.Http` imports
`javax.microedition` — proven the same way (`tools/http-probe`, MicroEmulator)
against the real GitHub releases API: `code: 200  ms: 516  bytes: 6211
tag_name: v1.5.0`, i.e. HTTP/1.1 request framing and response parsing done by
hand over TLS, matching this repo's own released tag. **Both emulator figures
(322 ms, 516 ms) describe MicroEmulator's desktop-speed CPU, not the device —
they say nothing about the E71's 369 MHz ARM11, where the four 4096-bit
modular exponentiations per handshake are the real cost and have not yet been
measured on hardware.** And the direct-then-bridge decision itself via
`test/TestDirectFallback.java` (26 assertions, in `./test.sh`): a successful
direct attempt never touches the bridge; an `IOException`, a
`RuntimeException`, an `Error`, or a null result from the direct leg all fall
back to the bridge; the bridge's own failure still surfaces to the caller
untouched; and the decision keeps no state between calls — a direct attempt
that fails is retried, not permanently disabled, on the next request. Only
`nok.core.Fallback`'s choice between transports rests on unit tests alone —
deliberately, since it is the piece that must keep working when everything
else fails.

**Longevity caveat, load-bearing for this whole section:** RFC 10015 (2026-07)
deprecates static-RSA key exchange in TLS 1.2 to MUST NOT. GitHub accepts this
suite today; when it stops, `nok.sys.TlsSocket` simply fails to construct (or
`TlsClient.handshake()` throws) and `nok.core.Fallback` routes every request
back to the bridge with no code change needed — that automatic degrade is why
the bridge is never removed and stays the default.

### nok.core.BigInt  (unsigned big-integer; modular exponentiation only)

```java
public final class BigInt {
    public BigInt(byte[] beUnsigned);              // big-endian unsigned magnitude; leading 0x00 dropped
    public byte[] toBytes(int len);                // big-endian, left-zero-padded/truncated to len
    public BigInt multiply(BigInt o);               // schoolbook O(n*m)
    public BigInt mod(BigInt m);                    // m must be nonzero; bit-by-bit shift-and-subtract
    public BigInt modPow(BigInt exp, BigInt m);     // left-to-right square-and-multiply, reduced every step
    public int compareTo(BigInt o);                 // -1/0/1
    public boolean equals(Object o);
    public int hashCode();
}
```
CLDC 1.1 has no `java.math.BigInteger` — the whole reason this class exists.
Magnitude is `int[]` base-2^32 limbs, little-endian limb order, never negative
(RSA never needs a sign). No Montgomery, no Barrett, no Karatsuba: algorithms
are chosen for being obviously right rather than fast, since a wrong `modPow`
does not crash, it silently makes a valid certificate look forged or produces
a premaster the server cannot decrypt. NOT constant-time — unnecessary, since
every number this class touches (signatures, public moduli/exponents) is
public, and the one secret in the handshake (the premaster) is only ever the
*message* of an encryption to a public key. Byte-exactness is pinned by
differential fuzzing against `java.math.BigInteger` in `test/TestBigInt.java`
(2000 iterations, up to a 4096-bit modulus).

### nok.core.Sha1 / nok.core.Sha384  (mirror Sha256.java's shape)

```java
public final class Sha1 {                          // 20-byte digest
    public Sha1();
    public void update(byte[] d, int off, int len);
    public byte[] digest();
    public static byte[] hash(byte[] data);
}
public final class Sha384 {                         // 48-byte digest
    public Sha384();
    public void update(byte[] d, int off, int len);
    public byte[] digest();
    public static byte[] hash(byte[] data);
}
```
Added for this suite's record MAC (HMAC-SHA1, RFC 5246 6.2.3.2) and the
`signature_algorithms` extension (Sha1), and because the live GitHub chain
turned out to need it (Sha384): the captured leaf is `sha256WithRSAEncryption`
but BOTH Sectigo intermediates are `sha384WithRSAEncryption`, so verifying up
to the pinned root is impossible on SHA-256 alone. Sha384 is the SHA-512 core
(64-bit words, 128-byte blocks) with SHA-384's initial state, truncated to the
first 48 of 64 output bytes; there is no separate Sha512 class because nothing
else needs one. Same `update`/`digest`/`hash` shape, same buffering style, same
NOT-reusable-after-`digest()` and NOT-thread-safe rules as `Sha256`. Neither
touches `Sha256`/`Hmac.sha256` (vault crypto), which are untouched by this work.
Byte-exact against FIPS 180-4 vectors plus a 500-iteration fuzz against
`java.security.MessageDigest` in `test/TestSha1.java` / `test/TestSha384.java`.

### nok.core.Hmac  (MODIFIED: sha1 added beside the existing sha256)

```java
public static byte[] sha1(byte[] key, byte[] msg);  // 20-byte HMAC-SHA1; same construction as sha256()
```
Same RFC 2104 shape as `sha256()` (over-length keys folded with `Sha1.hash`,
same 64-byte block size — SHA-1 and SHA-256 share it), swapped to `Sha1`.
`sha256()` is untouched. Pinned against RFC 2202 vectors 1-3 plus long-key and
empty-key edges in `test/TestHmacSha1.java`.

### nok.core.AesCbc  (AES-128, both directions, plus CBC)

```java
public final class AesCbc {
    public AesCbc(byte[] key16);                                       // throws IllegalArgumentException if not 16 bytes
    public void encryptBlock(byte[] in, int inOff, byte[] out, int outOff);
    public void decryptBlock(byte[] in, int inOff, byte[] out, int outOff);
    public byte[] encrypt(byte[] iv16, byte[] plain);   // CBC; plain.length must be a multiple of 16; IV NOT prepended
    public byte[] decrypt(byte[] iv16, byte[] cipher);  // CBC; cipher.length must be a multiple of 16
}
```
Separate from `nok.core.Aes` on purpose — that class is AES-256, encrypt-only,
and the encrypted-vault format depends on it byte for byte; it is NOT modified
by this work. `AesCbc` is AES-128 (Nk=4, Nr=10, 44-word schedule) with a real
inverse cipher (FIPS-197 5.3 InvCipher: InvSubBytes/InvShiftRows fused, then
InvMixColumns off GF(2^8) tables), since CBC decryption is not self-inverse the
way the vault's CTR mode is. One key schedule is shared by both directions.
NOT hardened against side channels (table/S-box lookups are cache-timing
dependent) — same threat model as `Aes.java`: a lost or synced phone, not code
running alongside the MIDlet. Pinned against FIPS-197 C.1 and NIST SP 800-38A
F.2 vectors plus a 500-iteration fuzz against `javax.crypto` in
`test/TestAesCbc.java`.

### nok.core.Entropy  (hedged entropy pool — CLDC has no SecureRandom)

```java
public final class Entropy {
    public static synchronized void feed(long sample);     // mix one observation into the pool
    public static synchronized void stir(int spins);       // harvest timing jitter over `spins` busy-loop iterations
    public static synchronized byte[] random(int n);        // n bytes, HMAC-extracted, pool re-absorbs after every block
    public static synchronized void resetPoolForTests(byte[] pool32);  // TEST-ONLY, never call from production code
}
```
For the one secret a static-RSA handshake has, the 48-byte premaster: MIDP has
no `SecureRandom`, and a weak RNG here is a documented, repeated real-world
break (Android 2013, Netscape 1996, VM-snapshot key reuse), not a theoretical
one. Design: `feed`/`stir` mix observations into a 32-byte pool via
`SHA-256(pool || data)` (never XOR, which a repeat observation would cancel);
`random()` extracts each output block as `HMAC-SHA256(pool, counter)` for a
strictly increasing 64-bit counter and immediately re-absorbs that block back
into the pool, so past output cannot be inverted to predict future output and
the pool advances forward on every call. **Honest caveat: `stir()`'s timing
jitter is a weak source** — CLDC exposes no clock finer than
`currentTimeMillis()`, and research on comparable embedded jitter puts the real
extractable entropy at roughly ~1 bit per byte gathered. That is why the
handshake caller MUST stir generously (`stir(4096)`, not `stir(32)`) and feed
whatever wall-clock/UI timestamps are available before ever requesting the
premaster — this class cannot manufacture entropy that was never gathered.

### nok.core.tls.TlsException

```java
public class TlsException extends java.io.IOException {
    public TlsException(String msg);
}
```
Every class in this package throws this and only this. No exception chaining
(Java 1.3 has none) — fold `cause.toString()` into the message at the throw
site. Extends `IOException` so a caller already catching stream/socket
failures can fold a TLS failure into the same catch and fall back.

### nok.core.tls.Asn1  (minimal cursor-style DER/ASN.1 reader)

```java
public final class Asn1 {
    public static final int TAG_SEQUENCE, TAG_SET, TAG_INTEGER, TAG_BIT_STRING, TAG_OCTET_STRING,
        TAG_NULL, TAG_OID, TAG_PRINTABLE_STRING, TAG_IA5_STRING, TAG_UTC_TIME, TAG_GENERALIZED_TIME,
        TAG_CTX0, TAG_CTX3;                          // = 0x30,0x31,0x02,0x03,0x04,0x05,0x06,0x13,0x16,0x17,0x18,0xa0,0xa3
    public Asn1(byte[] buf, int off, int len);        // read-only view over buf[off, off+len)
    public boolean hasMore();
    public int tag();                                 // next TLV's tag, -1 if exhausted; does NOT advance
    public Asn1 readSeq() throws TlsException;              // = readSeqOf(TAG_SEQUENCE)
    public Asn1 readSeqOf(int expectedTag) throws TlsException;   // enter a constructed TLV; sub-reader bounded to it
    public byte[] readValue(int expectedTag) throws TlsException; // contents only, tag asserted
    public byte[] readAny() throws TlsException;            // full TLV verbatim (tag+len+value)
    public void skip() throws TlsException;
    public static int len(byte[] b, int off, int[] outContentOff) throws TlsException;  // DER short/long-form length
}
```
TLV framing only — no BER indefinite-length, no tag-specific decoding (callers
interpret INTEGER/OID/time bytes themselves). ROBUSTNESS IS SECURITY HERE:
every byte arrives before any signature is checked, so every read bounds-checks
against its slice and throws `TlsException` rather than letting an
`ArrayIndexOutOfBoundsException` escape — a truncated tag, a truncated or
overflowing length, BER's indefinite length (`0x80`, illegal in DER), a length
running past the slice. `readSeqOf` scopes a sub-reader to exactly the entered
value's contents, so it can never walk into a sibling TLV. `readAny` exists
because `tbsCertificate` must be re-hashed exactly as it appeared on the wire
(`X509.verifiedBy`) — re-encoding from parsed fields could silently disagree
with a CA using a non-canonical but still valid encoding.

### nok.core.tls.X509  (certificate parse, PKCS#1 v1.5 verify, chain-to-pinned-root)

```java
public final class X509 {
    public static final int MAX_CHAIN = 10;           // longest presented chain this will look at
    public byte[] tbs;                                // tbsCertificate TLV, verbatim
    public byte[] sigAlgOid, signature, modulus, pubExp, subjectDN, issuerDN;
    public String subjectCN;                          // null when the subject has no CN
    public String[] sanDns;                           // dNSName SAN entries; never null, empty if absent
    public long notBefore, notAfter;                   // epoch ms UTC
    public boolean isCa;                               // basicConstraints cA
    public int pathLen;                                // basicConstraints pathLenConstraint, -1 = unconstrained
    public boolean keyCertSign;                        // keyUsage keyCertSign; true when keyUsage is absent
    public static boolean clockSkipped;                // set by every verifyChain call; see below

    public static X509 parse(byte[] der) throws TlsException;
    public boolean verifiedBy(X509 issuer);            // PKCS#1 v1.5 RSA-SHA256/384/1; false, never throws
    public static boolean hostMatches(String host, X509 leaf);   // SAN dNSName first, subject CN only if no SAN
    public static boolean verifyChain(byte[][] derChain, byte[] pinnedRootDer, String host, long now);
}
```
`verifyChain` is the gate and enforces, in order: the leaf's name matches
`host`; every certificate is signed by the next, and the last presented
certificate is signed by (or IS) `pinnedRootDer` — a chain reaching any other,
however genuine, is rejected, which is the entire point of pinning; every
**issuer** carries `basicConstraints CA:TRUE`, `keyCertSign` (if it states a
`keyUsage` at all), and a `pathLenConstraint` covering the intermediates below
it — without this check, anyone holding *any* end-entity certificate issued
under the pinned root could mint a certificate for `api.github.com` with their
own key, and every signature in that forged chain would still verify
(`test/TestX509.java` mounts exactly this attack); the whole chain is inside
its validity window at `now`, UNLESS `now <= 0` (device clock unset), in which
case the date check is skipped and `clockSkipped` is set true so the caller can
surface it — signature and pinning checks are never skipped by this flag.
`verifiedBy` does the safe direction of PKCS#1 v1.5: build the block the
issuer MUST have signed and compare all k bytes, never decrypt-then-scan
(the Bleichenbacher'06/BERserk hole). `hostMatches`/wildcard rule: a leading
`*.` matches exactly one label (`*.github.com` covers `api.github.com`, not
`a.b.github.com`, not bare `github.com`); once any SAN exists the CN is
ignored entirely. Deliberately NOT enforced: revocation (no CRL/OCSP fetch is
possible here), name constraints, certificate policies, unrecognised critical
extensions — accepted as a policy-only residual risk since the pinned root
itself has no name constraints. Signature algorithms accepted:
`sha256WithRSAEncryption`, `sha384WithRSAEncryption` (both Sectigo
intermediates on the real chain use this one), `sha1WithRSAEncryption`.

### nok.core.tls.TlsRecord  (CBC record layer: MAC-then-encrypt, explicit IV)

```java
public final class TlsRecord {
    public TlsRecord(byte[] clientMacKey, byte[] serverMacKey, byte[] clientKey, byte[] serverKey);
    public byte[] seal(int contentType, byte[] plain, byte[] iv16);          // fragment only, no 5-byte header
    public byte[] open(int contentType, byte[] record) throws TlsException; // inverse; throws on MAC/padding failure
}
```
Only the record FRAGMENT is handled here — the 5-byte header
(`type || 03 03 || uint16 length`) is written/parsed by `TlsClient`, since
framing needs the socket and this class must stay javax-free. `seal` always
writes with the CLIENT keys, `open` always reads with the SERVER keys; the two
64-bit sequence numbers start at 0 and step once per successfully processed
record, and are never reset here (this object is only constructed AFTER
ChangeCipherSpec — every handshake record before CCS is plaintext and never
reaches this class). A failed `open()` does NOT advance `seqIn`. Side channels:
`open()`'s padding and MAC checks are the Lucky-13 / padding-oracle surface, so
they check all 256 possible padding positions with a fixed iteration count and
no early exit, always recompute and compare the MAC (even when padding is
already known bad), and throw ONE exception with ONE message for both —
measured on desktop JDK, a valid-padding record and a single-corrupted-pad-byte
record of identical length differ by ~0ns out of ~14us. One small, accepted
residual leak remains (documented in the class's own header): the number of
SHA-1 compression blocks in the recomputed MAC still tracks the claimed
padding length by ~1.5us out of ~13us at the widest span; closing it needs a
constant-block-count HMAC this codebase does not have, and is judged
acceptable since the first bad record kills the connection (one measurement
per full RSA handshake).

### nok.core.tls.TlsClient  (handshake state machine + application data)

```java
public final class TlsClient {
    public TlsClient(java.io.InputStream netIn, java.io.OutputStream netOut, String host, byte[] pinnedRootDer);
    public void handshake() throws java.io.IOException;      // full flow; throws TlsException on any failure
    public void write(byte[] appData) throws java.io.IOException;
    public byte[] read() throws java.io.IOException;         // null once the server has sent close_notify
    public void close();                                      // best-effort close_notify + stream close
    // public so the desktop suite can pin them against a JCA oracle:
    public static byte[] masterSecret(byte[] preMaster, byte[] clientRandom, byte[] serverRandom);
    public static byte[] keyBlock(byte[] master, byte[] clientRandom, byte[] serverRandom);
    public static byte[] rsaEncryptPkcs1(byte[] modulus, byte[] pubExp, byte[] msg) throws TlsException;
}
```
Exactly one suite (`TLS_RSA_WITH_AES_128_CBC_SHA`, `0x00,0x2F`), one version
(TLS 1.2, `03 03`), no resumption, no renegotiation, no client certificates —
a `ServerKeyExchange`, `CertificateRequest`, or a `ServerHello` selecting
anything else all end the connection rather than being tolerated. Static RSA
key exchange means **no forward secrecy**: it is the only key exchange whose
client side is a single modular exponentiation with a small public exponent,
which is what makes it viable on the E71's KVM at all; an attacker who records
a session and later obtains GitHub's private key can decrypt it — a trade
documented here and in the plan, and the reason the LAN bridge is kept as the
default. Takes plain `java.io` streams rather than a `SocketConnection` so it
stays javax-free and the identical handshake code can be proven on a desktop
`java.net.Socket` (`test/manual/TlsLive.java`) before any javax socket wrapper
exists — see the STATUS note at the top of this section. `handshake()` runs
ClientHello -> ServerHello/Certificate/ServerHelloDone -> `X509.verifyChain`
against the pinned root (checked BEFORE any secret is derived) ->
ClientKeyExchange (RSA-encrypted 48-byte premaster) -> key derivation via
`Prf` -> ChangeCipherSpec -> both Finished messages, each covered by a running
transcript hash. Not thread-safe: one connection, one thread.

### nok.core.tls.Prf  (TLS 1.2 PRF, P_SHA256 only)

```java
public final class Prf {
    public static byte[] prf(byte[] secret, String label, byte[] seed, int outLen);
}
```
`PRF(secret,label,seed) = P_hash(secret, label_bytes || seed)`,
`P_hash(secret,s) = HMAC(secret,A(1)||s) || HMAC(secret,A(2)||s) || ...`,
`A(0)=s`, `A(i)=HMAC(secret,A(i-1))`, via `Hmac.sha256` — TLS 1.2 pins every
suite that does not specify otherwise to SHA-256, which covers the one suite
this client speaks. `label` is ASCII bytes with no trailing NUL. Pinned
against the RFC 5246 PRF-SHA256 known-answer vector in `test/TestPrf.java`.

### nok.core.Fallback  (the direct-then-bridge decision; nothing else)

```java
public final class Fallback {
    public interface Leg {
        Object run(boolean direct) throws IOException;  // true = direct-TLS attempt, false = bridge
    }
    public static Object run(boolean tryDirect, Leg leg) throws IOException;
}
```
The one seam `nok.sync.GitHub.send` routes every API call through, so the
try-direct/fall-back-to-bridge rule exists exactly once rather than once per
endpoint. `run`: if `tryDirect`, calls `leg.run(true)` inside a catch of
`Throwable` (not `IOException`) and returns its result if non-null; on ANY
throw or a null result, falls through to `leg.run(false)` (the bridge), whose
own result or exception is returned/thrown as-is, uncaught. The wide catch is
deliberate: the direct leg drives a hand-rolled TLS stack whose failures are
not all checked (a malformed certificate can surface as
`ArrayIndexOutOfBoundsException`, a big handshake on a ~2MB heap as
`OutOfMemoryError`), and none of those may strand a user who has a working
bridge configured. The direct failure is swallowed silently — not rethrown,
not logged, not surfaced to `SyncListener` — because it is not an error yet,
it is a transport that did not work out; the bridge's result (success or its
own `IOException`) is the one the caller sees. `run` keeps no state across
calls: a failed direct attempt is retried, not disabled, on the next call.
`Object` (not `HttpResp`) is the return type because `nok.core` may not import
anything `nok.sys` — the one caller (`GitHub.send`) casts it back. Pinned by
`test/TestDirectFallback.java` (26 assertions): direct-succeeds skips the
bridge entirely; `IOException`/`RuntimeException`/`Error`/null from the direct
leg all fall back; a failing bridge's own exception still surfaces; a null
`Leg` throws `IOException` rather than `NullPointerException`; repeated calls
are independent (no sticky disable).

---

## nok.sys.Config  (RMS-backed key-value store; RecordStore name "nokcfg")

```java
public final class Config {
    public static void load();                            // safe to call repeatedly
    public static String get(String key, String def);
    public static int getInt(String key, int def);
    public static void set(String key, String value);     // persists immediately
}
```
Serialization: single record, DataOutputStream: writeInt(count) then writeUTF(key)/writeUTF(value) pairs.
Known keys: `vault` (file URL, trailing '/'), `gh.owner`, `gh.repo`, `gh.branch` (default "main"),
`gh.token`, `gh.api` (default "https://api.github.com"), `sync.auto` ("1"/"0", default "1"),
`sync.interval` (minutes, default "15"), `sync.strategy` ("both"|"local"|"remote", default "both"),
`gh.direct` ("1"/"0", default "0" — opt into the native-TLS direct path, Settings "Direct GitHub (beta)").

## nok.sys.Files  (JSR-75 wrapper; `rel` paths are vault-relative, '/'-separated, no leading '/')

```java
public final class Files {
    public Files(String vaultUrl);                 // e.g. "file:///E:/Notes/" — MUST end with '/'
    public String vaultUrl();
    public byte[] read(String rel) throws IOException;
    public void write(String rel, byte[] data) throws IOException;   // auto-creates parent dirs, truncates
    public boolean exists(String rel);
    public boolean isDir(String rel);
    public void delete(String rel) throws IOException;               // file or empty dir
    public void mkdirs(String rel) throws IOException;
    public Vector list(String rel) throws IOException;   // child names, dirs end with '/'; "" = vault root; sorted dirs-first
    public long modified(String rel);                    // 0 on error
    public long size(String rel);                        // -1 on error
    public void rename(String rel, String newName) throws IOException; // newName = plain name, same dir
    public void scanAll(String rel, Vector out);         // recursive; adds rel paths of FILES only; skips ".noksidian/" and names starting with "."
    public static Vector listRoots();                    // Vector of String like "E:/" (from FileSystemRegistry)
}
```
File URL building: vaultUrl + percent-encoded rel (encode space as %20 and '%' as %25 per segment,
leave other chars incl. non-ASCII as-is). Every FileConnection MUST be closed in finally.
write(): open with Connector.READ_WRITE, create() if !exists, truncate(0), then OutputStream.

## nok.sys.HttpResp

```java
public final class HttpResp {
    public int code;
    public byte[] body;          // never null (empty array ok)
    public Hashtable headers;    // lowercase header name -> String value (subset is fine)
    public String bodyText();    // body as UTF-8 String ("" if empty)
}
```

## nok.sys.Http

```java
public final class Http {
    public static HttpResp request(String method, String url, Hashtable headers, byte[] body)
        throws IOException;
    public static HttpResp requestDirect(String method, String url, Hashtable headers, byte[] body)
        throws IOException;   // url MUST be https://; over nok.sys.TlsSocket, not javax.microedition.io
}
```
- Connector.open(url, Connector.READ_WRITE, true) cast to HttpConnection (works for https too).
- setRequestMethod, setRequestProperty for each header; always set "User-Agent: Noksidian/1.0"
  and "Connection: close". If body != null set "Content-Length" and write it.
- Read full response body (getLength() when >=0 else read to EOF, 4KB chunks).
- Capture response headers: etag, location, content-type, x-ratelimit-remaining.
- Follow up to 3 redirects (301/302/303/307) for GET only (re-open with Location).
- Close connection + streams in finally.
- `requestDirect`: bypasses javax.microedition.io entirely and speaks HTTP/1.1 by hand
  (request line, header block, chunked/Content-Length/EOF body de-framing) over one
  `nok.sys.TlsSocket` per call, torn down after. Same redirect loop, header whitelist and
  `HttpResp` shape as `request`, so a caller cannot tell the transports apart. A non-`https://`
  url, a redirect leaving https, a malformed status line, or a header carrying a CR/LF all
  throw `IOException` rather than downgrading or injecting. Opt-in and never load-bearing —
  every caller (`GitHub.send` via `nok.core.Fallback`) falls back to `request` over the bridge
  when this throws.

---

## nok.sys.TlsSocket  (MIDP end of the native TLS client; this package MAY import javax.microedition.io)

```java
public final class TlsSocket {
    public TlsSocket(String host, int port) throws IOException;   // connects + hands off to TlsClient.handshake()
    public java.io.OutputStream out();     // buffers; emits one TLS record per flush()
    public java.io.InputStream in();       // -1 once the peer sends close_notify
    public void close();                   // best-effort close_notify, then streams, then the socket
}
```
Opens `socket://host:port` (`SocketConnection`, `DELAY` off best-effort), loads the pinned root
from the jar (`/tls/usertrust-rsa-root.der`) and constructs/runs a `TlsClient` over the socket's
streams — the only bridge between the javax-free crypto/handshake stack and a real MIDP
connection, and deliberately the one class in this feature that is NOT desktop-testable. The
constructor BLOCKS on DNS, on a MIDP "allow network access?" prompt, on the TCP connect, and then
on the handshake's RSA modular exponentiations (real seconds on a 369 MHz ARM11) — callers MUST be
on a worker thread, never the MIDP event thread. Any failure during construction (missing pinned
root, refused permission, dead radio, a certificate that does not verify) tears down everything
already opened and rethrows; nothing half-open is left behind. One connection, one request/response
exchange, then `close()` — no pooling, no reuse; a fresh `TlsSocket` (and a fresh handshake) is paid
for every single direct API call, unlike the bridge, which pays for exactly one TLS handshake per
`ghproxy.py` process lifetime, not per request. A jar built without `res/tls` cannot construct one
at all (the resource load fails before any socket opens), so a build missing that folder simply
never offers a working direct path — the caller's fallback still applies. `out()`'s stream
`close()` only flushes (the connection itself is owned by `TlsSocket.close()`, and an HTTP
exchange still has a response to read after the request is fully written); `in()`'s stream
`close()` is a no-op for the same reason. `TlsSocket.close()` itself is idempotent, never
throws, and does NOT flush `out()` — it is a teardown that also runs on the failure path, so
callers must flush (or close) the stream they wrote to before calling it.

---

## nok.sync.GhEntry

```java
public final class GhEntry {
    public String path;
    public String sha;
    public long size;
    public GhEntry(String path, String sha, long size);
}
```

## nok.sync.GitHub  (REST v3 client; reads Config each call — no cached fields)

```java
public final class GitHub {
    public GitHub();
    public boolean configured();                       // owner+repo+token all non-empty
    public String apiBase();                           // Config gh.api trimmed of trailing '/'
    public Vector listTree() throws IOException;       // Vector of GhEntry (blobs only)
    public byte[] getBlob(String sha) throws IOException;
    public String putFile(String path, byte[] content, String knownSha, String message)
        throws IOException;                            // returns NEW blob sha
    public void deleteFile(String path, String sha, String message) throws IOException;
    public String test();                              // null if OK else human-readable error
}
```
- listTree: GET {base}/repos/{o}/{r}/git/trees/{branch}?recursive=1 ; parse "tree" array,
  keep entries with "type"=="blob"; if "truncated" is true → throw IOException("repo too large").
  404 → throw IOException("repo or branch not found").
- getBlob: GET {base}/repos/{o}/{r}/git/blobs/{sha} → json "content" base64 (may contain \n) → decode.
- putFile: PUT {base}/repos/{o}/{r}/contents/{urlEncodedPath} body {"message","content"(b64),"branch","sha"?}
  knownSha null → omit "sha" (create). Parse response "content"."sha". 409/422 → IOException("conflict: <path>").
- deleteFile: DELETE .../contents/{path} with {"message","sha","branch"}.
- Headers on every call: Authorization: "token " + gh.token ; Accept: "application/vnd.github+json".
- Non-2xx: parse json "message" if possible, throw IOException("HTTP <code> <message>").
- Every endpoint routes through a private `send(method,path,headers,body)` seam: when Config
  `gh.direct` is "1" it tries `Http.requestDirect(method, "https://api.github.com"+path, ...)`
  first via `nok.core.Fallback`, falling back to the unchanged bridge path
  (`Http.request(method, apiBase()+path, ...)`) on ANY failure from the direct leg. The direct
  base is the fixed constant `https://api.github.com`, never `apiBase()` — the direct transport
  pins GitHub's own certificate chain, so pointing it at an Enterprise host or the bridge could
  only fail the handshake. `gh.direct` defaults to "0"; a user who never sets it sees no change
  in behavior at all.

## nok.sync.SyncListener

```java
public interface SyncListener {
    void syncStatus(String msg);                 // short progress line, any thread
    void syncDone(boolean ok, String summary);   // end of a sync pass
}
```

## nok.sync.Sync  (engine; owns ONE worker thread + one java.util.Timer)

```java
public final class Sync {
    public Sync(Files files, SyncListener listener);
    public void start();                    // starts worker; if sync.auto=1 schedule periodic + initial (5s) sync
    public void stop();
    public void requestSync(String reason); // async, coalesced; no-op if unconfigured
    public void noteSaved(String rel);      // debounce: sync ~20s after last save
    public boolean isSyncing();
    public String lastSummary();            // "" initially
}
```
State file `.noksidian/state.json`:
`{"files":{"<path>":{"sha":"...","bin":{"sz":123,"mt":456}?}},"last":<millis>}`
(md entries: sha only + base copy exists; binary entries: sha + recorded size/mtime).
Base copies of markdown files at `.noksidian/base/<path>` (exact remote/base bytes at last sync).

Sync pass algorithm (worker thread):
1. If !github.configured() → done("not configured").
2. remote = listTree(); drop paths under ".noksidian/", ".git", ".github/", ".obsidian/" (those stay
   remote-only), and remote blobs > 1,500,000 bytes (log skip).
3. local = files.scanAll("") (already skips .noksidian + dotfiles).
4. state = parse state.json (missing → empty).
5. For each path in union(remote, local, state):
   - remote only, no state  → PULL (write file + base copy if md; record sha [+bin sz/mt]).
   - remote only, in state  → was deleted locally → gh.deleteFile, drop state.
   - local only, no state   → PUSH (create), record.
   - local only, in state   → deleted remotely → move local to ".noksidian/trash/<path>", drop state+base.
   - both, no state (first contact): md → merge3(base="", local, remote, strategy); write merged
     locally, PUSH with remote sha; binary → keep local, save remote bytes as sibling
     "<base> (remote).<ext>", PUSH local with remote sha.
   - both + state:
     * remoteSha == state.sha:
         md: local bytes == base copy → nothing; else PUSH (sha=state.sha), update base+state.
         bin: size/mtime == recorded → nothing; else PUSH.
     * remoteSha != state.sha:
         md: local == base → PULL (overwrite local + base, update sha).
             local != base → PULL remote bytes, merge3(base, local, remote, strategy);
             write merged locally + PUSH merged (sha=remoteSha); if result.conflict, count it;
             update base to merged, state to new sha.
         bin: local unmodified → PULL; modified → save remote as "<base> (remote).<ext>", PUSH local.
6. Save state.json (also after every 10 mutations). Commit messages: "Noksidian: update|add|delete <path>".
7. Failures: an op-level IOException aborts the pass; report via syncDone(false, msg) and schedule
   retry with backoff 60s → 2m → 5m → 15m (reset on success). Success → syncDone(true, "±N pulled, N pushed, N merged").
Strategy mapping from Config sync.strategy: "both"→KEEP_BOTH, "local"→PREFER_LOCAL, "remote"→PREFER_REMOTE.
Coalescing: boolean pending flag; worker loops while pending. All file+network IO on worker thread only.
Text ops use UTF-8. requestSync also wakes backoff wait early.

---

## UI common notes
- Obtain Display via midlet.disp (public field). Colors: Obsidian purple accent 0x7C3AED.
- All Displayable classes get a reference to `NoksidianMIDlet` in the constructor.
- Long operations (file IO ok-ish, network NEVER) must not run on the UI event thread.

## nok.NoksidianMIDlet

```java
public class NoksidianMIDlet extends MIDlet implements SyncListener {
    public Display disp;
    public Files files;          // null until vault chosen
    public Sync sync;            // null until vault chosen
    public NoteIndex index;      // rebuilt by rebuildIndex()
    protected void startApp();   // Config.load(); vault set ? initVault+showLibrary : welcome->VaultPicker
    protected void pauseApp();
    protected void destroyApp(boolean unconditional);
    public void vaultChosen(String fileUrl);       // save config, initVault(), first-run: offer Settings
    public void initVault();                       // create Files/Sync/NoteIndex, mkdirs .noksidian, sync.start()
    public void rebuildIndex();                    // files.scanAll -> index
    public void showLibrary(String dirRel);
    public void openNote(String rel);              // read file; Viewer (alerts on error)
    public void editNote(String rel);              // Editor (new files: empty content)
    public void openImage(String rel);
    public void openSettings();
    public void showAbout();
    public void searchNotes(String query);         // filename+content search -> results list -> openNote
    public void alertErr(String title, String msg);
    public void show(javax.microedition.lcdui.Displayable d);
    public void back();                            // return to library at last dir
    public void exit();
    // SyncListener impl forwards status to current Library ticker / title.
}
```

## nok.ui.VaultPicker

```java
public final class VaultPicker extends List implements CommandListener {
    public VaultPicker(NoksidianMIDlet m);         // starts at FileSystemRegistry roots
}
```
Navigate roots/dirs (List IMPLICIT). Commands: "Open" (default), "Use this folder" (calls
m.vaultChosen(currentDirUrl)), "New folder", "Back"(up), "Cancel". Show only directories.

## nok.ui.Library

```java
public final class Library extends List implements CommandListener {
    public Library(NoksidianMIDlet m, String dirRel);
    public void refresh();
    public void setStatus(String s);               // shows via setTicker
}
```
Entries: ".." (unless root), folders "name/", then files (only .md + images + txt shown).
Commands: Open (IMPLICIT default), "New note" (asks name → creates "<name>.md" → Editor),
"New folder", "Rename", "Delete" (confirm via Alert with Yes/No), "Search", "Sync now"
(m.sync.requestSync), "Settings", "About", "Exit". Open on folder → m.showLibrary(child);
on .md → m.openNote; on image → m.openImage. New note name input via TextBox screen.

## nok.ui.Editor

```java
public final class Editor extends TextBox implements CommandListener {
    public Editor(NoksidianMIDlet m, String rel, String content);
}
```
TextBox(Path.name(rel), content, max(65536, fallback to getMaxSize()), TextField.ANY).
If content longer than maxSize → alert "too large to edit" and show read-only viewer instead
(constructor can't easily bail — Library/midlet checks length BEFORE constructing; still guard).
Commands: "Save" (files.write UTF-8, sync.noteSaved(rel), m.rebuildIndex(), m.openNote(rel)),
"Cancel" (m.back()).

## nok.ui.Settings

```java
public final class Settings extends Form implements CommandListener {
    public Settings(NoksidianMIDlet m);
}
```
Fields: TextField owner, repo, branch, token (TextField.ANY — token visible; masked input on
Symbian breaks paste), api url, ChoiceGroup "Auto sync" (On/Off), ChoiceGroup interval
(5/15/30/60 min), ChoiceGroup conflicts ("Keep both", "Prefer phone", "Prefer GitHub"), an
info line ("Direct TLS: no bridge, falls back to it") followed by ChoiceGroup "Direct GitHub
(beta)" (Off/On, bound to `gh.direct`, default Off).
Commands: "Save" (Config.set all, alert "Saved", m.back()), "Test" (background thread →
private `testConnection(owner,repo,branch,token,api,direct)` with the ON-SCREEN, possibly-unsaved
field values AND the on-screen `gh.direct` choice → alert result — deliberately NOT
`new GitHub().test()`, since that reads Config and so cannot see an edit the user has not saved
yet), "Change vault" (new VaultPicker), "Back".

`testConnection`'s `direct` parameter follows `GitHub.send`'s rule (direct leg first via
`Http.requestDirect(DIRECT_BASE+path,...)`, `catch (Throwable)`, any throw or non-2xx-from-an-
exception falls through) but NOT `nok.core.Fallback` itself: `Fallback` collapses both legs into
one `Object` and drops the direct failure on the floor, which is correct for a real request but
useless here, where which leg answered (and why the other one did not) IS the result the user
needs — so the two legs are spelled out in `Settings` instead of reusing `Fallback`. Exact
outcomes, verdict shared between legs via a private `verdict(HttpResp)` (2xx→null, 401/403/404→
short reason, else GitHub's own JSON `message` if parseable):
- `direct` on-screen and it succeeds: `"Success! Connected directly to api.github.com (bridge
  not used)."` — the bridge leg is never called.
- `direct` on-screen and it throws (any `Throwable` — a malformed certificate can surface as
  `ArrayIndexOutOfBoundsException`, a big handshake as `OutOfMemoryError` on a ~2MB heap), but the
  bridge then succeeds: `"Success, but over the bridge. Direct GitHub failed: <reason>. Turn
  Direct GitHub off to stop every request trying it first."` — this is the one place a failing
  direct connection becomes visible to the user at all; every real sync request fails the same
  way but silently (see `nok.core.Fallback`).
- `direct` off (on-screen): behavior and message text (`"Success! GitHub connection works."`,
  the 401/403/404/other mappings) are byte-identical to before this feature existed.
- Both legs fail: the bridge's error leads (`bridgeErr`), with `" (direct also failed: <reason>)"`
  appended when direct was attempted — the bridge is what a real request falls back to, so its
  error is the one the user can act on.
`reason(Throwable)` renders the failure as the exception's simple class name, plus its message if
non-empty (an `OutOfMemoryError` carries none).

## nok.ui.Viewer  (the renderer — be thorough)

```java
public final class Viewer extends Canvas implements CommandListener {
    public Viewer(NoksidianMIDlet m);
    public void setNote(String rel, String text);   // parse + layout + repaint, reset scroll
}
```
- Layout pass builds a Vector of draw items (text runs with x,y,font,color,flags; images; rects)
  by word-wrapping spans with Font.stringWidth against width (240 in portrait? use getWidth()
  dynamically — E71 is 320x240).
- Fonts: body Font.getFont(FACE_PROPORTIONAL, PLAIN, SIZE_SMALL); bold/italic via STYLE flags;
  code FACE_MONOSPACE; H1/H2 SIZE_LARGE bold, H3/H4 SIZE_MEDIUM bold, H5/H6 SIZE_SMALL bold.
- Visuals: white bg; black text; T_LINK 0x1A4FBF underlined; T_WIKILINK 0x7C3AED underlined;
  T_TAG 0x7C3AED on 0xEFE7FD rounded pill; inline code / CODE blocks on 0xF2F2F2 (monospace,
  CODE block with left padding + border); QUOTE: 3px 0xB39DDB left bar, gray text; CALLOUT:
  0xEFE7FD box with bold title; HIGHLIGHT bg 0xFFF176; STRIKE line through middle; TASK: draw
  checkbox square, filled + check for checked; HR gray line; HEADING extra top margin;
  TABLE_ROW monospace small; FRONTMATTER: collapsed gray "--- properties ---" box (raw lines, small gray).
- IMAGE blocks & T_IMAGE spans: resolve src — if http(s) show as link text "[img: alt]" (T_LINK);
  else via index.resolve or direct rel path; load bytes files.read, Image.createImage(b,0,b.length)
  inside try/catch(Throwable) → on fail show "[image: name]" placeholder box. Downscale to fit
  content width using Image.getRGB + nearest-neighbor into new mutable Image. Skip decode if
  file > 400000 bytes (placeholder "image too large"). Cache Hashtable src→Image for current note only.
- Scroll: UP/DOWN game actions scroll 48px, clamp [0, contentH-viewH]; scrollbar thumb on right edge.
- Links: layout collects boxes {x,y,w,h,span}. LEFT/RIGHT cycles focus among boxes in view
  (wrap); focused box drawn with 0x7C3AED rounded outline; FIRE activates:
  T_WIKILINK → r=m.index.resolve(target); r!=null ? m.openNote(r) : Alert offer? → create:
  m.editNote(target+".md") after confirm Alert(Yes/No). T_LINK http → m.platformRequest(url)
  wrapped in try/catch, T_IMAGE → m.openImage(resolved), T_TAG → m.searchNotes("#"+tag).
- Commands: "Edit" (m.editNote(rel)), "Back" (m.back()), "Links" (List of all links in note → activate),
  "Top", "Info" (Alert: path, size, words). Key '0' → top. pointer events optional (E71 has none).

## nok.ui.ImageView

```java
public final class ImageView extends Canvas implements CommandListener {
    public ImageView(NoksidianMIDlet m, String rel);
}
```
Fit-to-screen (nearest-neighbor scale), FIRE toggles 1:1 ↔ fit, arrows pan at 1:1,
"Back" command. try/catch(Throwable) on decode → alert + back.
At fit, LEFT/RIGHT flips to the prev/next image of the same folder (nok.core.ImageNav
over Files.list order: images only, dot-names/dirs skipped, wraps at the ends); loads on
a background thread (one at a time), each photo opens fit with pan reset; soft-bar center
shows "n/m" ("..." while loading); a failed sibling load alerts and keeps the current
photo (no kick to library). Listing failure just disables navigation.

---

## Build

`build.sh` compiles src with `-source 1.3 -target 1.3 -bootclasspath` CLDC+MIDP+JSR75 stubs,
preverifies via ProGuard `-microedition`, jars with manifest + `res/icon.png` at jar root, emits JAD.
`test.sh` compiles `nok/core/**` + `test/**` with tools/jdk8 javac (default target) and runs the
three Test mains on the desktop JVM.
