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

    private static Source mp3(String url) {
        return skip -> new Mp3Stream(Downloader.open(url), skip);
    }

    private static Source hlsMp3(String url) {
        return skip -> new Mp3Stream(Hls.openMp3Stream(url), skip);
    }

    private static Source hlsAac(String url) {
        return skip -> {
            Hls.Media media = Hls.fetch(url);
            if (media.init() == null) throw new IOException("SoundCloud AAC HLS не содержит init-сегмент");
            return new AacStream(media.init(), media.segments(), skip);
        };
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
        return mp3(url);
    }

    // Из Spotify берём только название трека (звук Spotify защищён), и ищем его на SoundCloud
    private static String spotifyTitle(String url) throws IOException {
        byte[] json = Downloader.get("https://open.spotify.com/oembed?url=" + enc(url));
        try {
            String title = str(JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject(), "title");
            if (title.isBlank()) throw new IOException("Spotify не отдал название трека");
            return title;
        } catch (RuntimeException e) {
            throw new IOException("Spotify не отдал название трека");
        }
    }

    /** Есть ли у трека полноценный поток, который умеет декодировать мод. */
    private static boolean hasSupportedAudio(JsonObject t) {
        JsonObject media = t.getAsJsonObject("media");
        if (media == null || !media.has("transcodings")) return false;
        for (JsonElement e : media.getAsJsonArray("transcodings")) {
            JsonObject tc = e.getAsJsonObject();
            if (tc.has("snipped") && tc.get("snipped").getAsBoolean()) continue;
            JsonObject f = tc.getAsJsonObject("format");
            String mime = str(f, "mime_type");
            String protocol = str(f, "protocol");
            if (!protocol.contains("encrypted") && (
                    (protocol.equals("hls") && mime.startsWith("audio/mp4"))
                    || mime.equals("audio/mpeg") || mime.startsWith("audio/mpeg;"))) return true;
        }
        return false;
    }

    // Предпочитаем треки с поддерживаемым AAC HLS или MP3-потоком.
    private static JsonObject search(String query) throws IOException {
        JsonArray found = api("search/tracks", "limit=10&q=" + enc(query)).getAsJsonArray("collection");
        JsonObject fallback = null;
        for (JsonElement e : found) {
            JsonObject t = e.getAsJsonObject();
            String policy = str(t, "policy");
            if (!"track".equals(str(t, "kind")) || policy.equals("SNIP") || policy.equals("BLOCK")) continue;
            if (hasSupportedAudio(t)) return t;
            if (fallback == null) fallback = t;
        }
        if (fallback != null) return fallback;
        throw new IOException("трек «" + query + "» не найден на SoundCloud");
    }

    private static Source track(JsonObject t) throws IOException {
        // Search/resolve payloads can contain stale playback metadata. Re-fetch the track
        // before requesting a short-lived SoundCloud playback URL.
        t = refreshTrack(t);
        JsonObject aacHls = null, progressive = null, hlsMp3 = null;
        StringBuilder seen = new StringBuilder();
        JsonObject media = t.getAsJsonObject("media");
        if (media != null && media.has("transcodings")) {
            for (JsonElement e : media.getAsJsonArray("transcodings")) {
                JsonObject tc = e.getAsJsonObject();
                if (tc.has("snipped") && tc.get("snipped").getAsBoolean()) continue;
                JsonObject f = tc.getAsJsonObject("format");
                String protocol = str(f, "protocol");
                String mime = str(f, "mime_type");
                String preset = str(tc, "preset");
                seen.append(protocol).append(' ').append(mime).append(" [").append(preset).append("]; ");
                if (protocol.contains("encrypted")) continue;
                if (protocol.equals("hls") && mime.startsWith("audio/mp4")) {
                    if (aacHls == null || preset.contains("160")) aacHls = tc;
                } else if (protocol.equals("progressive")
                        && (mime.equals("audio/mpeg") || mime.startsWith("audio/mpeg;"))) {
                    if (progressive == null) progressive = tc;
                } else if (protocol.equals("hls")
                        && (mime.equals("audio/mpeg") || mime.startsWith("audio/mpeg;"))) {
                    if (hlsMp3 == null) hlsMp3 = tc;
                }
                // audio/mpegurl намеренно не считаем MP3: в актуальной выдаче SoundCloud
                // это legacy/ABR-транскодирование, которое после миграции часто возвращает 404.
            }
        }
        com.mojang.logging.LogUtils.getLogger().info("Radio: transcodings: {}", seen);
        String auth = str(t, "track_authorization");
        if (aacHls != null) return hlsAac(streamUrl(aacHls, auth));
        if (progressive != null) return mp3(streamUrl(progressive, auth));
        if (hlsMp3 != null) return hlsMp3(streamUrl(hlsMp3, auth));
        throw new IOException("у трека нет поддерживаемого незашифрованного AAC HLS или MP3-потока; SoundCloud может ограничивать внешнее воспроизведение");
    }

    private static JsonObject refreshTrack(JsonObject track) {
        String id = str(track, "id");
        if (id.isBlank()) {
            String urn = str(track, "urn");
            int colon = urn.lastIndexOf(':');
            if (colon >= 0 && colon + 1 < urn.length()) id = urn.substring(colon + 1);
        }
        if (id.isBlank()) return track;
        try {
            JsonObject fresh = api("tracks/" + enc(id), "");
            if (fresh.has("media") && fresh.get("media").isJsonObject()) return fresh;
        } catch (IOException ignored) {
            // Keep the resolve/search payload as a compatibility fallback.
        }
        return track;
    }

    private static String streamUrl(JsonObject transcoding, String auth) throws IOException {
        String endpoint = str(transcoding, "url");
        if (endpoint.isBlank()) throw new IOException("SoundCloud не вернул URL транскодирования");
        String separator = endpoint.contains("?") ? "&" : "?";
        String request = endpoint + separator + "client_id=" + enc(clientId())
                + (auth.isBlank() ? "" : "&track_authorization=" + enc(auth));
        try {
            JsonObject response = fetchJson(request);
            String resolved = str(response, "url");
            if (resolved.isBlank()) throw new IOException("SoundCloud не вернул playback URL");
            return resolved;
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("HTTP 404") && auth.isBlank())
                throw new IOException("SoundCloud вернул 404 при выдаче потока: у трека отсутствует track_authorization; поток может быть ограничен", e);
            throw e;
        }
    }

    /** Запрос к api-v2; при протухшем client_id получаем новый и повторяем один раз. */
    private static JsonObject api(String path, String params) throws IOException {
        String base = "https://api-v2.soundcloud.com/" + path + "?"
                + (params == null || params.isBlank() ? "" : params + "&") + "client_id=";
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
