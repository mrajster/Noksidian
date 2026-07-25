package nok.sys;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Enumeration;
import java.util.Hashtable;

import javax.microedition.io.Connector;
import javax.microedition.io.HttpConnection;

import nok.core.BodyCap;
import nok.core.Utf8;

/**
 * Blocking HTTP engine on top of javax.microedition.io.HttpConnection.
 * Always sends "User-Agent: Noksidian/1.0" and "Connection: close".
 * Follows up to 3 redirects (301/302/303/307) for GET requests.
 * Captures etag / location / content-type / x-ratelimit-remaining
 * response headers under lowercase names. Everything closed in finally.
 *
 * MIDP 2.0 gives us exactly one networking API: Connector.open() returning
 * an HttpConnection. There is no java.net, no URL class, no cookie store, no
 * connection pool and no chunked/gzip handling to opt into - whatever the
 * Symbian stack does is what happens. So this class is deliberately thin: it
 * sets request properties, triggers the exchange, slurps the body and closes
 * everything. Anything smarter (auth headers, JSON, error mapping) lives a
 * layer up in nok.sync.GitHub, and retry/backoff above that in nok.sync.Sync.
 *
 * The same Connector.open() call serves http:// and https://, but on the E71
 * the TLS stack tops out at TLS 1.0, so https://api.github.com cannot be
 * reached at all - the handshake dies before any HTTP is exchanged. Real
 * deployments therefore point gh.api at the LAN-side TLS bridge
 * (tools/ghproxy.py) over plain http. See docs/troubleshooting.md, "Nothing
 * syncs at all (it's TLS)".
 *
 * requestDirect() is the second, opt-in way out (Config "gh.direct"): it
 * bypasses javax.microedition.io entirely and speaks HTTP/1.1 down a
 * nok.sys.TlsSocket, i.e. the app's own TLS 1.2 client. That buys a bridgeless
 * setup at the price of doing by hand everything HttpConnection was doing for
 * us - request framing, the status line, the header block, chunked
 * de-framing - which is what onceDirect() and its helpers below are. The two
 * transports share the redirect loop, the header whitelist and the body
 * readers, so a response looks identical to callers whichever one produced it.
 * The bridge remains the default and the fallback; see nok.core.Fallback.
 *
 * Threading: every method here BLOCKS - on DNS, on the handshake, and
 * potentially on a MIDP "allow network access?" permission prompt that only
 * resolves when the user answers. Calling this from the MIDP event thread
 * freezes the UI (and can deadlock against the prompt itself). Sync runs it
 * on its worker thread; Settings' connection test spawns its own.
 *
 * Redirects are followed for GET only. A POST/PUT/DELETE body has already
 * been written to a now-dead connection and there is no general-purpose way
 * to know whether replaying it is safe, so non-GET redirects are handed back
 * to the caller as-is.
 *
 * Response bodies are capped, by EVERY reader here and on both transports: a
 * declared Content-Length, an unframed read to EOF, and the running total of a
 * chunked body all go through nok.core.BodyCap.accepts. The number and that
 * predicate live in nok.core rather than here because this class imports
 * javax.microedition and so cannot be compiled by ./test.sh at all - the same
 * reason nok.core.Fallback holds the transport decision. See BodyCap for why
 * there is a ceiling and why it is 256KB; what is left here is the wiring,
 * which test/manual/HttpCaps.java covers. DEPENDENT CONSTANT:
 * nok.sync.Sync.MAX_BLOB gates a FILE size, and the blobs API body carrying
 * that file is about 1.37x it once base64'd into JSON, so BodyCap bounds
 * MAX_BLOB at roughly 3/4 of itself - not the other way round.
 */
public final class Http {

    /**
     * Redirect hop budget. Small on purpose: the only redirects expected here
     * are GitHub's own (host canonicalisation, renamed repos), and every extra
     * hop is another full connection setup over a phone radio.
     */
    private static final int MAX_REDIRECTS = 3;

    /**
     * Ceilings on a response header block, for the direct path only (the MIDP
     * stack enforces its own on the bridge path). A server that never sends
     * the blank line terminating the block would otherwise grow a
     * StringBuffer until the heap is gone.
     *
     * Sized well above what GitHub actually sends - around 30 headers and
     * ~2KB, the bulk of it one long access-control-expose-headers list -
     * because tripping one of these is not a hard error but a fallback to the
     * bridge, and a limit set too close to reality would quietly turn the
     * direct transport into dead weight that fails on every single request.
     */
    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADER_BLOCK = 32768;
    private static final int MAX_HEADERS = 100;

    private Http() {
    }

