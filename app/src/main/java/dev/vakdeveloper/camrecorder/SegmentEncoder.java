package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Iterator;
import java.util.Locale;

/** Call from the recording thread. Only USB sample writes run on a separate worker. */
public final class SegmentEncoder {
    private final ClipStore store;
    private final Context app;
    private UsbSegment usb;
    private boolean detached;
    private long nextSyncUs;
    private final int minutes;
    private final int requestedBitrate;
    private final MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
    private final ByteBuffer empty = ByteBuffer.allocateDirect(1);
    private MediaCodec codec;
    private Surface surface;
    private MediaFormat outputFormat;
    private ClipStore.Clip clip;
    private MediaMuxer muxer;
    private UsbFrameWriter usbWriter;
    private int track;
    private long firstPtsUs;
    private long lastLocalUs = -1;
    private long framePeriodUs;
    private boolean cutRequested;
    private boolean wroteFrames;
    private boolean eos;
    private boolean closing;
    private boolean codecFailed;
    private VideoEncoderOptions.Selection selection;
    private Iterator<VideoEncoderOptions.Selection> remaining;
    private Size sourceSize;
    private long firstInputMs, videoBytes, videoFrames;
    private final StringBuilder rejected=new StringBuilder();
    private int bitrateMode;
    private boolean sampleMode;
    private File finished;
    CaptureTiming timing=new CaptureTiming();

    void startSample(Size source,int fps,boolean preferHevc) throws Exception {
        sampleMode=true;
        start(source,fps,preferHevc);
    }

    Size size() { return selection.size; }
    int fps() { return selection.fps; }

    String configuration() {
        return selection.parameters()+" · "+selection.encoder.name+" · "+VideoEncoderOptions.modeName(bitrateMode);
    }

    String verifySample() throws IOException {
        if (finished==null || !finished.isFile() || finished.length()==0)
            throw new IOException("Пробный MP4 не создан");
        MediaExtractor reader=new MediaExtractor();
        try {
            reader.setDataSource(finished.getAbsolutePath());
            for (int i=0;i<reader.getTrackCount();i++) {
                MediaFormat fmt=reader.getTrackFormat(i);
                if (!selection.encoder.mime.equals(fmt.getString(MediaFormat.KEY_MIME))) continue;
                reader.selectTrack(i);
                long duration=fmt.containsKey(MediaFormat.KEY_DURATION)?fmt.getLong(MediaFormat.KEY_DURATION):0;
                if (reader.getSampleTime()<0 || !reader.advance() || duration<1_000_000)
                    throw new IOException("В пробном MP4 недостаточно кадров");
                return String.format(Locale.ROOT,"MP4 проверен · %.1f с · %.1f МБ · %d×%d · %.2f Мбит/с\n%s",
                    duration/1e6,finished.length()/1048576.0,fmt.getInteger(MediaFormat.KEY_WIDTH),
                    fmt.getInteger(MediaFormat.KEY_HEIGHT),finished.length()*8.0/duration,finished.getName());
            }
            throw new IOException("В пробном MP4 отсутствует видеодорожка "+VideoEncoderOptions.label(selection.encoder.mime));
        } finally { reader.release(); }
    }

    public SegmentEncoder(Context context, ClipStore store, int minutes, int bitrate) {
        this.app = context.getApplicationContext();
        this.store = store;
        this.minutes = minutes;
        this.requestedBitrate = bitrate;
    }

    public void start(Size source, int fps, boolean preferHevc) throws Exception {
        if (codec != null) throw new IllegalStateException("Кодер уже запущен");
        if (fps<1 || source.getWidth()<1 || source.getHeight()<1)
            throw new IllegalArgumentException("Некорректный формат видео");
        wroteFrames = false;
        eos = false;
        try {
            sourceSize=source;
            remaining=VideoEncoderOptions.candidates(source,fps,requestedBitrate,preferHevc).iterator();
            app.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit()
                    .remove("lastEncoder").remove("codecRejected").remove("encodedVideo").apply();
            openCodec();
            allocate();
        } catch (Exception failure) {
            releaseCodec();
            throw failure;
        }
    }

    private void openCodec() throws IOException {
        IOException failure=new IOException("Нет доступного видеокодера · "+sourceSize);
        while (remaining.hasNext()) {
            VideoEncoderOptions.Selection candidate=remaining.next();
            // On the affected OMX implementation do not force a profile, level or bitrate mode.
            for (int mode:candidate.direct ? Collections.singletonList(VideoEncoderOptions.DEFAULT_MODE)
                                            : candidate.encoder.modes()) {
                // Some implementations advertise a profile and a bitrate mode but reject them together.
                if (mode!=VideoEncoderOptions.DEFAULT_MODE) {
                    try {
                        MediaFormat preferred=candidate.format(mode,true);
                        if (preferred.containsKey(MediaFormat.KEY_PROFILE)) {
                            configure(candidate,mode,preferred);
                            return;
                        }
                    } catch (IOException | RuntimeException e) {
                        rejectCandidate(candidate,mode,e);
                    }
                }
                try {
                    configure(candidate,mode,candidate.format(mode,false));
                    return;
                } catch (IOException | RuntimeException e) {
                    failure=rejectCandidate(candidate,mode,e);
                }
            }
        }
        throw failure;
    }

