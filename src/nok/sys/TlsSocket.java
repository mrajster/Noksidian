package nok.sys;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import javax.microedition.io.Connector;
import javax.microedition.io.SocketConnection;

import nok.core.tls.TlsClient;
import nok.core.tls.TlsException;

/**
 * The MIDP end of the hand-rolled TLS 1.2 client: opens a raw
 * socket://host:port SocketConnection, runs TlsClient's handshake over its
 * streams, and hands back plaintext in()/out() streams that the HTTP layer
 * writes a request into and reads a response out of.
 *
 * This class exists because nok.core.tls must not import javax.* (it is
 * compiled against the desktop JDK by test.sh, which is what makes the whole
 * crypto stack testable against an oracle). TlsClient therefore takes plain
 * java.io streams, and something has to supply them from a MIDP connection.
 * That something is this file, and it is deliberately the ONLY TLS code that
 * is not desktop-testable: everything here is socket plumbing and stream
 * adaptation, with no crypto and no wire format.
 *
 * The trust anchor is the single DER certificate bundled at
 * "/tls/usertrust-rsa-root.der" (build.sh copies res/tls into the jar). There
 * is no system trust store on CLDC to fall back on, so a jar built without
 * that resource cannot validate anything and this class refuses to construct
 * rather than connecting unauthenticated - the caller then stays on the
 * existing LAN bridge, which is always the fallback.
 *
 * Threading: the constructor BLOCKS - on DNS, on a MIDP "allow network
 * access?" permission prompt, on the TCP connect, and then on a handshake
 * whose client-side RSA exponentiation costs real seconds on a 369 MHz ARM11.
 * Constructing this on the MIDP event thread freezes the UI and can deadlock
 * against the permission prompt itself. Callers use a worker thread (Sync
 * already has one).
 *
 * Lifetime: one connection, one request/response exchange, then close(). No
 * pooling and no reuse - the handshake is far too expensive to throw away
 * casually, but keeping a socket parked open on a phone radio is worse, and
 * the HTTP layer above sends "Connection: close" anyway.
 */
public final class TlsSocket {

    /**
     * Jar path of the pinned root. Absolute (leading '/') because
     * getResourceAsStream resolves a relative name against this class's
     * package, which would look for "/nok/sys/tls/..." and always miss.
     */
    private static final String ROOT_RES = "/tls/usertrust-rsa-root.der";

    /**
     * Bytes buffered in out() before a record is emitted. One TLS record costs
     * 5 bytes of header plus a 16-byte explicit IV, a 20-byte MAC and up to 16
     * bytes of padding, so small unbuffered writes would spend more bytes on
     * framing than on payload and one AES-CBC pass each. 4096 holds an entire
     * GitHub request line + headers, so the common case is exactly one record
     * per request, and it stays affordable in a ~2MB heap.
     */
    private static final int OUT_BUF = 4096;

    private SocketConnection sock;
    private InputStream netIn;
    private OutputStream netOut;
    private TlsClient tls;

    /**
     * Both adapters are created before the connection exists so that the
     * teardown path in the constructor's finally has a fully-formed object to
     * work with, and so in()/out() can be final and never return null.
     */
    private final Out appOut = new Out();
    private final In appIn = new In();

    private boolean closed;

