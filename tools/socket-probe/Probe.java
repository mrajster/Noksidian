import javax.microedition.io.Connector;
import javax.microedition.io.SocketConnection;
import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Form;
import javax.microedition.midlet.MIDlet;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Throwaway device gate for the native TLS plan (Task 0). NOT part of Noksidian.
 *
 * The whole native-TLS feature rests on one unverified assumption: that an
 * UNSIGNED MIDlet on stock S60 3rd FP1 may open a raw TCP socket to port 443.
 * The MIDP 2.0.1 GSM/UMTS policy says Low Level Net Access is prompt-gated for
 * the Unidentified Third Party domain (not denied, and with no port list), but
 * the authoritative answer is what THIS handset does, so this probe asks it.
 *
 * Two connects, not one: :443 is the real question, and :80 is the control. If
 * :443 fails while :80 succeeds the device enforces a port policy; if both fail
 * the whole socket permission is refused and the feature is dead on a stock
 * phone; if both succeed the plan proceeds. The distinction decides whether the
 * remaining fourteen tasks are worth building, so it is worth the extra socket.
 */
public class Probe extends MIDlet {

    private Form form;

    public void startApp() {
        form = new Form("Socket probe");
        Display.getDisplay(this).setCurrent(form);
        form.append("Answer YES/NO per line, and note whether"
                + " a permission prompt appeared.\n");
        // 443 first: it is the question. A prompt (if any) fires here, and the
        // user's answer to it may be remembered for the :80 attempt, which is
        // why the control runs second and its prompt behaviour is not evidence.
        probe("api.github.com", 443);
        probe("github.com", 80);
        form.append("\ndone");
    }

    /**
     * Opens one socket and reports the outcome on the form. Catches Throwable,
     * not Exception: a refused permission surfaces as SecurityException (an
     * Error on some stacks), and the point of the probe is to READ that name -
     * an uncaught throw would kill the MIDlet and show nothing.
     */
    private void probe(String host, int port) {
        String url = "socket://" + host + ":" + port;
        SocketConnection sc = null;
        OutputStream os = null;
        InputStream is = null;
        try {
            sc = (SocketConnection) Connector.open(url);
            // Symbian opens lazily: Connector.open can return before the TCP
            // connect happens, so a stream write is what actually proves the
            // connection (and thus that the permission was really granted).
            os = sc.openOutputStream();
            os.write('\n');
            os.flush();
            is = sc.openInputStream();
            form.append("OK   " + port + " open+write\n");
        } catch (Throwable t) {
            form.append("FAIL " + port + " " + t.toString() + "\n");
        } finally {
            // Close in reverse order, each guarded: on a failed open some of
            // these are null, and a close() that throws must not mask the
            // result line already appended above.
            try { if (is != null) { is.close(); } } catch (Throwable t) { }
            try { if (os != null) { os.close(); } } catch (Throwable t) { }
            try { if (sc != null) { sc.close(); } } catch (Throwable t) { }
        }
    }

    public void pauseApp() {
    }

    public void destroyApp(boolean unconditional) {
    }
}
