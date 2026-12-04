package org.server.scrcpy;

import android.annotation.SuppressLint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.Surface;

import org.server.scrcpy.audio.AudioCaptureException;
import org.server.scrcpy.model.MediaPacket;
import org.server.scrcpy.model.VideoPacket;
import org.server.scrcpy.wrappers.DisplayManager;
import org.server.scrcpy.wrappers.ServiceManager;
import org.server.scrcpy.wrappers.SurfaceControl;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class ScreenEncoder implements Device.RotationListener {

    private static final int DEFAULT_FRAME_RATE = 60; // fps
    private static final int DEFAULT_I_FRAME_INTERVAL = 1; // seconds, lower = faster recovery

    private static final int REPEAT_FRAME_DELAY = 6; // repeat after 6 frames

    private static final int MICROSECONDS_IN_ONE_SECOND = 1_000_000;

    private final AtomicBoolean rotationChanged = new AtomicBoolean();

    private final AtomicBoolean requestKeyFrame = new AtomicBoolean(false);

    private int bitRate;
    private int frameRate;
    private int iFrameInterval;
    private String mimeType = "video/avc";
    private String encoderName = "";
    private String lastGoodEncoder = "";
    private final String videoInput;
    private final byte[] packetHeader = new byte[14];
    private byte[] videoFrameBuf = new byte[0];
    private byte[] bitstreamBuf = new byte[0];

    private static final long WRITE_SLOW_NS = 200_000_000L;

    public ScreenEncoder(int bitRate, int frameRate, int iFrameInterval) {
        this(bitRate, frameRate, iFrameInterval, "video/avc", "", "auto");
    }

    public ScreenEncoder(int bitRate, int frameRate, int iFrameInterval, String mimeType, String encoderName) {
        this(bitRate, frameRate, iFrameInterval, mimeType, encoderName, "auto");
    }

    public ScreenEncoder(int bitRate, int frameRate, int iFrameInterval, String mimeType, String encoderName,
                         String videoInput) {
        this.bitRate = bitRate;
        this.frameRate = frameRate > 0 ? frameRate : DEFAULT_FRAME_RATE;
        this.iFrameInterval = iFrameInterval;
        this.mimeType = mimeType == null || mimeType.isEmpty() ? "video/avc" : mimeType;
        this.encoderName = normalizeEncoderName(encoderName);
        this.videoInput = videoInput == null || videoInput.isEmpty() ? "auto" : videoInput.trim().toLowerCase();
    }

    public ScreenEncoder(int bitRate) {
        this(bitRate, DEFAULT_FRAME_RATE, DEFAULT_I_FRAME_INTERVAL);
    }

    public ScreenEncoder(Options options) {
        this(options.getBitRate(), options.getFrameRate(), DEFAULT_I_FRAME_INTERVAL,
                options.getVideoMimeType(),
                options.hasCustomEncoder() ? options.getVideoEncoder() : "",
                options.getVideoInput());
    }

    private static boolean isUnreliableEncoder(String encoderName) {
        if (encoderName == null) {
            return false;
        }
        String name = encoderName.toLowerCase();
        // c2.v4l2.* su alcuni SoC accetta configure/start ma non emette mai frame.
        return name.contains("v4l2");
    }

    private static boolean isSoftwareEncoder(MediaCodecInfo info, String name) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return info.isSoftwareOnly();
            } catch (Throwable ignored) {
            }
        }
        String n = name.toLowerCase();
        return n.contains("android") || n.contains("google") || n.contains(".sw.");
    }

    private static boolean supportsMime(MediaCodecInfo info, String mime) {
        String[] types = info.getSupportedTypes();
        if (types == null) {
            return false;
        }
        for (String type : types) {
            if (mime.equalsIgnoreCase(type)) {
                return true;
            }
        }
        return false;
    }

    private List<String> listEncoders(boolean software) {
        List<String> names = new ArrayList<>();
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (MediaCodecInfo info : codecs) {
            if (info == null || !info.isEncoder() || !supportsMime(info, mimeType)) {
                continue;
            }
            String name = info.getName();
            if (isUnreliableEncoder(name) || isSoftwareEncoder(info, name) != software) {
                continue;
            }
            names.add(name);
        }
        return names;
    }

    private static String normalizeEncoderName(String encoderName) {
        if (encoderName == null) {
            return "";
        }
        String name = encoderName.trim();
        if (name.isEmpty() || Options.DEFAULT_ENCODER.equals(name)) {
            return "";
        }
        return name;
    }

    private MediaCodec createCodec(int attempt) throws IOException {
        Exception last = null;
        List<String> hw = listEncoders(false);
        List<String> sw = listEncoders(true);
        if (attempt == 0 && lastGoodEncoder.isEmpty()) {
            Ln.i("HW encoders: " + hw);
            Ln.i("SW encoders: " + sw);
        }
        List<String> fallbacks = new ArrayList<>();
        // Software encoders are opt-in only (via the "Video encoder" field). Silently falling
        // back to c2.android.* turns "the hardware encoder failed" into "the mirror is a
        // slideshow on the PC", which is much harder to diagnose than an explicit error.
        boolean explicitSoftware = !encoderName.isEmpty() && sw.contains(encoderName);
        if (!encoderName.isEmpty()) {
            fallbacks.add(encoderName);
        }
        if (!lastGoodEncoder.isEmpty() && !fallbacks.contains(lastGoodEncoder)) {
            fallbacks.add(lastGoodEncoder);
        }
        for (String name : hw) {
            if (!fallbacks.contains(name)) {
                fallbacks.add(name);
            }
        }
        if (explicitSoftware) {
            Ln.i("Using explicitly requested software encoder: " + encoderName);
        } else if (fallbacks.isEmpty()) {
            Ln.e("No hardware encoder for " + mimeType
                    + "; software encoders are disabled (set one explicitly to override)");
        }

        for (String name : fallbacks) {
            if (name == null || name.isEmpty()) {
                continue;
            }
            try {
                Ln.i("Trying video encoder: " + name);
                MediaCodec codec = MediaCodec.createByCodecName(name);
                String actualName = codec.getName();
                if (isUnreliableEncoder(actualName) && !actualName.equalsIgnoreCase(encoderName)) {
                    Ln.w("Skipping unreliable video encoder: " + actualName);
                    try {
                        codec.release();
                    } catch (Exception ignored) {
                    }
                    continue;
                }
                Ln.i("Video encoder ready: " + actualName);
                return codec;
            } catch (Exception e) {
                Ln.e("Encoder candidate failed: " + name, e);
                last = e;
            }
        }
        if (last instanceof IOException) {
            throw (IOException) last;
        }
        throw new IOException("No video encoder available for " + mimeType, last);
    }

    private MediaFormat createFormat(int bitRate, int frameRate, int iFrameInterval, int colorFormat) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, mimeType);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval);
        // L3A/Amlogic OMX compatibility: use Android screenrecord's minimal MediaFormat.
        // KEY_LOW_LATENCY makes OMX.amlogic.video.encoder.avc fail configure (-22);
        // the extra latency/priority/color-range/bframes/repeat keys make it emit
        // SPS/PPS but no encoded frames. All are omitted here on purpose.
        return format;
    }

    private static IBinder createDisplay() throws Exception {
        // Since Android 12 (preview), secure displays could not be created with shell permissions anymore.
        // On Android 12 preview, SDK_INT is still R (not S), but CODENAME is "S".
        boolean secure = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (Build.VERSION.SDK_INT == Build.VERSION_CODES.R && !"S".equals(
                Build.VERSION.CODENAME));
        return SurfaceControl.createDisplay("scrcpy", secure);
    }

    private static void configure(MediaCodec codec, MediaFormat format) {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
    }

    private static void setSize(MediaFormat format, int width, int height) {
        format.setInteger(MediaFormat.KEY_WIDTH, width);
        format.setInteger(MediaFormat.KEY_HEIGHT, height);
    }

    private static void setDisplaySurface(IBinder display, Surface surface, Rect deviceRect, Rect displayRect) {
        SurfaceControl.openTransaction();
        try {
            SurfaceControl.setDisplaySurface(display, surface);
            SurfaceControl.setDisplayProjection(display, 0, deviceRect, displayRect);
            SurfaceControl.setDisplayLayerStack(display, 0);
        } finally {
            SurfaceControl.closeTransaction();
        }
    }

    private static void destroyDisplay(IBinder display) {
        SurfaceControl.destroyDisplay(display);
    }

    @Override
    public void onRotationChanged(int rotation) {
        rotationChanged.set(true);
    }

    public boolean consumeRotationChange() {
        return rotationChanged.getAndSet(false);
    }

    public void asyncRequestKeyFrame() {
        requestKeyFrame.set(true);
    }

    /**
     * 开启音频流转发
     *
     * @param outputStream
     */
    private void startAudioCapture(OutputStream outputStream) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                AudioEncoder audioEncoder = new AudioEncoder(128000);
                try {
                    audioEncoder.streamScreen(outputStream);
                } catch (IOException e) {
                    Ln.e("audio capture IOException", e);
                } catch (AudioCaptureException e) {
                    Ln.e("audio capture AudioCaptureException", e);
                } catch (Exception e) {
                    Ln.e("audio capture Exception", e);
                }
            }
        }).start();
    }

    public void streamScreen(Options options, Device device, OutputStream outputStream) throws IOException {
        // Log.d("ScreenCapture", buildDisplayListMessage());
        Size deviceSize = device.getScreenInfo().getDeviceSize();
        Size videoSize = device.getScreenInfo().getVideoSize();
        int[] buf = new int[]{
                deviceSize.getWidth(), deviceSize.getHeight(),
                videoSize.getWidth(), videoSize.getHeight()
        };
        final byte[] array = new byte[buf.length * 4];
        for (int j = 0; j < buf.length; j++) {
            final int c = buf[j];
            array[j * 4] = (byte) ((c & 0xFF000000) >> 24);
            array[j * 4 + 1] = (byte) ((c & 0xFF0000) >> 16);
            array[j * 4 + 2] = (byte) ((c & 0xFF00) >> 8);
            array[j * 4 + 3] = (byte) (c & 0xFF);
        }
        outputStream.write(array, 0, array.length);
        outputStream.flush();
        Ln.i("Sent device resolution " + buf[0] + "x" + buf[1]
                + " video=" + buf[2] + "x" + buf[3]
                + " mime=" + mimeType + " encoder=" + (encoderName.isEmpty() ? "default" : encoderName));
        Ln.i("Encoder config: frameRate=" + frameRate
                + (frameRate < 60 ? " (capped)" : " (uncapped)") + " iFrameInterval=" + iFrameInterval);

        if(options.isEnableAudioForward()){
            startAudioCapture(outputStream);  // start audio capture
        }

        MediaFormat format = createFormat(bitRate, frameRate, iFrameInterval,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        device.setRotationListener(this);
        boolean alive;
        int errorCount = 0;
        int busyRetries = 0;
        ScreenCapture capture = new ScreenCapture(device);
        try {
            do {
                MediaCodec codec = createCodec(errorCount + busyRetries);
                Rect videoRect = device.getScreenInfo().getVideoSize().toRect();
                setSize(format, videoRect.width(), videoRect.height());
                Surface surface = null;
                ImageReader reader = null;
                boolean byteBufferInput = shouldUseByteBufferInput(codec);

                try {
                    if (byteBufferInput) {
                        // Amlogic OMX converts the composited RGBA surface to YUV in a single
                        // thread (~200 cycles/px), capping mirroring at ~9.6 MP/s. Feeding NV12
                        // byte buffers lets us convert in parallel instead: 720p goes from
                        // ~10 fps to ~43 fps, 540p reaches ~58 fps.
                        MediaFormat yuvFormat = createFormat(bitRate, frameRate, iFrameInterval,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
                        setSize(yuvFormat, videoRect.width(), videoRect.height());
                        reader = ImageReader.newInstance(videoRect.width(), videoRect.height(),
                                PixelFormat.RGBA_8888, 4);
                        configure(codec, yuvFormat);
                        codec.start();
                        capture.start(reader.getSurface());
                        Ln.i("Video input: ImageReader byte buffers " + videoRect.width() + "x" + videoRect.height()
                                + " codec=" + codec.getName());
                        alive = encodeYuv(codec, reader, outputStream, videoRect.width(), videoRect.height());
                    } else {
                        configure(codec, format);
                        surface = codec.createInputSurface();
                        // L3A/Amlogic OMX: the virtual display must not feed the input
                        // surface before the codec reaches OMX_StateExecuting, otherwise
                        // emptyBuffer() fails with IncorrectStateOperation(0x80001018).
                        codec.start();
                        SystemClock.sleep(150);
                        capture.start(surface);
                        Ln.i("Video input: codec surface codec=" + codec.getName());
                        alive = encode(codec, outputStream);
                    }
                    errorCount = 0;
                    busyRetries = 0;
                } catch (IllegalStateException | IllegalArgumentException e) {
                    Ln.e("Encoding error: " + e.getClass().getName(), e);
                    // Amlogic HEVC allows only one encoder instance system-wide. On a fast
                    // reconnect the old session still holds it, so start() fails with
                    // InsufficientResources. Wait for it to be released instead of burning
                    // all attempts in ~100 ms and dying with a FATAL.
                    boolean encoderBusy = false;
                    if (e instanceof MediaCodec.CodecException) {
                        MediaCodec.CodecException ce = (MediaCodec.CodecException) e;
                        encoderBusy = ce.isRecoverable() || ce.isTransient()
                                || "start failed".equals(e.getMessage());
                    }
                    if (encoderBusy) {
                        // Keep this budget separate: the codec can finally start after a
                        // long wait and then hit a different transient error (e.g. the
                        // single HEVC instance being lost right after STARTED). Reusing
                        // errorCount here would rethrow immediately instead of retrying.
                        if (busyRetries >= 11) {
                            throw e;
                        }
                        long delay = Math.min(500L * (1L << Math.min(busyRetries, 5)), 10_000L);
                        Ln.i("HEVC encoder busy (single instance held by previous session); retry in "
                                + delay + "ms (" + (busyRetries + 1) + "/12)");
                        SystemClock.sleep(delay);
                        busyRetries++;
                    } else {
                        if (errorCount >= 3) {
                            throw e;
                        }
                        errorCount++;
                    }
                    Ln.i("Retrying...");
                    alive = true;
                } finally {
                    Log.d("ScreenCapture", "帧处理 finally 退出了");
                    try {
                        codec.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        codec.release();
                    } catch (Exception ignored) {
                    }
                    if (surface != null) {
                        surface.release();
                    }
                    if (reader != null) {
                        reader.close();
                    }
                }
            } while (alive);
        } finally {
            Log.d("ScreenCapture", "streamScreen 退出了");
            capture.release();
            // device.setRotationListener(null);
        }
    }

    public static String buildDisplayListMessage() {
        StringBuilder builder = new StringBuilder("List of displays:");
        DisplayManager displayManager = ServiceManager.getDisplayManager();
        int[] displayIds = displayManager.getDisplayIds();
        if (displayIds == null || displayIds.length == 0) {
            builder.append("\n    (none)");
        } else {
            for (int id : displayIds) {
                builder.append("\n    --display-id=").append(id).append("    (");
                DisplayInfo displayInfo = displayManager.getDisplayInfo(id);
                if (displayInfo != null) {
                    Size size = displayInfo.getSize();
                    builder.append(size.getWidth()).append("x").append(size.getHeight());
                } else {
                    builder.append("size unknown");
                }
                builder.append(")");
            }
        }
        return builder.toString();
    }

    /**
     * Decides whether to feed the encoder with NV12 byte buffers instead of a codec surface.
     * "auto" enables it for the Amlogic OMX encoders, whose surface path converts RGBA to YUV
     * scalar on a single core.
     */
    private boolean shouldUseByteBufferInput(MediaCodec codec) {
        if ("surface".equals(videoInput)) {
            return false;
        }
        if ("yuv".equals(videoInput) || "bytebuffer".equals(videoInput) || "bytes".equals(videoInput)) {
            return true;
        }
        String name = codec.getName();
        return name != null && name.toLowerCase().contains("amlogic");
    }

    /**
     * Capture (ImageReader) -> RGBA to NV12 conversion -> MediaCodec byte buffer input.
     * Frames are dropped instead of queued when the converter cannot keep up, so latency
     * stays bounded and the encoder never builds a backlog.
     */
    @SuppressLint("NewApi")
    private boolean encodeYuv(MediaCodec codec, ImageReader imageReader, OutputStream outputStream,
                              int width, int height) throws IOException {
        final int frameSize = width * height * 3 / 2;
        final YuvConverter converter = new YuvConverter(width, height);
        final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        boolean eof = false;
        boolean gotFrame = false;
        long lastPtsUs = 0;
        long idleSince = SystemClock.elapsedRealtime();
        long skippedFrames = 0;
        long slowWrites = 0;
        long statsSince = idleSince;
        long statsFed = 0;
        long fedFrames = 0;
        long droppedFrames = 0;
        final long frameIntervalNs = frameRate < 60 ? 1_000_000_000L / frameRate : 0L;
        long nextFeedNs = Long.MIN_VALUE;

        try {
            while (!consumeRotationChange() && !eof) {
                Image image = imageReader.acquireLatestImage();
                boolean fedInput = false;
                if (image != null) {
                    // KEY_FRAME_RATE alone does not throttle the Amlogic byte-buffer path,
                    // so cap explicit 30/15 fps here. The gate is disabled at 60 fps: the
                    // compositor delivers frames in bursts of two and a 16.7 ms gate drops
                    // one of each burst, halving the rate.
                    boolean accept = true;
                    if (frameIntervalNs > 0) {
                        long now = System.nanoTime();
                        if (now < nextFeedNs) {
                            accept = false;
                            skippedFrames++;
                        } else {
                            // Anchor to now, never accumulate: a burst must not borrow
                            // time from the next interval and emit a double frame later.
                            nextFeedNs = now + frameIntervalNs;
                        }
                    }
                    if (accept) {
                        int inputBufferId = codec.dequeueInputBuffer(10_000);
                        if (inputBufferId >= 0) {
                            converter.convert(image);
                            ByteBuffer inputBuffer = codec.getInputBuffer(inputBufferId);
                            if (inputBuffer != null) {
                                inputBuffer.clear();
                                inputBuffer.put(converter.getBuffer(), 0, frameSize);
                            }
                            long ptsUs = image.getTimestamp() / 1000;
                            if (ptsUs <= lastPtsUs) {
                                ptsUs = lastPtsUs + 1000;
                            }
                            lastPtsUs = ptsUs;
                            codec.queueInputBuffer(inputBufferId, 0, frameSize, ptsUs, 0);
                            fedFrames++;
                            fedInput = true;
                        } else {
                            droppedFrames++;
                        }
                    }
                    image.close();
                }

                if (requestKeyFrame.getAndSet(false)) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(b);
                    Log.i("Scrcpy", "request new key frame");
                }

                int outputBufferId = codec.dequeueOutputBuffer(bufferInfo, gotFrame ? 0 : 10_000);
                if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!gotFrame && SystemClock.elapsedRealtime() - idleSince > 6_000) {
                        throw new IllegalStateException("Encoder produced no frames");
                    }
                    if (image == null || !fedInput) {
                        // Nothing to do: do not spin the CPU while the screen is static
                        // or while frames are being skipped by the fps cap.
                        SystemClock.sleep(2);
                    }
                    continue;
                }
                idleSince = SystemClock.elapsedRealtime();
                if (outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue;
                }
                if (outputBufferId < 0) {
                    continue;
                }

                long now = SystemClock.elapsedRealtime();
                if (now - statsSince >= 5_000) {
                    double seconds = (now - statsSince) / 1000.0;
                    Ln.i(String.format("YUV path: fed=%d (+%.1f fps) dropped=%d skipped=%d slow=%d total=%d",
                            fedFrames, (fedFrames - statsFed) / seconds, droppedFrames, skippedFrames,
                            slowWrites, fedFrames));
                    statsSince = now;
                    statsFed = fedFrames;
                }

                eof = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                try {
                    if (consumeRotationChange()) {
                        break;
                    }
                    long writeStart = System.nanoTime();
                    writeVideoPacket(codec, outputBufferId, bufferInfo, outputStream);
                    if (System.nanoTime() - writeStart > WRITE_SLOW_NS) {
                        // The client is not draining the socket; ask for a key frame so it can
                        // resync immediately instead of replaying stale inter frames.
                        slowWrites++;
                        requestKeyFrame.set(true);
                    }
                    if (bufferInfo.size > 0) {
                        gotFrame = true;
                    }
                } finally {
                    codec.releaseOutputBuffer(outputBufferId, false);
                }
            }
        } finally {
            converter.release();
            Ln.i("YUV path stats: fed=" + fedFrames + " dropped=" + droppedFrames
                    + " skipped=" + skippedFrames + " slowWrites=" + slowWrites
                    + " rowStride=" + converter.getRowStride());
        }

        return !eof;
    }

    private void writeVideoPacket(MediaCodec codec, int outputBufferId, MediaCodec.BufferInfo bufferInfo,
                                  OutputStream outputStream) throws IOException {
        ByteBuffer outputBuffer = codec.getOutputBuffer(outputBufferId);
        if (bufferInfo.size <= 0 || outputBuffer == null) {
            return;
        }
        lastGoodEncoder = codec.getName();
        int size = bufferInfo.size;
        if (videoFrameBuf.length < size) {
            videoFrameBuf = new byte[size + (size >> 1) + 1024];
        }
        outputBuffer.position(bufferInfo.offset);
        outputBuffer.get(videoFrameBuf, 0, size);

        VideoPacket.Flag flag = VideoPacket.Flag.CONFIG;
        if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == MediaCodec.BUFFER_FLAG_END_OF_STREAM) {
            flag = VideoPacket.Flag.END;
        } else if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == MediaCodec.BUFFER_FLAG_KEY_FRAME) {
            flag = VideoPacket.Flag.KEY_FRAME;
        } else if (bufferInfo.flags == 0) {
            flag = VideoPacket.Flag.FRAME;
        }

        // Write the 14-byte packet head (4 size + 1 type + 1 flag + 8 pts) and the payload
        // straight out of the reused buffers: building a VideoPacket per frame allocated two
        // byte[] per packet and produced ~12 MB of GC churn every few seconds on the L3A.
        int packetSize = 10 + size;
        packetHeader[0] = (byte) (packetSize >>> 24);
        packetHeader[1] = (byte) (packetSize >>> 16);
        packetHeader[2] = (byte) (packetSize >>> 8);
        packetHeader[3] = (byte) packetSize;
        packetHeader[4] = MediaPacket.Type.VIDEO.getType();
        packetHeader[5] = flag.getFlag();
        long pts = bufferInfo.presentationTimeUs;
        for (int i = 0; i < 8; i++) {
            packetHeader[6 + i] = (byte) (pts >>> (56 - 8 * i));
        }
        outputStream.write(packetHeader, 0, 14);
        outputStream.write(videoFrameBuf, 0, size);
    }

    @SuppressLint("NewApi")
    private boolean encode(MediaCodec codec, OutputStream outputStream) throws IOException {
        @SuppressWarnings("checkstyle:MagicNumber")
        boolean eof = false;
        boolean gotFrame = false;
        int noFrameCount = 0;
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        while (!consumeRotationChange() && !eof) {
            // Dopo il primo frame non uccidere l'encoder se lo schermo è fermo:
            // REPEAT_FRAME può non arrivare e un timeout corto causa restart + lag.
            int timeoutUs = gotFrame ? 100_000 : 1_000_000;
            int outputBufferId = codec.dequeueOutputBuffer(bufferInfo, timeoutUs);
            if (outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!gotFrame) {
                    noFrameCount++;
                    if (noFrameCount > 6) {
                        throw new IllegalStateException("Encoder produced no frames");
                    }
                }
                continue;
            }
            noFrameCount = 0;
            eof = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            try {
                if (consumeRotationChange()) {
                    // must restart encoding with new size
                    break;
                }
                if (requestKeyFrame.getAndSet(false)) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    codec.setParameters(b);
                    Log.i("Scrcpy", "request new key frame");
                }
                if (outputBufferId >= 0) {
                    ByteBuffer outputBuffer;

                    outputBuffer = codec.getOutputBuffer(outputBufferId);

                    if (bufferInfo.size > 0 && outputBuffer != null) {
                        gotFrame = true;
                        lastGoodEncoder = codec.getName();
                        outputBuffer.position(bufferInfo.offset);
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size);
                        byte[] b = new byte[outputBuffer.remaining()];
                        outputBuffer.get(b);

                        MediaPacket.Type type = MediaPacket.Type.VIDEO;
                        VideoPacket.Flag flag = VideoPacket.Flag.CONFIG;

                        if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == MediaCodec.BUFFER_FLAG_END_OF_STREAM) {
                            flag = VideoPacket.Flag.END;
                        } else if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) == MediaCodec.BUFFER_FLAG_KEY_FRAME) {
                            flag = VideoPacket.Flag.KEY_FRAME;
                        } else if (bufferInfo.flags == 0) {
                            flag = VideoPacket.Flag.FRAME;
                        }
                        VideoPacket packet = new VideoPacket(type, flag, bufferInfo.presentationTimeUs, b);
                        outputStream.write(packet.toByteArray());
                    }

                }
            } finally {
                if (outputBufferId >= 0) {
                    codec.releaseOutputBuffer(outputBufferId, false);
                }
            }
        }

        return !eof;
    }
}
