package com.example.ja.retro;

import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Registry of every supported console: which libretro core runs it, which file
 * extensions belong to it, which BIOS files it needs, how its touch controls look
 * and which No-Intro / Redump / libretro-thumbnails names identify it.
 *
 * Button key codes follow LibretroDroid's convention (Android gamepad codes mapped
 * by position onto the libretro RetroPad):
 *   RetroPad A (right)  = KEYCODE_BUTTON_B
 *   RetroPad B (bottom) = KEYCODE_BUTTON_A
 *   RetroPad X (top)    = KEYCODE_BUTTON_Y
 *   RetroPad Y (left)   = KEYCODE_BUTTON_X
 */
public final class Systems {

    public static final int K_A = KeyEvent.KEYCODE_BUTTON_B;
    public static final int K_B = KeyEvent.KEYCODE_BUTTON_A;
    public static final int K_X = KeyEvent.KEYCODE_BUTTON_Y;
    public static final int K_Y = KeyEvent.KEYCODE_BUTTON_X;
    public static final int K_L = KeyEvent.KEYCODE_BUTTON_L1;
    public static final int K_R = KeyEvent.KEYCODE_BUTTON_R1;
    public static final int K_L2 = KeyEvent.KEYCODE_BUTTON_L2;
    public static final int K_R2 = KeyEvent.KEYCODE_BUTTON_R2;

    public static final class Bios {
        public final String file;
        public final boolean required;
        public final String note;

        Bios(String file, boolean required, String note) {
            this.file = file;
            this.required = required;
            this.note = note;
        }
    }

    public static final class Btn {
        public final String label;
        public final int keyCode;

        Btn(String label, int keyCode) {
            this.label = label;
            this.keyCode = keyCode;
        }
    }

    public static final class GameSystem {
        public String id;
        public String name;
        /** Core name as published on buildbot.libretro.com, without "_libretro_android.so". */
        public String core;
        /** libretro-thumbnails / playlist name, e.g. "Nintendo - Nintendo Entertainment System". */
        public String thumbFolder;
        /** Other DAT header names that identify this system (No-Intro / Redump). */
        public List<String> datNames = new ArrayList<>();
        public Set<String> exts = new HashSet<>();
        public List<Bios> bios = new ArrayList<>();
        public List<Btn> face = new ArrayList<>();
        public List<Btn> shoulders = new ArrayList<>();
        public String selectLabel = "Select";
        public String startLabel = "Start";
        public boolean analogStick;
        public boolean cButtons;
        public boolean touchScreen;
        /** Keep .zip files as-is (arcade sets). Otherwise zips are unpacked on scan. */
        public boolean keepZip;
        /** Number of header bytes to also try skipping when hashing (with the magic that marks it). */
        public int headerSize;
        public byte[] headerMagic;

        public boolean acceptsExt(String ext) {
            return exts.contains(ext.toLowerCase(Locale.US));
        }

        public boolean isDiscBased() {
            return exts.contains("cue") || exts.contains("chd");
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static final Map<String, GameSystem> ALL = new LinkedHashMap<>();

    private static final class B {
        final GameSystem s = new GameSystem();

        B(String id, String name, String core, String thumb, String... exts) {
            s.id = id;
            s.name = name;
            s.core = core;
            s.thumbFolder = thumb;
            s.datNames.add(thumb);
            s.exts.addAll(Arrays.asList(exts));
        }

        B dat(String... names) { s.datNames.addAll(Arrays.asList(names)); return this; }
        B bios(String file, boolean required, String note) { s.bios.add(new Bios(file, required, note)); return this; }
        B face(Object... pairs) { for (int i = 0; i < pairs.length; i += 2) s.face.add(new Btn((String) pairs[i], (Integer) pairs[i + 1])); return this; }
        B shoulders(Object... pairs) { for (int i = 0; i < pairs.length; i += 2) s.shoulders.add(new Btn((String) pairs[i], (Integer) pairs[i + 1])); return this; }
        B selStart(String sel, String start) { s.selectLabel = sel; s.startLabel = start; return this; }
        B analog() { s.analogStick = true; return this; }
        B cButtons() { s.cButtons = true; return this; }
        B touch() { s.touchScreen = true; return this; }
        B keepZip() { s.keepZip = true; return this; }
        B header(int size, String magic) { s.headerSize = size; s.headerMagic = magic.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1); return this; }
        void add() { ALL.put(s.id, s); }
    }

