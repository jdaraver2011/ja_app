package com.example.ja.retro;

public final class Game {
    public long id;
    public String system;
    public String path;
    public String title;
    /** Official No-Intro / Redump name when matched against an imported DAT, else null. */
    public String matchName;
    public String crc;
    public String sha1;
    public long size;
    public long lastPlayed;
    public boolean commercialVerified;
    public boolean temporaryDownload;

    /** Name used to look up box art on libretro-thumbnails. */
    public String artName() {
        if (matchName != null) return matchName;
        return Paths.stripExt(new java.io.File(path).getName());
    }
}
