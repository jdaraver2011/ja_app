package com.example.ja;

import java.util.List;

public final class JaHlsSnapshotRulesTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static List<JaHlsSnapshotRules.Segment> parse(String body) {
        return JaHlsSnapshotRules.parse("https://example.test/live/index.m3u8?token=old", body);
    }
    public static void main(String[] args) {
        String head = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:23251\n";
        List<JaHlsSnapshotRules.Segment> segments = parse(head +
                "#EXTINF:2,\n../part?token=a\n#EXTINF:2,\n#EXT-X-BYTERANGE:10@5\nshared\n" +
                "#EXTINF:2,\n#EXT-X-BYTERANGE:8\nshared\n");
        check(segments.size() == 3);
        check(segments.get(0).sequence == 23251);
        check(segments.get(0).matches("https://example.test/part?token=a", 0, -1));
        check(!segments.get(0).matches("https://example.test/part?token=b", 0, -1));
        check(segments.get(1).matches("https://example.test/live/shared", 5, 10));
        check(segments.get(2).matches("https://example.test/live/shared", 15, 8));
        check(!segments.get(2).matches("https://example.test/live/shared", 5, 8));
        check(segments.get(0).sameEntry(parse(head + "#EXTINF:2,\n../part?token=a\n").get(0)));
        check(!segments.get(0).sameEntry(parse(head + "#EXTINF:2,\n../part?token=b\n").get(0)));
        check(parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nchild.m3u8\n").isEmpty());
        check(!parse(head + "#EXTINF:2,\n#EXT-X-BYTERANGE:10\nother\n").get(0)
                .matches("https://example.test/live/other", 0, 10));
        check(JaHlsSnapshotRules.parse("https://example.test/redirected/sub/list.m3u8",
                head + "#EXTINF:2,\npart\n").get(0).matches(
                "https://example.test/redirected/sub/part", 0, -1));
        check(parse(head + "#EXTINF:2,\nfile:///private\n").isEmpty());
        check(parse("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:invalid\n#EXTINF:2,\npart\n").isEmpty());
        check(parse(head + "#EXTINF:2,\npart\n").get(0)
                .matches("https://example.test/live/part", 0, -1));
        JaHandoffCooldown cooldown = new JaHandoffCooldown();
        cooldown.record("origin-a", 100);
        check(cooldown.active("origin-a", 30100 - 1));
        check(!cooldown.active("origin-b", 101));
        check(!cooldown.active("origin-a", 30100));
        check(JaIptvHandoffPolicy.retryLive404(1));
        check(!JaIptvHandoffPolicy.retryLive404(2));
        check(JaIptvHandoffPolicy.MAX_HANDOFF_ATTEMPTS == 2);
        System.out.println("HLS snapshot rules passed");
    }
}
