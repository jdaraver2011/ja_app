package com.example.ja;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Read-only HLS snapshot parsing for diagnostics. Never logs or rewrites URIs. */
final class JaHlsSnapshotRules {
    static final class Segment {
        final long sequence;
        final URI uri;
        // -1 denotes a full resource, -2 an invalid or unresolved byte range.
        final long offset, length;
        Segment(long sequence, URI uri, long offset, long length) {
            this.sequence = sequence;
            this.uri = uri;
            this.offset = offset;
            this.length = length;
        }
        boolean matches(String outgoing, long position, long requestedLength) {
            if (!uri.toString().equals(outgoing) || offset == -2) return false;
            if (offset == -1) return position == 0 && requestedLength == -1;
            return position == offset && requestedLength == length;
        }
        boolean sameEntry(Segment other) {
            return other != null && sequence == other.sequence && uri.toString().equals(other.uri.toString())
                    && offset == other.offset && length == other.length;
        }
    }

    static List<Segment> parse(String finalUri, String text) {
        try {
            URI base = new URI(finalUri);
            String[] lines = text.replace("\uFEFF", "").split("\\r?\\n");
            if (lines.length == 0 || !lines[0].trim().equals("#EXTM3U")) return Collections.emptyList();
            long sequence = 0;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    sequence = Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
                    if (sequence < 0) return Collections.emptyList();
                    break;
                }
            }
            List<Segment> result = new ArrayList<>();
            boolean segment = false;
            String range = null;
            Segment previous = null;
            for (String raw : lines) {
                String line = raw.trim();
                if (line.startsWith("#EXTINF:")) { segment = true; continue; }
                if (line.startsWith("#EXT-X-BYTERANGE:")) { range = line.substring(line.indexOf(':') + 1).trim(); continue; }
                if (line.isEmpty() || line.startsWith("#") || !segment) continue;
                if (result.size() >= 2048) return Collections.emptyList();
                URI uri = base.resolve(new URI(line));
                if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                        || uri.getHost() == null) return Collections.emptyList();
                long offset = -1, length = -1;
                if (range != null) {
                    offset = -2; length = -2;
                    try {
                        String[] parts = range.split("@", -1);
                        long size = Long.parseLong(parts[0]);
                        long start = parts.length == 2 ? Long.parseLong(parts[1]) :
                                parts.length == 1 && previous != null && previous.offset >= 0
                                        && previous.uri.toString().equals(uri.toString())
                                        ? Math.addExact(previous.offset, previous.length) : -1;
                        if (size > 0 && start >= 0 && parts.length <= 2) {
                            Math.addExact(start, size);
                            offset = start; length = size;
                        }
                    } catch (RuntimeException ignored) { }
                }
                previous = new Segment(Math.addExact(sequence, result.size()), uri, offset, length);
                result.add(previous);
                segment = false; range = null;
            }
            return Collections.unmodifiableList(result);
        } catch (Exception ignored) { return Collections.emptyList(); }
    }

    private JaHlsSnapshotRules() { }
}
