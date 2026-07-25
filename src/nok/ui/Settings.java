package nok.ui;

import java.util.Hashtable;
import java.util.Vector;

import javax.microedition.lcdui.Font;
import javax.microedition.lcdui.Graphics;

import nok.NoksidianMIDlet;
import nok.core.Fallback;
import nok.core.Json;
import nok.core.Path;
import nok.sys.Config;
import nok.sys.Http;
import nok.sys.HttpResp;

/**
 * GitHub + app configuration, rendered as a fully themed vertical form
 * (a {@link UiScreen}, not a native Form) so it honors {@link Theme} on
 * every repaint. Each row is a text field, a cyclable choice, an action,
 * or an info line:
 *
 * <ul>
 *   <li>text rows open a {@link UiInput} on FIRE (token masked) that writes
 *       the typed value back into the row's pending buffer;</li>
 *   <li>choice rows cycle their value on FIRE / LEFT / RIGHT (cycling the
 *       Theme row applies {@link Theme#load} immediately so this very screen
 *       repaints in the new palette);</li>
 *   <li>action rows run Test, the encryption flows, Change vault, or Save.</li>
 * </ul>
 *
 * Save persists every Config key exactly as before, reloads the Theme and
 * pushes the current crypto scope into the sync engine. Test checks the
 * on-screen values directly over HTTP without touching Config, so unsaved
 * fields never persist. Leaving via Back without Save reverts a
 * live-previewed theme change.
 *
 * <p>Editing model: every row keeps its own pending buffer, seeded from
 * Config when the screen is built and not written back until Save. The one
 * exception is the Theme row, which writes Config immediately so the
 * palette can be previewed and is reverted by Back (see menuSelect). The
 * pending buffers are what make Back cheap and Test meaningful on unsaved
 * values. Config is a single RMS record, so persist() uses setQuiet for
 * every key and commits once with flush.</p>
 *
 * <p>Threading: everything here runs on the MIDP event thread except the
 * two explicitly spawned workers (the Test HTTP probe and the sync engine
 * restart), both of which would block the UI for seconds if run inline.
 * Neither touches the rows Vector: Test works from values snapshotted into
 * finals and reports through a UiDialog, the restart returns nothing.</p>
 *
 * <p>Two of the choice rows can only be cycled INTO their dangerous value
 * through a confirmation: gh.fallback (letting the cleartext bridge rescue a
 * failed direct connection) and gh.tokenguard (letting the GitHub token onto
 * a plain-http transport at all). Both carry a warning glyph in the label -
 * which is why every label on this screen is painted through
 * {@link EmojiText}, not {@link Ui#clip}, since clip strips exactly the
 * characters the warning is made of. Cycling back to the safe value is
 * unconfirmed; declining reverts the row so nothing is accepted silently.</p>
 */
