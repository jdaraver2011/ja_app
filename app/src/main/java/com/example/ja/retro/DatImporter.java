package com.example.ja.retro;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Reads No-Intro (DAT-o-MATIC) and Redump DAT files in the standard Logiqx XML format,
 * either as a bare .dat/.xml or inside the .zip DAT-o-MATIC hands out. Each &lt;rom crc=".."&gt;
 * becomes a CRC -&gt; official game name entry used to identify your dumps.
 */
public final class DatImporter {
    private DatImporter() {}

    public static final class ParsedDat {
        public String fileName;
        public String header;
        public final List<String[]> entries = new ArrayList<>();
    }

    public static List<ParsedDat> parse(InputStream raw, String fileName) throws IOException {
        List<ParsedDat> out = new ArrayList<>();
        BufferedInputStream in = new BufferedInputStream(raw);
        in.mark(4);
        int b0 = in.read(), b1 = in.read();
        in.reset();
        if (b0 == 'P' && b1 == 'K') {
            ZipInputStream zin = new ZipInputStream(in);
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String n = e.getName().toLowerCase(java.util.Locale.US);
                if (e.isDirectory() || !(n.endsWith(".dat") || n.endsWith(".xml"))) continue;
                out.add(parseXml(new NonClosing(zin), e.getName()));
            }
        } else {
            out.add(parseXml(in, fileName));
        }
        return out;
    }

    private static ParsedDat parseXml(InputStream in, String fileName) throws IOException {
        ParsedDat dat = new ParsedDat();
        dat.fileName = fileName;
        try {
            XmlPullParser p = Xml.newPullParser();
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            p.setInput(in, null);
            boolean inHeader = false;
            String game = null;
            int ev;
            while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String tag = p.getName();
                    if ("header".equals(tag)) {
                        inHeader = true;
                    } else if ("name".equals(tag) && inHeader && dat.header == null) {
                        dat.header = p.nextText().trim();
                    } else if ("game".equals(tag) || "machine".equals(tag)) {
                        game = p.getAttributeValue(null, "name");
                    } else if ("rom".equals(tag) && game != null) {
                        String crc = p.getAttributeValue(null, "crc");
                        if (crc != null && crc.length() == 8) dat.entries.add(new String[]{crc, game});
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("header".equals(p.getName())) inHeader = false;
                    else if ("game".equals(p.getName()) || "machine".equals(p.getName())) game = null;
                }
            }
        } catch (XmlPullParserException e) {
            throw new IOException("Not a Logiqx XML DAT: " + e.getMessage());
        }
        return dat;
    }

    /** Lets the XML parser close its stream without closing the surrounding zip. */
    private static final class NonClosing extends FilterInputStream {
        NonClosing(InputStream in) { super(in); }
        @Override public void close() {}
    }
}