    /**
     * Performs one HTTP exchange, following GET redirects, and returns the
     * status code, body bytes and captured headers. A null or empty method
     * means GET; headers may be null; body is written only for non-null.
     * Non-2xx is NOT an error here - it comes back as an HttpResp with that
     * code, and callers decide what it means.
     */
    public static HttpResp request(String method, String url, Hashtable headers, byte[] body)
            throws IOException {
        return exchange(method, url, headers, body, false);
    }

    /**
     * As {@link #request}, but over nok.sys.TlsSocket - the app's own TLS 1.2
     * client - instead of javax.microedition.io. The url MUST be https://;
     * anything else throws rather than silently downgrading, because the
     * whole point of this path is that the connection is verified against the
     * pinned root in /tls/usertrust-rsa-root.der.
     *
     * Opt-in and never load-bearing: every caller is expected to fall back to
     * {@link #request} over the configured bridge when this throws, which it
     * will do for an unreachable host, a chain that does not verify, a cipher
     * GitHub has stopped offering, or a response this hand-rolled parser
     * cannot make sense of. See nok.core.Fallback and nok.sync.GitHub.send.
     */
    public static HttpResp requestDirect(String method, String url, Hashtable headers,
            byte[] body) throws IOException {
        return exchange(method, url, headers, body, true);
    }

    // ------------------------------------------------------------------
    // shared request path

    /**
     * The redirect loop, shared by both transports. Only the one line that
     * performs an exchange differs between them, so redirect policy, the
     * cross-host credential rule and the hop budget cannot drift apart
     * depending on which transport a user has switched on.
     */
    private static HttpResp exchange(String method, String url, Hashtable headers, byte[] body,
            boolean direct) throws IOException {
        if (url == null || url.length() == 0) {
            throw new IOException("empty url");
        }
        String m = (method == null || method.length() == 0) ? "GET" : method.toUpperCase();
        String cur = url;
        int hops = 0;
        boolean isGet = m.equals("GET");
        while (true) {
            HttpResp r = direct ? onceDirect(m, cur, headers, body)
                    : once(m, cur, headers, body);
            if (isGet && hops < MAX_REDIRECTS && isRedirect(r.code)) {
                String loc = (String) r.headers.get("location");
                if (loc != null && loc.length() > 0) {
                    String next = resolveLocation(cur, loc);
                    // Reassigning the local only: stripAuthorization returns a
                    // copy, so the Hashtable the caller passed in is never
                    // mutated behind its back.
                    if (headers != null && !sameOrigin(cur, next)) {
                        // Cross-origin redirect: never forward credentials to a
                        // foreign host, or to the same host over a WEAKER
                        // scheme (mirrors curl CVE-2018-1000007 / Go /
                        // python-requests). Same-origin redirects keep auth so
                        // e.g. GitHub 301s for renamed private repos still work.
                        headers = stripAuthorization(headers);
                    }
                    cur = next;
                    hops++;
                    continue;
                }
            }
            return r;
        }
    }

    // ------------------------------------------------------------------
    // internals

