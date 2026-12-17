package com.example.radiomod;

import net.minecraft.client.sounds.AudioStream;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Decouples MP3/AAC decoding from Minecraft's audio thread.
 * A background worker decodes ahead into a bounded queue; read() waits for
 * complete mixer buffers instead of exposing temporary decoder underruns.
 * The queue holds roughly 11.9 seconds of 44.1 kHz mono 16-bit PCM, giving
 * the decoder substantial scheduling headroom after the source was preloaded.
 */
final class BufferedAudioStream implements AudioStream {
    // 64 KiB is about 0.74 s of 44.1 kHz mono PCM or 0.37 s stereo.
    // 24 chunks retain up to ~9 s mono / ~4.5 s stereo without unbounded RAM use.
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int QUEUE_CHUNKS = 24;
    private static final int STARTUP_PREFILL_CHUNKS = 4;
    private static final Object EOF = new Object();

    private final AudioStream source;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CHUNKS);
    private final Thread worker;
    private final CountDownLatch startupReady = new CountDownLatch(1);
    private final AtomicInteger producedChunks = new AtomicInteger();
    private volatile boolean closed;
    private ByteBuffer current;
    private IOException failure;
    private boolean eof;

    BufferedAudioStream(AudioStream source) {
        this.source = source;
        this.worker = new Thread(this::produce, "RadioMod-AudioDecoder");
        this.worker.setDaemon(true);
        this.worker.start();
        // getStream() runs on Minecraft's IO pool, not the audio mixer thread.
        // Do not hand the stream to the mixer until a few chunks are ready.
        try {
            if (!startupReady.await(10, TimeUnit.SECONDS)) {
                com.mojang.logging.LogUtils.getLogger().warn(
                        "Radio: audio prebuffer timed out ({} chunks ready)", producedChunks.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly();
            throw new IllegalStateException("ожидание аудиобуфера прервано", e);
        }
    }

    private void produce() {
        try {
            while (!closed) {
                ByteBuffer decoded = source.read(CHUNK_SIZE);
                if (decoded == null) {
                    startupReady.countDown();
                    queue.put(EOF);
                    return;
                }
                if (!decoded.hasRemaining()) {
                    // A zero-length non-EOF read must not spin at 100% CPU.
                    Thread.sleep(2);
                    continue;
                }
                ByteBuffer copy = ByteBuffer.allocateDirect(decoded.remaining());
                copy.put(decoded.duplicate());
                copy.flip();
                queue.put(copy);
                if (producedChunks.incrementAndGet() >= STARTUP_PREFILL_CHUNKS) startupReady.countDown();
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            failure = e;
            startupReady.countDown();
            try { queue.put(EOF); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        } catch (RuntimeException e) {
            failure = new IOException("ошибка фонового декодирования аудио", e);
            startupReady.countDown();
            try { queue.put(EOF); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        } finally {
            startupReady.countDown();
        }
    }

    @Override
    public AudioFormat getFormat() {
        return source.getFormat();
    }

    @Override
    public ByteBuffer read(int size) throws IOException {
        int wanted = Math.max(0, size);
        if (wanted == 0) return ByteBuffer.allocateDirect(0);

        ByteBuffer result = ByteBuffer.allocateDirect(wanted);
        while (result.hasRemaining()) {
            if (current == null || !current.hasRemaining()) {
                if (eof) {                      // EOF уже получен раньше: больше не ждём очередь
                    if (result.position() == 0 && failure != null) throw failure;
                    if (result.position() == 0) return null;
                    break;
                }
                Object item;
                try {
                    item = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("чтение аудио прервано", e);
                }
                if (item == EOF) {
                    eof = true;
                    if (result.position() == 0 && failure != null) throw failure;
                    if (result.position() == 0) return null;
                    break;
                }
                current = (ByteBuffer) item;
            }

            int count = Math.min(result.remaining(), current.remaining());
            int oldLimit = current.limit();
            current.limit(current.position() + count);
            result.put(current);
            current.limit(oldLimit);
        }

        result.flip();
        return result;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        worker.interrupt();
        queue.clear();
        queue.offer(EOF);
        source.close();
    }

    private void closeQuietly() {
        try { close(); } catch (IOException ignored) { }
    }
}
