package com.example.radiomod;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;

class Downloader {
    private static final int LIMIT = 30 * 1024 * 1024;

    static byte[] get(String url) throws IOException {
        URI uri = URI.create(url);
        for (int redirect = 0; redirect < 5; redirect++) {
            String scheme = uri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) throw new IOException("нужна http(s) ссылка");
            // не даём чужой ссылке лезть в локальную сеть игрока
            InetAddress ip = InetAddress.getByName(uri.getHost());
            if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress())
                throw new IOException("локальные адреса запрещены");

            HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 RadioMod");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String next = c.getHeaderField("Location");
                if (next == null) throw new IOException("плохой редирект");
                uri = uri.resolve(next);
                continue;
            }
            if (code != 200) throw new IOException("ошибка HTTP " + code + " (" + uri.getHost() + uri.getPath() + ")");
            try (InputStream in = c.getInputStream()) {
                byte[] data = in.readNBytes(LIMIT + 1);
                if (data.length > LIMIT) throw new IOException("файл больше 30 МБ");
                return data;
            }
        }
        throw new IOException("слишком много редиректов");
    }

    /** Открывает HTTP-поток без скачивания всего файла в память. Владение потоком передаётся вызывающему коду. */
    static InputStream open(String url) throws IOException {
        URI uri = URI.create(url);
        for (int redirect = 0; redirect < 6; redirect++) {
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                throw new IOException("нужна http(s) ссылка");
            if (uri.getHost() == null) throw new IOException("некорректный адрес");
            InetAddress ip = InetAddress.getByName(uri.getHost());
            if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress())
                throw new IOException("локальные адреса запрещены");

            HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 RadioMod");
            c.setRequestProperty("Accept", "audio/mpeg,audio/*;q=0.9,*/*;q=0.5");
            int code;
            try { code = c.getResponseCode(); }
            catch (IOException e) { c.disconnect(); throw e; }
            if (code >= 300 && code < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                if (next == null) throw new IOException("плохой редирект");
                uri = uri.resolve(next);
                continue;
            }
            if (code != 200 && code != 206) {
                c.disconnect();
                throw new IOException("ошибка HTTP " + code + " (" + uri.getHost() + uri.getPath() + ")");
            }
            InputStream in;
            try { in = c.getInputStream(); }
            catch (IOException e) { c.disconnect(); throw e; }
            return new java.io.FilterInputStream(in) {
                private boolean closed;
                @Override public void close() throws IOException {
                    if (!closed) { closed = true; try { super.close(); } finally { c.disconnect(); } }
                }
            };
        }
        throw new IOException("слишком много редиректов");
    }

    /** Идёт по редиректам короткой ссылки и возвращает конечный адрес (без скачивания страницы). */
    static String resolveRedirect(String url) throws IOException {
        URI uri = URI.create(url);
        for (int hop = 0; hop < 5; hop++) {
            InetAddress ip = InetAddress.getByName(uri.getHost());
            if (ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress())
                throw new IOException("локальные адреса запрещены");
            HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 RadioMod");
            int code = c.getResponseCode();
            String next = c.getHeaderField("Location");
            c.disconnect();
            if (code < 300 || code >= 400 || next == null) return uri.toString();
            uri = uri.resolve(next);
        }
        throw new IOException("слишком много редиректов");
    }
}