    private void configure(VideoEncoderOptions.Selection candidate,int mode,MediaFormat format) throws IOException {
        codec=MediaCodec.createByCodecName(candidate.encoder.name);
        codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface=codec.createInputSurface();
        codec.start();
        selection=candidate;
        codecFailed=false;
        bitrateMode=mode;
        firstInputMs=0;
        framePeriodUs=1_000_000L / candidate.fps;
        eos=false;
        app.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit()
                .putString("lastEncoder",sourceSize+" → "+configuration()).apply();
        RecorderApp.stage(app,"Кодер запущен · "+configuration());
    }

    private IOException rejectCandidate(VideoEncoderOptions.Selection candidate,int mode,Exception error) {
        releaseCodec();
        String detail=candidate.encoder.name+" · "+candidate.parameters()+" · "+
                VideoEncoderOptions.modeName(mode)+" · "+HardwareDiagnostics.error(error);
        Log.w("CamRecorder",detail);
        if (rejected.length()<2048) {
            rejected.append("\n  ").append(detail);
            app.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit()
                    .putString("codecRejected",rejected.toString()).apply();
        }
        return new IOException(detail,error);
    }

    static final class RejectedOutput extends IOException {
        RejectedOutput(String reason) { super(reason); }
        RejectedOutput(String reason,IllegalStateException cause) { super(reason,cause); }
    }

    void checkStartup(long now) throws RejectedOutput {
        if (wroteFrames || !selection.direct) return;
        if (firstInputMs==0) firstInputMs=now;
        if (now-firstInputMs>=3000 || eos) throw new RejectedOutput("Кодек не выдал видеоданные");
    }

    boolean retryBeforeFirstFrame(VideoCanvas canvas,Exception cause) throws IOException {
        // No track or sample has reached the muxer yet. Keep the same file and camera textures.
        if (wroteFrames || muxer!=null || usbWriter!=null || (!selection.direct && !codecFailed) || !remaining.hasNext()) return false;
        RecorderApp.captureError(app,"Повтор запуска кодера",cause);
        canvas.detachEncoder();
        rejectCandidate(selection,bitrateMode,cause);
        openCodec();
        canvas.attachEncoder(surface,size());
        return true;
    }

    private void allocate() throws IOException {
        if (sampleMode) {
            clip = store.beginSample();
        } else {
            int bitrate=selection.bitrate;
            try {
                detached=false;
                usb = new UsbSegment(app,store,minutes,bitrate,timing);
            } catch (UsbRecording.Unavailable failure) {
                if (!UsbRecording.fallback(app) || RecorderStorage.hasMountedUsb(app)) throw failure;
            }
            if (usb == null) clip = store.beginInternal(minutes,bitrate);
        }
        lastLocalUs = -1;
        videoBytes=videoFrames=0;
        cutRequested = false;
    }

    public Surface input() {
        return surface;
    }

    public boolean hasFrames() {
        return wroteFrames;
    }

    public String detail() {
        if (selection==null) return "";
        String mode=selection.parameters();
        if (buffering()) return "USB недоступен · кадры в оперативной памяти";
        if (usb != null) return (usb.internal()?"Запись · ГУ · ":"Запись · USB · ") + mode;
        if (clip != null) return "Запись · ГУ · " + mode;
        return mode;
    }

    boolean buffering() {
        return usbWriter!=null && usbWriter.buffering();
    }

    void checkWriter() throws UsbRecording.Unavailable {
        if (usbWriter==null) return;
        try { usbWriter.check(); }
        catch (IOException error) { throw new UsbRecording.Unavailable(error.getMessage(),error); }
    }

    void ejected(String root) {
        if (usb!=null && usb.onVolume(root)) detach();
    }

    private void detach() {
        requestKey();
        if (usbWriter!=null) usbWriter.disconnected();
        else detached=true;
    }

    void checkStorage() throws IOException {
        if (sampleMode) return;
        if (usb!=null && !buffering() && usb.missing()) detach();
        if (clip!=null || (usb!=null && usb.internal())) {
            if (!UsbRecording.fallback(app))
                throw new UsbRecording.Unavailable("Резервная запись в ГУ отключена",null);
            if (RecorderStorage.hasMountedUsb(app)) requestCut();
        }
    }