    static {
        // ---------------- Nintendo ----------------
        new B("nes", "NES", "fceumm", "Nintendo - Nintendo Entertainment System", "nes", "unf", "unif", "fds")
                .dat("Nintendo - Family Computer Disk System")
                .header(16, "NES\u001a")
                .bios("disksys.rom", false, "Famicom Disk System games only")
                .face("B", K_B, "A", K_A).add();
        new B("snes", "SNES", "snes9x", "Nintendo - Super Nintendo Entertainment System", "sfc", "smc", "fig", "swc")
                .face("Y", K_Y, "X", K_X, "B", K_B, "A", K_A).shoulders("L", K_L, "R", K_R).add();
        new B("gb", "Game Boy", "gambatte", "Nintendo - Game Boy", "gb")
                .face("B", K_B, "A", K_A).add();
        new B("gbc", "Game Boy Color", "gambatte", "Nintendo - Game Boy Color", "gbc")
                .face("B", K_B, "A", K_A).add();
        new B("gba", "Game Boy Advance", "mgba", "Nintendo - Game Boy Advance", "gba")
                .bios("gba_bios.bin", false, "Optional; improves accuracy")
                .face("B", K_B, "A", K_A).shoulders("L", K_L, "R", K_R).add();
        new B("n64", "Nintendo 64", "mupen64plus_next_gles3", "Nintendo - Nintendo 64", "n64", "z64", "v64")
                .face("B", K_Y, "A", K_B).shoulders("L", K_L, "Z", K_L2, "R", K_R)
                .selStart(null, "Start").analog().cButtons().add();
        new B("nds", "Nintendo DS", "melonds", "Nintendo - Nintendo DS", "nds")
                .bios("bios7.bin", false, "Optional with melonDS, needed for some games")
                .bios("bios9.bin", false, "Optional with melonDS, needed for some games")
                .bios("firmware.bin", false, "Optional with melonDS")
                .face("Y", K_Y, "X", K_X, "B", K_B, "A", K_A).shoulders("L", K_L, "R", K_R).touch().add();
        new B("vb", "Virtual Boy", "mednafen_vb", "Nintendo - Virtual Boy", "vb", "vboy")
                .face("B", K_B, "A", K_A).shoulders("L", K_L, "R", K_R).add();

        // ---------------- Sega ----------------
        new B("genesis", "Sega Genesis", "genesis_plus_gx", "Sega - Mega Drive - Genesis", "md", "gen", "smd", "bin")
                .face("A", K_Y, "B", K_B, "C", K_A).selStart("Mode", "Start").add();
        new B("sms", "Sega Master System", "genesis_plus_gx", "Sega - Master System - Mark III", "sms")
                .face("1", K_B, "2", K_A).selStart(null, "Pause").add();
        new B("gg", "Sega Game Gear", "genesis_plus_gx", "Sega - Game Gear", "gg")
                .face("1", K_B, "2", K_A).selStart(null, "Start").add();
        new B("segacd", "Sega CD", "genesis_plus_gx", "Sega - Mega-CD - Sega CD", "cue", "chd", "iso", "m3u")
                .dat("Sega - Mega CD & Sega CD")
                .bios("bios_CD_U.bin", true, "US Sega CD BIOS (dump from your console)")
                .bios("bios_CD_E.bin", false, "EU Mega-CD BIOS, for PAL discs")
                .bios("bios_CD_J.bin", false, "JP Mega-CD BIOS, for Japanese discs")
                .face("A", K_Y, "B", K_B, "C", K_A).selStart("Mode", "Start").add();
        new B("32x", "Sega 32X", "picodrive", "Sega - 32X", "32x")
                .face("A", K_Y, "B", K_B, "C", K_A).selStart("Mode", "Start").add();
        new B("saturn", "Sega Saturn", "yabause", "Sega - Saturn", "cue", "chd", "iso", "m3u")
                .bios("saturn_bios.bin", false, "Recommended; core falls back to HLE BIOS")
                .face("X", K_L, "Y", K_X, "Z", K_R, "A", K_Y, "B", K_B, "C", K_A)
                .shoulders("L", K_L2, "R", K_R2).selStart(null, "Start").add();

        // ---------------- Sony ----------------
        new B("psx", "PlayStation", "pcsx_rearmed", "Sony - PlayStation", "cue", "chd", "pbp", "m3u", "iso")
                .bios("scph5501.bin", false, "Recommended (US BIOS). scph1001.bin / scph7001.bin also work; HLE fallback otherwise")
                .face("□", K_Y, "△", K_X, "✕", K_B, "○", K_A)
                .shoulders("L1", K_L, "L2", K_L2, "R1", K_R, "R2", K_R2).add();

        // ---------------- Atari ----------------
        new B("a2600", "Atari 2600", "stella2014", "Atari - 2600", "a26", "bin")
                .face("Fire", K_B).selStart("Select", "Reset").add();
        new B("a5200", "Atari 5200", "a5200", "Atari - 5200", "a52", "bin")
                .bios("5200.rom", true, "Atari 5200 BIOS")
                .face("Fire 1", K_B, "Fire 2", K_A).selStart("Pause", "Start").add();
        new B("a7800", "Atari 7800", "prosystem", "Atari - 7800", "a78", "bin")
                .header(128, "\u0001ATARI7800")
                .bios("7800 BIOS (U).rom", false, "Optional; shows the boot screen")
                .face("1", K_B, "2", K_A).selStart("Select", "Pause").add();
        new B("jaguar", "Atari Jaguar", "virtualjaguar", "Atari - Jaguar", "j64", "jag")
                .face("A", K_Y, "B", K_B, "C", K_A).selStart("Option", "Pause").add();
        new B("lynx", "Atari Lynx", "handy", "Atari - Lynx", "lnx", "lyx")
                .header(64, "LYNX")
                .bios("lynxboot.img", true, "Atari Lynx boot ROM")
                .face("B", K_B, "A", K_A).shoulders("Opt1", K_L, "Opt2", K_R).selStart(null, "Pause").add();

        // ---------------- Others ----------------
        new B("pce", "TurboGrafx-16", "mednafen_pce_fast", "NEC - PC Engine - TurboGrafx 16", "pce")
                .dat("NEC - PC Engine - TurboGrafx-16", "NEC - PC Engine & TurboGrafx-16")
                .face("II", K_B, "I", K_A).selStart("Select", "Run").add();
        new B("arcade", "Arcade / MAME", "mame2003_plus", "MAME 2003-Plus", "zip")
                .dat("MAME")
                .face("1", K_B, "2", K_A, "3", K_Y, "4", K_X).shoulders("5", K_L, "6", K_R)
                .selStart("Coin", "Start").keepZip().add();
        new B("coleco", "ColecoVision", "gearcoleco", "Coleco - ColecoVision", "col", "cv", "rom")
                .bios("colecovision.rom", true, "ColecoVision BIOS")
                .face("L", K_B, "R", K_A).selStart("Key 2", "Key 1").add();
        new B("c64", "Commodore 64", "vice_x64", "Commodore - 64", "d64", "t64", "prg", "crt", "tap", "g64")
                .dat("Commodore - Commodore 64", "Commodore - Commodore 64 (PP)", "Commodore - Commodore 64 (Tapes)")
                .face("Fire", K_B, "Space", K_A).selStart("Keyboard", "Menu").add();
        new B("vic20", "Commodore VIC-20", "vice_xvic", "Commodore - VIC-20", "20", "a0", "b0", "prg", "crt", "d64", "tap")
                .face("Fire", K_B, "Space", K_A).selStart("Keyboard", "Menu").add();
        new B("amiga", "Commodore Amiga", "puae", "Commodore - Amiga", "adf", "adz", "dms", "ipf", "hdf", "lha")
                .bios("kick34005.A500", true, "Kickstart 1.3 (A500)")
                .bios("kick40068.A1200", false, "Kickstart 3.1 (A1200), for AGA games")
                .face("Fire", K_B, "2", K_A).selStart("Keyboard", "Menu").add();
        new B("3do", "3DO", "opera", "The 3DO Company - 3DO", "iso", "chd", "cue")
                .dat("Panasonic - 3DO Interactive Multiplayer")
                .bios("panafz10.bin", true, "Panasonic FZ-10 BIOS (dump from your console)")
                .face("A", K_Y, "B", K_B, "C", K_A).shoulders("L", K_L, "R", K_R).selStart("X", "P").add();
    }