    /**
     * Connects, handshakes, and returns only when the peer is authenticated
     * against the pinned root and the connection is encrypted. Any failure -
     * missing resource, refused permission, dead radio, bad certificate,
     * hostname mismatch - closes everything this constructor opened and is
     * rethrown; a half-open socket or one whose handshake failed is never
     * left behind for the caller to trip over.
     *
     * host must be the name to verify in the certificate, not an IP literal:
     * X509.verifyChain matches it against the leaf's SAN entries.
     */
    public TlsSocket(String host, int port) throws IOException {
        if (host == null || host.length() == 0) {
            throw new TlsException("TLS: empty host");
        }
        if (port <= 0 || port > 65535) {
            throw new TlsException("TLS: bad port " + port);
        }
        // Loaded before the socket is opened: a jar built without res/tls is a
        // build mistake, not a network condition, and there is no reason to
        // spend a permission prompt and a TCP connect discovering it.
        byte[] root = loadPinnedRoot();

        String url = "socket://" + host + ":" + port;
        boolean ok = false;
        try {
            try {
                // The one-argument overload on purpose: this exact call is what
                // the Task 0 device probe proved an unsigned MIDlet may make to
                // port 443 on stock S60 3rd FP1. It offers no timeout flag, so a
                // handset that has wandered out of range blocks here until the
                // stack gives up - which is survivable only because callers are
                // on a worker thread, never the event thread.
                sock = (SocketConnection) Connector.open(url);
            } catch (IOException e) {
                // The Symbian stack's own message is frequently a bare numeric
                // code; naming the stage and the URL is what makes a failure
                // read off the phone screen actionable.
                throw new IOException("tls open " + url + ": " + e.toString());
            }
            // Nagle off, best effort. The handshake is a run of small writes
            // followed by a read (ClientKeyExchange, ChangeCipherSpec,
            // Finished), which is precisely the pattern where Nagle's algorithm
            // meeting the peer's delayed ACK adds a fixed ~200ms stall. Guarded
            // with Throwable because socket options are optional for a MIDP
            // implementation and an unsupported one must not fail the connect.
            try {
                sock.setSocketOption(SocketConnection.DELAY, 0);
            } catch (Throwable t) {
                // option unsupported; the connection is still fine
            }
            netOut = sock.openOutputStream();
            netIn = sock.openInputStream();
            tls = new TlsClient(netIn, netOut, host, root);
            tls.handshake();
            ok = true;
        } finally {
            // finally rather than catch: this must also run for a
            // RuntimeException or an Error (an OutOfMemoryError mid-handshake
            // is entirely plausible in a ~2MB heap), and it rethrows whatever
            // was in flight without needing to name its type - Java 1.3 has no
            // multi-catch and no try-with-resources.
            if (!ok) {
                close();
            }
        }
    }

    /**
     * Plaintext sink. Buffers, and emits one TLS record per flush(); nothing
     * reaches the wire until flush() or close() is called on it.
     */
    public OutputStream out() {
        return appOut;
    }

    /** Plaintext source. Returns -1 once the peer has sent close_notify. */
    public InputStream in() {
        return appIn;
    }

