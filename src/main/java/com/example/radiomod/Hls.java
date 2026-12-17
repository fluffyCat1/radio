package com.example.radiomod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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

    /**
     * Поток HLS: плейлист загружается сразу, медиасегменты — строго по одному,
     * когда декодер дочитал предыдущий. В памяти не удерживается весь трек.
     */
    static InputStream openMp3Stream(String playlistUrl) throws IOException {
        Playlist p = readPlaylist(playlistUrl);
        if (p.initUrl != null) throw new IOException("SoundCloud вернул fMP4/AAC вместо MP3 HLS");
        if (p.segments.isEmpty()) throw new IOException("в HLS-плейлисте нет сегментов");
        return new InputStream() {
            private int index;
            private byte[] current = new byte[0];
            private int offset;
            private boolean closed;

            private boolean advance() throws IOException {
                while (!closed && offset >= current.length && index < p.segments.size()) {
                    current = Downloader.get(p.segments.get(index++));
                    offset = 0;
                    // Удаляем ID3-заголовок, если он присутствует в начале сегмента.
                    if (current.length > 10 && current[0] == 'I' && current[1] == 'D' && current[2] == '3') {
                        int size = ((current[6] & 0x7f) << 21) | ((current[7] & 0x7f) << 14)
                                | ((current[8] & 0x7f) << 7) | (current[9] & 0x7f);
                        int skip = Math.min(current.length, 10 + size);
                        offset = skip;
                    }
                }
                return offset < current.length;
            }

            @Override public int read() throws IOException {
                if (!advance()) return -1;
                return current[offset++] & 0xff;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                if (!advance()) return -1;
                int copied = 0;
                while (copied < len && advance()) {
                    int n = Math.min(len - copied, current.length - offset);
                    System.arraycopy(current, offset, b, off + copied, n);
                    offset += n;
                    copied += n;
                }
                return copied == 0 ? -1 : copied;
            }

            @Override public void close() { closed = true; current = new byte[0]; }
        };
    }

    private record Playlist(String initUrl, List<String> segments) { }

    private static Playlist readPlaylist(String playlistUrl) throws IOException {
        String text = new String(Downloader.get(playlistUrl), StandardCharsets.UTF_8);
        URI base = URI.create(playlistUrl);
        String[] lines = text.split("\\r?\\n");
        if (text.contains("#EXT-X-STREAM-INF")) {
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
                for (int j = i + 1; j < lines.length; j++) {
                    String l = lines[j].trim();
                    if (!l.isEmpty() && !l.startsWith("#"))
                        return readPlaylist(resolveChild(base, l));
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
                if (m.find()) initUrl = resolveChild(base, m.group(1));
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                urls.add(resolveChild(base, l));
            }
        }
        return new Playlist(initUrl, urls);
    }


    /** Resolve a playlist child while preserving signed query parameters on relative URLs. */
    private static String resolveChild(URI base, String child) {
        URI relative = URI.create(child);
        URI resolved = base.resolve(relative);
        if (relative.isAbsolute() || relative.getRawQuery() != null || base.getRawQuery() == null) return resolved.toString();
        String value = resolved.toASCIIString();
        return value + (value.contains("?") ? "&" : "?") + base.getRawQuery();
    }

    static Media fetch(String playlistUrl) throws IOException {
        String text = new String(Downloader.get(playlistUrl), StandardCharsets.UTF_8);
        URI base = URI.create(playlistUrl);
        String[] lines = text.split("\\r?\\n");

        if (text.contains("#EXT-X-STREAM-INF")) {            // мастер-плейлист: берём первый вариант
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue;
                for (int j = i + 1; j < lines.length; j++) {
                    String l = lines[j].trim();
                    if (!l.isEmpty() && !l.startsWith("#")) return fetch(resolveChild(base, l));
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
                if (m.find()) initUrl = resolveChild(base, m.group(1));
            } else if (!l.isEmpty() && !l.startsWith("#")) {
                urls.add(resolveChild(base, l));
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