    private Systems() {}

    public static List<GameSystem> all() {
        return Collections.unmodifiableList(new ArrayList<>(ALL.values()));
    }

    public static GameSystem byId(String id) {
        return ALL.get(id);
    }

    /** Systems that accept this extension, most specific first. */
    public static List<GameSystem> candidatesForExt(String ext) {
        List<GameSystem> out = new ArrayList<>();
        String e = ext.toLowerCase(Locale.US);
        for (GameSystem s : ALL.values()) if (s.acceptsExt(e)) out.add(s);
        return out;
    }

    /** Matches a DAT header name like "Nintendo - Game Boy (20240101-000000)" to a system. */
    public static GameSystem forDatName(String header) {
        if (header == null) return null;
        String h = header.trim();
        GameSystem best = null;
        int bestLen = 0;
        for (GameSystem s : ALL.values()) {
            for (String n : s.datNames) {
                // "Nintendo - Game Boy Color" must not match "Nintendo - Game Boy": whatever follows
                // the system name has to be a parenthesised suffix like "(Headered)" or a date.
                boolean match = h.equalsIgnoreCase(n)
                        || (h.length() > n.length() && h.regionMatches(true, 0, n, 0, n.length())
                            && h.substring(n.length()).trim().startsWith("("));
                if (match) {
                    if (n.length() > bestLen) {
                        best = s;
                        bestLen = n.length();
                    }
                }
            }
        }
        return best;
    }

    public static Set<String> allCores() {
        Set<String> cores = new java.util.LinkedHashSet<>();
        for (GameSystem s : ALL.values()) cores.add(s.core);
        return cores;
    }
}
