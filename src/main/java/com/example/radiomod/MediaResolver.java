package com.example.radiomod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SoundCloud и Spotify (поиск по названию на SoundCloud) без внешних программ; остальное качается напрямую. */
class MediaResolver {
    /** Источник звука: умеет открыть поток, пропустив уже сыгранные секунды. */
    interface Source {
        net.minecraft.client.sounds.AudioStream open(double skipSeconds) throws IOException;
    }

    private static Source mp3(byte[] data) {
        return skip -> new Mp3Stream(data, skip);
    }

    private static final Set<String> SC_HOSTS = Set.of("soundcloud.com", "www.soundcloud.com", "m.soundcloud.com");
    private static final Set<String> YT_HOSTS = Set.of("youtube.com", "www.youtube.com", "m.youtube.com",
            "music.youtube.com", "youtu.be");
    private static final Pattern SCRIPT = Pattern.compile("<script[^>]+src=\"(https://a-v2\\.sndcdn\\.com/assets/[^\"]+\\.js)\"");
    private static final Pattern CLIENT_ID = Pattern.compile("client_id\\s*[:=]\\s*\"([a-zA-Z0-9]{32})\"");
    private static volatile String clientId;

    static Source load(String url) throws IOException {
        URI uri = URI.create(url);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (host.equals("on.soundcloud.com")) {
            // короткая ссылка из приложения: разворачиваем в обычную и убираем utm-мусор
            url = Downloader.resolveRedirect(url);
            int q = url.indexOf('?');
            if (q >= 0) url = url.substring(0, q);
            uri = URI.create(url);
            host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            if (!SC_HOSTS.contains(host)) throw new IOException("короткая ссылка ведёт не на SoundCloud");
        }
        if (YT_HOSTS.contains(host)) throw new IOException("YouTube не поддерживается");
        if (host.equals("open.spotify.com")) {
            if (!uri.getPath().contains("/track/")) throw new IOException("нужна ссылка на один трек Spotify");
            return track(search(spotifyTitle(url)));
        }
        if (SC_HOSTS.contains(host)) {
            JsonObject t = api("resolve", "url=" + enc(url));
            if (!"track".equals(str(t, "kind"))) throw new IOException("нужна ссылка на один трек SoundCloud");
            return track(t);
        }
        byte[] data = Downloader.get(url);
        if (data.length > 0 && (data[0] == '<' || data[0] == '{'))
            throw new IOException("ссылка ведёт на сайт, а не на MP3-файл");
        return mp3(data);
    }

    // Из Spotify берём только название трека (звук Spotify защищён), и ищем его на SoundCloud
    private static String spotifyTitle(String url) throws IOException {
        byte[] json = Downloader.get("https://open.spotify.com/oembed?url=" + enc(url));
        try {
            return JsonParser.parseString(new String(json, StandardCharsets.UTF_8))
                    .getAsJsonObject().get("title").getAsString();
        } catch (RuntimeException e) {
            throw new IOException("Spotify не отдал название трека");
        }
    }

    /** Есть ли у трека полноценный (не превью, не зашифрованный) MP3-поток. */
    private static boolean hasMp3(JsonObject t) {
        JsonObject media = t.getAsJsonObject("media");
        if (media == null || !media.has("transcodings")) return false;
        for (JsonElement e : media.getAsJsonArray("transcodings")) {
            JsonObject tc = e.getAsJsonObject();
            if (tc.has("snipped") && tc.get("snipped").getAsBoolean()) continue;
            JsonObject f = tc.getAsJsonObject("format");
            if (str(f, "mime_type").startsWith("audio/mpeg") && !str(f, "protocol").contains("encrypted"))
                return true;
        }
        return false;
    }

    // Берём первый результат с MP3: AAC через JAAD даёт рывки. Если MP3 нет ни у кого, берём первый подходящий.
    private static JsonObject search(String query) throws IOException {
        JsonArray found = api("search/tracks", "limit=10&q=" + enc(query)).getAsJsonArray("collection");
        JsonObject fallback = null;
        for (JsonElement e : found) {
            JsonObject t = e.getAsJsonObject();
            String policy = str(t, "policy");
            if (!"track".equals(str(t, "kind")) || policy.equals("SNIP") || policy.equals("BLOCK")) continue;
            if (hasMp3(t)) return t;
            if (fallback == null) fallback = t;
        }
        if (fallback != null) return fallback;
        throw new IOException("трек «" + query + "» не найден на SoundCloud");
    }

