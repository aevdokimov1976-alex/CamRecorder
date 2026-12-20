package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;

/** A capture segment can outlive several USB file descriptors. All muxer calls
 * after handoff run on the writer, including close and remount probes. */
final class UsbSegment implements UsbFrameWriter.Sink {
    private final Context app;
    private final ClipStore store;
    private final int minutes,bitrate;
    private final long estimate;
    private long period;
    private final CaptureTiming stats;
    private final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
    private final LocalDateTime start=LocalDateTime.now();
    private volatile UsbRecording usb;
    private volatile ClipStore.Clip local;
    private MediaFormat format;
    private MediaMuxer muxer; // Opt-in HU fallback only.
    private FragmentedMp4 movie;
    private long startUs,offsetUs;
    private int track=-1;
    private long last=-1,offlineAt=-1;
    private boolean damaged,formatError;
    // Last output only, read after the writer has joined.
    long frames,bytes,durationUs;
    boolean savedLocally;

    UsbSegment(Context context,ClipStore store,int minutes,int bitrate,CaptureTiming stats)
            throws IOException {
        this.app=context;
        this.store=store;
        this.minutes=minutes;
        this.bitrate=bitrate;
        this.stats=stats;
        long bytes=bitrate*60L*minutes/8;
        estimate=bytes+bytes/10;
        usb=UsbRecording.begin(app,store.internal(),ClipStore.partialName(start),estimate);
    }

    UsbFrameWriter writer(MediaFormat format,long period) {
        this.format=format;
        this.period=period;
        return new UsbFrameWriter(this);
    }
    boolean onVolume(String path) {
        UsbRecording current=usb;
        return current!=null && current.onVolume(path);
    }
    boolean missing() {
        UsbRecording current=usb;
        return current!=null && !current.mounted();
    }
    boolean internal() { return local!=null; }
    @Override public boolean recoverable() { return !internal() && !formatError; }

    @Override public void write(ByteBuffer data,long pts,int flags) throws IOException {
        pts+=offsetUs;
        // The queue also replays the previous keyframe group for a replacement
        // drive. For an in-place resume these samples are already in movie.
        if (pts<=last) return;
        try {
            if (muxer==null && movie==null) {
                long init=System.nanoTime();
                if (local==null) {
                    Mp4Video video=new Mp4Video(MediaFormat.MIMETYPE_VIDEO_HEVC.equals(format.getString(MediaFormat.KEY_MIME)),
                        format.getInteger(MediaFormat.KEY_WIDTH),format.getInteger(MediaFormat.KEY_HEIGHT),
                        format.getByteBuffer("csd-0"),format.getByteBuffer("csd-1"),format.getByteBuffer("csd-2"));
                    movie=new FragmentedMp4(video,usb.name(),usb.channel(),stats.fragments);
                } else {
                    muxer=new MediaMuxer(local.file.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    track=muxer.addTrack(format);
                    muxer.start();
                }
                stats.muxStart.since(init);
            }
            int size=data.remaining();
            long before=System.nanoTime();
            if (movie!=null) movie.sample(data,pts,(flags&MediaCodec.BUFFER_FLAG_KEY_FRAME)!=0);
            else {
                info.set(0,size,pts,flags);
                muxer.writeSampleData(track,data,info);
            }
            stats.mux.since(before);
            last=pts;
            frames++;
            bytes+=size;
        } catch (IOException | RuntimeException e) {
            damaged=true;
            formatError=movie==null || e instanceof Mp4Video.InvalidSample;
            RecorderApp.captureError(app,"Запись MP4",e);
            throw e;
        }
        if (offlineAt>=0) {
            event((internal()?"Запись в ГУ":"USB восстановлен")+" · "+
                  (SystemClock.elapsedRealtime()-offlineAt)+" мс");
            offlineAt=-1;
        }
    }

    private void event(String text) {
        RecorderApp.remember(app,"usbRecovery",text,8);
    }

    @Override public void abort() {
        if (usb!=null) {
            usb.abort(last>=0 || damaged);
            usb=null;
        }
        movie=null;
        if (muxer!=null) {
            try { muxer.release(); } catch (RuntimeException ignored) {}
            muxer=null;
        }
        if (local!=null) {
            if (last>=0) store.recoverOnNextMount(local);
            else store.discard(local);
            local=null;
        }
    }

    @Override public void disconnect() {
        if (offlineAt<0 && format!=null) {
            offlineAt=SystemClock.elapsedRealtime();
            event("USB недоступен · кадры в оперативной памяти");
        }
        // Keep the unsynced fragment, its timeline and the archive reservation.
        UsbRecording current=usb;
        if (current!=null) current.detach();
    }

    @Override public void reopen(long firstUs) throws IOException {
        if (RecorderStorage.hasMountedUsb(app)) {
            if (usb!=null && usb.resume(movie)) {
                offsetUs=firstUs-startUs;
                damaged=false;
                event("Продолжение исходного MP4 · "+usb.name());
                return;
            }
            String name=ClipStore.partialName(start.plusNanos(firstUs*1000));
            UsbRecording replacement=UsbRecording.begin(app,store.internal(),name,estimate);
            abort();
            usb=replacement;
            event("Новый MP4 после отключения · "+name);
        } else if (UsbRecording.fallback(app)) {
            ClipStore.Clip fallback=store.beginInternal(minutes,bitrate);
            abort();
            local=fallback;
        } else throw new IOException("Флешка отключена");
        frames=bytes=offsetUs=0;
        startUs=firstUs;
        last=-1;
        damaged=false;
    }

    @Override public void finish() throws IOException {
        try {
            if (last<0 || damaged) return;
            durationUs=last+period;
            savedLocally=local!=null;
            if (local!=null) {
                info.set(0,0,durationUs,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                muxer.writeSampleData(track,ByteBuffer.allocateDirect(1),info);
                muxer.stop();
                muxer.release();
                muxer=null;
                store.finish(local,true);
                local=null;
            } else {
                movie.flush(durationUs);
                long before=System.nanoTime();
                String name=usb.finish(Math.max(1,(last+period)/1000));
                stats.sync.since(before);
                usb=null;
                app.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit().putString("lastClosed",
                        HardwareDiagnostics.time(System.currentTimeMillis())+" · USB · "+name).apply();
                ArchiveService.kick(app);
            }
        } finally { abort(); }
    }
}
