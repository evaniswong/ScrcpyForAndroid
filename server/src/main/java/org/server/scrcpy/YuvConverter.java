package org.server.scrcpy;

import android.media.Image;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * RGBA_8888 -> NV12 (COLOR_FormatYUV420SemiPlanar) converter used by the byte-buffer
 * encoding path.
 *
 * <p>The virtual display compositor always produces RGBA buffers (asking ImageReader for
 * YUV_420_888 makes the producer fail with "producer output buffer format 0x1 doesn't
 * match"), so the conversion has to happen here. On a 4-core A53 the copy+convert costs
 * ~19 ms for 720p split over 4 worker threads, which beats the ~86 ms/frame the Amlogic
 * OMX HAL spends doing the same job scalar in a single thread.
 *
 * <p>The gralloc buffer is an uncached mapping: reading it 4 bytes at a time via
 * {@code ByteBuffer.getInt()} is twice as slow as copying whole row bands into a heap
 * array first, hence the two-step band copy.
 */
public class YuvConverter {

    private final int width;
    private final int height;
    private final int threadCount;
    private final byte[] nv12;
    private final ExecutorService pool;

    private byte[] rgba;
    private int rowStride = -1;
    private final boolean nativeOk;

    public YuvConverter(int width, int height) {
        this.width = width;
        this.height = height;
        int cpus = Runtime.getRuntime().availableProcessors();
        this.threadCount = Math.max(1, Math.min(4, cpus));
        this.nv12 = new byte[width * height * 3 / 2];
        this.pool = Executors.newFixedThreadPool(threadCount);
        this.nativeOk = NativeYuv.load();
    }

    public byte[] getBuffer() {
        return nv12;
    }

    /** Row stride of the last converted image, -1 before the first frame. */
    public int getRowStride() {
        return rowStride;
    }

    public void convert(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        final int stride = plane.getRowStride() > 0 ? plane.getRowStride() : width * 4;
        final int bytes = Math.min(stride * height, buffer.capacity());
        final int rows = (bytes / stride) & ~1;
        rowStride = stride;
        if (rows <= 0) {
            return;
        }

        // The producer truncates the plane limit to rowStride*(h-1)+w*4; raise it so the
        // whole mapped buffer can be copied, otherwise the IntBuffer/row math runs off the end.
        if (buffer.limit() < buffer.capacity()) {
            buffer.limit(buffer.capacity());
        }
        // NEON path: the platform libyuv does the whole frame in one call. It is roughly
        // 4x faster than the four-thread Java loop on this SoC, which is what lets 720p60
        // and 1080p40 reach the encoder instead of being capped by the conversion.
        if (nativeOk && buffer.isDirect() && rows == height) {
            int rc = NativeYuv.rgbaToNv12(buffer, buffer.position(), stride, width, height, nv12);
            if (rc == 0) {
                return;
            }
            Ln.e("NativeYuv: rgbaToNv12 failed rc=" + rc + ", falling back to Java");
        }
        if (rgba == null || rgba.length < bytes) {
            rgba = new byte[bytes];
        }

        final byte[] src = rgba;
        final byte[] dst = nv12;
        final int rowsPer = (((rows / 2) + threadCount - 1) / threadCount) * 2;
        final CountDownLatch latch = new CountDownLatch(threadCount);

        for (int t = 0; t < threadCount; t++) {
            final int y0 = t * rowsPer;
            final int y1 = Math.min(rows, y0 + rowsPer);
            if (y0 >= y1) {
                latch.countDown();
                continue;
            }
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        int offset = y0 * stride;
                        int length = (y1 - y0) * stride;
                        ByteBuffer band = buffer.duplicate();
                        band.position(offset);
                        band.limit(offset + length);
                        band.get(src, offset, length);
                        convertRows(src, dst, y0, y1, stride);
                    } catch (Throwable e) {
                        Ln.e("YUV conversion failed: " + e, e);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void convertRows(byte[] s, byte[] d, int y0, int y1, int stride) {
        final int w = width;
        final int h = height;
        final int uvBase = w * h;
        for (int y = y0; y < y1; y += 2) {
            int b0 = y * stride;
            int b1 = b0 + stride;
            int yo = y * w;
            int uo = uvBase + (y >> 1) * w;
            for (int x = 0; x < w; x += 2) {
                int i0 = b0 + x * 4;
                int i1 = b1 + x * 4;

                int r0 = s[i0] & 0xff, g0 = s[i0 + 1] & 0xff, b00 = s[i0 + 2] & 0xff;
                int r1 = s[i0 + 4] & 0xff, g1 = s[i0 + 5] & 0xff, b01 = s[i0 + 6] & 0xff;
                int r2 = s[i1] & 0xff, g2 = s[i1 + 1] & 0xff, b02 = s[i1 + 2] & 0xff;
                int r3 = s[i1 + 4] & 0xff, g3 = s[i1 + 5] & 0xff, b03 = s[i1 + 6] & 0xff;

                int o = yo + x;
                d[o] = (byte) ((77 * r0 + 150 * g0 + 29 * b00 + 128) >> 8);
                d[o + 1] = (byte) ((77 * r1 + 150 * g1 + 29 * b01 + 128) >> 8);
                d[o + w] = (byte) ((77 * r2 + 150 * g2 + 29 * b02 + 128) >> 8);
                d[o + w + 1] = (byte) ((77 * r3 + 150 * g3 + 29 * b03 + 128) >> 8);

                int rs = (r0 + r1 + r2 + r3) >> 2;
                int gs = (g0 + g1 + g2 + g3) >> 2;
                int bs = (b00 + b01 + b02 + b03) >> 2;
                d[uo + x] = (byte) (((-43 * rs - 85 * gs + 128 * bs + 128) >> 8) + 128);
                d[uo + x + 1] = (byte) (((128 * rs - 107 * gs - 21 * bs + 128) >> 8) + 128);
            }
        }
    }

    public void release() {
        pool.shutdownNow();
        rgba = null;
    }
}