    private static Source track(JsonObject t) throws IOException {
        JsonObject progressive = null, hlsMp3 = null, hlsAac = null;
        boolean encrypted = false;
        StringBuilder seen = new StringBuilder();
        JsonObject media = t.getAsJsonObject("media");
        if (media != null) {
            for (JsonElement e : media.getAsJsonArray("transcodings")) {
                JsonObject tc = e.getAsJsonObject();
                if (tc.has("snipped") && tc.get("snipped").getAsBoolean()) continue;
                JsonObject f = tc.getAsJsonObject("format");
                String protocol = str(f, "protocol");
                String mime = str(f, "mime_type");
                seen.append(protocol).append(' ').append(mime).append("; ");
                if (protocol.contains("encrypted")) encrypted = true;
                boolean isMp3 = mime.equals("audio/mpeg") || mime.startsWith("audio/mpeg;");
                if (protocol.equals("progressive") && isMp3) {
                    if (progressive == null) progressive = tc;
                } else if (protocol.equals("hls") && isMp3) {
                    if (hlsMp3 == null) hlsMp3 = tc;
                } else if (protocol.equals("hls") && mime.startsWith("audio/mp4") && mime.contains("mp4a")) {
                    if (hlsAac == null || str(tc, "preset").contains("160")) hlsAac = tc;
                }
            }
        }
        com.mojang.logging.LogUtils.getLogger().info("Radio: transcodings: {}", seen);
        String auth = str(t, "track_authorization");
        try {
            if (progressive != null) return mp3(Downloader.get(streamUrl(progressive, auth)));
            if (hlsMp3 != null) {
                Hls.Media m = Hls.fetch(streamUrl(hlsMp3, auth));
                return mp3(Hls.joinMp3(m.segments()));
            }
            if (hlsAac != null) {
                Hls.Media m = Hls.fetch(streamUrl(hlsAac, auth));
                if (m.init() == null) throw new IOException("AAC в формате .ts пока не поддерживается");
                // диагностика: исходный AAC до декодирования
                try (var o = java.nio.file.Files.newOutputStream(
                        net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("radiomod_debug.mp4"))) {
                    o.write(m.init());
                    for (byte[] s : m.segments()) o.write(s);
                }
                return skip -> new AacStream(m.init(), m.segments(), skip);
            }
        } catch (IOException e) {
            if (encrypted && e.getMessage() != null && e.getMessage().contains("HTTP 404"))
                throw new IOException("трек защищён SoundCloud (только зашифрованный HLS), его нельзя проиграть");
            throw e;
        }
        throw new IOException("у трека нет поддерживаемого потока (только Opus или шифрованный HLS)");
    }

    private static String streamUrl(JsonObject transcoding, String auth) throws IOException {
        JsonObject s = fetchJson(str(transcoding, "url") + "?client_id=" + clientId()
                + (auth.isEmpty() ? "" : "&track_authorization=" + enc(auth)));
        return str(s, "url");
    }

    /** Запрос к api-v2; при протухшем client_id получаем новый и повторяем один раз. */
    private static JsonObject api(String path, String params) throws IOException {
        String base = "https://api-v2.soundcloud.com/" + path + "?" + params + "&client_id=";
        try {
            return fetchJson(base + clientId());
        } catch (IOException e) {
            if (e.getMessage() == null || !e.getMessage().contains("HTTP 40")) throw e;
            clientId = null;
            return fetchJson(base + clientId());
        }
    }

    private static JsonObject fetchJson(String url) throws IOException {
        try {
            return JsonParser.parseString(new String(Downloader.get(url), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("SoundCloud вернул странный ответ");
        }
    }

    /** Публичный client_id берём из скриптов главной страницы SoundCloud. */
    private static synchronized String clientId() throws IOException {
        if (clientId != null) return clientId;
        String html = new String(Downloader.get("https://soundcloud.com"), StandardCharsets.UTF_8);
        java.util.List<String> scripts = new java.util.ArrayList<>();
        Matcher m = SCRIPT.matcher(html);
        while (m.find()) scripts.add(m.group(1));
        for (int i = scripts.size() - 1; i >= 0; i--) {
            Matcher c = CLIENT_ID.matcher(new String(Downloader.get(scripts.get(i)), StandardCharsets.UTF_8));
            if (c.find()) return clientId = c.group(1);
        }
        throw new IOException("не удалось получить доступ к SoundCloud");
    }

    private static String str(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