    /**
     * Tears the connection down: close_notify (if the handshake completed),
     * then the streams, then the socket. Idempotent, never throws, and every
     * step is guarded separately so that one failure cannot prevent the rest -
     * native connection handles are scarce on the E71, and leaking one
     * eventually kills all further networking on the device.
     *
     * Does NOT flush out(): this is a teardown, it runs on the failure path
     * too, and pushing a half-written request onto a connection that is about
     * to be closed helps nobody. Callers flush (or close) the stream they
     * wrote to before they get here.
     */
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (tls != null) {
                // Already best-effort internally, and it closes netIn/netOut
                // itself; the guarded closes below are the path for a
                // constructor that failed before TlsClient existed.
                tls.close();
            }
        } catch (Throwable t) {
            // ignore
        }
        try {
            if (netOut != null) {
                netOut.close();
            }
        } catch (Throwable t) {
            // ignore
        }
        try {
            if (netIn != null) {
                netIn.close();
            }
        } catch (Throwable t) {
            // ignore
        }
        try {
            if (sock != null) {
                sock.close();
            }
        } catch (Throwable t) {
            // ignore
        }
    }

    // ------------------------------------------------------------------
    // internals

    /**
     * Reads the pinned root out of the jar. A missing resource means the jar
     * was packaged without res/tls, which is unrecoverable at runtime and must
     * say so plainly: the alternative would be an unauthenticated connection,
     * so this throws and the caller falls back to the bridge.
     */
    private static byte[] loadPinnedRoot() throws IOException {
        InputStream in = TlsSocket.class.getResourceAsStream(ROOT_RES);
        if (in == null) {
            throw new TlsException("TLS: pinned root " + ROOT_RES
                    + " missing from the jar");
        }
        try {
            // Read to EOF rather than trusting a size: a jar entry's length is
            // not available through getResourceAsStream on CLDC, and the root
            // is ~1.5KB so growth costs nothing.
            ByteArrayOutputStream bo = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[512];
            while (true) {
                int r = in.read(buf, 0, buf.length);
                if (r < 0) {
                    break;
                }
                if (r > 0) {
                    bo.write(buf, 0, r);
                }
            }
            byte[] der = bo.toByteArray();
            if (der.length == 0) {
                throw new TlsException("TLS: pinned root " + ROOT_RES + " is empty");
            }
            return der;
        } finally {
            try {
                in.close();
            } catch (Throwable t) {
                // ignore
            }
        }
    }

    /**
     * Buffering plaintext sink over TlsClient.write.
     *
     * The buffer is the whole point. HTTP request framing is written in small
     * pieces (a method, a URL, a header at a time), and a record per piece
     * would mean a MAC, an AES-CBC pass and 41+ bytes of overhead each - on a
     * 369 MHz phone over a phone radio that is not a micro-optimisation.
     * Anything at least as large as the buffer bypasses it entirely and goes
     * straight to TlsClient, which splits at the 2^14 record limit itself, so
     * a 40KB note body is never copied through here twice.
     */
    private final class Out extends OutputStream {

        private final byte[] buf = new byte[OUT_BUF];
        private int len;

        public void write(int b) throws IOException {
            if (len >= buf.length) {
                flush();
            }
            buf[len++] = (byte) b;
        }

        public void write(byte[] b, int off, int n) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (off < 0 || n < 0 || off + n > b.length || off + n < 0) {
                throw new IndexOutOfBoundsException();
            }
            if (n == 0) {
                return;
            }
            if (n >= buf.length) {
                // Big write: flush what is queued so byte order is preserved,
                // then hand the caller's array to the record layer directly.
                flush();
                tls.write(copy(b, off, n));
                return;
            }
            if (len + n > buf.length) {
                flush();
            }
            System.arraycopy(b, off, buf, len, n);
            len += n;
        }

        /** Emits everything buffered as one TLS record (or none if empty). */
        public void flush() throws IOException {
            if (len == 0) {
                return;
            }
            byte[] rec = copy(buf, 0, len);
            // Cleared BEFORE the write so a failed record cannot be re-sent by
            // a later flush() on the way out through close().
            len = 0;
            tls.write(rec);
        }

        /**
         * Flushes but does NOT close the connection: the socket and the TLS
         * layer belong to TlsSocket.close(), and an HTTP exchange still has a
         * response to read after the request has been fully written.
         */
        public void close() throws IOException {
            flush();
        }

        /** TlsClient.write takes a whole array, and CLDC has no ByteBuffer. */
        private byte[] copy(byte[] b, int off, int n) {
            byte[] c = new byte[n];
            System.arraycopy(b, off, c, 0, n);
            return c;
        }
    }

    /**
     * Plaintext source over TlsClient.read.
     *
     * TlsClient hands back one decrypted record at a time; this serves bytes
     * out of the most recent one and fetches the next only when it is drained.
     * Both read() and read(byte[],int,int) are implemented: InputStream's
     * default bulk read loops over the single-byte form, which would put a
     * virtual call and a bounds check on every byte of a response body.
     */
    private final class In extends InputStream {

        private byte[] chunk = new byte[0];
        private int off;
        private boolean eof;

        public int read() throws IOException {
            if (!fill()) {
                return -1;
            }
            return chunk[off++] & 0xFF;
        }

        public int read(byte[] b, int o, int n) throws IOException {
            if (b == null) {
                throw new NullPointerException();
            }
            if (o < 0 || n < 0 || o + n > b.length || o + n < 0) {
                throw new IndexOutOfBoundsException();
            }
            if (n == 0) {
                return 0;
            }
            if (!fill()) {
                return -1;
            }
            // One record's worth at most, and never a blocking second read:
            // the InputStream contract allows a short count, and waiting for a
            // full buffer would stall a caller that already has enough.
            int take = chunk.length - off;
            if (take > n) {
                take = n;
            }
            System.arraycopy(chunk, off, b, o, take);
            off += take;
            return take;
        }

        /** Bytes readable without blocking, i.e. what is left of this record. */
        public int available() {
            return chunk.length - off;
        }

        /**
         * No-op. The TLS layer and the socket are owned by TlsSocket.close();
         * closing them here would break the common finally-block shape where a
         * caller closes its streams and then the connection.
         */
        public void close() {
        }

        /**
         * Ensures at least one unread byte is in chunk, fetching records until
         * there is one. Returns false at end of stream - which for TlsClient
         * means a received close_notify and NOT a socket that merely went
         * quiet, because a truncated response is a TlsException there.
         *
         * The loop rather than an if: a zero-length application-data record is
         * legal (some stacks send them as an anti-BEAST measure), so a fetch
         * can legitimately yield nothing readable.
         */
        private boolean fill() throws IOException {
            while (off >= chunk.length) {
                if (eof) {
                    return false;
                }
                byte[] next = tls.read();
                if (next == null) {
                    eof = true;
                    chunk = new byte[0];
                    off = 0;
                    return false;
                }
                chunk = next;
                off = 0;
            }
            return true;
        }
    }
}
