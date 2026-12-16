package com.example.radiomod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Минимальный загрузчик незашифрованного HLS: init-сегмент (если есть) и список сегментов. */
final class Hls {
    record Media(byte[] init, List<byte[]> segments) { }

    private static final Pattern MAP_URI = Pattern.compile("URI=\"([^\"]+)\"");
    private static final long TOTAL_LIMIT = 60L * 1024 * 1024;

    static Media fetch(String playlistUrl) throws IOException {
        String text = new String(Downloader.get(playlistUrl), StandardCharsets.UTF_8);
        URI base = URI.create(playlistUrl);
        String[] lines = text.split("\\r?\\n");

        if (text.contains("#EXT-X-STREAM-INF")) {            // мастер-плейлист: берём первый вариант
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
                for (int j = i + 1; j < lines.length; j++) {
                    String l = lines[j].trim();
                    if (!l.isEmpty() && !l.startsWith("#")) return fetch(base.resolve(l).toString());
                }
            }
            throw new IOException("пустой HLS-плейлист");
        }

        List<String> urls = new ArrayList<>();
        String initUrl = null;
        for (String raw : lines) {
            String l = raw.trim();
            if (l.startsWith("#EXT-X-KEY") && !l.contains("METHOD=NONE"))
                throw new IOException("зашифрованный HLS не поддерживается");
            if (l.startsWith("#EXT-X-MAP")) {
                Matcher m = MAP_URI.matcher(l);
                if (m.find()) initUrl = base.resolve(m.group(1)).toString();
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                urls.add(base.resolve(l).toString());
            }
        }
        if (urls.isEmpty()) throw new IOException("в HLS-плейлисте нет сегментов");

        long total = 0;
        byte[] init = null;
        if (initUrl != null) {
            init = Downloader.get(initUrl);
            total += init.length;
        }
        List<byte[]> segments = new ArrayList<>(urls.size());
        for (String u : urls) {
            byte[] seg = Downloader.get(u);
            total += seg.length;
            if (total > TOTAL_LIMIT) throw new IOException("трек слишком большой");
            segments.add(seg);
        }
        return new Media(init, segments);
    }

    /** Склеивает MP3-сегменты, вырезая ID3-теги, которые HLS добавляет в начало каждого. */
    static byte[] joinMp3(List<byte[]> segments) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] s : segments) {
            if (s.length > 10 && s[0] == 'I' && s[1] == 'D' && s[2] == '3') {
                int size = ((s[6] & 0x7f) << 21) | ((s[7] & 0x7f) << 14) | ((s[8] & 0x7f) << 7) | (s[9] & 0x7f);
                int off = 10 + size;
                if (off < s.length) s = Arrays.copyOfRange(s, off, s.length);
            }
            out.writeBytes(s);
        }
        return out.toByteArray();
    }
}
