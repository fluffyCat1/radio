package com.example.radiomod;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;
import net.minecraft.client.sounds.AudioStream;
import org.lwjgl.BufferUtils;

import javax.sound.sampled.AudioFormat;
import java.io.InputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

class Mp3Stream implements AudioStream {
    private final Bitstream bitstream;
    private final Decoder decoder = new Decoder();
    private final AudioFormat format;
    private short[] pending;
    private int pendingOffset;

    Mp3Stream(InputStream data, double skipSeconds) throws IOException {
        bitstream = new Bitstream(data);
        try {
            double skippedMs = 0;
            while (skippedMs < skipSeconds * 1000) {
                Header h = bitstream.readFrame();
                if (h == null) break;
                skippedMs += h.ms_per_frame();
                bitstream.closeFrame();
            }
            pending = nextFrame();
            if (pending == null && skipSeconds == 0) throw new IOException("это не MP3");
            int rate = pending == null ? 44100 : decoder.getOutputFrequency();
            format = new AudioFormat(rate, 16, 1, true, false);
        } catch (Exception e) {
            try { bitstream.close(); } catch (Exception ignored) { }
            if (e instanceof IOException io) throw io;
            throw new IOException("это не MP3", e);
        }
    }

    /** Декодирует один кадр и сводит в моно. null = конец трека. */
    private short[] nextFrame() throws IOException {
        try {
            Header h = bitstream.readFrame();
            if (h == null) return null;
            SampleBuffer out = (SampleBuffer) decoder.decodeFrame(h, bitstream);
            int ch = out.getChannelCount();
            short[] src = out.getBuffer();
            short[] mono = new short[out.getBufferLength() / ch];
            for (int i = 0; i < mono.length; i++) {
                mono[i] = ch == 2 ? (short) ((src[i * 2] + src[i * 2 + 1]) / 2) : src[i];
            }
            bitstream.closeFrame();
            return mono;
        } catch (Exception e) {
            throw new IOException("ошибка чтения MP3", e);
        }
    }

    @Override
    public AudioFormat getFormat() { return format; }

    @Override
    public ByteBuffer read(int size) throws IOException {
        // AudioFormat объявлен little-endian: PCM должен иметь тот же порядок байтов.
        // Остаток MP3-кадра переносится в следующий read(), без потери и переполнения.
        int capacity = Math.max(0, size) & ~1;
        if (capacity == 0) return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);

        ByteBuffer buf = BufferUtils.createByteBuffer(capacity).order(ByteOrder.LITTLE_ENDIAN);
        while (buf.remaining() >= 2 && pending != null) {
            while (pendingOffset < pending.length && buf.remaining() >= 2) {
                buf.putShort(pending[pendingOffset++]);
            }
            if (pendingOffset >= pending.length) {
                pending = nextFrame();
                pendingOffset = 0;
            }
        }
        if (buf.position() == 0) return null;
        buf.flip();
        return buf;
    }

    @Override
    public void close() {
        try { bitstream.close(); } catch (Exception ignored) { }
    }
}
