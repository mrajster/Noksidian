// Live end-to-end proof of the hand-rolled TLS 1.2 client against the real
// api.github.com. NOT part of ./test.sh: it needs the network, and the core
// test run must stay hermetic and offline.
//
// This harness exists because TlsClient deliberately takes java.io streams
// rather than a javax.microedition SocketConnection, so the identical code the
// phone will run can be exercised here over a desktop java.net.Socket. That
// makes the whole crypto stack testable against the real server without an
// emulator or a handset in the loop.
//
// Run:  tools/jdk8/bin/javac -Xlint:-options -sourcepath src -d /tmp/live \
//         $(find src/nok/core -name '*.java') test/manual/TlsLive.java
//       tools/jdk8/bin/java -cp /tmp/live:res TlsLive
import nok.core.tls.TlsClient;
import java.io.*;
import java.net.Socket;

public class TlsLive {

    public static void main(String[] args) throws Exception {
        String host = (args.length > 0) ? args[0] : "api.github.com";
        String path = (args.length > 1) ? args[1] : "/zen";
        byte[] root = load("/tls/usertrust-rsa-root.der");
        System.out.println("pinned root: " + root.length + " bytes");

        Socket s = new Socket(host, 443);
        s.setSoTimeout(30000);
        long t0 = System.currentTimeMillis();
        TlsClient tls = new TlsClient(s.getInputStream(), s.getOutputStream(),
                host, root);
        tls.handshake();
        long t1 = System.currentTimeMillis();
        System.out.println("HANDSHAKE OK in " + (t1 - t0) + " ms");

        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nUser-Agent: Noksidian/1.0\r\nConnection: close\r\n\r\n";
        tls.write(req.getBytes("UTF-8"));

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (;;) {
            byte[] chunk = tls.read();
            if (chunk == null) {
                break;
            }
            body.write(chunk, 0, chunk.length);
        }
        long t2 = System.currentTimeMillis();
        tls.close();
        s.close();

        String resp = new String(body.toByteArray(), "UTF-8");
        int cut = resp.indexOf("\r\n\r\n");
        System.out.println("--- response head ---");
        System.out.println(cut < 0 ? resp : resp.substring(0, cut));
        if (cut >= 0) {
            System.out.println("--- body ---");
            System.out.println(resp.substring(cut + 4).trim());
        }
        System.out.println("total " + (t2 - t0) + " ms, " + resp.length() + " bytes");
    }

    /** Reads a bundled resource the same way the MIDlet will on the device. */
    private static byte[] load(String res) throws IOException {
        InputStream in = TlsLive.class.getResourceAsStream(res);
        if (in == null) {
            throw new IOException("resource missing: " + res
                    + " (put res/ on the classpath)");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        for (int n = in.read(buf); n > 0; n = in.read(buf)) {
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }
}
