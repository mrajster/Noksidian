package nok.ui;

import java.io.IOException;
import java.util.Calendar;
import java.util.Timer;
import java.util.TimerTask;
import java.util.Vector;

import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;

import nok.NoksidianMIDlet;
import nok.core.Path;
import nok.sys.Config;

/**
 * Themed vault directory listing (the home screen), fully Canvas-drawn so it
 * honors {@link Theme}. Rows: ".." (MARK_UP unless at the vault root), folders
 * (MARK_FOLDER, trailing '/'), then markdown / image / txt files (every type
 * when ui.showall=1). MARK_NOTE / MARK_IMAGE glyphs mark files; the encryption
 * descriptor "_vault.nkv" is never listed.
 *
 * <p>Right-soft "Open" (or FIRE) opens the selection: a folder navigates in, a
 * markdown note opens the viewer, an image opens the image view. Left-soft
 * "Menu" opens a {@link UiMenu} of vault commands. A sync/status line is drawn
 * under the title. File mutations (new note, folder, rename, delete, move,
 * paste, today, todo) run on a background thread so the paint path never
 * blocks.</p>
 *
 * <p>Threading model: paint runs on the LCDUI event thread; everything that
 * touches JSR-75 (listing, create, rename, delete) runs on a plain worker
 * Thread. The state they share is the row model and the status line; the row
 * model is swapped whole rather than mutated in place, so a half-built list
 * can never be painted, and paint snapshots status into a local before
 * testing it. Every worker body catches Throwable rather than IOException: an
 * uncaught exception on a bare thread takes the whole MIDlet down, and
 * Symbian's JSR-75 throws unchecked IllegalArgumentException for names it
 * dislikes (emoji, leading dot) instead of a checked IOException.</p>
 *
 * <p>Note that no {@link UiList} instance is used here even though one exists:
 * the rows are hand-painted so the status ticker can share the body rect, and
 * because UiList.drawGlyph paints every mark in one color while the folder
 * glyph here has to be Theme.wikilink. Only the MARK_* constants are borrowed
 * from UiList.</p>
 */
