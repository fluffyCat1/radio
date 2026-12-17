package com.example.radiomod;

import net.minecraft.client.sounds.AudioStream;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Decouples MP3/AAC decoding from Minecraft's audio thread.
 * A background worker decodes ahead into a bounded queue; read() waits for
 * complete mixer buffers instead of exposing temporary decoder underruns.
 * The queue holds roughly 11.9 seconds of 44.1 kHz mono 16-bit PCM, giving
 * the decoder substantial scheduling headroom after the source was preloaded.
 */
final class BufferedAudioStream implements AudioStream {
    private static final int CHUNK_SIZE = 16 * 1024;
    private static final int QUEUE_CHUNKS = 64;
    private static final int PREFILL_CHUNKS = 16;
    private static final Object EOF = new Object();

    private final AudioStream source;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CHUNKS);
    private final Thread worker;
    private volatile boolean closed;
    private ByteBuffer current;
    private IOException failure;
    private boolean eof;

    BufferedAudioStream(AudioStream source) throws IOException {
        this.source = source;
        this.worker = new Thread(this::produce, "RadioMod-AudioDecoder");
        this.worker.setDaemon(true);
        this.worker.start();

        // Не отдаём поток микшеру Minecraft с пустой очередью: сначала накапливаем
        // примерно 1.5 секунды PCM (для 44.1 kHz mono), либо дожидаемся EOF.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
        try {
            while (queue.size() < PREFILL_CHUNKS && worker.isAlive()
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            throw new IOException("ожидание предварительного аудиобуфера прервано", e);
        }
        if (queue.isEmpty() && !worker.isAlive()) {
            close();
            if (failure != null) throw failure;
            throw new IOException("аудиопоток завершился до начала воспроизведения");
        }
        if (queue.isEmpty()) {
            close();
            throw new IOException("не удалось предварительно загрузить аудио за 12 секунд");
        }
        com.mojang.logging.LogUtils.getLogger().info(
                "Radio: audio prebuffer ready: {} chunks", queue.size());
    }

    private void produce() {
        try {
            while (!closed) {
                ByteBuffer decoded = source.read(CHUNK_SIZE);
                if (decoded == null) {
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
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            failure = e;
            try { queue.put(EOF); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        } catch (RuntimeException e) {
            failure = new IOException("ошибка фонового декодирования аудио", e);
            try { queue.put(EOF); } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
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
}
