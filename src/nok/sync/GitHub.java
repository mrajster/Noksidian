package nok.sync;

import java.io.IOException;
import java.util.Hashtable;
import java.util.Vector;

import nok.core.Base64;
import nok.core.Fallback;
import nok.core.Json;
import nok.core.Path;
import nok.core.Utf8;
import nok.sys.Config;
import nok.sys.Http;
import nok.sys.HttpResp;

/**
 * Minimal GitHub REST v3 client. Reads Config at call time (no cached
 * fields), so settings changes take effect immediately.
 *
 * Endpoints used:
 *   GET    {base}/repos/{o}/{r}/git/trees/{branch}?recursive=1
 *   GET    {base}/repos/{o}/{r}/git/blobs/{sha}
 *   PUT    {base}/repos/{o}/{r}/contents/{path}
 *   DELETE {base}/repos/{o}/{r}/contents/{path}
 *
 * Every call sends Authorization: "token <gh.token>" and
 * Accept: "application/vnd.github+json". Non-2xx responses become
 * IOException("HTTP <code> <message>") with the server's json
 * "message" field when parseable.
 *
 * CLDC 1.1 ships no HTTP client library and no JSON parser, so this client
 * is three hand-rolled layers from this repo stacked together: nok.sys.Http
 * (one blocking exchange over javax.microedition.io), nok.core.Json
 * (parse/write) and nok.core.Base64 (blob payloads). Everything a desktop
 * client would inherit from a library is simply absent: no retries, no
 * pagination, no ETag caching, no typed exception hierarchy. Redirect
 * following is the one such nicety, and it lives a layer down in Http.
 *
 * Only two of GitHub's several file APIs are used, and the split is
 * deliberate. The git trees API with recursive=1 returns the whole branch in
 * ONE request; walking the contents API directory by directory would cost a
 * request per folder, which over a phone radio turns a sync pass into
 * minutes. Writes go through the contents API because a single PUT creates
 * the blob, the tree and the commit at once - the same thing through the git
 * data API is four round trips (blob, tree, commit, ref update) per file.
 *
 * Statelessness is the whole design. Every accessor below re-reads Config,
 * so a token or branch edited in Settings applies to the very next request
 * with no restart and no cache to invalidate; a Config lookup is a Hashtable
 * hit, free next to a network round trip. Instances are throwaway - Sync
 * holds one purely for convenience.
 *
 * Threading: EVERY method here blocks, because Http.request blocks on DNS,
 * the handshake, the transfer, and possibly on a MIDP "allow network
 * access?" permission prompt that only clears when the user answers. None of
 * them may be called from the MIDP event thread. Sync's worker thread is the
 * only caller in the app.
 *
 * On a real E71 gh.api almost never points at api.github.com: the phone's
 * TLS stack tops out at TLS 1.0, so the handshake dies before any HTTP is
 * exchanged. Real deployments point gh.api at the LAN-side TLS bridge in
 * tools/ghproxy.py over plain http, which is why apiBase() keeps any path
 * component of the configured URL - the bridge's optional "--secret WORD"
 * mode expects every request to arrive under /WORD/.
 *
 * Config "gh.direct" = "1" adds a second way out: send() then tries
 * api.github.com over the app's own TLS 1.2 client (Http.requestDirect)
 * first. What it does NOT do any more is drop back to the bridge on any
 * failure whatsoever. That silent rescue was an attacker's switch: the bridge
 * carries "Authorization: token <PAT>" in the clear, so anyone able to break
 * the encrypted leg - by dropping packets, or by answering with a
 * certificate that does not verify - could move every request onto cleartext
 * and read the token off the wire. Two settings now gate it, both defaulting
 * to the safe side:
 *
 *   gh.fallback   "0" (default) - a failed direct attempt is an ERROR the
 *                 user sees. "1" restores the old rescue, behind a consent
 *                 dialog in Settings, and even then a certificate that does
 *                 not verify still refuses to fall back.
 *   gh.tokenguard "1" (default) - a request carrying the token is REFUSED
 *                 rather than sent to a plain-http destination. This is what
 *                 breaks an existing bridge-only install on upgrade, on
 *                 purpose; the refusal text names both ways out.
 *
 * A user who leaves gh.direct off still takes exactly the same code path as
 * before - one bridge request, no direct attempt - up to that guard. That is
 * why every request in this class goes through send(): all three decisions
 * exist once, in nok.core.Fallback, rather than once per endpoint.
 *
 * The URL split follows from that. Endpoints below build a PATH
 * ("/repos/o/r/..."); send() prefixes whichever base the chosen transport
 * needs. Only the bridge base carries a possible path component (the
 * "--secret WORD" prefix), which is exactly why the direct base is a fixed
 * constant and not apiBase().
 *
 * Error strings are user-facing. Sync does not match on them, it prints them
 * verbatim in the status line, so they are worded for a phone screen ("repo
 * too large", "conflict: <path>") rather than for a log file.
 */
