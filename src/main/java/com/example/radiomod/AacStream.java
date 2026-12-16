package com.example.radiomod;

import net.minecraft.client.sounds.AudioStream;
import net.sourceforge.jaad.aac.Decoder;
import net.sourceforge.jaad.aac.SampleBuffer;
import org.lwjgl.BufferUtils;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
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
    private int dropped;
    private byte[] pcm = new byte[0];
    private int pcmPosition;

    AacStream(byte[] init, List<byte[]> segments, double skipSeconds) throws IOException {
        try {
            decoder = new Decoder(readAudioSpecificConfig(init));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("не удалось запустить AAC-декодер", e);
        }

        for (byte[] seg : segments) parseSegment(seg, frames);
        if (frames.isEmpty()) {
            throw new IOException("в сегментах нет AAC-кадров (формат не поддерживается)");
        }

        // Decode up front; read() only copies ready PCM data.
        java.io.ByteArrayOutputStream decoded = new java.io.ByteArrayOutputStream();
        short[] samples;
        while ((samples = nextPcm()) != null) {
            for (short sample : samples) {
                decoded.write(sample & 0xff);
                decoded.write((sample >>> 8) & 0xff);
            }
        }

        if (rate <= 0) {
            throw new IOException("AAC-декодер не вернул корректную частоту дискретизации");
        }

        byte[] allPcm = decoded.toByteArray();
        long skipSamples = Math.max(0L, (long) (Math.max(0.0, skipSeconds) * rate));
        long skipBytes = Math.min((long) allPcm.length, skipSamples * 2L);
        int skip = (int) (skipBytes & ~1L);
        pcm = Arrays.copyOfRange(allPcm, skip, allPcm.length);
        format = new AudioFormat(rate, 16, 1, true, false);

        com.mojang.logging.LogUtils.getLogger().info("Radio: AAC кадров {}, пропущено {}, PCM {} байт",
                frames.size(), dropped, pcm.length);
    }

    // ---------- декодирование ----------

    private short[] nextPcm() {
        while (next < frames.size()) {
            int frameIndex = next++;
            try {
                decoder.decodeFrame(frames.get(frameIndex), sb);
            } catch (Exception e) {
                dropped++;
                continue;
            }

            byte[] d = sb.getData();
            int ch = Math.max(1, sb.getChannels());
            int n = d.length / 2 / ch;
            if (n == 0) continue;

            int sampleRate = sb.getSampleRate();
            if (sampleRate > 0) rate = sampleRate;

            boolean be = sb.isBigEndian();
            short[] out = new short[n];
            for (int i = 0; i < n; i++) {
                int sum = 0;
                for (int c = 0; c < ch; c++) {
                    int idx = (i * ch + c) * 2;
                    sum += be ? (short) (((d[idx] & 0xff) << 8) | (d[idx + 1] & 0xff))
                              : (short) (((d[idx + 1] & 0xff) << 8) | (d[idx] & 0xff));
                }
                out[i] = (short) (sum / ch);
            }
            return out;
        }
        return null;
    }

    @Override
    public AudioFormat getFormat() {
        return format;
    }

    @Override
    public ByteBuffer read(int size) {
        if (pcmPosition >= pcm.length) return null;
        int length = Math.min(Math.max(0, size), pcm.length - pcmPosition) & ~1;
        if (length <= 0) return null;

        ByteBuffer buffer = BufferUtils.createByteBuffer(length);
        buffer.put(pcm, pcmPosition, length);
        pcmPosition += length;
        buffer.flip();
        return buffer;
    }

    @Override
    public void close() {
        // Decoded PCM is kept until the stream is closed by its owner.
    }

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
                int end = (int) Math.min(s.length, pos + size);
                if (type(s, pos + 4).equals("moof")) parseMoof(s, pos, pos + hdr, end, out);
                pos = end;
            }
        } catch (RuntimeException ignored) { }
    }

    private static void parseMoof(byte[] s, int moofStart, int p, int end, List<byte[]> out) {
        while (p + 8 <= end) {
            int size = (int) u32(s, p);
            if (size < 8) break;
            if (type(s, p + 4).equals("traf")) parseTraf(s, moofStart, p + 8, Math.min(end, p + size), out);
            p += size;
        }
    }

    private static void parseTraf(byte[] s, int moofStart, int p, int end, List<byte[]> out) {
        int defaultSize = 0;
        while (p + 8 <= end) {
            int size = (int) u32(s, p);
            if (size < 8) break;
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
                    if (sz <= 0 || off < 0 || off + sz > s.length) return;
                    out.add(Arrays.copyOfRange(s, off, off + sz));
                    off += sz;
                }
            }
            p += size;
        }
    }
}