    void requestCut() {
        if (cutRequested) return;
        cutRequested = true;
        requestKey();
    }

    private void requestKey() {
        Bundle sync = new Bundle();
        sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            codec.setParameters(sync);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            // Encoders that reject an explicit request still have a one-second I-frame interval.
        }
    }

    public void drain() throws Exception {
        if (codec == null || eos || codecFailed) return;
        while (!eos && readOne(0)) {
            // Only consume buffers already available.
        }
    }

    private RejectedOutput invalidCodec(String operation,IllegalStateException error) {
        codecFailed=true;
        return new RejectedOutput("MediaCodec."+operation+" · "+HardwareDiagnostics.error(error),error);
    }

    private boolean readOne(long waitUs) throws Exception {
        long startNs=System.nanoTime();
        int index;
        try { index=codec.dequeueOutputBuffer(encoded,waitUs); }
        catch (IllegalStateException e) { throw invalidCodec("dequeueOutputBuffer",e); }
        if (!closing) timing.dequeue.since(startNs);
        if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (lastLocalUs >= 0 && !closing) nextClip();
            try { outputFormat=codec.getOutputFormat(); }
            catch (IllegalStateException e) { throw invalidCodec("getOutputFormat",e); }
            if (!wroteFrames && selection.direct) {
                int w=outputFormat.containsKey(MediaFormat.KEY_WIDTH)?outputFormat.getInteger(MediaFormat.KEY_WIDTH):0;
                int h=outputFormat.containsKey(MediaFormat.KEY_HEIGHT)?outputFormat.getInteger(MediaFormat.KEY_HEIGHT):0;
                String mime=outputFormat.getString(MediaFormat.KEY_MIME);
                if (w!=size().getWidth() || h!=size().getHeight() || !selection.encoder.mime.equals(mime))
                    throw new RejectedOutput("Кодек изменил формат · "+mime+" · "+w+"×"+h);
            }
            return true;
        }
        if (index < 0) return true;
        Exception pending=null;
        try {
            if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                ByteBuffer bytes;
                try { bytes=codec.getOutputBuffer(index); }
                catch (IllegalStateException e) { throw invalidCodec("getOutputBuffer",e); }
                if (bytes == null) throw new IOException("Пустой буфер кодера");
                consume(bytes);
            }
            eos = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        } catch (Exception failure) {
            pending=failure;
            throw failure;
        } finally {
            if (!codecFailed) {
                try { codec.releaseOutputBuffer(index,false); }
                catch (IllegalStateException e) {
                    RejectedOutput rejected=invalidCodec("releaseOutputBuffer",e);
                    if (pending==null) throw rejected;
                    pending.addSuppressed(rejected);
                }
            }
        }
        return true;
    }

    private void consume(ByteBuffer bytes) throws Exception {
        if (clip == null && usb == null) throw new IOException("Накопитель недоступен");
        boolean key = (encoded.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if (usb!=null && !closing) {
            // Some OMX encoders ignore KEY_I_FRAME_INTERVAL. Keep a recent
            // independently decodable group for reconnect without cutting the clip.
            if (key) nextSyncUs=encoded.presentationTimeUs+1_100_000L;
            else if (encoded.presentationTimeUs>=nextSyncUs) {
                requestKey();
                nextSyncUs=encoded.presentationTimeUs+1_000_000L;
            }
        }
        if (!closing && lastLocalUs >= 0 && encoded.presentationTimeUs - firstPtsUs >= minutes * 60_000_000L) requestCut();
        if (!closing && key && cutRequested && lastLocalUs >= 0 && !buffering()) nextClip();
        if (lastLocalUs < 0 && !key) return;
        try {
            write(bytes, key);
        } catch (IOException | RuntimeException error) {
            if (usb != null) throw new UsbRecording.Unavailable("Ошибка записи USB · "+HardwareDiagnostics.error(error),error);
            throw error;
        }
    }

    private void write(ByteBuffer bytes, boolean key) throws IOException {
        long startNs=System.nanoTime();
        if (muxer == null && usbWriter==null) {
            if (outputFormat == null) throw new IOException("Кодер не сообщил формат видеопотока");
            if (usb == null) {
                muxer = new MediaMuxer(clip.file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                track=muxer.addTrack(outputFormat);
                muxer.start();
            } else {
                usbWriter=usb.writer(outputFormat,framePeriodUs);
                if (detached) usbWriter.disconnected();
            }
            firstPtsUs = encoded.presentationTimeUs;
            cutRequested = false;
        }
        long localUs = Math.max(lastLocalUs + 1, encoded.presentationTimeUs - firstPtsUs);
        int flags=key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
        if (usbWriter!=null) {
            usbWriter.submit(bytes,encoded.offset,encoded.size,localUs,flags);
            timing.enqueue.since(startNs);
        } else {
            sample.set(encoded.offset,encoded.size,localUs,flags);
            muxer.writeSampleData(track,bytes,sample);
            timing.mux.since(startNs);
        }
        if (lastLocalUs>=0) timing.gaps.add((localUs-lastLocalUs)*1000);
        lastLocalUs = localUs;
        wroteFrames = true;
        videoBytes+=encoded.size;
        videoFrames++;
    }

    private void nextClip() throws Exception {
        finishFile();
        allocate();
    }

    private void drainUsb() throws IOException {
        UsbFrameWriter writer=usbWriter;
        if (writer==null) return;
        usbWriter=null;
        long start=System.nanoTime();
        writer.finish();
        timing.drain.since(start);
        timing.peakBytes=writer.peakBytes;
        timing.peakFrames=writer.peakFrames;
        timing.waits=writer.waits;
    }

    private void finishFile() throws Exception {
        if (clip == null && usb == null) return;
        if (lastLocalUs < 0) {
            discardFile();
            return;
        }
        try {
            if (usb!=null) {
                drainUsb();
                videoBytes=usb.bytes;
                videoFrames=usb.frames;
                reportVideo(usb.durationUs,!usb.savedLocally);
                usb=null;
            } else {
                // An explicit track end gives even a single-frame clip a positive duration.
                sample.set(0, 0, lastLocalUs + framePeriodUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                muxer.writeSampleData(track, empty, sample);
                muxer.stop();
                muxer.release();
                muxer = null;
                finished=store.finish(clip,!sampleMode);
                clip = null;
                reportVideo(lastLocalUs+framePeriodUs,false);
            }
            timing=new CaptureTiming();
            lastLocalUs = -1;
        } catch (Exception failure) {
            boolean failedOnUsb = usb != null;
            discardFile();
            if (failedOnUsb && !(failure instanceof UsbRecording.Unavailable))
                throw new UsbRecording.Unavailable("Ошибка завершения USB · "+HardwareDiagnostics.error(failure),failure);
            throw failure;
        }
    }

    private void reportVideo(long durationUs,boolean onUsb) {
        try {
            String actual=String.format(Locale.ROOT,"%s · %d×%d · %.1f кадр/с · %.2f Мбит/с",
                    VideoEncoderOptions.label(outputFormat.getString(MediaFormat.KEY_MIME)),
                    outputFormat.getInteger(MediaFormat.KEY_WIDTH),outputFormat.getInteger(MediaFormat.KEY_HEIGHT),
                    videoFrames*1e6/durationUs,videoBytes*8.0/durationUs);
            String result=HardwareDiagnostics.time(System.currentTimeMillis())+" · "+actual;
            app.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit()
                    .putString("encodedVideo",result)
                    .putString(onUsb?"timingUsb":"timingHu",result+" · "+selection.encoder.name+
                            " · "+videoFrames+" кадров"+timing.report()).apply();
        } catch (RuntimeException e) {
            Log.w("CamRecorder","Video statistics unavailable",e);
        }
    }

    private void discardFile() {
        try { drainUsb(); } catch (IOException e) { Log.w("CamRecorder","USB writer",e); }
        if (muxer != null) {
            try { muxer.release(); } catch (RuntimeException ignored) { }
            muxer = null;
        }
        if (usb != null) {
            if (lastLocalUs<0) usb.abort();
            usb=null;
            ArchiveService.kick(app);
        }
        if (lastLocalUs >= 0) store.recoverOnNextMount(clip);
        else store.discard(clip);
        clip = null;
        lastLocalUs = -1;
    }

    public void close() throws Exception {
        if (codec == null) { discardFile(); return; }
        if (clip==null && usb==null) { releaseCodec(); return; }
        closing=true;
        Exception problem = null;
        try {
            if (!codecFailed && !eos) {
                codec.signalEndOfInputStream();
                long deadline = SystemClock.elapsedRealtime() + 3000;
                while (!eos && SystemClock.elapsedRealtime() < deadline) readOne(10_000);
                if (!eos) throw new IOException("Истекло время ожидания завершения кодера");
            }
        } catch (Exception failure) {
            problem = failure;
        }
        try {
            finishFile();
        } catch (Exception failure) {
            if (problem == null) problem = failure;
            else problem.addSuppressed(failure);
        } finally {
            releaseCodec();
        }
        if (problem != null) throw problem;
    }

    private void releaseCodec() {
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            try { codec.release(); } catch (RuntimeException ignored) { }
            codec = null;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
        outputFormat = null;
    }
}
