import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Form;
import javax.microedition.midlet.MIDlet;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

import nok.sys.TlsSocket;

/**
 * Throwaway live proof of nok.sys.TlsSocket (native-TLS plan, Task 12). NOT
 * part of Noksidian - it is built by tools/tls-probe/build.sh into its own jar
 * and never rides along in the shipped suite.
 *
 * The crypto is already proven: test/manual/TlsLive.java completed a real
 * handshake with api.github.com on the desktop over the identical TlsClient.
 * What is NOT proven, and what this MIDlet exists to answer, is whether that
 * same code survives on a MIDP stack and what it costs there - the client's
 * RSA-2048 encryption of the pre-master secret is one modular exponentiation
 * that a 369 MHz ARM11 running an interpreter may take seconds over. So the
 * handshake time is reported separately from the total: the transfer time is
 * ordinary radio latency, the handshake time is the open question.
 *
 * Everything runs on a worker thread. TlsSocket's constructor blocks through
 * DNS, a possible "allow network access?" permission prompt, the TCP connect
 * and the whole handshake; doing that on the MIDP event thread would freeze
 * the UI and can deadlock against the prompt, which needs that same thread to
 * paint and to deliver the answer.
 */
public class TlsProbe extends MIDlet implements Runnable {

    private static final String HOST = "api.github.com";
    /** /zen returns a one-line body, so the whole response fits on a Form. */
    private static final String PATH = "/zen";

    private Form form;
    private boolean started;

    public void startApp() {
        // startApp() runs again after every pauseApp(); without this guard a
        // task-switch on the phone would launch a second handshake.
        if (started) {
            return;
        }
        started = true;
        form = new Form("TLS probe");
        Display.getDisplay(this).setCurrent(form);
        form.append(HOST + PATH + "\nconnecting...\n");
        new Thread(this).start();
    }

    public void run() {
        TlsSocket s = null;
        long t0 = System.currentTimeMillis();
        try {
            s = new TlsSocket(HOST, 443);
            long t1 = System.currentTimeMillis();
            // Appended the moment it is known rather than at the end: if the
            // transfer afterwards hangs or dies, the number this probe was
            // built to measure is already on screen.
            form.append("handshake " + (t1 - t0) + " ms\n");

            String req = "GET " + PATH + " HTTP/1.1\r\nHost: " + HOST
                    + "\r\nUser-Agent: Noksidian/1.0\r\nConnection: close\r\n\r\n";
            OutputStream os = s.out();
            os.write(req.getBytes("UTF-8"));
            // Nothing leaves the buffer without this: TlsSocket emits one TLS
            // record per flush, and an unflushed request would simply hang.
            os.flush();

            byte[] resp = readAll(s.in());
            long t2 = System.currentTimeMillis();
            String text = new String(resp, "UTF-8");

            int eol = text.indexOf("\r\n");
            form.append("status: " + (eol < 0 ? "(no status line)" : text.substring(0, eol))
                    + "\n");
            int cut = text.indexOf("\r\n\r\n");
            String body = (cut < 0) ? "(no body)" : text.substring(cut + 4).trim();
            // Capped because a Form is a phone screen and an unexpected large
            // response (an error page) would otherwise be unreadable anyway.
            // The body may still carry chunked-transfer framing - this probe
            // speaks no HTTP beyond the request line, by design.
            if (body.length() > 512) {
                body = body.substring(0, 512) + "...";
            }
            form.append("body: " + body + "\n");
            form.append("total " + (t2 - t0) + " ms, " + resp.length + " bytes\n");
        } catch (Throwable t) {
            // Throwable, not Exception: a refused socket permission surfaces as
            // a SecurityException (an Error on some stacks), an OutOfMemoryError
            // mid-handshake is plausible in a ~2MB heap, and a probe that dies
            // silently teaches nothing. The elapsed time goes out too - it says
            // whether the failure was at connect or deep in the handshake.
            form.append("FAIL after " + (System.currentTimeMillis() - t0) + " ms\n");
            form.append(t.toString() + "\n");
            t.printStackTrace();
        } finally {
            if (s != null) {
                s.close();
            }
        }
    }

    /** Reads to end of stream in 1KB chunks; TlsSocket.in() returns -1 at close_notify. */
    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(2048);
        byte[] buf = new byte[1024];
        while (true) {
            int r = in.read(buf, 0, buf.length);
            if (r < 0) {
                break;
            }
            if (r > 0) {
                bo.write(buf, 0, r);
            }
        }
        return bo.toByteArray();
    }

    public void pauseApp() {
    }

    public void destroyApp(boolean unconditional) {
    }
}
