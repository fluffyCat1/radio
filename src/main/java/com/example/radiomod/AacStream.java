package com.example.radiomod;

import net.minecraft.client.sounds.AudioStream;
import net.sourceforge.jaad.aac.Decoder;
import net.sourceforge.jaad.aac.SampleBuffer;
import org.lwjgl.BufferUtils;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** AAC из фрагментированного MP4 (CMAF): init.mp4 + сегменты .m4s. Декодирует в моно 16 бит. */
class AacStream implements AudioStream {
    private final Decoder decoder;
    private final List<byte[]> frames = new ArrayList<>();
    private final SampleBuffer sb = new SampleBuffer();
    private final AudioFormat format;
    private int next;
    private int rate;
    private short[] pending;
    private int pendingOffset;
    /** Весь трек, декодированный заранее (моно, 16 бит LE) — воспроизведение не зависит от скорости декодера. */
    private ByteBuffer pcm;
    private int failedFrames;

    AacStream(byte[] init, List<byte[]> segments, double skipSeconds) throws IOException {
        try {
            decoder = new Decoder(readAudioSpecificConfig(init));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("не удалось запустить AAC-декодер");
        }
        for (byte[] seg : segments) parseSegment(seg, frames);
        if (frames.isEmpty()) throw new IOException("в сегментах нет AAC-кадров (формат не поддерживается)");

        double skipped = 0;
        short[] first;
        while ((first = nextPcm()) != null) {
            skipped += first.length / (double) rate;
            if (skipped > skipSeconds) break;
        }
        pending = first;
        format = new AudioFormat(rate == 0 ? 44100 : rate, 16, 1, true, false);
        predecodeAll();
    }