public final class Library extends UiScreen
        implements UiListOwner, UiMenuOwner {

    // Left-soft "Menu" items, in the order fixed by CONTRACTS-UI.md. Dispatch
    // in menuSelect is by string, not by index, so this array is the single
    // place the wording lives.
    private static final String[] MENU = {
        "New note", "New folder", "Rename", "Delete",
        "Move", "Cut", "Copy", "Paste", "Search",
        "TODO", "Today", "Sync now", "Settings", "About", "Exit"
    };

    /**
     * Folder the TODO command owns, and the single note inside it. Fixed rather
     * than configurable (unlike daily.folder) because there is one running
     * to-do list, not one per day: the name is what makes the command mean the
     * same thing on every device and after every sync.
     */
    private static final String TODO_DIR = "TODO";
    private static final String TODO_FILE = "Today.md";

    // Prompt modes. All four commands reuse one UiInput screen, so the mode is
    // what tells handleName which action the returned text belongs to. These
    // are NOT indices into MENU.
    private static final int P_NEW_NOTE = 0;
    private static final int P_NEW_FOLDER = 1;
    private static final int P_RENAME = 2;
    private static final int P_SEARCH = 3;
    private static final int P_MOVE = 4;

    /**
     * Clipboard for Cut/Copy: the vault-relative source, or null when empty.
     *
     * <p>Static, because every folder is a NEW Library instance - showLibrary
     * builds one per navigation - so an instance field would be dropped the
     * moment the user walked to the folder they meant to paste into. One
     * clipboard for the app is also what the user expects; there is only one
     * pair of scissors.</p>
     */
    private static String clipRel;
    /** True when clipRel was Cut (paste moves it), false when it was Copied. */
    private static boolean clipCut;

    /** Vault-relative directory this instance lists; "" is the vault root. */
    private final String dirRel;
    /**
     * Cached dirRel.length() == 0. Suppresses the ".." row, makes listBack a
     * no-op, and gates the "noksidian/" filter (that dir only exists at the
     * vault root, so deeper folders must not hide a note of that name).
     */
    private final boolean atRoot;

    // Two parallel Vectors rather than a Vector of row objects: CLDC 1.1 has
    // no generics and one small object per row is real heap pressure in ~2MB,
    // so the mark is a boxed Integer alongside the label instead.
    /** Row model (swapped atomically by refresh so paint never sees a gap). */
    private Vector labels = new Vector();   // String display names
    private Vector marks = new Vector();    // Integer MARK_* per row

    /** Index of the highlighted row into labels; clamped by refresh/paint. */
    private int sel;
    /** Vertical list offset in PIXELS (not rows); 0 at the top of the list. */
    private int scroll;
    /** Ticker text under the title, or null for no ticker band at all. */
    private String status;

    /**
     * Live type-ahead search, or null when none is running. Held as typed (not
     * lowercased) because it is also what the "find:" pill shows.
     */
    private String find;
    /** When the last search character arrived; see FIND_MS. */
    private long findMs;
    /**
     * How long a search stays open between keystrokes. Long enough to type a
     * word on a thumbboard without the buffer resetting mid-name, short enough
     * that coming back to the phone later starts a fresh search rather than
     * appending to whatever was typed before.
     */
    private static final long FIND_MS = 2000;
    /**
     * One timer for the screen's life, re-armed on every search keystroke, so
     * the "find:" pill disappears by itself when the window lapses. Without it
     * nothing repaints after the last keystroke and the pill would sit there
     * claiming a search that has already expired. Held so hideNotify can stop
     * the thread when the library is not on screen.
     */
    private Timer findTimer;
    private TimerTask findTask;

    /** Target of a pending rename prompt. */
    private String renameRel;
    /** Target of a pending move prompt; see startMove. */
    private String moveRel;
    /**
     * Whether renameRel was a markdown file, remembered because the prompt
     * shows a bare name: an extensionless reply then gets ".md" re-appended so
     * renaming "Notes.md" to "Ideas" does not silently drop it from the vault.
     */
    private boolean renameWasMd;

    public Library(NoksidianMIDlet m, String dirRel) {
        super(m, (dirRel == null || dirRel.length() == 0) ? "Noksidian"
                : Path.name(dirRel));
        this.dirRel = (dirRel == null) ? "" : dirRel;
        this.atRoot = this.dirRel.length() == 0;
        this.leftLabel = "Menu";
        this.rightLabel = "Open";
        // The first listing of a directory can pull a JSR-75 permission prompt
        // and hit a slow memory card, so it must not run on the LCDUI thread
        // that is about to paint this screen. The screen therefore appears
        // empty for a moment and fills in when refresh() repaints.
        new Thread(new Runnable() {
            public void run() {
                refresh();
            }
        }).start();
    }

    // ------------------------------------------------------------------
    // Model
    // ------------------------------------------------------------------

    // Does blocking file I/O, so it must never be reached from the LCDUI
    // thread: the constructor and every mutation below call it from a worker.
    // It publishes the new model by plain field assignment rather than under a
    // lock, so paint is never blocked waiting on a slow memory card.
    /** Re-reads the directory into a fresh row model. */
    public void refresh() {
        Vector labs = new Vector();
        Vector mks = new Vector();
        if (!atRoot) {
            labs.addElement("..");
            mks.addElement(new Integer(UiList.MARK_UP));
        }
        if (m.files != null) {
            boolean showAll = "1".equals(Config.get("ui.showall", "0"));
            try {
                // Memory-cached listing: re-entering a folder in one session is
                // prompt-free (the first visit lists, later visits are served
                // from memory until a mutation clears the cache).
                Vector names = m.listDir(dirRel);
                for (int i = 0; i < names.size(); i++) {
                    String name = (String) names.elementAt(i);
                    // Hidden entries, including Obsidian's own .obsidian dir.
                    if (name.length() == 0 || name.charAt(0) == '.') {
                        continue;
                    }
                    // The app dir is "noksidian", not ".noksidian": the real
                    // E71's JSR-75 rejects any path segment starting with '.'
                    // outright, so it cannot be hidden by the rule above and
                    // has to be filtered by name here.
                    if (atRoot && name.equals("noksidian/")) {
                        continue; // app's private sync-state dir
                    }
                    // JSR-75's list() returns directory names with a trailing
                    // '/' and Files.list passes that through; it is the only
                    // type information a listing carries, so the slash is kept
                    // in the label and stripped again in entryRel and
                    // startRename when a real path or a bare name is needed.
                    if (name.endsWith("/")) {
                        labs.addElement(name);
                        mks.addElement(new Integer(UiList.MARK_FOLDER));
                        continue;
                    }
                    if (NoksidianMIDlet.VAULT_DESC.equals(name)) {
                        continue; // encryption descriptor: never listed
                    }
                    // Default view is vault-shaped, not file-manager-shaped:
                    // only the types this app can actually open. ui.showall=1
                    // lifts the filter for people keeping PDFs etc. alongside
                    // their notes (they still cannot be opened, only seen).
                    if (showAll || Path.isMarkdown(name) || Path.isImage(name)
                            || "txt".equals(Path.ext(name))) {
                        labs.addElement(name);
                        mks.addElement(new Integer(Path.isImage(name)
                                ? UiList.MARK_IMAGE : UiList.MARK_NOTE));
                    }
                }
                status = null;
            } catch (Throwable e) {
                // Throwable, not just IOException: this runs on a bare worker
                // thread (constructor), and files.list() can throw a
                // RuntimeException (e.g. a rejected emoji URL on Symbian). An
                // uncaught exception here would kill the whole MIDlet.
                status = "Cannot list " + (atRoot ? "vault" : dirRel);
            }
        }
        // Assign marks before labels: paint keys row count off labels, so a
        // concurrent snapshot never sees new labels paired with stale marks.
        this.marks = mks;
        this.labels = labs;
        // The row under the cursor may have just been deleted or renamed away,
        // so pin the selection back inside the new model rather than resetting
        // it to 0: after a delete the cursor should stay where the user was.
        if (sel >= labs.size()) {
            sel = (labs.size() > 0) ? labs.size() - 1 : 0;
        }
        if (sel < 0) {
            sel = 0;
        }
        repaint();
    }

    /** Sync/status line shown under the title (null clears it). */
    public void setStatus(String s) {
        status = (s == null || s.length() == 0) ? null : s;
        repaint();
    }

    // ------------------------------------------------------------------
    // Painting
    // ------------------------------------------------------------------

    protected void paintBody(Graphics g, int cx, int cy, int cw, int ch) {
        int listY = cy;
        int listH = ch;
        // Snapshot the volatile-ish status once: a worker thread can null it
        // between the emptiness test and the draw, and re-reading the field
        // would then NPE inside the paint path.
        String st = status;
        if (st != null && st.length() > 0) {
            Font sf = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                    Font.SIZE_SMALL);
            int shh = sf.getHeight() + 4;
            // ticker band: subtle bg2 panel with a hr hairline below it, a
            // small accent activity dot, and muted status text.
            g.setColor(Theme.bg2);
            g.fillRect(cx, cy, cw, shh);
            g.setColor(Theme.hr);
            g.drawLine(cx, cy + shh - 1, cx + cw, cy + shh - 1);
            g.setColor(Theme.accent);
            g.fillArc(cx + 4, cy + shh / 2 - 2, 4, 4, 0, 360);
            g.setFont(sf);
            g.setColor(Theme.dimText);
            g.drawString(Ui.clip(st, sf, cw - 15), cx + 12, cy + 2,
                    Graphics.TOP | Graphics.LEFT);
            listY += shh;
            listH -= shh;
        }
        if (listH < 0) {
            listH = 0;
        }
        paintList(g, cx, listY, cw, listH);
        // After the rows, so the pill floats over them rather than under.
        paintFind(g, cx, listY, cw, listH);
    }

    /**
     * Draws the rows into the rect left over below the ticker. Row geometry is
     * recomputed every frame instead of cached because the body font follows
     * Theme.bodySize, which the user can change in Settings at any time.
     */
    private void paintList(Graphics g, int cx, int cy, int cw, int ch) {
        // Snapshot both Vectors once. refresh() swaps the fields wholesale from
        // a worker thread, so re-reading them mid-loop could pair labels with
        // the wrong marks; markAt additionally tolerates a shorter mks.
        Vector labs = labels;
        Vector mks = marks;
        Font f = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                Theme.bodySize);
        int fh = f.getHeight();
        int rowH = fh + 4;
        int n = labs.size();
        int total = n * rowH;
        boolean overflow = total > ch;
        // Scroll is clamped here rather than on key press because the viewport
        // height is only known during paint (full-screen mode, and the ticker
        // steals a variable slice of the body).
        ensureVisible(rowH, ch, n);
        int listW = overflow ? (cw - 5) : cw;
        // Glyph is sized off the font so icons track the chosen text size, with
        // a floor because below ~6px the hand-drawn shapes stop being legible.
        int glyph = fh - 4;
        if (glyph < 6) {
            glyph = 6;
        }
        int textX = cx + 6 + glyph + 4;
        for (int i = 0; i < n; i++) {
            int ry = cy + i * rowH - scroll;
            // Cull off-screen rows: a large vault can hold hundreds of entries
            // and drawString per row is the expensive part of a repaint.
            if (ry + rowH < cy || ry > cy + ch) {
                continue;
            }
            boolean seld = (i == sel);
            int fg;
            if (seld) {
                // selBg tint fill + 3px accent bar down the left edge
                g.setColor(Theme.selBg);
                g.fillRect(cx, ry, listW, rowH);
                g.setColor(Theme.accent);
                g.fillRect(cx, ry, 3, rowH);
                fg = Theme.selText;
            } else {
                fg = Theme.text;
            }
            int gy = ry + (rowH - glyph) / 2;
            drawGlyph(g, markAt(mks, i), cx + 6, gy, glyph, seld);
            g.setFont(f);
            g.setColor(fg);
            String lab = (String) labs.elementAt(i);
            EmojiText.drawClipped(g, lab, f, textX, ry + 2,
                    listW - (textX - cx) - 2);
        }
        if (n == 0) {
            g.setFont(f);
            g.setColor(Theme.faint);
            g.drawString("(empty)", cx + 6, cy + 4,
                    Graphics.TOP | Graphics.LEFT);
        }
        if (overflow) {
            Ui.drawScrollbar(g, cx + cw - 4, cy, ch, total, ch, scroll);
        }
    }

    /**
     * Clamps sel into the model and scrolls the minimum distance needed to put
     * the selected row fully inside the viewport. n is the caller's snapshot of
     * the row count, so sel is re-clamped against it rather than against the
     * live Vector, which a worker may have replaced since.
     */
    private void ensureVisible(int rowH, int viewH, int n) {
        if (n == 0) {
            scroll = 0;
            sel = 0;
            return;
        }
        if (sel < 0) {
            sel = 0;
        }
        if (sel >= n) {
            sel = n - 1;
        }
        int selTop = sel * rowH;
        int selBot = selTop + rowH;
        if (selTop < scroll) {
            scroll = selTop;
        }
        if (selBot > scroll + viewH) {
            scroll = selBot - viewH;
        }
        // Never scroll past the last row: when the whole list fits, max goes
        // negative and is floored to 0 so short lists stay pinned to the top.
        int max = n * rowH - viewH;
        if (max < 0) {
            max = 0;
        }
        if (scroll > max) {
            scroll = max;
        }
        if (scroll < 0) {
            scroll = 0;
        }
    }

    /**
     * Mark for row i, degrading to MARK_NONE for a null, short or non-Integer
     * Vector. Belt and braces around the lock-free model swap: refresh()
     * stores marks before labels so a mismatch should be impossible, but the
     * cost of being wrong here is a repaint that throws on the LCDUI thread,
     * so a missing glyph is taken instead.
     */
    private static int markAt(Vector mks, int i) {
        if (mks == null || i >= mks.size()) {
            return UiList.MARK_NONE;
        }
        Object o = mks.elementAt(i);
        return (o instanceof Integer) ? ((Integer) o).intValue()
                : UiList.MARK_NONE;
    }

    /**
     * Draws one row icon at (gx,gy) in a gs-by-gs box. The icons are primitive
     * calls rather than bitmaps deliberately: an image set would have to ship
     * at several sizes to follow the ui.font setting, would cost heap for every
     * decoded Image, and could not be recolored per theme.
     */
    private void drawGlyph(Graphics g, int mark, int gx, int gy, int gs,
            boolean seld) {
        if (mark == UiList.MARK_NONE) {
            return;
        }
        if (mark == UiList.MARK_FOLDER) {
            // Folder glyph is Theme.wikilink for every row (contract), not the
            // dimText/accent used for the other, unspecified glyph types.
            g.setColor(Theme.wikilink);
            int tabW = gs / 2;
            g.fillRect(gx, gy + gs / 4 - 2, tabW, 3);
            g.fillRect(gx, gy + gs / 4, gs, gs / 2 + 1);
            return;
        }
        // minimal line-weight glyphs: accent when selected, dimText otherwise
        int gc = seld ? Theme.accent : Theme.dimText;
        if (mark == UiList.MARK_NOTE) {
            // Sheet outline with three text rules, the last one short.
            g.setColor(gc);
            g.drawRect(gx + 1, gy, gs - 3, gs - 1);
            g.drawLine(gx + 3, gy + 3, gx + gs - 4, gy + 3);
            g.drawLine(gx + 3, gy + gs / 2, gx + gs - 4, gy + gs / 2);
            g.drawLine(gx + 3, gy + gs - 4, gx + gs - 6, gy + gs - 4);
        } else if (mark == UiList.MARK_IMAGE) {
            // Photo frame: a sun dot plus a two-segment mountain ridge.
            g.setColor(gc);
            g.drawRect(gx, gy, gs - 1, gs - 1);
            g.fillArc(gx + 2, gy + 2, 3, 3, 0, 360);
            g.drawLine(gx + 1, gy + gs - 2, gx + gs / 2, gy + gs / 2);
            g.drawLine(gx + gs / 2, gy + gs / 2, gx + gs - 2, gy + gs - 2);
        } else if (mark == UiList.MARK_UP) {
            g.setColor(gc);
            g.fillTriangle(gx + gs / 2, gy, gx, gy + gs - 1,
                    gx + gs - 1, gy + gs - 1);
        }
    }

    // ------------------------------------------------------------------
    // Keys
    // ------------------------------------------------------------------

    protected void onUp() {
        find = null;
        move(-1);
    }

    protected void onDown() {
        find = null;
        move(1);
    }

    // ------------------------------------------------------------------
    // Type-ahead
    // ------------------------------------------------------------------

    /**
     * Typing letters jumps to the matching entry, the way a desktop file list
     * does. Characters accumulate into {@link #find} until the user pauses for
     * FIND_MS or moves the cursor by hand, so "re" reaches "README.md" while a
     * later "n" starts a fresh search rather than extending a stale one.
     *
     * <p>A character that would match nothing is dropped instead of being
     * appended: a single typo would otherwise wedge the search until the
     * timeout, with every following keystroke silently discarded.
     */
    protected void onChar(char c) {
        long now = System.currentTimeMillis();
        String base = (find != null && live(now)) ? find : "";
        // A separator cannot OPEN a search: nearly every name holds a space or
        // a dot, so one stray press of either would jump the cursor to an
        // unrelated row behind a pill whose contents are invisible. Mid-word
        // they are ordinary search characters ("sync setup").
        if (base.length() == 0 && !opensSearch(c)) {
            return;
        }
        String next = base + c;
        int hit = match(next);
        if (hit < 0) {
            // Nothing matches the extended search. A lone character still gets
            // a chance as a fresh search, which is what makes typing the first
            // letter of another file work without waiting out the timeout -
            // but not for a separator, for the reason above.
            if (base.length() > 0 && opensSearch(c)) {
                next = "" + c;
                hit = match(next);
            }
            if (hit < 0) {
                return;
            }
        }
        find = next;
        findMs = now;
        sel = hit;
        armFindExpiry();
        repaint();
    }

    /**
     * Clear shortens a running search, so a mistyped last letter costs one
     * keypress to undo. With no search running it stays inert, as it was
     * before type-ahead existed - the ".." row and the right soft key are the
     * documented ways out of a folder, and a Clear that navigated would be a
     * surprise for anyone who pressed it out of habit.
     */
    protected void onBackspace() {
        if (find == null || !live(System.currentTimeMillis())) {
            return;
        }
        if (find.length() <= 1) {
            find = null;
            repaint();
            return;
        }
        find = find.substring(0, find.length() - 1);
        findMs = System.currentTimeMillis();
        int hit = match(find);
        if (hit >= 0) {
            sel = hit;
        }
        armFindExpiry();
        repaint();
    }

    /**
     * (Re-)arms the one-shot repaint that retires the pill. The task is
     * replaced rather than the Timer, so a whole word typed at speed still
     * costs exactly one thread. The FIND_MS margin makes it fire just AFTER
     * live() starts answering false, so the repaint it triggers is the one
     * that finds the search already expired.
     */
    private void armFindExpiry() {
        if (findTimer == null) {
            findTimer = new Timer();
        }
        if (findTask != null) {
            findTask.cancel();
        }
        findTask = new TimerTask() {
            public void run() {
                // Written from the timer thread and read by paint; the race is
                // benign - both agree the search is over, and the worst case
                // is one repaint that draws no pill (same as the caret blink).
                find = null;
                repaint();
            }
        };
        findTimer.schedule(findTask, FIND_MS + 100);
    }

    /** Stops the expiry timer; safe to call repeatedly. */
    private void stopFindExpiry() {
        if (findTask != null) {
            findTask.cancel();
            findTask = null;
        }
        if (findTimer != null) {
            findTimer.cancel();
            findTimer = null;
        }
    }

    // A backgrounded library must not keep a timer thread alive; the search is
    // dropped with it, which is right - coming back to the screen later should
    // start a fresh one.
    protected void hideNotify() {
        find = null;
        stopFindExpiry();
    }

    /**
     * Whether a search started at findMs is still open at now. The negative
     * test is not paranoia: System.currentTimeMillis is the wall clock and a
     * network time correction can step it BACKWARDS, which would make the
     * elapsed time negative and keep a minutes-old search alive (and its pill
     * on screen) instead of expiring it. UiScreen.confirmAccepted guards the
     * same way for the same reason.
     */
    private boolean live(long now) {
        long since = now - findMs;
        return since >= 0 && since <= FIND_MS;
    }

    /** Characters allowed to start a type-ahead (see onChar). */
    private static boolean opensSearch(char c) {
        return c != ' ' && c != '.';
    }

    /**
     * Row index for the search string q, or -1 when nothing matches. Three
     * passes, best first: a name that STARTS with q, then one whose later word
     * starts with q ("sync" finds "Obsidian sync setup.md"), then a plain
     * substring. Folders are matched on their bare name, without the trailing
     * '/' the listing carries, so typing "no" reaches "notes/".
     */
    private int match(String q) {
        Vector labs = labels;
        int n = labs.size();
        String needle = q.toLowerCase();
        int word = -1;
        int any = -1;
        for (int i = 0; i < n; i++) {
            String lab = (String) labs.elementAt(i);
            if (lab == null || "..".equals(lab)) {
                continue;
            }
            if (lab.endsWith("/")) {
                lab = lab.substring(0, lab.length() - 1);
            }
            String hay = lab.toLowerCase();
            if (hay.startsWith(needle)) {
                return i;
            }
            int at = hay.indexOf(needle);
            if (at < 0) {
                continue;
            }
            // EVERY occurrence is examined, not just the first: in
            // "Resync my sync setup.md" the first hit sits mid-word and the
            // word-start hit is the second one, and testing only the first
            // would hand the row to the substring pass and let an earlier
            // mid-word row win.
            if (word < 0) {
                int at2 = at;
                while (at2 > 0) {
                    char prev = hay.charAt(at2 - 1);
                    if (prev == ' ' || prev == '-' || prev == '_') {
                        word = i;
                        break;
                    }
                    at2 = hay.indexOf(needle, at2 + 1);
                    if (at2 < 0) {
                        break;
                    }
                }
            }
            if (any < 0) {
                any = i;
            }
        }
        return (word >= 0) ? word : any;
    }

    /**
     * Draws the live search as a small pill over the list, so the jumping
     * cursor has a visible cause. Nothing is drawn once the search has lapsed,
     * and the timer started in onChar guarantees a repaint at that moment so
     * the pill cannot outlive the search it describes.
     *
     * <p>Two placement rules earn their keep: the label is clipped to the body
     * width (a long query would otherwise run off the right edge and hide the
     * letters just typed, which are the ones the user is checking), and the
     * pill moves to the TOP of the list whenever the selected row is in the
     * bottom band - the row the search just found is the last thing that
     * should be covered by the pill announcing it.
     */
    private void paintFind(Graphics g, int cx, int cy, int cw, int ch) {
        String q = find;
        if (q == null || !live(System.currentTimeMillis())) {
            return;
        }
        Font f = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                Font.SIZE_SMALL);
        int ph = f.getHeight() + 6;
        // Widest the pill may be: the body less a margin on both sides.
        int maxW = cw - 16;
        if (maxW < 24) {
            maxW = (cw > 24) ? cw : 24;
        }
        String label = Ui.clip("find: " + q, f, maxW - 14);
        int pw = f.stringWidth(label) + 14;
        if (pw > maxW) {
            pw = maxW;
        }
        int px = cx + cw - pw - 8;
        if (px < cx) {
            px = cx;
        }
        // Bottom by default; top when the cursor is down there. rowH mirrors
        // paintList's own geometry (font height + 4).
        int rowH = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                Theme.bodySize).getHeight() + 4;
        int selY = cy + sel * rowH - scroll;
        boolean selLow = (selY + rowH > cy + ch - ph - 12);
        int py = selLow ? (cy + 6) : (cy + ch - ph - 6);
        if (py < cy) {
            py = cy;
        }
        g.setColor(Theme.bg2);
        g.fillRoundRect(px, py, pw, ph, 8, 8);
        g.setColor(Theme.accent);
        g.drawRoundRect(px, py, pw - 1, ph - 1, 8, 8);
        g.setFont(f);
        g.setColor(Theme.text);
        g.drawString(label, px + 7, py + 3, Graphics.TOP | Graphics.LEFT);
    }

    /**
     * Moves the selection by d rows, wrapping around the ends. Wrapping is
     * worth it on a d-pad: reaching the last entry of a long folder is one
     * "up" press instead of a hundred "down" presses. The double modulo is
     * there because Java's % keeps the sign of the dividend, so a plain
     * (sel + d) % n goes negative when moving up off row 0.
     */
    private void move(int d) {
        int n = labels.size();
        if (n == 0) {
            return;
        }
        sel = ((sel + d) % n + n) % n;
        repaint();
    }

    // Every deliberate action ends the type-ahead: once the user has acted on
    // the row they searched for, the next letter should start a new search
    // instead of extending the one that got them there.

    protected void onSelect() {
        find = null;
        openSelected();
    }

    protected void onRightSoft() {
        find = null;
        openSelected();
    }

    protected void onLeftSoft() {
        find = null;
        new UiMenu(m, this, MENU, this).show();
    }

    // ------------------------------------------------------------------
    // UiListOwner (self-owner: our key handlers route through these)
    // ------------------------------------------------------------------

    /** Activates row index (moving the cursor there first). */
    public void listSelect(int index) {
        sel = index;
        openSelected();
    }

    /** Runs a menu command by name; index -1 means "not from a menu row". */
    public void listMenu(String command) {
        menuSelect(command, -1);
    }

    /** Back: go up one directory, or do nothing when already at the root. */
    public void listBack() {
        if (!atRoot) {
            m.showLibrary(Path.parent(dirRel));
        }
    }

    // ------------------------------------------------------------------
    // UiMenuOwner
    // ------------------------------------------------------------------

    /**
     * Runs a MENU command. Matched on the label rather than the index so the
     * menu can be reordered or reached from listMenu (which has no index)
     * without this dispatch silently firing the wrong action.
     */
    public void menuSelect(String item, int index) {
        if ("New note".equals(item)) {
            prompt("New note", "", P_NEW_NOTE);
        } else if ("New folder".equals(item)) {
            prompt("New folder", "", P_NEW_FOLDER);
        } else if ("Rename".equals(item)) {
            startRename();
        } else if ("Delete".equals(item)) {
            confirmDelete();
        } else if ("Move".equals(item)) {
            startMove();
        } else if ("Cut".equals(item)) {
            clipTake(true);
        } else if ("Copy".equals(item)) {
            clipTake(false);
        } else if ("Paste".equals(item)) {
            paste();
        } else if ("Search".equals(item)) {
            prompt("Search", "", P_SEARCH);
        } else if ("TODO".equals(item)) {
            openTodo();
        } else if ("Today".equals(item)) {
            openToday();
        } else if ("Sync now".equals(item)) {
            syncNow();
        } else if ("Settings".equals(item)) {
            m.openSettings();
        } else if ("About".equals(item)) {
            showAbout();
        } else if ("Exit".equals(item)) {
            m.exit();
        }
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    /**
     * The highlighted row's raw label (folders keep their trailing '/'), or
     * null when the list is empty or sel is stale after a concurrent refresh.
     * Every command starts here and bails on null, so an empty folder can
     * never dereference a missing row.
     */
    private String selectedLabel() {
        Vector labs = labels;
        if (sel < 0 || sel >= labs.size()) {
            return null;
        }
        return (String) labs.elementAt(sel);
    }

    /** Rel path of an entry (folder entries lose their trailing slash). */
    private String entryRel(String entry) {
        String name = entry;
        if (name.endsWith("/")) {
            name = name.substring(0, name.length() - 1);
        }
        return Path.join(dirRel, name);
    }

    /**
     * Opens the selection, dispatching on the label's shape because that is
     * all the listing tells us: ".." and a trailing '/' are directories, and
     * the rest is decided by extension. Anything not an image is handed to
     * openNote, which is also how ui.showall=1 rows behave.
     */
    private void openSelected() {
        String s = selectedLabel();
        if (s == null) {
            return;
        }
        if (s.equals("..")) {
            m.showLibrary(Path.parent(dirRel));
        } else if (s.endsWith("/")) {
            m.showLibrary(entryRel(s));
        } else if (Path.isImage(s)) {
            m.openImage(entryRel(s));
        } else {
            m.openNote(entryRel(s));
        }
    }

    /**
     * Asks the sync engine for a run. requestSync only queues the request; the
     * engine reports back through the MIDlet's SyncListener, which drives this
     * screen's ticker via setStatus, so nothing is awaited here. sync is null
     * until a vault has been chosen.
     */
    private void syncNow() {
        if (m.sync != null) {
            m.sync.requestSync("manual");
            setStatus("Sync requested...");
        } else {
            setStatus("Sync not ready");
        }
    }

    private void showAbout() {
        UiDialog.info(m, this, "About Noksidian",
                "Noksidian 1.0\nObsidian-style markdown vault for the Nokia"
                        + " E71.\nMarkdown viewer, editor and GitHub sync.\n"
                        + "Vault: " + Config.get("vault", "(none)"));
    }

    /**
     * Captures the rename target and opens the name prompt. The target is
     * stashed in a field because UiInput answers asynchronously, by which time
     * sel may have moved; ".." is excluded so the parent cannot be renamed
     * from inside a child folder.
     */
    private void startRename() {
        String s = selectedLabel();
        if (s == null || s.equals("..")) {
            return;
        }
        renameRel = entryRel(s);
        renameWasMd = !s.endsWith("/") && Path.isMarkdown(s);
        String name = s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        prompt("Rename", name, P_RENAME);
    }

    /**
     * Asks for confirmation before deleting. Files.delete is unconditional and
     * the next sync pass turns the local deletion into a remote one, so there
     * is no undo; the target path is therefore frozen into the DeleteOwner now
     * rather than re-read from sel once the user answers.
     */
    private void confirmDelete() {
        String s = selectedLabel();
        if (s == null || s.equals("..")) {
            return;
        }
        new UiDialog(m, this, "Delete", "Delete " + s + "?",
                UiDialog.YES_NO, new DeleteOwner(entryRel(s))).show();
    }

    /**
     * Opens today's daily note (&lt;daily.folder&gt;/YYYY-MM-DD.md), creating
     * it with a "# YYYY-MM-DD" heading on a background thread if missing.
     */
    private void openToday() {
        if (m.files == null) {
            return;
        }
        // ISO date assembled by hand: CLDC 1.1 has no SimpleDateFormat and no
        // String.format, and Calendar.MONTH is 0-based so it needs the +1.
        // This uses the device clock in its local zone, which is what a daily
        // note should follow.
        Calendar cal = Calendar.getInstance();
        final String date = cal.get(Calendar.YEAR) + "-"
                + pad2(cal.get(Calendar.MONTH) + 1) + "-"
                + pad2(cal.get(Calendar.DAY_OF_MONTH));
        // Daily notes live at a fixed place in the vault, not in whatever
        // folder is currently open, so "Today" means the same thing anywhere.
        // A blank config value falls back rather than writing to the root.
        String folder = Config.get("daily.folder", "Daily").trim();
        if (folder.length() == 0) {
            folder = "Daily";
        }
        String rel = Path.join(folder, date + ".md");
        setStatus("Opening " + date + ".md ...");
        // Make sure the ticker set above is actually on screen while the worker
        // runs. Redundant on the menu path (UiMenu shows the back screen before
        // dispatching), but openToday must not depend on who invoked it.
        m.show(this);
        openOrCreate(rel, "# " + date + "\n", "Today");
    }

    /**
     * Opens the running to-do list, TODO/Today.md, creating the folder and the
     * note (heading plus one empty task box) on first use.
     *
     * <p>Deliberately NOT a daily note: Today rolls over at midnight and leaves
     * yesterday's file behind, whereas this is the one list the user keeps
     * coming back to, so it is a single fixed path that every device and every
     * sync agrees on.</p>
     */
    private void openTodo() {
        if (m.files == null) {
            return;
        }
        String rel = Path.join(TODO_DIR, TODO_FILE);
        setStatus("Opening " + TODO_FILE + " ...");
        m.show(this);
        // An empty task box rather than a bare heading: MdList continues a
        // "- [ ] " line on Enter, so the first keystroke in the editor already
        // starts item two instead of prose.
        openOrCreate(rel, "# Today\n\n- [ ] \n", "TODO");
    }

    /**
     * Opens rel on a worker thread, creating it with seed first when missing.
     *
     * <p>Create-if-missing, never overwrite: invoking the same command twice
     * must reopen the note, not wipe it. writeText goes through the codec seam
     * (so a new note in an encrypted vault lands encrypted at once) and
     * Files.write creates the parent folder on the way, so no mkdirs is needed
     * here. title only labels the error dialog.</p>
     */
    private void openOrCreate(final String rel, final String seed,
            final String title) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (!m.files.exists(rel)) {
                        m.writeText(rel, seed);
                        m.noteWritten(rel);
                    }
                    setStatus(null);
                    m.openNote(rel);
                } catch (Throwable e) {
                    setStatus(null);
                    m.show(Library.this);
                    UiDialog.info(m, Library.this, title,
                            rel + ": " + e.toString());
                }
            }
        }).start();
    }

    /** Zero-pads to two digits; CLDC has no String.format to do it for us. */
    private static String pad2(int v) {
        return (v < 10) ? "0" + v : Integer.toString(v);
    }

    // ------------------------------------------------------------------
    // Move / Cut / Copy / Paste
    //
    // JSR-75 has no move and no cross-directory rename: FileConnection.rename
    // takes a bare name and can only rewrite the last path segment. Every move
    // here is therefore copy-then-delete, which is also why a move can fail
    // half way and why the source is only deleted once the copy has returned.
    // ------------------------------------------------------------------

    /**
     * Puts the selection on the clipboard. Nothing on disk is touched, not even
     * for a Cut: the source is only moved when a Paste names a destination, so
     * an abandoned cut leaves the vault exactly as it was and the row stays
     * where it is until the paste completes.
     */
    private void clipTake(boolean cut) {
        String s = selectedLabel();
        if (s == null || s.equals("..")) {
            return;
        }
        clipRel = entryRel(s);
        clipCut = cut;
        setStatus((cut ? "Cut " : "Copied ") + Path.name(clipRel));
    }

    /**
     * Applies the clipboard to the folder on screen. A Cut moves and empties
     * the clipboard; a Copy leaves it loaded so the same note can be pasted
     * into several folders.
     *
     * <p>Collisions are handled differently on purpose. A Copy onto an existing
     * name lands beside it as "Note copy.md", which is what makes Copy+Paste in
     * one folder a duplicate command; a Move onto an existing name is refused,
     * because silently renaming the thing being moved would hide the clash
     * rather than report it. Neither ever overwrites.</p>
     */
    private void paste() {
        if (m.files == null) {
            return;
        }
        final String src = clipRel;
        if (src == null) {
            setStatus("Clipboard empty");
            return;
        }
        // The source can be gone by now: it was cut before a delete, or the
        // sync pass removed it. Drop the stale clipboard rather than fail deep
        // inside the copy walk.
        if (!m.files.exists(src)) {
            clipRel = null;
            UiDialog.info(m, this, "Paste", src + ": no longer there");
            return;
        }
        // Pasting a folder into itself or into any folder below it would make
        // the recursive copy walk into what it is writing and never terminate.
        if (isInside(dirRel, src)) {
            UiDialog.info(m, this, "Paste",
                    "Cannot paste " + Path.name(src) + " into itself");
            return;
        }
        String dst = Path.join(dirRel, Path.name(src));
        if (clipCut) {
            if (dst.equals(src)) {
                clipRel = null; // already in this folder: nothing to move
                setStatus(null);
                return;
            }
            if (m.files.exists(dst)) {
                UiDialog.info(m, this, "Paste", "Already exists: " + dst);
                return;
            }
        } else {
            dst = freeRel(dst);
            if (dst == null) {
                UiDialog.info(m, this, "Paste",
                        "Too many copies of " + Path.name(src));
                return;
            }
        }
        transfer(src, dst, clipCut, "Paste");
    }

    /**
     * Captures the move target and asks for a destination folder, pre-filled
     * with the current one so the user edits a path instead of typing one.
     *
     * <p>The reply is a vault-relative folder; "/" means the vault root,
     * because the shared prompt reads an empty reply as a cancel and the root
     * therefore needs a character the user can actually type. A folder that
     * does not exist yet is created, the same way "New folder" accepts a nested
     * path in one go.</p>
     */
    private void startMove() {
        String s = selectedLabel();
        if (s == null || s.equals("..")) {
            return;
        }
        moveRel = entryRel(s);
        prompt("Move", atRoot ? "/" : dirRel, P_MOVE);
    }

    /** Applies a move to the target captured by startMove. */
    private void doMove(String folder) {
        final String src = moveRel;
        moveRel = null;
        if (src == null || m.files == null) {
            m.show(this);
            return;
        }
        // normalize turns the "/" root marker into "" and tidies any typed
        // separators; validName then rejects "..", drive colons and the rest,
        // so a typed destination cannot escape the vault.
        String dir = Path.normalize(folder);
        if (dir.length() > 0 && !validName(dir)) {
            UiDialog.info(m, this, "Move", "Invalid folder: " + folder);
            return;
        }
        String dst = Path.join(dir, Path.name(src));
        if (dst.equals(src)) {
            m.show(this); // already there
            return;
        }
        if (isInside(dir, src)) {
            UiDialog.info(m, this, "Move",
                    "Cannot move " + Path.name(src) + " into itself");
            return;
        }
        if (m.files.exists(dst)) {
            UiDialog.info(m, this, "Move", "Already exists: " + dst);
            return;
        }
        // A destination folder that does not exist yet IS created - the copy
        // walk builds it on the way - but only after asking. The path was typed
        // on a phone keypad, and a slip like "rojects" would otherwise silently
        // spawn a folder beside the intended one and hide the note inside it.
        if (dir.length() > 0 && !m.files.isDir(dir)) {
            new UiDialog(m, this, "Move", "Create folder " + dir + "?",
                    UiDialog.YES_NO, new MoveOwner(src, dst)).show();
            return;
        }
        transfer(src, dst, true, "Move");
    }

    /**
     * Runs one transfer on a worker thread and re-lists when it finishes. When
     * cut is true the source subtree is deleted after the copy returns, so a
     * failure mid-copy leaves the original intact and only litters a partial
     * destination.
     */
    private void transfer(final String src, final String dst,
            final boolean cut, final String title) {
        setStatus((cut ? "Moving " : "Copying ") + Path.name(src) + "...");
        m.show(this);
        new Thread(new Runnable() {
            public void run() {
                try {
                    copyTree(src, dst);
                    if (cut) {
                        deleteTree(src);
                        // One index event for the whole subtree: renameSubtree
                        // re-prefixes children, which a per-file remove/add
                        // pair would only manage at N times the cost.
                        m.noteRenamed(src, dst);
                        if (src.equals(clipRel)) {
                            clipRel = null; // the source no longer exists
                        }
                    } else {
                        indexNew(dst);
                    }
                    // A transfer changes the vault exactly like a save does, so
                    // it feeds the same debounced pass and gets pushed.
                    if (m.sync != null) {
                        m.sync.noteSaved(dst);
                    }
                    setStatus(null);
                    refresh();
                    m.show(Library.this);
                } catch (Throwable e) {
                    setStatus(null);
                    m.show(Library.this);
                    UiDialog.info(m, Library.this, title,
                            dst + ": " + e.toString());
                }
            }
        }).start();
    }

    /**
     * Recursive copy. Directories are recreated and walked; files go through
     * Files.copy, which streams raw bytes - no decrypt/re-encrypt, so this also
     * works while an encrypted vault is locked.
     */
    private void copyTree(String src, String dst) throws IOException {
        if (!m.files.isDir(src)) {
            m.files.copy(src, dst);
            return;
        }
        m.files.mkdirs(dst);
        Vector kids = m.files.list(src);
        for (int i = 0; i < kids.size(); i++) {
            String kid = bare((String) kids.elementAt(i));
            if (kid.length() > 0) {
                copyTree(Path.join(src, kid), Path.join(dst, kid));
            }
        }
    }

    /**
     * Recursive delete, children first: Files.delete (and JSR-75 under it) only
     * removes a file or an EMPTY directory.
     */
    private void deleteTree(String rel) throws IOException {
        if (m.files.isDir(rel)) {
            Vector kids = m.files.list(rel);
            for (int i = 0; i < kids.size(); i++) {
                String kid = bare((String) kids.elementAt(i));
                if (kid.length() > 0) {
                    deleteTree(Path.join(rel, kid));
                }
            }
        }
        m.files.delete(rel);
    }

    /**
     * Registers freshly copied content with the note index: one file, or every
     * file under a copied folder. A folder walk costs one index-cache rewrite
     * per file, which is the price of keeping search correct without a full
     * rescan; pasted folders are small in practice.
     */
    private void indexNew(String rel) {
        if (!m.files.isDir(rel)) {
            m.noteWritten(rel);
            return;
        }
        Vector out = new Vector();
        m.files.scanAll(rel, out);
        for (int i = 0; i < out.size(); i++) {
            m.noteWritten((String) out.elementAt(i));
        }
        m.invalidateDirCache(); // an empty copied folder fires no noteWritten
    }

    /** A listing entry without the trailing '/' that marks a directory. */
    private static String bare(String entry) {
        if (entry != null && entry.endsWith("/")) {
            return entry.substring(0, entry.length() - 1);
        }
        return (entry == null) ? "" : entry;
    }

    /** True when path is dir itself or anything beneath it. */
    private static boolean isInside(String path, String dir) {
        if (dir.length() == 0) {
            return false; // everything is under the root; that is not a cycle
        }
        return path.equals(dir) || path.startsWith(dir + "/");
    }

    /**
     * First free name at rel: "Note.md", then "Note copy.md", "Note copy 2.md".
     * The suffix goes before the extension so a copied note stays markdown, and
     * a leading dot is left alone (same rule as Path.baseName). Returns null
     * rather than looping when the folder already holds 99 copies.
     */
    private String freeRel(String rel) {
        if (!m.files.exists(rel)) {
            return rel;
        }
        String dir = Path.parent(rel);
        String n = Path.name(rel);
        int dot = n.lastIndexOf('.');
        // Split by hand rather than via Path.ext, which lowercases: a copy of
        // "Photo.PNG" must keep the extension the file system actually has.
        String base = (dot <= 0) ? n : n.substring(0, dot);
        String tail = (dot <= 0) ? "" : n.substring(dot);
        for (int i = 1; i < 100; i++) {
            String suffix = (i == 1) ? " copy" : (" copy " + i);
            String cand = Path.join(dir, base + suffix + tail);
            if (!m.files.exists(cand)) {
                return cand;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Input prompt handling
    // ------------------------------------------------------------------

    /**
     * Opens the shared single-line prompt in the given P_* mode. The answer
     * arrives later on PromptOwner.inputOk, so nothing after this call may
     * assume the user has replied.
     */
    private void prompt(String title, String initial, int mode) {
        // Contract: UiInput shows a prompt line above the field. Search asks
        // "Find:"; Move asks "Folder:" because its reply is a destination path,
        // not a name; the name-entry prompts (new note/folder, rename) ask
        // "Name:".
        String label = (mode == P_SEARCH) ? "Find:"
                : (mode == P_MOVE) ? "Folder:" : "Name:";
        m.show(new UiInput(m, title, label, initial, false,
                new PromptOwner(mode)));
    }

    /** Routes a non-empty prompt answer to the command that asked for it. */
    private void handleName(int mode, String name) {
        if (mode == P_SEARCH) {
            m.searchNotes(name);
        } else if (mode == P_NEW_NOTE) {
            newNote(name);
        } else if (mode == P_NEW_FOLDER) {
            newFolder(name);
        } else if (mode == P_RENAME) {
            doRename(name);
        } else if (mode == P_MOVE) {
            doMove(name);
        }
    }

    /**
     * Creates an empty note in the current folder and opens the editor on it;
     * an already-existing file of that name is opened untouched. The ".md"
     * suffix is appended unless the user typed one, so notes stay markdown
     * even when named casually.
     */
    private void newNote(String name) {
        // Strip trailing dots/spaces first so "Foo." yields "Foo.md" rather
        // than "Foo..md", and an all-dots name reduces to empty and is
        // rejected by validName (B11).
        String base = trimName(name);
        if (!validName(base)) {
            UiDialog.info(m, this, "New note", "Invalid name: " + name);
            return;
        }
        // Case-insensitive test so a typed "Foo.MD" is left alone instead of
        // becoming "Foo.MD.md"; Path.isMarkdown accepts either casing too.
        String n = base;
        if (!n.toLowerCase().endsWith(".md")) {
            n = n + ".md";
        }
        final String rel = Path.join(dirRel, n);
        setStatus("Creating " + Path.name(rel) + "...");
        m.show(this);
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (m.files.exists(rel)) {
                        setStatus(null);
                        m.editNote(rel); // never truncate an existing note
                        return;
                    }
                    // writeText goes through the codec seam so a new note in
                    // an encrypted vault lands on disk encrypted at once.
                    m.writeText(rel, "");
                    m.noteWritten(rel);
                    setStatus(null);
                    m.editNote(rel);
                } catch (Throwable e) {
                    setStatus(null);
                    m.show(Library.this);
                    UiDialog.info(m, Library.this, "New note",
                            rel + ": " + e.toString());
                }
            }
        }).start();
    }

    /**
     * Creates a folder under the current one and re-lists. A name containing
     * '/' is allowed on purpose: mkdirs builds the whole chain, so one prompt
     * can create a nested path on a keypad-hostile device.
     */
    private void newFolder(final String name) {
        if (!validName(name)) {
            UiDialog.info(m, this, "New folder", "Invalid name: " + name);
            return;
        }
        final String rel = Path.join(dirRel, name);
        setStatus("Creating " + name + "...");
        m.show(this);
        new Thread(new Runnable() {
            public void run() {
                try {
                    m.files.mkdirs(rel);
                    // mkdirs bypasses the note* callbacks, so drop the cached
                    // listing directly before refresh re-lists this folder.
                    m.invalidateDirCache();
                    setStatus(null);
                    refresh();
                    m.show(Library.this);
                } catch (Throwable e) {
                    setStatus(null);
                    m.show(Library.this);
                    UiDialog.info(m, Library.this, "New folder",
                            name + ": " + e.toString());
                }
            }
        }).start();
    }

    /**
     * Applies a rename to the target captured by startRename. Unlike new
     * note/folder this is a pure rename within the same parent, so '/' is
     * rejected outright: Files.rename takes a bare name, not a path, and a
     * slash would otherwise be an accidental move request.
     */
    private void doRename(String name) {
        final String rel = renameRel;
        if (rel == null) {
            m.show(this);
            return;
        }
        if (name.indexOf('/') >= 0 || !validName(name)) {
            UiDialog.info(m, this, "Rename", "Invalid name: " + name);
            return;
        }
        // Re-attach ".md" only when the reply has no extension at all: the user
        // may deliberately be changing "a.md" to "a.txt", but a bare "a" almost
        // certainly means they just retyped the name and would otherwise drop
        // the note out of the markdown listing.
        String n = name;
        if (renameWasMd && n.indexOf('.') < 0) {
            n = n + ".md";
        }
        final String newName = n;
        setStatus("Renaming " + Path.name(rel) + "...");
        m.show(this);
        new Thread(new Runnable() {
            public void run() {
                try {
                    m.files.rename(rel, newName);
                    // noteRenamed re-prefixes the whole subtree in the note
                    // index, so renaming a folder keeps its children findable
                    // without a full rescan.
                    m.noteRenamed(rel, Path.join(Path.parent(rel), newName));
                    setStatus(null);
                    refresh();
                    m.show(Library.this);
                } catch (Throwable e) {
                    setStatus(null);
                    m.show(Library.this);
                    UiDialog.info(m, Library.this, "Rename",
                            rel + ": " + e.toString());
                }
            }
        }).start();
    }

    /** Upper bound on an entered name (before any ".md" is appended). */
    private static final int MAX_NAME = 120;

    /** Removes trailing dots and blanks (which FSes strip or choke on). */
    private static String trimName(String s) {
        if (s == null) {
            return "";
        }
        int e = s.length();
        while (e > 0) {
            char c = s.charAt(e - 1);
            if (c == '.' || c == ' ' || c == '\t') {
                e--;
            } else {
                break;
            }
        }
        return s.substring(0, e);
    }

    /**
     * Rejects names that would escape the vault or break URL building:
     * backslashes, over-long names, and empty / "." / ".." path segments.
     */
    private static boolean validName(String n) {
        // The blacklist is the FAT/Symbian illegal set. Rejecting here gives a
        // clear "Invalid name" dialog instead of an opaque JSR-75 failure (or,
        // worse, a file that is created but then cannot be reopened) later.
        if (n == null || n.length() == 0 || n.length() > MAX_NAME
                || n.indexOf('\\') >= 0
                || n.indexOf(':') >= 0 || n.indexOf('*') >= 0
                || n.indexOf('?') >= 0 || n.indexOf('<') >= 0
                || n.indexOf('>') >= 0 || n.indexOf('|') >= 0
                || n.indexOf('"') >= 0) {
            return false;
        }
        // Hand-rolled split (CLDC has no String.split and no java.util.regex):
        // walk to length() inclusive so the trailing segment after the last
        // '/' is checked too. A ".." segment is the path-escape case, and an
        // empty one comes from "a//b" or a leading/trailing slash.
        int start = 0;
        for (int i = 0; i <= n.length(); i++) {
            if (i == n.length() || n.charAt(i) == '/') {
                String seg = n.substring(start, i);
                if (seg.length() == 0 || seg.equals(".")
                        || seg.equals("..")) {
                    return false;
                }
                start = i + 1;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Owners
    // ------------------------------------------------------------------

    /**
     * Receives the answer from the shared UiInput and replays it into the
     * command that opened the prompt, using the P_* mode captured when the
     * prompt was raised: by the time the user replies, sel and the row model
     * may both have moved on.
     */
    private final class PromptOwner implements UiInputOwner {
        private final int mode;

        PromptOwner(int mode) {
            this.mode = mode;
        }

        public void inputOk(String value) {
            // An empty (or all-blank) reply is treated as a cancel rather than
            // an error: OK on an untouched field is a common misfire on a
            // keypad and should not raise a dialog.
            String name = (value == null) ? "" : value.trim();
            if (name.length() == 0) {
                m.show(Library.this);
                return;
            }
            handleName(mode, name);
        }

        public void inputCancel() {
            m.show(Library.this);
        }
    }

    /**
     * Confirmation handler for a Move whose destination folder does not exist
     * yet. Both answers navigate: a UiDialog that HAS an owner does not restore
     * the screen behind it, so a "No" branch that only returned would leave the
     * dialog on screen looking dead.
     */
    private final class MoveOwner implements UiDialogOwner {
        private final String src;
        private final String dst;

        MoveOwner(String src, String dst) {
            this.src = src;
            this.dst = dst;
        }

        public void dialogResult(boolean positive) {
            if (!positive) {
                m.show(Library.this);
                return;
            }
            transfer(src, dst, true, "Move"); // shows the Library itself
        }
    }

    /**
     * Confirmation handler for Delete, holding the path frozen at the moment
     * the dialog was raised so a stray key press cannot make the answer apply
     * to a different row.
     */
    private final class DeleteOwner implements UiDialogOwner {
        private final String rel;

        DeleteOwner(String rel) {
            this.rel = rel;
        }

        public void dialogResult(boolean positive) {
            if (!positive) {
                m.show(Library.this);
                return;
            }
            setStatus("Deleting " + Path.name(rel) + "...");
            m.show(Library.this);
            new Thread(new Runnable() {
                public void run() {
                    try {
                        m.files.delete(rel);
                        // noteRemoved drops the whole subtree from the note
                        // index and invalidates the listing cache, so the
                        // refresh below re-lists from the file system.
                        m.noteRemoved(rel);
                        setStatus(null);
                        refresh();
                        m.show(Library.this);
                    } catch (Throwable e) {
                        setStatus(null);
                        m.show(Library.this);
                        UiDialog.info(m, Library.this, "Delete",
                                rel + ": " + e.toString());
                    }
                }
            }).start();
        }
    }
}
