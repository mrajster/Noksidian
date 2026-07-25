import javax.microedition.lcdui.Display;
import javax.microedition.lcdui.Form;
import javax.microedition.midlet.MIDlet;
import java.util.Hashtable;
import nok.sys.Http;
import nok.sys.HttpResp;

/**
 * Exercises the LAST untested link of the direct-TLS path: Http.requestDirect,
 * i.e. HTTP/1.1 request framing and response parsing carried over TlsSocket.
 *
 * TlsProbe already proved the handshake and the raw byte streams under MIDP.
 * The pieces between that and a working sync -- building the request line and
 * headers, Content-Length, reading the status line, folding headers, and
 * terminating the body on a Connection: close stream -- only exist in
 * nok.sys.Http, which cannot run on a desktop JVM because it imports
 * javax.microedition. So it gets its own throwaway MIDlet rather than being
 * taken on trust.
 */
public class HttpProbe extends MIDlet {

    public void startApp() {
        Form f = new Form("Http.requestDirect");
        Display.getDisplay(this).setCurrent(f);
        try {
            Hashtable h = new Hashtable();
            h.put("User-Agent", "Noksidian/1.0");
            h.put("Accept", "application/vnd.github+json");
            long t0 = System.currentTimeMillis();
            HttpResp r = Http.requestDirect("GET",
                    "https://api.github.com/repos/mrajster/Noksidian/releases/latest",
                    h, null);
            long ms = System.currentTimeMillis() - t0;
            f.append("code: " + r.code + "\n");
            f.append("ms: " + ms + "\n");
            f.append("bytes: " + r.body.length + "\n");
            String b = r.bodyText();
            // Pull the release tag out by hand rather than pulling in the JSON
            // parser: this probe is testing transport, not parsing.
            int i = b.indexOf("\"tag_name\"");
            f.append(i < 0 ? "no tag_name in body\n"
                    : "tag: " + b.substring(i, Math.min(i + 30, b.length())) + "\n");
        } catch (Throwable t) {
            f.append("FAILED: " + t.toString() + "\n");
        }
    }

    public void pauseApp() {
    }

    public void destroyApp(boolean unconditional) {
    }
}