    private void predecodeAll() {
        long t0 = System.nanoTime();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 20);
        byte[] tmp = new byte[8192];
        long samples = 0;
        while (pending != null) {
            int n = pending.length - pendingOffset;
            int pos = 0;
            for (int i = 0; i < n; i++) {
                short v = pending[pendingOffset + i];
                tmp[pos++] = (byte) v;
                tmp[pos++] = (byte) (v >> 8);
                if (pos == tmp.length) { out.write(tmp, 0, pos); pos = 0; }
            }
            if (pos > 0) out.write(tmp, 0, pos);
            samples += n;
            pending = nextPcm();
            pendingOffset = 0;
        }
        byte[] all = out.toByteArray();
        pcm = BufferUtils.createByteBuffer(all.length).order(ByteOrder.LITTLE_ENDIAN);
        pcm.put(all).flip();
        dumpWav(all);
        double audioSec = samples / (double) (rate == 0 ? 44100 : rate);
        double took = (System.nanoTime() - t0) / 1e9;
        com.mojang.logging.LogUtils.getLogger().info(
                "Radio: AAC decoded {}s of audio in {}s, rate={}, dropped frames={}",
                String.format("%.1f", audioSec), String.format("%.2f", took), rate, failedFrames);
    }

    // ---------- декодирование ----------

    /** Диагностика: сохраняет декодированный звук в <папка игры>/radiomod_debug.wav, чтобы послушать вне игры. */
    private void dumpWav(byte[] pcmBytes) {
        try {
            java.nio.file.Path path = net.neoforged.fml.loading.FMLPaths.GAMEDIR.get().resolve("radiomod_debug.wav");
            int sr = rate == 0 ? 44100 : rate;
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt(36 + pcmBytes.length).put("WAVE".getBytes());
            h.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                    .putInt(sr).putInt(sr * 2).putShort((short) 2).putShort((short) 16);
            h.put("data".getBytes()).putInt(pcmBytes.length);
            try (java.io.OutputStream o = java.nio.file.Files.newOutputStream(path)) {
                o.write(h.array());
                o.write(pcmBytes);
            }
            com.mojang.logging.LogUtils.getLogger().info("Radio: debug WAV saved to {}", path);
        } catch (Exception e) {
            com.mojang.logging.LogUtils.getLogger().warn("Radio: could not save debug WAV", e);
        }
    }

    private short[] nextPcm() {
        while (next < frames.size()) {
            try {
                decoder.decodeFrame(frames.get(next++), sb);
            } catch (Exception e) {
                failedFrames++;
                continue;                                   // битый кадр пропускаем
            }
            // JAAD may resize/replace SampleBuffer.data for every decoded frame.
            // Treat the reported PCM format as authoritative; never interpret an
            // unsupported sample format as 16-bit PCM (that creates periodic noise/silence).
            byte[] d = sb.getData();
            int ch = sb.getChannels();
            int bits = sb.getBitsPerSample();
            int sampleRate = sb.getSampleRate();
            if (d == null || d.length == 0) {
                failedFrames++;
                continue;
            }
            if (bits != 16 || ch < 1 || ch > 2 || sampleRate < 8000 || sampleRate > 192000
                    || (d.length % (2 * ch)) != 0) {
                failedFrames++;
                com.mojang.logging.LogUtils.getLogger().warn(
                        "Radio: unsupported AAC PCM frame: bytes={}, rate={}, channels={}, bits={}",
                        d.length, sampleRate, ch, bits);
                continue;
            }
            int n = d.length / 2 / ch;
            if (n == 0) {
                failedFrames++;
                continue;
            }
            rate = sampleRate;
            boolean be = sb.isBigEndian();
            short[] out = new short[n];
            // Minecraft's positional radio is mono. Averaging L+R can cancel
            // anti-phase stereo content (including much of the music signal),
            // producing apparent dropouts although every AAC frame decoded.
            // Keep the left channel instead of destructively summing channels.
            for (int i = 0; i < n; i++) {
                int idx = (i * ch) * 2;
                out[i] = be ? (short) (((d[idx] & 0xff) << 8) | (d[idx + 1] & 0xff))
                            : (short) (((d[idx + 1] & 0xff) << 8) | (d[idx] & 0xff));
            }
            return out;
        }
        return null;
    }

    @Override
    public AudioFormat getFormat() { return format; }

    @Override
    public ByteBuffer read(int size) {
        int capacity = Math.max(0, size) & ~1;
        if (capacity == 0) return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        int n = Math.min(capacity, pcm.remaining());
        if (n <= 0) return null;
        ByteBuffer out = BufferUtils.createByteBuffer(n).order(ByteOrder.LITTLE_ENDIAN);
        int oldLimit = pcm.limit();
        pcm.limit(pcm.position() + n);
        out.put(pcm);
        pcm.limit(oldLimit);
        out.flip();
        return out;
    }

    @Override
    public void close() { }

    // ---------- разбор init.mp4: достаём AudioSpecificConfig из esds ----------

    private static byte[] readAudioSpecificConfig(byte[] b) throws IOException {
        int i = -1;
        for (int k = 0; k + 4 <= b.length; k++) {
            if (b[k] == 'e' && b[k + 1] == 's' && b[k + 2] == 'd' && b[k + 3] == 's') { i = k; break; }
        }
        if (i < 0) throw new IOException("в init-сегменте нет esds (не AAC)");
        try {
            int[] p = { i + 8 };                              // после "esds" + version/flags
            expect(b, p, 0x03);
            readLen(b, p);
            p[0] += 2;
            int fl = b[p[0]++] & 0xff;
            if ((fl & 0x80) != 0) p[0] += 2;
            if ((fl & 0x40) != 0) p[0] += 1 + (b[p[0]] & 0xff);
            if ((fl & 0x20) != 0) p[0] += 2;
            expect(b, p, 0x04);
            readLen(b, p);
            p[0] += 13;
            expect(b, p, 0x05);
            int len = readLen(b, p);
            return Arrays.copyOfRange(b, p[0], p[0] + len);
        } catch (RuntimeException e) {
            throw new IOException("не удалось прочитать настройки AAC");
        }
    }

    private static void expect(byte[] b, int[] p, int tag) throws IOException {
        if ((b[p[0]++] & 0xff) != tag) throw new IOException("неожиданная структура esds");
    }

    private static int readLen(byte[] b, int[] p) {
        int len = 0;
        for (int k = 0; k < 4; k++) {
            int v = b[p[0]++] & 0xff;
            len = (len << 7) | (v & 0x7f);
            if ((v & 0x80) == 0) break;
        }
        return len;
    }

    // ---------- разбор фрагментов: moof/traf/trun -> кадры из mdat ----------

    private static long u32(byte[] s, int p) {
        return ((s[p] & 0xffL) << 24) | ((s[p + 1] & 0xffL) << 16) | ((s[p + 2] & 0xffL) << 8) | (s[p + 3] & 0xffL);
    }

    private static String type(byte[] s, int p) {
        return new String(s, p, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static void parseSegment(byte[] s, List<byte[]> out) {
        try {
            int pos = 0;
            while (pos + 8 <= s.length) {
                long size = u32(s, pos);
                int hdr = 8;
                if (size == 1) { size = (u32(s, pos + 8) << 32) | u32(s, pos + 12); hdr = 16; }
                else if (size == 0) size = s.length - pos;
                if (size < hdr) break;
                if (size > s.length - pos) break;
                int end = (int) (pos + size);
                if (type(s, pos + 4).equals("moof")) parseMoof(s, pos, pos + hdr, end, out);
                pos = end;
            }
        } catch (RuntimeException ignored) { }
    }

    private static void parseMoof(byte[] s, int moofStart, int p, int end, List<byte[]> out) {
        while (p + 8 <= end) {
            long boxSize = u32(s, p);
            if (boxSize < 8 || boxSize > end - p) break;
            int size = (int) boxSize;
            if (type(s, p + 4).equals("traf")) parseTraf(s, moofStart, p + 8, p + size, out);
            p += size;
        }
    }

    private static void parseTraf(byte[] s, int moofStart, int p, int end, List<byte[]> out) {
        int defaultSize = 0;
        while (p + 8 <= end) {
            long boxSize = u32(s, p);
            if (boxSize < 8 || boxSize > end - p) break;
            int size = (int) boxSize;
            String t = type(s, p + 4);
            if (t.equals("tfhd")) {
                int flags = (int) (u32(s, p + 8) & 0xffffff);
                int q = p + 12 + 4;                           // version/flags + track id
                if ((flags & 0x01) != 0) q += 8;
                if ((flags & 0x02) != 0) q += 4;
                if ((flags & 0x08) != 0) q += 4;
                if ((flags & 0x10) != 0) defaultSize = (int) u32(s, q);
            } else if (t.equals("trun")) {
                int flags = (int) (u32(s, p + 8) & 0xffffff);
                int q = p + 12;
                int count = (int) u32(s, q);
                q += 4;
                int dataOffset = 0;
                if ((flags & 0x01) != 0) { dataOffset = (int) u32(s, q); q += 4; }
                if ((flags & 0x04) != 0) q += 4;
                int off = moofStart + dataOffset;
                for (int i = 0; i < count; i++) {
                    if ((flags & 0x100) != 0) q += 4;
                    int sz = defaultSize;
                    if ((flags & 0x200) != 0) { sz = (int) u32(s, q); q += 4; }
                    if ((flags & 0x400) != 0) q += 4;
                    if ((flags & 0x800) != 0) q += 4;
                    if (sz <= 0 || off < 0 || off > s.length || sz > s.length - off) return;
                    out.add(Arrays.copyOfRange(s, off, off + sz));
                    off += sz;
                }
            }
            p += size;
        }
    }
}