public final class Settings extends UiScreen
        implements UiInputOwner, UiMenuOwner, UiDialogOwner {

    // Row kinds. T_INFO is label-only: it can still take focus, it simply
    // does nothing on FIRE, and it opens a new visual section (see the
    // hairline rule in paintBody).
    private static final int T_TEXT = 0;
    private static final int T_CHOICE = 1;
    private static final int T_ACTION = 2;
    private static final int T_INFO = 3;

    // Action row ids, dispatched by doAction.
    private static final int A_TEST = 1;
    private static final int A_SETPW = 2;
    private static final int A_CHANGEPW = 3;
    private static final int A_DECRYPT = 4;
    private static final int A_FORGET = 5;
    private static final int A_VAULT = 6;
    private static final int A_SAVE = 7;

    /** Public GitHub endpoint; also the value substituted for a cleared
     *  API URL field, so Enterprise users can point elsewhere but nobody
     *  can end up with an empty base URL. */
    private static final String API_DEFAULT = "https://api.github.com";

    /** Where the direct-TLS leg always goes, mirroring GitHub's own
     *  DIRECT_BASE (private there). Deliberately not the API URL row: that
     *  leg verifies against a pinned root, so it only ever speaks to
     *  api.github.com whatever an Enterprise user typed above. */
    private static final String DIRECT_BASE = "https://api.github.com";

    // Choice tables. Each LABELS array is index-parallel with its VALS array:
    // choiceIdx indexes both, labels are shown, vals are what Config stores.
    // ON_OFF and OFF_ON exist as separate pairs so that each setting's own
    // default ("1" for sync.auto, "0" for the ui.* flags) sits at index 0.
    private static final String[] ON_OFF = { "On", "Off" };
    private static final String[] VAL_ON_OFF = { "1", "0" };
    private static final String[] OFF_ON = { "Off", "On" };
    private static final String[] VAL_OFF_ON = { "0", "1" };
    // The token-guard row is worded as the DANGEROUS direction ("send the
    // token unencrypted?"), because that is the answer the user is consenting
    // to; its value table is therefore inverted, so label index 0 ("No")
    // stores gh.tokenguard = "1", the armed default, and index 0 keeps
    // holding the default exactly like every other pair here.
    private static final String[] NO_YES = { "No", "Yes" };
    private static final String[] VAL_GUARD = { "1", "0" };

    /**
     * U+26A0 U+FE0F, the warning sign in its emoji presentation, as escapes -
     * every source file in this repo is ASCII, and a literal here would also
     * be at the mercy of whatever encoding javac was handed. It is in the
     * bundled glyph pack (id 3463), so {@link EmojiText} blits it in color;
     * with no pack it is dropped like any other emoji and the label reads as
     * plain words. It appears in row labels only: {@link UiDialog} paints its
     * text with plain drawString, where this would be two missing-glyph boxes.
     */
    private static final String WARN = "\u26A0\uFE0F ";
    private static final String[] INT_LABELS =
            { "5 min", "15 min", "30 min", "60 min" };
    private static final String[] INT_VALS = { "5", "15", "30", "60" };
    private static final String[] STRAT_LABELS =
            { "Keep both", "Prefer phone", "Prefer GitHub" };
    private static final String[] STRAT_VALS = { "both", "local", "remote" };
    private static final String[] THEME_LABELS = { "Light", "Dark" };
    private static final String[] THEME_VALS = { "light", "dark" };
    // Font size options: every crisp size this handset can render - the 3
    // native heights plus pixel-perfect integer upscales of the LARGE font
    // at x2/x3/x4. Measured at runtime so the list is correct on any device;
    // values are stored in Config "ui.font" as pixel-height strings.
    private static final int FONT_SMALL_H = fontH(Font.SIZE_SMALL);
    private static final int FONT_MEDIUM_H = fontH(Font.SIZE_MEDIUM);
    private static final int FONT_LARGE_H = fontH(Font.SIZE_LARGE);
    private static final String[] FONT_VALS = buildFontVals();
    private static final String[] FONT_LABELS = buildFontLabels();

    /** Measured pixel height of a native SIZE_* face. MIDP only names three
     *  sizes and never states their heights, so they must be probed. */
    private static int fontH(int size) {
        return Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                size).getHeight();
    }

    /** Sorted, de-duplicated px option values as strings. */
    private static String[] buildFontVals() {
        int[] opt = new int[6];
        opt[0] = FONT_SMALL_H;
        opt[1] = FONT_MEDIUM_H;
        opt[2] = FONT_LARGE_H;
        opt[3] = FONT_LARGE_H * 2;
        opt[4] = FONT_LARGE_H * 3;
        opt[5] = FONT_LARGE_H * 4;
        // Insertion sort by hand: CLDC 1.1 ships no java.util.Arrays, and at
        // six elements the O(n^2) is free.
        for (int i = 1; i < opt.length; i++) {
            int v = opt[i];
            int j = i - 1;
            while (j >= 0 && opt[j] > v) {
                opt[j + 1] = opt[j];
                j--;
            }
            opt[j + 1] = v;
        }
        // Collapse duplicates (now adjacent). Handsets are free to map two
        // of the three named sizes onto the same pixel height - and an
        // upscale can land on a native height too - which would otherwise
        // put the same "N px" entry in the list twice, one of them
        // unreachable because the lookup in fontRow stops at the first
        // match. Runs over the sorted array, so one pass suffices.
        int n = 0;
        int[] uniq = new int[opt.length];
        for (int i = 0; i < opt.length; i++) {
            if (n == 0 || uniq[n - 1] != opt[i]) {
                uniq[n++] = opt[i];
            }
        }
        String[] out = new String[n];
        for (int i = 0; i < n; i++) {
            out[i] = Integer.toString(uniq[i]);
        }
        return out;
    }

    private static String[] buildFontLabels() {
        String[] out = new String[FONT_VALS.length];
        for (int i = 0; i < FONT_VALS.length; i++) {
            out[i] = FONT_VALS[i] + " px";
        }
        return out;
    }

    /** Maps legacy "small"/"medium"/"large" to the native px string. */
    private static String migrateFont(String v) {
        if ("small".equals(v)) {
            return Integer.toString(FONT_SMALL_H);
        }
        if ("medium".equals(v)) {
            return Integer.toString(FONT_MEDIUM_H);
        }
        if ("large".equals(v)) {
            return Integer.toString(FONT_LARGE_H);
        }
        return v;
    }
    // crypt.scope: "all" keeps ciphertext in the repo too, "local" decrypts
    // on push (Sync.toPlain) so the GitHub copy stays readable. The row is
    // shown even when encryption is off, so the choice is already made when
    // a password is set later.
    private static final String[] SCOPE_LABELS =
            { "Phone + GitHub", "Phone only" };
    private static final String[] SCOPE_VALS = { "all", "local" };

    private final Vector rows = new Vector();
    private int sel;
    /** Index of the first visible row. Recomputed and clamped every paint,
     *  so nothing outside paintBody has to keep it in range. */
    private int scroll;

    private Row editingRow;   // text row whose UiInput is open
    private Row encInfoRow;   // dynamic "Encryption: ..." status line
    private Row forgetRow;    // present only while crypt.dk is set

    /** Re-entry guard for the Test action: cleared by the worker thread, so
     *  it is written off the event thread. Only ever gates a user-initiated
     *  keypress, so a stale read costs at worst one duplicate probe. */
    private boolean testing;
    /** ui.theme value when this screen opened; the Theme row live-previews
     *  by persisting immediately, so Back without Save restores this. */
    private final String themeAtOpen;
    /** True once Save committed the on-screen values. */
    private boolean committed;
    /** Choice row whose newly-cycled DANGEROUS value is waiting on a consent
     *  dialog, plus the index to restore if the answer is No. Non-null is
     *  also what tells dialogResult that the dialog reporting back is a
     *  consent prompt and not the Save confirmation, which is the only other
     *  dialog owned by this screen. Event-thread only: the dialog is a modal
     *  Canvas, so no second prompt can be open at once. */
    private Row consentRow;
    private int consentUndo;

    public Settings(NoksidianMIDlet m) {
        super(m, "Settings");
        this.leftLabel = "Menu";
        this.rightLabel = "Save";
        this.themeAtOpen = Config.get("ui.theme", "light");
        buildRows();
    }

    // ------------------------------------------------------------------
    // Row model
    // ------------------------------------------------------------------

    /**
     * One form line. A bare mutable struct with no accessors and no equals:
     * encInfoRow and forgetRow are references into the Vector and are matched
     * by identity (paintRow's == test, Vector.removeElement). Only the fields
     * relevant to the row's type are populated - the rest stay null/0.
     */
    private static final class Row {
        int type;
        String label;
        String key;
        boolean masked;
        String emptyDefault;    // text: substituted when the trimmed value is ""
        String pending;         // text: current buffer
        String[] choiceLabels;
        String[] choiceVals;
        int choiceIdx;
        int action;
    }

    /**
     * Free-text row. Two distinct fallbacks: def is what Config.get yields
     * when the key was never written, emptyDefault is what replaces a value
     * the user has explicitly blanked (both on Save and in Test). Rows that
     * have a real default pass the same string for both; the rows where an
     * empty value is meaningful (owner, repo, token) pass null, so blank is
     * a valid, persisted value there. masked hides the value behind
     * "(set)"/"(none)" and opens the UiInput with bullets.
     */
    private Row textRow(String label, String key, String def,
            String emptyDefault, boolean masked) {
        Row r = new Row();
        r.type = T_TEXT;
        r.label = label;
        r.key = key;
        r.masked = masked;
        r.emptyDefault = emptyDefault;
        r.pending = Config.get(key, def);
        return r;
    }

    /**
     * Cyclable row over index-parallel label/value tables. A stored value
     * outside vals (older build, hand-edited RMS) silently selects index 0,
     * which Save then writes back - a choice row can never persist a value
     * the UI is unable to display.
     */
    private Row choiceRow(String label, String key, String[] labels,
            String[] vals, String def) {
        Row r = new Row();
        r.type = T_CHOICE;
        r.label = label;
        r.key = key;
        r.choiceLabels = labels;
        r.choiceVals = vals;
        String cur = Config.get(key, def);
        int idx = 0;
        for (int i = 0; i < vals.length; i++) {
            if (vals[i].equals(cur)) {
                idx = i;
                break;
            }
        }
        r.choiceIdx = idx;
        return r;
    }

    /**
     * Font size choice row. The stored value is a px string; legacy word
     * values are migrated (in-row only, persisted on Save) to the native
     * height they used to select, so old installs keep their size.
     */
    private Row fontRow() {
        Row r = new Row();
        r.type = T_CHOICE;
        r.label = "Font size";
        r.key = "ui.font";
        r.choiceLabels = FONT_LABELS;
        r.choiceVals = FONT_VALS;
        String cur = migrateFont(Config.get("ui.font", "small"));
        int idx = 0;
        for (int i = 0; i < FONT_VALS.length; i++) {
            if (FONT_VALS[i].equals(cur)) {
                idx = i;
                break;
            }
        }
        r.choiceIdx = idx;
        return r;
    }

    private static Row actionRow(String label, int action) {
        Row r = new Row();
        r.type = T_ACTION;
        r.label = label;
        r.action = action;
        return r;
    }

    /**
     * Populates the form. Insertion order is the whole layout: it fixes the
     * visual order, and paintBody derives the section hairlines from it
     * (before the info row, and before the first of a run of actions), so
     * moving a row also moves a separator. Called once from the constructor;
     * the encryption rows therefore reflect the vault state at open time.
     */
    private void buildRows() {
        rows.removeAllElements();
        rows.addElement(textRow("GitHub owner", "gh.owner", "", null, false));
        rows.addElement(textRow("Repository", "gh.repo", "", null, false));
        rows.addElement(textRow("Branch", "gh.branch", "main", "main", false));
        rows.addElement(textRow("Access token", "gh.token", "", null, true));
        rows.addElement(textRow("API URL", "gh.api", API_DEFAULT,
                API_DEFAULT, false));
        rows.addElement(choiceRow("Auto sync", "sync.auto", ON_OFF,
                VAL_ON_OFF, "1"));
        rows.addElement(choiceRow("Sync interval", "sync.interval", INT_LABELS,
                INT_VALS, "15"));
        rows.addElement(choiceRow("Conflicts", "sync.strategy", STRAT_LABELS,
                STRAT_VALS, "both"));
        // Direct GitHub opens its own section, so the explanation the toggle's
        // own row has no room for goes on a T_INFO line above it, the same way
        // the encryption status line introduces the crypt.* rows. Off by
        // default: the API URL bridge above is the settled path, and this one
        // rides on the app's own TLS client.
        Row direct = new Row();
        direct.type = T_INFO;
        direct.label = "Direct TLS: no bridge, no silent fallback";
        rows.addElement(direct);
        rows.addElement(choiceRow("Direct GitHub (beta)", "gh.direct", OFF_ON,
                VAL_OFF_ON, "0"));
        // The two rows the whole consent machinery exists for. They sit here,
        // under the transport they qualify, rather than beside the API URL
        // they punish - the question "may my token cross the LAN in the
        // clear?" only makes sense next to the answer "or use direct TLS".
        // Both default to the safe end and both hold the warning glyph, so
        // the dangerous value is visible on the form, not only in the dialog
        // that was agreed to once, months ago.
        rows.addElement(choiceRow(WARN + "Allow bridge fallback", "gh.fallback",
                OFF_ON, VAL_OFF_ON, "0"));
        rows.addElement(choiceRow(WARN + "Send token unencrypted",
                "gh.tokenguard", NO_YES, VAL_GUARD, "1"));
        rows.addElement(choiceRow("Theme", "ui.theme", THEME_LABELS,
                THEME_VALS, "light"));
        rows.addElement(fontRow());
        rows.addElement(choiceRow("Show all files", "ui.showall", OFF_ON,
                VAL_OFF_ON, "0"));
        rows.addElement(choiceRow("Open last note", "ui.resume", OFF_ON,
                VAL_OFF_ON, "0"));
        // Native S60 fields default to sentence case ("Abc"); the editor
        // replicates that, and this is its off switch.
        rows.addElement(choiceRow("Auto-capitalise", "edit.autocap", ON_OFF,
                VAL_ON_OFF, "1"));
        rows.addElement(textRow("Daily notes folder", "daily.folder", "Daily",
                "Daily", false));
        // The label set here is only a seed: paintRow recomputes the text
        // for this exact row on every frame, so the flows below can change
        // the vault state without anyone rebuilding the form.
        Row info = new Row();
        info.type = T_INFO;
        info.label = encStatusText();
        encInfoRow = info;
        rows.addElement(info);
        rows.addElement(choiceRow("Encrypted sync scope", "crypt.scope",
                SCOPE_LABELS, SCOPE_VALS, "all"));
        // Enable and change/disable are mutually exclusive, mirroring the
        // preconditions CryptoSetup.startEnable/startChange enforce anyway -
        // offering the impossible one would only produce an error dialog.
        if (m.vaultEncrypted()) {
            rows.addElement(actionRow("Change password", A_CHANGEPW));
            rows.addElement(actionRow("Decrypt vault", A_DECRYPT));
        } else {
            rows.addElement(actionRow("Set password", A_SETPW));
        }
        // Only offer "Forget" when there is actually a remembered key to
        // forget; crypt.dk holds the derived key, not the password.
        forgetRow = null;
        if (Config.get("crypt.dk", "").length() > 0) {
            forgetRow = actionRow("Forget password", A_FORGET);
            rows.addElement(forgetRow);
        }
        rows.addElement(actionRow("Test", A_TEST));
        rows.addElement(actionRow("Change vault", A_VAULT));
        rows.addElement(actionRow("Save", A_SAVE));
        // Dead in practice (the only caller is the constructor, where sel is
        // still 0), but it keeps buildRows safe to re-run after the optional
        // rows above have changed the row count.
        if (sel >= rows.size()) {
            sel = rows.size() - 1;
        }
        if (sel < 0) {
            sel = 0;
        }
    }

    /** Status line: off / on (phone+GitHub) / on (phone only). */
    private String encStatusText() {
        if (!m.vaultEncrypted()) {
            return "Encryption: off";
        }
        // Reads the persisted scope, not the pending choice row, so the line
        // describes how the vault is stored right now rather than what Save
        // would change it to.
        return "all".equals(Config.get("crypt.scope", "all"))
                ? "Encryption: on (phone+GitHub)"
                : "Encryption: on (phone only)";
    }

    // ------------------------------------------------------------------
    // Painting
    // ------------------------------------------------------------------

    /**
     * Draws the visible slice of the row list. Chrome deliberately uses the
     * fixed native SMALL face rather than Theme.bodyPx: the font-size setting
     * governs note reading only, and at the 4x option a form row would be
     * tall enough to make the setting hard to reach and change back.
     */
    protected void paintBody(Graphics g, int cx, int cy, int cw, int ch) {
        Font f = Font.getFont(Font.FACE_PROPORTIONAL, Font.STYLE_PLAIN,
                Font.SIZE_SMALL);
        g.setFont(f);
        int rowH = f.getHeight() + 8;
        int n = rows.size();
        // Partial rows are not drawn, so visRows floors; force at least one
        // so a pathologically short body still shows the selection.
        int visRows = ch / rowH;
        if (visRows < 1) {
            visRows = 1;
        }
        // Scroll follows the selection rather than the other way round: the
        // navigation code only moves sel, and every clamp lives here.
        if (sel < scroll) {
            scroll = sel;
        }
        if (sel >= scroll + visRows) {
            scroll = sel - visRows + 1;
        }
        int maxScroll = n - visRows;
        if (maxScroll < 0) {
            maxScroll = 0;
        }
        if (scroll > maxScroll) {
            scroll = maxScroll;
        }
        if (scroll < 0) {
            scroll = 0;
        }

        // Reserve the scrollbar gutter only when there is something to
        // scroll, so a short form uses the full width.
        boolean overflow = n > visRows;
        int listW = cw - (overflow ? 6 : 0);
        int y = cy;
        for (int i = 0; i < visRows; i++) {
            int idx = scroll + i;
            if (idx >= n) {
                break;
            }
            Row r = (Row) rows.elementAt(idx);
            boolean selRow = (idx == sel);
            // A hairline opens a new section before the encryption status
            // line and before the first of a run of action rows.
            if (idx > 0) {
                Row prev = (Row) rows.elementAt(idx - 1);
                if (r.type == T_INFO
                        || (r.type == T_ACTION && prev.type != T_ACTION)) {
                    g.setColor(Theme.hr);
                    g.drawLine(cx + 2, y, cx + listW - 2, y);
                }
            }
            if (selRow) {
                // Modern selection: subtle tint fill + a 3px accent left bar.
                g.setColor(Theme.selBg);
                g.fillRect(cx, y, listW, rowH);
                g.setColor(Theme.accent);
                g.fillRect(cx, y, 3, rowH);
            }
            paintRow(g, f, r, cx + 6, y + 4, listW - 10, selRow);
            y += rowH;
        }
        if (overflow) {
            Ui.drawScrollbar(g, cx + cw - 4, cy, ch, n, visRows, scroll);
        }
    }

    /**
     * Paints one row as "label ... value", the value right-aligned. Identity
     * comparison against encInfoRow makes the encryption status self-updating
     * without anyone having to rebuild the form after a crypto flow.
     *
     * Labels go through EmojiText.drawClipped rather than Ui.clip, matching
     * UiList/Library/VaultPicker. Ui.clip calls Ui.plain first, which DROPS
     * the surrogate/variation-selector range - so the warning glyph on the two
     * security rows would have vanished without a trace, leaving a bare
     * "Send token unencrypted" that reads like any other preference. Called
     * after paintBody has already filled the selection background, so the
     * blitted glyph sits on top of the highlight rather than under it. In a
     * build with no glyph pack drawClipped IS g.drawString(Ui.clip(...)), so
     * every other row is pixel-identical either way; values keep using
     * Ui.clip, being ASCII by construction.
     */
    private void paintRow(Graphics g, Font f, Row r, int x, int y, int w,
            boolean selRow) {
        String label = (r == encInfoRow) ? encStatusText() : r.label;
        int labelColor;
        if (selRow) {
            labelColor = Theme.selText;
        } else if (r.type == T_ACTION) {
            labelColor = Theme.link;
        } else if (r.type == T_INFO) {
            labelColor = Theme.dimText;
        } else {
            labelColor = Theme.text;
        }
        String val = rowValue(r);
        if (val == null) {
            g.setColor(labelColor);
            EmojiText.drawClipped(g, label, f, x, y, w);
            return;
        }
        // The value may take at most two thirds of the row; the label then
        // gets whatever width the clipped value actually left over. The 20px
        // floor keeps a long value (a repo URL, say) from squeezing the label
        // out entirely and leaving an unidentifiable line - at that point the
        // two are allowed to collide instead.
        String valDisp = Ui.clip(val, f, (w * 2) / 3);
        int vW = f.stringWidth(valDisp);
        int labMax = w - vW - 8;
        if (labMax < 20) {
            labMax = 20;
        }
        g.setColor(labelColor);
        EmojiText.drawClipped(g, label, f, x, y, labMax);
        // Choice values signal the active setting in the accent color;
        // free-text values stay muted.
        g.setColor(r.type == T_CHOICE ? Theme.accent : Theme.dimText);
        g.drawString(valDisp, x + w, y, Graphics.TOP | Graphics.RIGHT);
    }

    /** Right-hand value for a row, or null when the row is label-only. */
    private String rowValue(Row r) {
        if (r.type == T_CHOICE) {
            return r.choiceLabels[r.choiceIdx];
        }
        if (r.type == T_TEXT) {
            // A masked value is never rendered, not even clipped or as
            // asterisks whose count leaks the token length.
            if (r.masked) {
                return (r.pending != null && r.pending.length() > 0)
                        ? "(set)" : "(none)";
            }
            return (r.pending != null) ? r.pending : "";
        }
        // Actions and the info line carry no value; paintRow uses the null
        // to give their label the whole row width.
        return null;
    }

    // ------------------------------------------------------------------
    // Navigation / activation
    // ------------------------------------------------------------------

    protected void onUp() {
        move(-1);
    }

    protected void onDown() {
        move(1);
    }

    // LEFT/RIGHT are free on this screen (no horizontal panning), so they
    // become the natural bidirectional cycle for choice rows; FIRE can only
    // ever go forwards.
    protected void onLeftArrow() {
        Row r = focused();
        if (r != null && r.type == T_CHOICE) {
            cycleChoice(r, -1);
        }
    }

    protected void onRightArrow() {
        Row r = focused();
        if (r != null && r.type == T_CHOICE) {
            cycleChoice(r, 1);
        }
    }

    protected void onSelect() {
        Row r = focused();
        if (r == null) {
            return;
        }
        if (r.type == T_TEXT) {
            openInput(r);
        } else if (r.type == T_CHOICE) {
            cycleChoice(r, 1);
        } else if (r.type == T_ACTION) {
            doAction(r.action);
        }
    }

    /** Back lives in the menu rather than on a soft key because the right
     *  soft key is spent on Save and this handset has only two. */
    protected void onLeftSoft() {
        String[] items = { "Save", "Back" };
        new UiMenu(m, this, items, this).show();
    }

    protected void onRightSoft() {
        save();
    }

    private Row focused() {
        if (sel < 0 || sel >= rows.size()) {
            return null;
        }
        return (Row) rows.elementAt(sel);
    }

    /** Moves the cursor by d rows, wrapping at both ends - Save sits last,
     *  so one UP from the top row reaches it without scrolling the form. */
    private void move(int d) {
        int n = rows.size();
        if (n == 0) {
            return;
        }
        sel += d;
        if (sel < 0) {
            sel = n - 1;
        }
        if (sel >= n) {
            sel = 0;
        }
        repaint();
    }

    /** Advances a choice row by d, wrapping. The +n before the modulo is
     *  needed because Java's % keeps the sign of the dividend, so a plain
     *  (idx - 1) % n at index 0 would yield -1. */
    private void cycleChoice(Row r, int d) {
        int n = r.choiceVals.length;
        int was = r.choiceIdx;
        r.choiceIdx = (r.choiceIdx + d + n) % n;
        if ("ui.theme".equals(r.key)) {
            // Live preview: Theme reads Config's in-memory table, so update it
            // (without a flash commit) then reload; Save flushes the final value.
            Config.setQuiet("ui.theme", r.choiceVals[r.choiceIdx]);
            Theme.load();
        }
        repaint();
        // Nothing here is persisted until Save, so the value the row now shows
        // has no effect yet - which is what makes "confirm before it takes
        // effect" and "revert visibly on No" the same act. The repaint above
        // runs first on purpose: the dialog dims a snapshot of this screen, so
        // the row is already showing what is being agreed to behind the box.
        String warn = consentText(r);
        if (warn != null) {
            consentRow = r;
            consentUndo = was;
            new UiDialog(m, this, consentTitle(r), warn, UiDialog.YES_NO,
                    this).show();
        }
    }

    /**
     * The confirmation a row's NEW value demands, or null when it is the safe
     * value (cycling back needs no ceremony). Deliberately says what an
     * attacker GETS rather than that a setting is "less secure": the token is
     * a live credential to every repo it can reach, and the notes are the
     * whole vault.
     *
     * Plain words, no glyph: UiDialog paints its message with drawString via
     * Ui.wrap, so the warning sign that renders in the row label would be two
     * missing-glyph boxes here.
     */
    private static String consentText(Row r) {
        String v = r.choiceVals[r.choiceIdx];
        if ("gh.fallback".equals(r.key) && "1".equals(v)) {
            return "If the direct connection fails, requests are re-sent over"
                    + " the bridge in plain text. Anyone on the network can"
                    + " then read your GitHub token and every note, and can"
                    + " break the direct connection on purpose to force it."
                    + " Allow that?";
        }
        if ("gh.tokenguard".equals(r.key) && "0".equals(v)) {
            return "The bridge sends your GitHub token in plain text. Anyone"
                    + " on the network can copy it and read, change or delete"
                    + " every note in the repo. Send it anyway?";
        }
        return null;
    }

    /** Title for consentText's prompt; only called when that returned non-null. */
    private static String consentTitle(Row r) {
        return "gh.fallback".equals(r.key) ? "Allow fallback?"
                : "Send token in the clear?";
    }

    /**
     * Hands the row over to the full-screen UiInput editor. UiInput is a
     * Displayable of its own, so it replaces this screen and reports back
     * through inputOk/inputCancel; editingRow is what remembers where the
     * result belongs across that round trip.
     */
    private void openInput(Row r) {
        editingRow = r;
        m.show(new UiInput(m, r.label, r.label + ":",
                r.pending != null ? r.pending : "", r.masked, this));
    }

    /**
     * Runs an action row. The three CryptoSetup flows end in the Library
     * rather than here, so any pending (unsaved) edits on the form are lost
     * once one of them is started; VaultPicker by contrast snapshots this
     * screen as its Cancel target, so backing out of it returns to this same
     * instance with the pending buffers intact.
     */
    private void doAction(int action) {
        if (action == A_TEST) {
            test();
        } else if (action == A_SETPW) {
            CryptoSetup.startEnable(m);
        } else if (action == A_CHANGEPW) {
            CryptoSetup.startChange(m);
        } else if (action == A_DECRYPT) {
            CryptoSetup.startDisable(m);
        } else if (action == A_FORGET) {
            forgetPassword();
        } else if (action == A_VAULT) {
            m.show(new VaultPicker(m));
        } else if (action == A_SAVE) {
            save();
        }
    }

    // ------------------------------------------------------------------
    // UiInput / UiMenu / UiDialog owner callbacks
    // ------------------------------------------------------------------

    /** Stores the typed text in the row's pending buffer only; nothing
     *  reaches Config until Save. Stored verbatim - trimming and the
     *  empty-default substitution happen in persist and pendingText. */
    public void inputOk(String value) {
        if (editingRow != null) {
            editingRow.pending = value;
            editingRow = null;
        }
        m.show(this);
    }

    public void inputCancel() {
        editingRow = null;
        m.show(this);
    }

    public void menuSelect(String item, int index) {
        if ("Save".equals(item)) {
            save();
        } else if ("Back".equals(item)) {
            // The Theme row persists immediately for live preview; leaving
            // without Save must not keep that unsaved change.
            if (!committed
                    && !themeAtOpen.equals(Config.get("ui.theme", "light"))) {
                // Persist the revert durably (not setQuiet): otherwise an
                // interleaved full Config.set elsewhere would flush the
                // un-saved preview theme to RMS and this revert would never
                // reach disk, so the unsaved theme survived a restart.
                Config.set("ui.theme", themeAtOpen);
                Theme.load();
            }
            m.back();
        }
    }

    /**
     * Reports back from the two dialogs this screen owns. consentRow is what
     * tells them apart: set means a security row is waiting on an answer, in
     * which case No puts the row back where it was and either answer returns
     * here; null means the Save confirmation, which is terminal.
     *
     * Both branches navigate, because a dialog WITH an owner does not restore
     * the previous screen by itself - a branch that answered nothing would
     * leave the user staring at a dead dialog.
     */
    public void dialogResult(boolean positive) {
        if (consentRow != null) {
            Row r = consentRow;
            consentRow = null;
            if (!positive) {
                // Declined: back to the safe value, visibly. Nothing was
                // persisted, so there is nothing else to undo.
                r.choiceIdx = consentUndo;
            }
            m.show(this);
            repaint();
            return;
        }
        m.back();
    }

    // ------------------------------------------------------------------
    // Forget / Save / Test
    // ------------------------------------------------------------------

    /** Clears the remembered key (Config crypt.dk); prompts next start. */
    private void forgetPassword() {
        Config.set("crypt.dk", null);
        if (forgetRow != null) {
            rows.removeElement(forgetRow);
            forgetRow = null;
            if (sel >= rows.size()) {
                sel = rows.size() - 1;
            }
        }
        UiDialog.info(m, this, "Forget password",
                "Stored key removed. You will be asked for the vault"
                        + " password on the next start.");
    }

    /** Writes every field into Config. Skips label-only rows. */
    private void persist() {
        for (int i = 0; i < rows.size(); i++) {
            Row r = (Row) rows.elementAt(i);
            // The trim and empty-default substitution below must stay
            // identical to pendingText's, or Test would probe values other
            // than the ones Save is about to store.
            if (r.type == T_TEXT) {
                String v = (r.pending != null) ? r.pending.trim() : "";
                if (v.length() == 0 && r.emptyDefault != null) {
                    v = r.emptyDefault;
                }
                Config.setQuiet(r.key, v);
            } else if (r.type == T_CHOICE) {
                Config.setQuiet(r.key, r.choiceVals[r.choiceIdx]);
            }
        }
        // One flash commit for the whole Settings save instead of ~14.
        Config.flush();
    }

    /**
     * Commits the form: Config, then Theme, then the sync engine. Ends on a
     * confirmation dialog whose dismissal (dialogResult) leaves the screen,
     * so Save is always terminal - there is no "saved, keep editing" state.
     */
    private void save() {
        // Set first: from here on the previewed theme IS the saved theme, so
        // a later Back must not revert it.
        committed = true;
        persist();
        // A token that has just been saved is a device secret the pool may not
        // have seen yet (a user who saves without pressing Test), and the sync
        // engine is restarted a few lines below, so the next handshake can be
        // seconds away. Re-seeding reads the values straight back out of Config,
        // which persist() has just written, so no pending values are needed here.
        NoksidianMIDlet.seedEntropy();
        // Re-derive the palette and the body font metrics from the values
        // just written, so the confirmation dialog below already draws in
        // the saved theme.
        Theme.load();
        if (m.sync != null) {
            // Apply the (possibly changed) scope live; crypto may be null
            // for an unencrypted vault, which setCrypto handles.
            m.sync.setCrypto(m.crypto,
                    "all".equals(Config.get("crypt.scope", "all")));
            // stop() can block for many seconds waiting on a running
            // pass, so restart the engine off the UI event thread
            // (Sync guards its own lifecycle).
            new Thread(new Runnable() {
                public void run() {
                    try {
                        m.sync.stop();
                        m.sync.start();
                    } catch (Exception e) {
                    }
                }
            }).start();
        }
        new UiDialog(m, this, "Settings", "Saved.", UiDialog.OK, this).show();
    }

    /**
     * One-shot GitHub connectivity probe against the on-screen credentials.
     * Runs on its own thread because a GPRS/3G round trip can take tens of
     * seconds and the MIDP event thread must stay responsive; the title bar
     * carries the progress and a UiDialog delivers the verdict.
     */
    private void test() {
        if (testing) {
            return;
        }
        testing = true;
        // Test the on-screen (possibly unsaved) values directly; nothing
        // is persisted, so a crash mid-test can never leave unsaved
        // fields in Config. Persistence belongs to Save alone.
        final String owner = pendingText("gh.owner", "");
        final String repo = pendingText("gh.repo", "");
        final String branch = pendingText("gh.branch", "main");
        final String token = pendingText("gh.token", "");
        final String api = pendingText("gh.api", API_DEFAULT);
        // The transport is part of what is being tested: probing the bridge
        // while the form on screen says "Direct GitHub: On" would report a
        // success for something the user did not select, and direct-mode
        // failures are silent everywhere else (see Fallback), so this is
        // the only place they can surface at all.
        final boolean direct = "1".equals(pendingChoice("gh.direct", "0"));
        // Same for the two security rows, and for a stronger reason than
        // fidelity: with the guard armed a probe over a plain-http bridge
        // would put the token on the wire itself, which is the one thing this
        // screen must never do behind the user's back. Read the dangerous
        // value explicitly in both cases so an absent row fails closed.
        final boolean allowFallback =
                "1".equals(pendingChoice("gh.fallback", "0"));
        final boolean guardToken =
                !"0".equals(pendingChoice("gh.tokenguard", "1"));
        // Snapshotting into finals is both a Java 1.3 requirement (an inner
        // class can only capture finals) and the reason the worker never
        // touches the rows Vector, which belongs to the event thread.
        title = "Settings (testing...)";
        repaint();
        new Thread(new Runnable() {
            public void run() {
                String msg;
                try {
                    // Put the on-screen token into the entropy pool BEFORE the
                    // handshake that carries it. On a fresh install the startup
                    // seeding ran against an empty Config, so without this the
                    // first-ever direct connection - which is usually this one,
                    // since Test is how a new token gets checked - draws its
                    // premaster from a pool holding nothing but the clock and a
                    // jitter harvest, and the token would only reach the pool on
                    // the NEXT launch. Reuses the MIDlet's seeding entry point
                    // rather than repeating it: that method owns the stored-seed
                    // validation, the vault key and rolling rng.seed forward, and
                    // a second copy here would drift from it.
                    //
                    // On this thread and not the event thread: it spends ~32ms
                    // stirring plus an RMS write, and the connection it is
                    // seeding for is about to spend a GPRS round trip anyway.
                    NoksidianMIDlet.seedEntropy(token, null);
                    msg = testConnection(owner, repo, branch, token, api,
                            direct, allowFallback, guardToken);
                } catch (Throwable t) {
                    // Belt and braces: testConnection already swallows
                    // everything, but an escaping Throwable here would kill
                    // the thread with testing stuck true and Test dead for
                    // the life of the screen.
                    msg = t.toString();
                }
                testing = false;
                title = "Settings";
                // testConnection words the whole verdict, success included:
                // "it worked" is no longer one sentence once the bridge can
                // have rescued a failed direct attempt.
                UiDialog.info(m, Settings.this, "Test", msg);
            }
        }).start();
    }

    /** Pending (on-screen) value of a text row, trimmed, with the row's
     *  empty-default applied; falls back to def when the row is absent. */
    private String pendingText(String key, String def) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = (Row) rows.elementAt(i);
            if (r.type == T_TEXT && key.equals(r.key)) {
                String v = (r.pending != null) ? r.pending.trim() : "";
                if (v.length() == 0 && r.emptyDefault != null) {
                    v = r.emptyDefault;
                }
                return v;
            }
        }
        return def;
    }

    /** Pending (on-screen) value of a choice row; falls back to def when the
     *  row is absent. The choice twin of pendingText, and there for the same
     *  reason: Test probes what the form currently shows, not Config. */
    private String pendingChoice(String key, String def) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = (Row) rows.elementAt(i);
            if (r.type == T_CHOICE && key.equals(r.key)) {
                return r.choiceVals[r.choiceIdx];
            }
        }
        return def;
    }

    /**
     * Connectivity/credentials check against explicit values (same
     * request and error mapping as GitHub.test(), which reads Config
     * and therefore cannot test unsaved fields). Returns the line the
     * verdict dialog shows - success or failure, never null. Never throws.
     *
     * The legs are spelled out here rather than run through Fallback, and not
     * for want of trying - Fallback collapses them into one Object and keeps
     * no record of which one answered, which is exactly right for a sync
     * request and useless here, where WHICH leg answered (and why the other
     * one did not) IS the result. What is NOT re-implemented is the policy:
     * allowFallback and guardToken arrive from the same rows GitHub.send reads
     * from Config, the refusal wording comes from Fallback.tokenRefusal, and
     * "the certificate did not verify" is Fallback.interference's verdict, not
     * a second opinion. A Test that probed a transport the app is about to
     * refuse would be worse than no Test at all - and a Test that reached a
     * plain-http bridge under an armed guard would have leaked the token to
     * prove the token must not be leaked.
     */
    private static String testConnection(String owner, String repo,
            String branch, String token, String api, boolean direct,
            boolean allowFallback, boolean guardToken) {
        if (branch.length() == 0) {
            branch = "main";
        }
        // Strip every trailing slash (a pasted "https://host/api/v3//") so
        // the concatenation below cannot produce "//repos".
        while (api.endsWith("/")) {
            api = api.substring(0, api.length() - 1);
        }
        if (api.length() == 0) {
            api = API_DEFAULT;
        }
        if (owner.length() == 0 || repo.length() == 0
                || token.length() == 0) {
            return "not configured (owner, repo and token required)";
        }
        // A branch read is the cheapest request that exercises all four
        // things at once: reachability, token validity, repo visibility
        // and the branch name. Only the branch is encoded (owner and repo
        // cannot contain anything that needs it); urlEncodePath keeps the
        // '/' of a "feature/x" name and escapes spaces and non-ASCII.
        // A path, not a URL, because each leg prefixes its own base.
        String path = "/repos/" + owner + "/" + repo
                + "/branches/" + Path.urlEncodePath(branch);
        Hashtable h = new Hashtable();
        h.put("Authorization", "token " + token);
        h.put("Accept", "application/vnd.github+json");
        String directErr = null;
        boolean intercepted = false;
        if (direct) {
            try {
                HttpResp r = Http.requestDirect("GET", DIRECT_BASE + path,
                        h, null);
                // An answer is an answer: a 401 here is the same 401 the
                // bridge would hand back, and a real request would not retry
                // it either - Fallback falls back on a throw, not on a status
                // code - so whatever this says is the verdict.
                String e = verdict(r);
                return (e == null)
                        ? "Success! Connected directly to api.github.com"
                                + " (bridge not used)."
                        : e;
            } catch (Throwable t) {
                // As wide as Fallback's catch and for its reasons: the app's
                // own TLS stack can throw unchecked (a malformed certificate
                // as an AIOOBE, a big handshake as OutOfMemoryError on a ~2MB
                // heap), and none of that may skip the bridge attempt below
                // or take the settings screen down with it. Unlike Fallback
                // the reason is kept, because telling the user why direct
                // mode is failing is the entire point of testing it.
                directErr = reason(t);
                intercepted = Fallback.interference(t);
            }
            // Both of these stop the probe exactly where a real request would
            // stop, rather than quietly proving the bridge still works.
            if (intercepted) {
                return "Direct GitHub: the certificate did not verify."
                        + " Someone may be intercepting this connection."
                        + " The bridge was NOT tried - it would send your"
                        + " token to whoever that is.";
            }
            if (!allowFallback) {
                return "Direct GitHub failed: " + directErr
                        + ". Bridge fallback is off, so sync stops here."
                        + " Fix it, or allow bridge fallback in Settings.";
            }
        }
        // The guard is checked before the request, not after: the probe below
        // carries the same Authorization header every sync request does.
        String refusal = Fallback.tokenRefusal(guardToken, api);
        if (refusal != null) {
            return (directErr == null) ? refusal
                    : "Direct GitHub failed: " + directErr + ". And " + refusal;
        }
        String bridgeErr;
        try {
            bridgeErr = verdict(Http.request("GET", api + path, h, null));
            if (bridgeErr == null) {
                return (directErr == null)
                        ? "Success! GitHub connection works."
                        : "Success, but over the bridge. Direct GitHub"
                                + " failed: " + directErr + ". Turn Direct"
                                + " GitHub off to stop every request trying"
                                + " it first.";
            }
        } catch (Throwable t) {
            bridgeErr = "connection failed: " + t.toString();
        }
        // Both legs are out. The bridge error leads: it is the transport the
        // app falls back to, so it is the one the user can act on.
        return (directErr == null) ? bridgeErr
                : bridgeErr + " (direct also failed: " + directErr + ")";
    }

    /**
     * Maps one probe response to an error line, or null when it succeeded.
     * Shared by both legs so neither transport can drift into reporting a
     * 404 differently from the other.
     */
    private static String verdict(HttpResp r) {
        if (r.code >= 200 && r.code < 300) {
            return null;
        }
        if (r.code == 401) {
            return "bad token (HTTP 401)";
        }
        if (r.code == 403) {
            return "access denied or rate limited (HTTP 403)";
        }
        if (r.code == 404) {
            // GitHub also answers 404 for a private repo the token
            // cannot see, so the wording stays deliberately vague.
            return "repo or branch not found (HTTP 404)";
        }
        // Anything else: surface GitHub's own "message" field if the
        // body parses, since the status code alone rarely explains it.
        String msg = null;
        try {
            Hashtable o = Json.obj(Json.parse(r.bodyText()));
            msg = Json.str(o, "message");
        } catch (Throwable t) {
            // body not json; fall through
        }
        return (msg == null || msg.length() == 0)
                ? "HTTP " + r.code
                : "HTTP " + r.code + " " + msg;
    }

    /**
     * One short line for a failed direct attempt. The bare class name when
     * there is no message (an OutOfMemoryError carries none), the class name
     * plus the message otherwise - an "ArrayIndexOutOfBoundsException: 12"
     * from a malformed certificate says nothing as just "12". Clipped,
     * because the dialog silently drops lines that overflow the box.
     */
    private static String reason(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String n = t.getClass().getName();
        int dot = n.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < n.length()) {
            n = n.substring(dot + 1);
        }
        String m = t.getMessage();
        StringBuffer b = new StringBuffer(n);
        if (m != null && m.trim().length() > 0) {
            b.append(": ").append(m.trim());
        }
        String s = b.toString();
        return (s.length() > 60) ? s.substring(0, 60) + "..." : s;
    }
}
