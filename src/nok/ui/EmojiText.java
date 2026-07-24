package nok.ui;

import java.io.IOException;
import java.util.Hashtable;
import java.util.Vector;

import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;
import javax.microedition.lcdui.Image;

import nok.core.Emoji;

/**
 * The app-wide emoji strip-page cache plus a single-line, emoji-aware
 * measure/draw pair, so any Canvas row - the Viewer's word flow, a file-list
 * label - can size and paint text with inline color glyphs instead of the empty
 * boxes the E71 system font draws for astral emoji.
 *
 * <p>Page cache: {@link #page} owns an 8-slot LRU of decoded /emoji/pN.png
 * strips, hoisted verbatim out of the Viewer so the Viewer's own drawEmoji and
 * every list row now share ONE budget (~256KB decoded) rather than each keeping
 * its own. A page is a slice of the bundled pack, not of any note, so nothing
 * clears it. Paint-thread only (Viewer and the themed lists all paint on the
 * single LCDUI thread), so the LRU touch/evict runs without synchronization,
 * exactly as it did as a Viewer private.
 *
 * <p>Rendering: {@link #width} and {@link #drawClipped} walk the string once,
 * left to right, gating each position with {@link Emoji#maybe} then acting on
 * {@link Emoji#match} - a glyph blits an 18px box (16px art, 1px inset each
 * side), an INVISIBLE result (ZWJ, variation selector, unknown astral) is
 * consumed and drawn as nothing, and everything else stays a run of the caller's
 * font. The walk allocates nothing per call (match/maybe are allocation-free and
 * text is measured/drawn in place with substringWidth/drawSubstring), so a row
 * can re-walk on every repaint exactly like {@link Ui#clip} re-measures today.
 *
 * <p>Degraded (no-pack) mode: when {@link Emoji#available} is false the two
 * methods delegate straight to {@code Ui.plain}/{@code Ui.clip}, so a build
 * shipped without the glyph pack renders and sizes rows byte-for-byte as the
 * pre-pack release did.
 *
 * Java 1.3 / CLDC 1.1 / MIDP 2.0; static-only, never instantiated.
 */
public final class EmojiText {

    /** Rendered glyph art is a 16x16 square within its strip page. */
    private static final int GLYPH = 16;
    /** On-line advance of one glyph box: 16px art + 1px breathing room a side. */
    private static final int ADVANCE = 18;
    /** Clip marker, two ASCII dots to match Ui.clip (never the U+2026 box). */
    private static final String MARK = "..";

    /**
     * Max decoded strip pages held resident at once. Each is one 512x16 PNG
     * (~32KB decoded), so 8 caps the pack's app-wide paint-time footprint at
     * ~256KB no matter how many distinct emoji are on screen. LRU-evicted.
     */
    private static final int PAGE_CAP = 8;
    /**
     * Decoded strip pages, Integer(pageNo) -> Image, bounded to PAGE_CAP. Note-
     * and screen-INDEPENDENT (a page is a slice of the bundled pack), so nothing
     * clears it - the pages one row needs are almost always already resident
     * from the last. Touched (LRU) only on the paint thread via page().
     */
    private static final Hashtable pageCache = new Hashtable();
    /** LRU order for pageCache: element 0 is least-recently-used. */
    private static final Vector pageOrder = new Vector();

    // All-static: never instantiated.
    private EmojiText() {
    }

    /**
     * Returns the decoded strip page n from the LRU cache, loading and inserting
     * it (evicting the least-recently-used page past PAGE_CAP) on a miss. Null
     * when the page could not be loaded, which the caller treats as a blank
     * glyph box. Paint-thread only, so no synchronization.
     */
    public static Image page(int n) {
        Integer key = new Integer(n);
        Object c = pageCache.get(key);
        if (c != null) {
            touchPage(key);
            return (Image) c;
        }
        Image img = loadPage(n);
        if (img == null) {
            return null;
        }
        if (pageCache.size() >= PAGE_CAP && !pageOrder.isEmpty()) {
            Object lru = pageOrder.elementAt(0);
            pageOrder.removeElementAt(0);
            pageCache.remove(lru);
        }
        pageCache.put(key, img);
        pageOrder.addElement(key);
        return img;
    }

    /** Moves key to the most-recently-used end (linear scan, <= 8 entries). */
    private static void touchPage(Object key) {
        for (int i = 0; i < pageOrder.size(); i++) {
            if (pageOrder.elementAt(i).equals(key)) {
                pageOrder.removeElementAt(i);
                break;
            }
        }
        pageOrder.addElement(key);
    }