public final class GitHub {

    /**
     * Base for the direct-TLS path. Deliberately a constant rather than
     * apiBase(): the direct transport pins GitHub's certificate chain, so
     * pointing it at an Enterprise host or at the bridge could only ever fail
     * the handshake. An Enterprise user leaves gh.direct off and keeps the
     * bridge, which is the default anyway.
     */
    private static final String DIRECT_BASE = "https://api.github.com";

    public GitHub() {
    }

    /** True when gh.owner, gh.repo and gh.token are all non-empty. */
    public boolean configured() {
        // gh.branch is deliberately NOT part of the check: branch() falls back
        // to "main", so a settings form with the branch left blank still syncs.
        return owner().length() > 0 && repo().length() > 0 && token().length() > 0;
    }

    /** Config gh.api (default https://api.github.com) with trailing '/' trimmed. */
    public String apiBase() {
        String s = Config.get("gh.api", "https://api.github.com").trim();
        // repoUrl() appends "/repos/...", so one trailing slash typed into the
        // settings form would produce "//repos/" - a 404 from api.github.com,
        // and a 403 through ghproxy.py --secret WORD, whose prefix test wants
        // the path to start with "/WORD/" exactly. Loop rather than strip once
        // so a pasted "https://host/api/v3//" is fully cleaned; Settings'
        // testConnection() does the same by hand for unsaved fields.
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() == 0) {
            s = "https://api.github.com";
        }
        // Note what is NOT stripped: the path. "http://host:8180/WORD" survives
        // intact because tools/ghproxy.py --secret WORD demands that prefix.
        return s;
    }

    /**
     * Lists all blobs of the configured branch (recursive tree).
     * Throws IOException("repo too large") when the tree is truncated
     * and IOException("repo or branch not found") on 404.
     *
     * This one request is the entire remote side of a sync pass, which makes
     * its completeness safety-critical: Sync treats "in state but absent from
     * the tree" as a remote deletion and moves the local file to trash. A
     * silently truncated tree would therefore read as a mass delete and bin
     * the user's vault, so truncation is a hard failure rather than a
     * best-effort listing. GitHub truncates around 100k entries or 7MB of
     * response, far above any plausible note vault.
     *
     * The tree is passed by branch NAME, which the API accepts as a tree-ish
     * alongside a commit sha. That means every pass sees the branch tip with
     * no extra ref lookup, at the cost of not being able to pin a snapshot -
     * fine here, since Sync re-reconciles from scratch each pass anyway.
     */
    public Vector listTree() throws IOException {
        String path = repoPath() + "/git/trees/" + Path.urlEncodePath(branch())
                + "?recursive=1";
        HttpResp r = send("GET", path, baseHeaders(), null);
        // 404 is intercepted before the generic path because GitHub answers it
        // for several different mistakes - wrong owner/repo, wrong branch, and
        // a private repo whose token lacks the scope to see it - and its own
        // "Not Found" message helps nobody. The wording names the two the user
        // can most easily check.
        if (r.code == 404) {
            throw new IOException("repo or branch not found");
        }
        if (!ok2xx(r.code)) {
            throw httpError(r);
        }
        Hashtable o = parseObj(r);
        if (Json.bool(o, "truncated", false)) {
            throw new IOException("repo too large");
        }
        Vector out = new Vector();
        Vector tree = Json.arr(o.get("tree"));
        if (tree == null) {
            // Json.arr yields null when "tree" is missing or is not an array.
            // Reported as an empty listing rather than an error, which is the
            // right answer on a first sync against a bare branch: Sync then
            // pushes every local file.
            return out;
        }
        int n = tree.size();
        for (int i = 0; i < n; i++) {
            Hashtable e = Json.obj(tree.elementAt(i));
            if (e == null) {
                continue;
            }
            // A recursive tree also lists "tree" entries (directories) and
            // "commit" entries (submodule pointers). Neither has fetchable
            // content, and a directory has no meaning locally - the vault's
            // folders are implied by its file paths.
            if (!"blob".equals(Json.str(e, "type"))) {
                continue;
            }
            String p = Json.str(e, "path");
            String sha = Json.str(e, "sha");
            // Skip rather than throw on a malformed entry: one weird blob must
            // not abort a pass that would otherwise sync hundreds of notes.
            // A missing "size" defaults to 0, which is safe because Sync uses
            // it only as an oversize gate (0 just means "not skipped").
            if (p == null || sha == null) {
                continue;
            }
            out.addElement(new GhEntry(p, sha, Json.num(e, "size", 0)));
        }
        return out;
    }

    /** Fetches a blob by sha and decodes its base64 content. */
    public byte[] getBlob(String sha) throws IOException {
        // No size guard here on purpose - Sync gates on the tree entry's size
        // (MAX_BLOB, ~1.5MB) before calling. It has to: at peak this method
        // holds the raw json body bytes, its String form, the base64 String
        // pulled out of that AND the decoded array, several times the file
        // size live at once in a ~2MB heap.
        // The sha is a hex string straight from listTree, so it needs no
        // encoding; anything else would be a caller bug, not user input.
        String path = repoPath() + "/git/blobs/" + sha;
        HttpResp r = send("GET", path, baseHeaders(), null);
        if (!ok2xx(r.code)) {
            throw httpError(r);
        }
        Hashtable o = parseObj(r);
        String content = Json.str(o, "content");
        if (content == null) {
            throw new IOException("blob " + sha + ": no content");
        }
        String enc = Json.str(o, "encoding");
        // The blobs API may answer with either "base64" or "utf-8" encoding.
        // Under "utf-8" the "content" field is already the literal file text,
        // and base64-decoding it would silently corrupt the note. Anything
        // that is not utf-8 is assumed to be base64.
        if (enc != null && enc.toLowerCase().equals("utf-8")) {
            return utf8(content);
        }
        try {
            // GitHub wraps blob base64 at 60 chars; Base64.decode skips CR/LF
            // itself, so the payload is handed over unclean rather than paying
            // for another full-size String just to strip newlines.
            return Base64.decode(content);
        } catch (IllegalArgumentException e) {
            // Base64 signals corruption with an unchecked exception. Convert
            // it so every failure out of this client is an IOException and no
            // caller has to guard the unchecked path separately.
            throw new IOException("blob " + sha + ": bad base64: " + e.toString());
        }
    }

    /**
     * Creates or updates a file via the contents API. knownSha == null
     * creates; otherwise updates that blob. Returns the NEW blob sha.
     * 409/422 -> IOException("conflict: <path>").
     *
     * knownSha doubles as the optimistic-concurrency token: GitHub refuses the
     * write unless the file on the branch still has exactly that blob sha, so
     * a change pushed from elsewhere between this pass's listTree and this PUT
     * is rejected instead of silently overwritten. Sync does its own three-way
     * merge before ever getting here, so this is a last-resort guard against a
     * race inside the pass rather than the normal conflict path.
     *
     * Returning the NEW sha matters just as much: Sync stores it in
     * state.json, so the next pass compares it against the tree listing and
     * recognises its own write as "unchanged" without downloading the blob
     * back. Drop the return value and every push costs a pull next pass.
     */
    public String putFile(String path, byte[] content, String knownSha, String message)
            throws IOException {
        Hashtable body = new Hashtable();
        // Hashtable rejects null values, so a null message or content is
        // normalised to empty rather than conditionally omitted. Empty content
        // is a legitimate request: it creates a zero-byte file.
        body.put("message", message == null ? "" : message);
        body.put("content", Base64.encode(content == null ? new byte[0] : content));
        body.put("branch", branch());
        // Presence of "sha" is the only thing that makes this an update rather
        // than a create; getting it wrong in either direction is a 4xx, which
        // is why the split is expressed purely by whether the caller had a sha
        // to give instead of by a separate flag.
        if (knownSha != null) {
            body.put("sha", knownSha);
        }
        Hashtable h = baseHeaders();
        h.put("Content-Type", "application/json");
        HttpResp r = send("PUT", contentsPath(path), h, utf8(Json.write(body)));
        // Both codes are collapsed into "the branch moved under our feet",
        // since a stale or missing sha can surface as either. Throwing leaves
        // the local file untouched and aborts the pass, so the next pass
        // re-lists the tree and reconciles against the new remote state. The
        // cost of collapsing them is that a genuine 422 validation error (bad
        // path, oversize content) also reads as "conflict" and loses the
        // server's own message.
        if (r.code == 409 || r.code == 422) {
            throw new IOException("conflict: " + path);
        }
        if (!ok2xx(r.code)) {
            throw httpError(r);
        }
        Hashtable o = parseObj(r);
        Hashtable c = Json.obj(o.get("content"));
        String sha = Json.str(c, "sha");
        if (sha == null) {
            throw new IOException("put " + path + ": no sha in response");
        }
        return sha;
    }

    /** Deletes a file via the contents API (needs its current blob sha). */
    public void deleteFile(String path, String sha, String message) throws IOException {
        Hashtable body = new Hashtable();
        body.put("message", message == null ? "" : message);
        body.put("sha", sha == null ? "" : sha);
        body.put("branch", branch());
        Hashtable h = baseHeaders();
        h.put("Content-Type", "application/json");
        HttpResp r = send("DELETE", contentsPath(path), h, utf8(Json.write(body)));
        if (!ok2xx(r.code)) {
            throw httpError(r);
        }
    }

    /**
     * Connectivity/credentials check. Returns null when everything is
     * fine, else a short human-readable error message. Never throws.
     */
    public String test() {
        if (!configured()) {
            return "not configured (owner, repo and token required)";
        }
        try {
            String path = repoPath() + "/branches/" + Path.urlEncodePath(branch());
            HttpResp r = send("GET", path, baseHeaders(), null);
            if (ok2xx(r.code)) {
                return null;
            }
            if (r.code == 401) {
                return "bad token (HTTP 401)";
            }
            if (r.code == 403) {
                return "access denied or rate limited (HTTP 403)";
            }
            if (r.code == 404) {
                return "repo or branch not found (HTTP 404)";
            }
            return httpError(r).getMessage();
        } catch (Throwable t) {
            return "connection failed: " + t.toString();
        }
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private String owner() {
        return Config.get("gh.owner", "").trim();
    }

    private String repo() {
        return Config.get("gh.repo", "").trim();
    }

    private String branch() {
        String b = Config.get("gh.branch", "main").trim();
        if (b.length() == 0) {
            b = "main";
        }
        return b;
    }

    private String token() {
        return Config.get("gh.token", "").trim();
    }

    // Paths, not URLs: send() owns the base, because which base applies
    // depends on which transport ends up carrying the request.
    //
    // owner/repo go through urlEncodePath for the same reason branch() does at
    // the two call sites above: they are free text typed into Settings, and on
    // the direct transport nok.sys.Http writes the request line by hand. A
    // value carrying a space or a CR/LF would otherwise land verbatim in
    // "GET <target> HTTP/1.1" and split it into extra request lines - the
    // MIDP HttpConnection validated the target for us on the bridge path, and
    // hand-rolled framing gave that guard up. A legitimate owner or repo name
    // is A-Za-z0-9 - _ . only, all of which urlEncodePath passes through
    // unchanged, so nothing that works today changes shape.
    private String repoPath() {
        return "/repos/" + Path.urlEncodePath(owner()) + "/" + Path.urlEncodePath(repo());
    }

    private String contentsPath(String path) {
        return repoPath() + "/contents/" + Path.urlEncodePath(Path.normalize(path));
    }

    /** True when the user has opted into the direct-TLS transport. */
    private static boolean directEnabled() {
        // Read per request like every other setting here, so the Settings
        // toggle takes effect on the very next call with no restart.
        return Config.get("gh.direct", "0").equals("1");
    }

    /**
     * True when the user has explicitly allowed a failed direct attempt to be
     * reissued over the cleartext bridge. Default off, and tested for the
     * dangerous value rather than the safe one, so an absent, empty or
     * hand-edited RMS value lands on strict.
     */
    private static boolean fallbackAllowed() {
        return Config.get("gh.fallback", "0").equals("1");
    }

    /**
     * True while the token guard is armed. Tested against "0" for the mirror
     * of the reason above: this one defaults ON, so anything that is not an
     * explicit opt-out keeps the guard.
     */
    private static boolean tokenGuard() {
        return !Config.get("gh.tokenguard", "1").equals("0");
    }

    /**
     * THE seam. Every request in this class goes through here, which is what
     * makes the direct/bridge decision exist exactly once - a second copy of
     * it that forgot to fall back would be a silent way to break sync for
     * someone whose bridge was fine.
     *
     * path is everything after the base ("/repos/o/r/..."), already encoded.
     * The two legs differ only in which base they prefix and which transport
     * they use; nok.core.Fallback decides between them, owns the wide catch
     * around the direct attempt, and owns both refusals (strict fallback and
     * the token guard) so no endpoint can be added that skips them.
     *
     * The guard's subject is the Authorization header, so what is passed is
     * whether THIS request actually carries one, not whether the class
     * usually sends one. Every endpoint here does (baseHeaders), but an
     * unauthenticated request leaks nothing and has no business being refused.
     */
    private HttpResp send(String method, String path, Hashtable headers, byte[] body)
            throws IOException {
        // Snapshotted into finals because a Java 1.3 inner class can only
        // capture finals. The Leg is stateless and per-call, so nothing here
        // is shared between Sync's worker and the UI thread.
        final String fMethod = method;
        final String fPath = path;
        final Hashtable fHeaders = headers;
        final byte[] fBody = body;
        boolean secret = headers != null && headers.get("Authorization") != null;
        Object r = Fallback.run(directEnabled(), fallbackAllowed(),
                tokenGuard() && secret, apiBase(), new Fallback.Leg() {
            public Object run(boolean direct) throws IOException {
                if (direct) {
                    return Http.requestDirect(fMethod, DIRECT_BASE + fPath, fHeaders, fBody);
                }
                // The bridge path, byte for byte what it always was.
                return Http.request(fMethod, apiBase() + fPath, fHeaders, fBody);
            }
        });
        return (HttpResp) r;
    }

    private Hashtable baseHeaders() {
        Hashtable h = new Hashtable();
        h.put("Authorization", "token " + token());
        h.put("Accept", "application/vnd.github+json");
        return h;
    }

    private static boolean ok2xx(int code) {
        return code >= 200 && code < 300;
    }

    /** Parses the response body as a JSON object; IOException otherwise. */
    private static Hashtable parseObj(HttpResp r) throws IOException {
        Object v;
        try {
            v = Json.parse(r.bodyText());
        } catch (IllegalArgumentException e) {
            throw new IOException("bad json from server: " + e.toString());
        }
        Hashtable o = Json.obj(v);
        if (o == null) {
            throw new IOException("unexpected json from server");
        }
        return o;
    }

    /** Builds IOException("HTTP <code> <message>") from an error response. */
    private static IOException httpError(HttpResp r) {
        String msg = null;
        try {
            Hashtable o = Json.obj(Json.parse(r.bodyText()));
            msg = Json.str(o, "message");
        } catch (Throwable t) {
            // body not json; fall through
        }
        if (msg == null || msg.length() == 0) {
            return new IOException("HTTP " + r.code);
        }
        return new IOException("HTTP " + r.code + " " + msg);
    }

    // nok.core.Utf8, not the platform codec: this encodes request bodies AND,
    // via getBlob's encoding=="utf-8" branch, the literal file text of a pulled
    // note - so an emoji note pulled on that branch must round-trip through the
    // same CESU-8-tolerant codec the write path uses, not the untrusted stack.
    private static byte[] utf8(String s) {
        return Utf8.encode(s);
    }
}