    /**
     * The redirect codes worth following here. 308 is absent because nothing
     * in this deployment (GitHub or the bridge) has been seen to emit it; a
     * 308 therefore comes back to the caller unfollowed.
     */
    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307;
    }

    // Used only to compare two URLs for same-host-ness, so what matters is
    // that both sides are normalised identically, not that this is a correct
    // URL parser. Hand-rolled because CLDC has no URL class and no regex.
    /** Lowercased authority (host[:port]) of an absolute http(s) URL, or "". */
    private static String authority(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) {
            return "";
        }
        int start = scheme + 3;
        int end = url.indexOf('/', start);
        int q = url.indexOf('?', start);
        // "http://host?x=1" is legal and has no path slash, so the authority
        // ends at whichever of '/' or '?' comes first.
        if (q >= 0 && (end < 0 || q < end)) {
            end = q;
        }
        String a = (end < 0) ? url.substring(start) : url.substring(start, end);
        return a.toLowerCase();
    }

    /** Lowercased scheme of an absolute URL ("https"), or "" when there is
     *  none. Compared, never trusted: onceDirect does its own https check. */
    private static String scheme(String url) {
        int i = url.indexOf("://");
        return (i < 0) ? "" : url.substring(0, i).toLowerCase();
    }

    /**
     * True when two URLs share a scheme AND an authority, which is the
     * question the Authorization header actually turns on. Comparing the
     * authority alone - as this did - made https://api.github.com/x and
     * http://api.github.com/x equal, so a 302 from https to http kept the
     * user's GitHub token and then sent it in cleartext. That is the scheme
     * downgrade curl fixed as CVE-2018-1000007 and that Go and requests both
     * strip on. The direct transport would refuse the http hop anyway
     * (onceDirect is https-only), but the bridge transport has no such guard,
     * and the rule this app is built to keep - the token never goes on the
     * network in the clear - has to hold on both.
     *
     * Two hosts differing only in an explicit default port ("host" vs
     * "host:443") count as different origins here. That is the conservative
     * direction: it drops a credential that could have been kept, which costs
     * a 401 at worst and nothing in this deployment, since GitHub does not
     * redirect between those two forms.
     */
    private static boolean sameOrigin(String a, String b) {
        return scheme(a).equals(scheme(b)) && authority(a).equals(authority(b));
    }

    /** Shallow copy of headers with any Authorization key removed (case-insensitive). */
    private static Hashtable stripAuthorization(Hashtable headers) {
        Hashtable copy = new Hashtable();
        Enumeration k = headers.keys();
        while (k.hasMoreElements()) {
            Object key = k.nextElement();
            // instanceof guard because Hashtable is untyped on CLDC 1.1 (no
            // generics) and the cast would otherwise be a crash waiting for a
            // caller that keys by something else.
            if (key instanceof String && "Authorization".equalsIgnoreCase((String) key)) {
                continue;
            }
            copy.put(key, headers.get(key));
        }
        return copy;
    }

    /**
     * One exchange, no redirect handling. Each stage rewraps its IOException
     * with the URL, and most of them with a stage word too, because the
     * Symbian stack's own messages are frequently just a numeric code, which
     * makes a bug report read off the phone screen impossible to act on.
     * The URL is safe to embed - the token lives in a header, not the URL.
     */
    private static HttpResp once(String method, String url, Hashtable headers, byte[] body)
            throws IOException {
        HttpConnection hc = null;
        InputStream in = null;
        OutputStream out = null;
        try {
            try {
                // The trailing 'true' declares that the caller wants timeout
                // exceptions instead of an indefinite block. Honouring it is
                // optional for the stack, but on a phone that has wandered out
                // of WiFi range the alternative is a worker thread hung for
                // good, so it is worth asking for.
                hc = (HttpConnection) Connector.open(url, Connector.READ_WRITE, true);
            } catch (IOException e) {
                throw new IOException("open " + url + ": " + e.toString());
            }
            hc.setRequestMethod(method);
            // GitHub rejects requests with no User-Agent outright. "close"
            // because nothing here pools connections, and a stack that thinks
            // it is keeping one alive can stall the following read.
            hc.setRequestProperty("User-Agent", "Noksidian/1.0");
            hc.setRequestProperty("Connection", "close");
            if (headers != null) {
                Enumeration k = headers.keys();
                while (k.hasMoreElements()) {
                    String name = (String) k.nextElement();
                    Object val = headers.get(name);
                    if (val != null) {
                        hc.setRequestProperty(name, val.toString());
                    }
                }
            }
            if (body != null) {
                // Set explicitly rather than left to the stack: the body is
                // fully in hand, so declaring its length avoids depending on
                // whatever framing (chunked or none) the stack would pick.
                hc.setRequestProperty("Content-Length", Integer.toString(body.length));
                try {
                    out = hc.openOutputStream();
                    out.write(body);
                    out.close();
                    // Nulled so the finally block skips it: a second close is
                    // not reliably a no-op on MIDP stacks, and anything it
                    // threw would be swallowed there anyway.
                    out = null;
                } catch (IOException e) {
                    throw new IOException("send " + method + " " + url + ": " + e.toString());
                }
            }
            HttpResp r = new HttpResp();
            try {
                // Triggers the actual exchange; can itself throw on CLDC.
                r.code = hc.getResponseCode();
            } catch (IOException e) {
                throw new IOException(method + " " + url + ": " + e.toString());
            }
            captureHeaders(hc, r);
            // Open the input stream only after the response code was read.
            try {
                in = hc.openInputStream();
            } catch (IOException e) {
                // Swallowed rather than thrown: the status code is already in
                // hand and is the useful part. Some stacks refuse to hand over
                // a stream for 4xx/5xx at all, and turning that into an
                // exception would lose the code the caller needs to react to.
                // Cost: GitHub's JSON error message is then unavailable, so
                // GitHub.httpError() degrades to a bare "HTTP <code>".
                in = null; // no body (e.g. 204 / some error codes) -> empty
            }
            if (in != null) {
                try {
                    long len = hc.getLength();
                    // A known length lets us allocate the array once at the
                    // exact size instead of growing a buffer. An OVERSIZE one
                    // is refused here rather than handed to readAll: reading a
                    // body the server has already told us will not fit only
                    // spends the radio to arrive at the same failure, and it
                    // used to be the way to reach the uncapped reader.
                    // getLength() returns -1 whenever the length is unknown
                    // (chunked responses), so readAll() is a normal path here,
                    // not an exotic one - and it is capped too. Note the order:
                    // "unknown" is answered first, so it is never confused with
                    // "unacceptable", which is the confusion the old code made.
                    if (len < 0) {
                        r.body = readAll(in);
                    } else if (BodyCap.accepts(len)) {
                        r.body = readN(in, (int) len);
                    } else {
                        throw new IOException("body too large: " + len);
                    }
                } catch (IOException e) {
                    throw new IOException("read body " + url + ": " + e.toString());
                }
            }
            return r;
        } finally {
            // Streams before the connection, and every close swallows
            // Throwable (not just IOException) so that a stack throwing a
            // RuntimeException on close cannot escape and replace the real
            // failure. Native connection handles are scarce on the E71 -
            // leaking one here eventually kills all further networking.
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable t) {
                    // ignore
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable t) {
                    // ignore
                }
            }
            if (hc != null) {
                try {
                    hc.close();
                } catch (Throwable t) {
                    // ignore
                }
            }
        }
    }

    /**
     * Captures etag / location / content-type / x-ratelimit-remaining under
     * lowercase names. Scans indexed headers first (case-safe on every stack),
     * then falls back to lookups by name for anything still missing.
     */
    private static void captureHeaders(HttpConnection hc, HttpResp r) {
        try {
            // Bounded at 64 rather than looping to the first null pair alone:
            // a stack that never terminates the enumeration would spin here
            // forever, and no response we care about carries 64 headers.
            for (int i = 0; i < 64; i++) {
                String k = hc.getHeaderFieldKey(i);
                String v = hc.getHeaderField(i);
                if (k == null && v == null) {
                    break;
                }
                if (k == null || v == null) {
                    continue; // status-line slot on some stacks
                }
                String lk = k.toLowerCase();
                if (wanted(lk)) {
                    r.headers.put(lk, v);
                }
            }
        } catch (Throwable t) {
            // indexed enumeration unsupported; rely on named lookups below
        }
        grab(hc, r, "etag", "ETag");
        grab(hc, r, "location", "Location");
        grab(hc, r, "content-type", "Content-Type");
        grab(hc, r, "x-ratelimit-remaining", "X-RateLimit-Remaining");
    }

    /**
     * Whitelist of the headers worth keeping. Only "location" is consumed in
     * this file (by the redirect loop); the other three are captured for
     * callers and diagnostics. Capturing wholesale would park a Hashtable of
     * dead strings in a ~2MB heap for every response.
     */
    private static boolean wanted(String lk) {
        return lk.equals("etag") || lk.equals("location")
                || lk.equals("content-type") || lk.equals("x-ratelimit-remaining");
    }

    /**
     * Named-lookup fallback for one header, no-op if the indexed scan already
     * found it. Tries the conventional capitalisation first, then the all
     * lowercase spelling, because MIDP does not promise getHeaderField(name)
     * is case-insensitive, so a stack that compares exactly would miss the
     * other spelling. Wrapped in Throwable because this is the fallback path
     * already - a stack that cannot answer must not take the response down.
     */
    private static void grab(HttpConnection hc, HttpResp r, String lowerName, String typical) {
        if (r.headers.get(lowerName) != null) {
            return;
        }
        try {
            String v = hc.getHeaderField(typical);
            if (v == null) {
                v = hc.getHeaderField(lowerName);
            }
            if (v != null) {
                r.headers.put(lowerName, v);
            }
        } catch (Throwable t) {
            // header not available; skip
        }
    }

    // ------------------------------------------------------------------
    // direct transport: HTTP/1.1 by hand over nok.sys.TlsSocket

    /**
     * One exchange over the app's own TLS client, no redirect handling. The
     * shape mirrors once() deliberately - same argument list, same HttpResp,
     * same "non-2xx is not an error" rule - so exchange() can pick either.
     *
     * Everything HttpConnection used to do is done explicitly here, and every
     * failure mode of that hand work (a status line that is not one, a chunk
     * header that is not hex, a header block with no end) is an IOException,
     * because the caller's answer to all of them is the same: fall back to the
     * bridge. Nothing is retried at this level.
     */
    private static HttpResp onceDirect(String method, String url, Hashtable headers, byte[] body)
            throws IOException {
        int scheme = url.indexOf("://");
        // https only, and not as a formality: TlsSocket verifies the chain
        // against the pinned root, so accepting an http:// url here would be
        // a silent downgrade of the one property this transport exists for.
        // A redirect that leaves https therefore lands as an exception and
        // the caller falls back to the bridge, which is the right outcome.
        if (scheme < 0 || !url.substring(0, scheme).toLowerCase().equals("https")) {
            throw new IOException("direct: not an https url: " + url);
        }
        // Reuses the same authority parser the redirect logic compares hosts
        // with, so "same host" there and "who we connect to" here can never
        // disagree. It yields host[:port], lowercased.
        String auth = authority(url);
        String host = auth;
        int port = 443;
        int colon = auth.indexOf(':');
        if (colon >= 0) {
            host = auth.substring(0, colon);
            try {
                port = Integer.parseInt(auth.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                throw new IOException("direct: bad port in " + url);
            }
        }
        if (host.length() == 0 || port < 1 || port > 65535) {
            throw new IOException("direct: bad authority in " + url);
        }
        // Built before the socket is opened: a malformed header (see the CR/LF
        // guard in buildRequest) then costs nothing instead of a handshake.
        byte[] head = buildRequest(method, requestTarget(url), auth, headers, body);
        TlsSocket s = null;
        try {
            s = new TlsSocket(host, port);
            OutputStream out = s.out();
            out.write(head);
            if (body != null && body.length > 0) {
                out.write(body);
            }
            // One flush, not one per write: TlsSocket emits a TLS record per
            // flush, and splitting a small request across two records is both
            // wasteful and a well-known way to confuse middleboxes.
            out.flush();
            return readResponse(s.in());
        } finally {
            // Swallows Throwable for the same reason once()'s finally does:
            // a close that fails must not replace the real failure, and a
            // leaked socket handle eventually kills all further networking.
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable t) {
                    // ignore
                }
            }
        }
    }

    /**
     * Serialises the request line and header block. The four framing headers
     * are written by us and stripped from the caller's table (see reserved):
     * a second Host or Content-Length is a parsing ambiguity, not an
     * override, and on the bridge path setRequestProperty collapses them for
     * us. Nothing in this app sets any of the four anyway.
     */
    private static byte[] buildRequest(String method, String target, String hostHeader,
            Hashtable headers, byte[] body) throws IOException {
        // Same guard as the header check below, applied to the request line
        // itself. It is framed by two spaces and terminated by CRLF, so a
        // method or target carrying a space, a CR or an LF does not merely
        // look wrong - it splits the line, and everything after the split is
        // read by the server as another request. The paths this app builds are
        // percent-encoded (nok.core.Path.urlEncodePath) and cannot contain
        // any of those, but that is a property of the caller, and this is the
        // layer that HttpConnection used to police on the bridge path.
        if (!requestLineSafe(method) || !requestLineSafe(target)) {
            throw new IOException("direct: illegal request line");
        }
        // The Host header was the one header written below WITHOUT this check,
        // even though it is assembled from a URL that can arrive in a Location
        // header. readLine strips a single trailing CR, so an INTERIOR bare CR
        // in a redirect target survives into the authority and was emitted as
        // "Host: api.github.com:443<CR><CR><LF>". No LF can reach here - it is
        // what terminates the line readLine returned - so this was not request
        // splitting, and TlsSocket still connects to the genuine pinned host;
        // it was simply a hole in the header the CR/LF guard exists to protect.
        // requestLineSafe rather than hasCtl because an authority is the same
        // kind of field as a request target: a space in it is as wrong as a CR.
        if (hostHeader == null || !requestLineSafe(hostHeader)) {
            throw new IOException("direct: illegal Host header");
        }
        StringBuffer sb = new StringBuffer(256);
        sb.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(hostHeader).append("\r\n");
        // GitHub rejects requests with no User-Agent outright. "close" because
        // nothing here pools connections - the TlsSocket is torn down after
        // every exchange - and a server that thinks it is keeping one alive
        // would stall the read below waiting for an EOF that never comes.
        sb.append("User-Agent: Noksidian/1.0\r\n");
        sb.append("Connection: close\r\n");
        if (body != null) {
            // Declared rather than chunked: the body is fully in hand, and
            // chunked request framing would be one more thing to get right.
            sb.append("Content-Length: ").append(Integer.toString(body.length)).append("\r\n");
        }
        if (headers != null) {
            Enumeration k = headers.keys();
            while (k.hasMoreElements()) {
                Object key = k.nextElement();
                // instanceof guard for the same reason stripAuthorization has
                // one: Hashtable is untyped on CLDC 1.1.
                if (!(key instanceof String)) {
                    continue;
                }
                String name = (String) key;
                Object val = headers.get(name);
                if (val == null || reserved(name)) {
                    continue;
                }
                String v = val.toString();
                // Header injection guard. gh.token and the API URL are typed
                // into Settings fields, so a pasted value carrying a CR or LF
                // would otherwise inject whole extra request lines into a
                // request that already carries the user's credentials. The
                // MIDP stack does this check for us on the bridge path.
                if (hasCtl(name) || hasCtl(v)) {
                    throw new IOException("direct: illegal header " + name);
                }
                sb.append(name).append(": ").append(v).append("\r\n");
            }
        }
        sb.append("\r\n");
        // nok.core.Utf8 rather than String.getBytes(): CLDC does not promise
        // what the default encoding is. Header bytes are ASCII here (paths
        // arrive percent-encoded from Path.urlEncodePath, tokens are hex), and
        // UTF-8 is the identity map over ASCII.
        return Utf8.encode(sb.toString());
    }

    /** Headers this method writes itself, which the caller must not duplicate. */
    private static boolean reserved(String name) {
        return "host".equalsIgnoreCase(name)
                || "user-agent".equalsIgnoreCase(name)
                || "connection".equalsIgnoreCase(name)
                || "content-length".equalsIgnoreCase(name)
                || "transfer-encoding".equalsIgnoreCase(name);
    }

    /**
     * True when s is non-empty and made only of visible ASCII (0x21..0x7E),
     * which is exactly what RFC 7230 allows in a method or an origin-form
     * request target. Stricter than hasCtl on purpose: a space is not a
     * control character but is what delimits the three fields of the request
     * line, so it has to be refused here too.
     */
    private static boolean requestLineSafe(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    /** True when s carries a control character, i.e. cannot go in a header. */
    private static boolean hasCtl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    /**
     * The origin-form request target: everything from the path onwards,
     * query included. "https://host" with no path at all becomes "/", which
     * is what HTTP/1.1 requires - an empty target is not a legal request line.
     */
    private static String requestTarget(String url) {
        int scheme = url.indexOf("://");
        int start = scheme + 3;
        int slash = url.indexOf('/', start);
        int q = url.indexOf('?', start);
        if (slash >= 0 && (q < 0 || slash < q)) {
            return url.substring(slash);
        }
        // "https://host?x=1" is legal and has no path slash; the target still
        // needs one in front of the query.
        if (q >= 0) {
            return "/" + url.substring(q);
        }
        return "/";
    }

    /**
     * Reads a whole response: status line, header block, body. Fills the same
     * HttpResp shape once() does, and captures exactly the same whitelisted
     * headers (see wanted), so a caller cannot tell the transports apart.
     */
    private static HttpResp readResponse(InputStream in) throws IOException {
        HttpResp r = new HttpResp();
        // [0] transfer-encoding, [1] content-length. Kept out of r.headers
        // because they are framing for this method only - wanted() does not
        // whitelist them, and callers have no use for them.
        String[] framing = new String[2];
        for (int skips = 0; ; skips++) {
            String status = readLine(in);
            if (status == null) {
                throw new IOException("direct: empty response");
            }
            r.code = statusCode(status);
            // Fresh table per header block so an interim 1xx block cannot
            // leave its headers behind on the real response.
            r.headers = new Hashtable();
            framing[0] = null;
            framing[1] = null;
            readHeaders(in, r, framing);
            // A 1xx is an interim response with its own header block; the real
            // one follows. Nothing here sends "Expect: 100-continue" so this
            // should never fire, but an unconsumed interim block would be
            // parsed as the body. Bounded so a server stuck emitting them
            // cannot spin this loop forever.
            if (r.code < 100 || r.code >= 200 || skips >= 3) {
                break;
            }
        }
        r.body = readBody(in, r.code, framing[0], framing[1]);
        return r;
    }

    /** Status code out of "HTTP/1.1 200 OK"; the reason phrase is unused. */
    private static int statusCode(String statusLine) throws IOException {
        int sp = statusLine.indexOf(' ');
        if (sp < 0) {
            throw new IOException("direct: bad status line '" + clipLine(statusLine) + "'");
        }
        int end = statusLine.indexOf(' ', sp + 1);
        String num = (end < 0) ? statusLine.substring(sp + 1)
                : statusLine.substring(sp + 1, end);
        int c;
        try {
            c = Integer.parseInt(num.trim());
        } catch (NumberFormatException e) {
            throw new IOException("direct: bad status line '" + clipLine(statusLine) + "'");
        }
        // Range-checked because a plausible-looking parse of junk (say a
        // proxy's plain-text error page) would otherwise become an HttpResp
        // the caller treats as a real answer.
        if (c < 100 || c > 599) {
            throw new IOException("direct: bad status code " + c);
        }
        return c;
    }

    /**
     * Consumes the header block up to and including its blank line, keeping
     * the whitelisted headers and the two framing ones. Names are lowercased
     * on the way in, matching once()'s capture convention exactly.
     */
    private static void readHeaders(InputStream in, HttpResp r, String[] framing)
            throws IOException {
        int total = 0;
        for (int i = 0; i < MAX_HEADERS; i++) {
            String line = readLine(in);
            if (line == null || line.length() == 0) {
                return; // blank line ends the block; null is a truncated one
            }
            total += line.length();
            if (total > MAX_HEADER_BLOCK) {
                throw new IOException("direct: header block too large");
            }
            int c = line.indexOf(':');
            // A line with no colon is either an obsolete folded continuation
            // or junk. Skipped rather than fatal: nothing GitHub sends folds,
            // and the headers that matter are all present as their own lines.
            if (c <= 0) {
                continue;
            }
            String name = line.substring(0, c).trim().toLowerCase();
            String val = line.substring(c + 1).trim();
            if (wanted(name)) {
                r.headers.put(name, val);
            } else if (name.equals("transfer-encoding")) {
                framing[0] = val.toLowerCase();
            } else if (name.equals("content-length")) {
                framing[1] = val;
            }
        }
        throw new IOException("direct: too many response headers");
    }

    /**
     * The body, de-framed. GitHub's API answers are chunked far more often
     * than not, so that branch is the normal one here - on the bridge path
     * the MIDP stack hid it entirely.
     */
    private static byte[] readBody(InputStream in, int code, String transferEncoding,
            String contentLength) throws IOException {
        // Statuses defined to carry no body at all. Reading anyway would still
        // work (Connection: close makes EOF the delimiter) but would spend a
        // round trip waiting for the FIN on every one of them.
        if (code == 204 || code == 304 || (code >= 100 && code < 200)) {
            return new byte[0];
        }
        if (transferEncoding != null && transferEncoding.indexOf("chunked") >= 0) {
            return readChunked(in);
        }
        if (contentLength != null) {
            int n;
            try {
                n = Integer.parseInt(contentLength.trim());
            } catch (NumberFormatException e) {
                // Fatal, NOT a fall-through to readAll. This branch used to be
                // inverted in exactly the way that matters: an HONEST length
                // took the capped reader while "-5", "99999999999", "cheese"
                // or "" fell through to the uncapped one, so declaring
                // something absurd was how a server got past the cap.
                throw new IOException("direct: bad Content-Length '"
                        + clipLine(contentLength) + "'");
            }
            if (!BodyCap.accepts(n)) {
                throw new IOException("direct: Content-Length out of range " + n);
            }
            return readN(in, n);
        }
        // No framing header at all: "Connection: close" makes EOF the
        // delimiter, which is exactly what readAll assumes.
        return readAll(in);
    }

    /**
     * RFC 7230 chunked de-framing: size line in hex, that many bytes, CRLF,
     * repeat until a zero-size chunk, then an optional trailer block.
     */
    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(4096);
        // One reusable transfer buffer for the whole body. Reading a chunk
        // into an array of its own would mean a second full-size copy live
        // beside the growing ByteArrayOutputStream, and GitHub is free to send
        // a whole blob as one chunk - which on a ~2MB heap is the difference
        // between working and an OutOfMemoryError. The chunk header is capped
        // at BodyCap.MAX_BODY below, so that copy is bounded by it too.
        byte[] buf = new byte[4096];
        int total = 0;
        while (true) {
            String line = readLine(in);
            if (line == null) {
                throw new IOException("direct: truncated chunked body");
            }
            // Chunk extensions (";name=value") are legal and ignorable.
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            line = line.trim();
            int n;
            try {
                n = Integer.parseInt(line, 16);
            } catch (NumberFormatException e) {
                throw new IOException("direct: bad chunk size '" + clipLine(line) + "'");
            }
            if (!BodyCap.accepts(n)) {
                throw new IOException("direct: bad chunk size " + n);
            }
            if (n == 0) {
                break;
            }
            total += n;
            // Same ceiling applied to the running total: a stream of valid
            // chunks that simply never ends must not grow the buffer past what
            // a single declared body would have been allowed to be.
            if (!BodyCap.accepts(total)) {
                throw new IOException("direct: chunked body too large");
            }
            int left = n;
            while (left > 0) {
                int want = (left < buf.length) ? left : buf.length;
                int got = in.read(buf, 0, want);
                // EOF mid-chunk means the response is truncated. Silently
                // keeping what arrived would hand the JSON parser a half
                // object, which reads as a server bug rather than a dropped
                // connection - so it is fatal, and the caller falls back.
                if (got < 0) {
                    throw new IOException("direct: short chunk");
                }
                bo.write(buf, 0, got);
                left -= got;
            }
            readLine(in); // the CRLF terminating the chunk data
        }
        // Trailer block, discarded: nothing here reads trailers, but they must
        // be consumed before the stream is closed.
        String t;
        do {
            t = readLine(in);
        } while (t != null && t.length() > 0);
        return bo.toByteArray();
    }

    /**
     * One CRLF- (or bare-LF-) terminated line, without its terminator; null
     * at a clean EOF with nothing buffered. Bytes are widened to chars
     * one-for-one, which is right for the ASCII these lines are made of.
     *
     * Byte at a time because there is no pushback available: the body follows
     * the header block on the very same stream, so reading ahead into a buffer
     * would have to hand the surplus back. A header block is a couple of KB,
     * and TlsSocket.in() serves those bytes out of an already-decrypted
     * record, so the per-call cost is an array index, not a syscall.
     */
    private static String readLine(InputStream in) throws IOException {
        StringBuffer sb = new StringBuffer(64);
        while (true) {
            int c = in.read();
            if (c < 0) {
                return (sb.length() > 0) ? sb.toString() : null;
            }
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') {
                    sb.setLength(n - 1);
                }
                return sb.toString();
            }
            sb.append((char) (c & 0xff));
            if (sb.length() > MAX_LINE) {
                throw new IOException("direct: header line too long");
            }
        }
    }

    /** First 60 chars of a line, for an error message read off a phone screen. */
    private static String clipLine(String s) {
        return (s.length() <= 60) ? s : s.substring(0, 60);
    }

    // The loop is required because InputStream.read is free to return a short
    // count on every call. A truncated response must come back as a short
    // array rather than one padded with zero bytes: HttpResp.bodyText()
    // decodes the whole array as UTF-8 and hands it to the JSON parser, which
    // trailing NULs would break in a way that looks like a server bug.
    /** Reads exactly n bytes (or fewer on early EOF). */
    private static byte[] readN(InputStream in, int n) throws IOException {
        if (n <= 0) {
            return new byte[0];
        }
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r < 0) {
                break;
            }
            got += r;
        }
        if (got == n) {
            return b;
        }
        byte[] t = new byte[got];
        System.arraycopy(b, 0, t, 0, got);
        return t;
    }

    // Used when the length is not declared at all, which for GitHub means
    // every chunked response, so this is a normal path and not an exotic one.
    // The chunk size is a compromise: big enough to keep the syscall count
    // down, small enough that the transient buffer plus the growing
    // ByteArrayOutputStream stay affordable in a ~2MB heap.
    /** Reads to EOF in 4KB chunks, up to BodyCap.MAX_BODY. */
    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int total = 0;
        while (true) {
            int r = in.read(buf, 0, buf.length);
            if (r < 0) {
                break;
            }
            if (r > 0) {
                total += r;
                // Checked BEFORE the write, so the buffer never grows past the
                // ceiling even by one doubling. Without this the only limit on
                // a server that just keeps sending is the heap itself, and
                // finding that limit is an OutOfMemoryError, not an IOException.
                if (!BodyCap.accepts(total)) {
                    throw new IOException("body too large");
                }
                bo.write(buf, 0, r);
            }
        }
        return bo.toByteArray();
    }

    // Servers may send absolute URLs, absolute paths or relative references,
    // and CLDC has no URL class to do this for us, so all three cases are
    // handled by hand below. This covers the shapes GitHub and the bridge
    // emit; it is not a full RFC 3986 resolver (no "." / ".." collapsing, and
    // no protocol-relative "//host/path" form).
    /** Resolves a Location header value against the current URL. */
    private static String resolveLocation(String cur, String loc) {
        if (loc.startsWith("http://") || loc.startsWith("https://")) {
            return loc;
        }
        int scheme = cur.indexOf("://");
        if (scheme < 0) {
            return loc;
        }
        // Absolute path: keep scheme+authority from cur, replace everything
        // after it. No '/' after the authority means cur had no path at all.
        if (loc.startsWith("/")) {
            int hostEnd = cur.indexOf('/', scheme + 3);
            if (hostEnd < 0) {
                return cur + loc;
            }
            return cur.substring(0, hostEnd) + loc;
        }
        // Relative reference: resolve against cur's directory. The query
        // string is dropped first because it is not part of the path and
        // must not leak into the resolved target.
        String base = cur;
        int q = base.indexOf('?');
        if (q >= 0) {
            base = base.substring(0, q);
        }
        int lastSlash = base.lastIndexOf('/');
        // A lastSlash at or before scheme+2 is the second slash of "://",
        // i.e. cur is a bare "http://host" with no path, so there is no
        // directory to strip - just append.
        if (lastSlash <= scheme + 2) {
            return base + "/" + loc;
        }
        return base.substring(0, lastSlash + 1) + loc;
    }
}