    /**
     * Decodes strip page n from the jar. IOException (missing/corrupt entry) is
     * a blank glyph box. OutOfMemoryError is recoverable once: drop every
     * resident page to reclaim ~256KB and retry; if it still fails, give up for
     * this paint pass (the box stays blank, no crash).
     */
    private static Image loadPage(int n) {
        try {
            return Image.createImage("/emoji/p" + n + ".png");
        } catch (IOException e) {
            return null;
        } catch (OutOfMemoryError oom) {
            pageCache.clear();
            pageOrder.removeAllElements();
            try {
                return Image.createImage("/emoji/p" + n + ".png");
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /**
     * Pixel width of s laid out on one line with font f: each drawn emoji counts
     * ADVANCE (18) px, INVISIBLE units count zero, and every other stretch is a
     * run of f. Measured in place (substringWidth over runs, match/maybe
     * allocation-free), so it costs nothing to call per repaint. In no-pack mode
     * it is exactly f.stringWidth(Ui.plain(s)) - what the plain-text row draws.
     */
    public static int width(String s, Font f) {
        if (s == null) {
            return 0;
        }
        if (!Emoji.available()) {
            return (f == null) ? 0 : f.stringWidth(Ui.plain(s));
        }
        int n = s.length();
        int w = 0;
        int runStart = 0; // pending text run is [runStart, i)
        int i = 0;
        while (i < n) {
            if (Emoji.maybe(s, i)) {
                int r = Emoji.match(s, i);
                if (r != 0) {
                    if (i > runStart && f != null) {
                        w += f.substringWidth(s, runStart, i - runStart);
                    }
                    if ((r & 0xFFFF) != Emoji.INVISIBLE) {
                        w += ADVANCE;
                    }
                    i += (r >> 16) & 0xFFFF;
                    runStart = i;
                    continue;
                }
            }
            i++;
        }
        if (i > runStart && f != null) {
            w += f.substringWidth(s, runStart, i - runStart);
        }
        return w;
    }

    /**
     * Draws s on one line at (x, y) with the caller's already-set font and
     * color, clipped to maxW pixels: text runs paint with f, emoji glyphs blit
     * from their strip page, INVISIBLE units draw nothing. When the next drawn
     * piece plus a trailing ".." marker would overrun maxW the walk stops and
     * draws the marker (Ui.clip's rule and its "marker itself does not fit ->
     * draw nothing" edge). A glyph whose page failed to load leaves an 18px blank
     * (never a crash). In no-pack mode this is exactly the pre-pack row painter:
     * g.drawString(Ui.clip(s, f, maxW), x, y, TOP|LEFT).
     */
    public static void drawClipped(Graphics g, String s, Font f, int x, int y,
            int maxW) {
        if (g == null || s == null) {
            return;
        }
        if (!Emoji.available()) {
            g.drawString(Ui.clip(s, f, maxW), x, y, Graphics.TOP | Graphics.LEFT);
            return;
        }
        boolean clip = width(s, f) > maxW;
        int ew = (f == null) ? 0 : f.stringWidth(MARK);
        if (clip && ew > maxW) {
            return; // not even the marker fits, as Ui.clip returns ""
        }
        int right = x + (clip ? maxW - ew : maxW); // content must stay left of this
        int gy = glyphY(y, f);
        int n = s.length();
        int px = x;       // x where the pending text run starts
        int runStart = 0; // pending text run is [runStart, i)
        int runW = 0;     // its measured pixel width
        int i = 0;
        while (i < n) {
            int units = 1;
            int glyph = -1; // -1 => plain text char at i (no emoji here)
            if (Emoji.maybe(s, i)) {
                int r = Emoji.match(s, i);
                if (r != 0) {
                    units = (r >> 16) & 0xFFFF;
                    glyph = r & 0xFFFF; // a glyph id, or Emoji.INVISIBLE
                }
            }
            if (glyph < 0) {
                // Plain text: grow the run one char so the cut lands on the same
                // character Ui.clip would stop at (MIDP fonts are unkerned, so
                // summed charWidth equals substringWidth).
                int cw = (f == null) ? 0 : f.charWidth(s.charAt(i));
                if (clip && px + runW + cw > right) {
                    px = drawRun(g, s, runStart, i, runW, px, y);
                    g.drawString(MARK, px, y, Graphics.TOP | Graphics.LEFT);
                    return;
                }
                runW += cw;
                i++;
                continue;
            }
            if (glyph == Emoji.INVISIBLE) {
                // Undrawable filler: flush the text before it, consume its units,
                // draw nothing (drops exactly what Ui.plain drops).
                px = drawRun(g, s, runStart, i, runW, px, y);
                i += units;
                runStart = i;
                runW = 0;
                continue;
            }
            // Visible glyph: an atomic 18px box. If it will not fit alongside the
            // reserved marker, flush what precedes it and stop with "..".
            if (clip && px + runW + ADVANCE > right) {
                px = drawRun(g, s, runStart, i, runW, px, y);
                g.drawString(MARK, px, y, Graphics.TOP | Graphics.LEFT);
                return;
            }
            px = drawRun(g, s, runStart, i, runW, px, y);
            drawGlyph(g, glyph, px, gy);
            px += ADVANCE;
            i += units;
            runStart = i;
            runW = 0;
        }
        // End reached without clipping (only when the whole line fit): trailing
        // text run.
        drawRun(g, s, runStart, n, runW, px, y);
    }

    /** Draws the pending text run s[a..b) at px, returns px advanced by runW. */
    private static int drawRun(Graphics g, String s, int a, int b, int runW,
            int px, int y) {
        if (b > a) {
            g.drawSubstring(s, a, b - a, px, y, Graphics.TOP | Graphics.LEFT);
        }
        return px + runW;
    }

    /** Blits glyph's 16x16 art at px+1, gy; a null/failed page leaves it blank. */
    private static void drawGlyph(Graphics g, int glyph, int px, int gy) {
        Image page = page(Emoji.pageOf(glyph));
        if (page == null) {
            return;
        }
        int slot = Emoji.slotOf(glyph);
        // 0 == Sprite.TRANS_NONE; the one literal avoids importing Sprite.
        g.drawRegion(page, slot * GLYPH, 0, GLYPH, GLYPH, 0, px + 1, gy,
                Graphics.TOP | Graphics.LEFT);
    }

    /**
     * Top y for a 16px glyph centered on font f's line box, clamped to y - 3 so a
     * glyph taller than a small font still sits inside the fh+6 list row (the
     * row's own 3px top padding), never poking above it.
     */
    private static int glyphY(int y, Font f) {
        int gy = y + (((f == null) ? GLYPH : f.getHeight()) - GLYPH) / 2;
        if (gy < y - 3) {
            gy = y - 3;
        }
        return gy;
    }
}
