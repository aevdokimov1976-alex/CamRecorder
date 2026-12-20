package dev.vakdeveloper.camrecorder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** One producer and one writer. Only the writer touches the active MP4. */
final class UsbFrameWriter {
    static final int MAX_BYTES=16*1024*1024, MAX_FRAMES=450;
    static final int GRACE_MS=10_000;
    static final class Offline extends IOException {
        Offline() { super("USB · истекло время ожидания флешки"); }
    }
    interface Sink {
        void write(ByteBuffer bytes,long timeUs,int flags) throws IOException;
        default boolean recoverable() { return false; }
        default void disconnect() {}
        default void abort() { disconnect(); }
        default void reopen(long firstUs) throws IOException { throw new IOException("USB"); }
        default void finish() throws IOException {}
    }

    private static final class Frame {
        final ByteBuffer bytes;
        final long timeUs;
        final int flags;
        Frame(ByteBuffer source,int offset,int length,long timeUs,int flags) {
            // MediaCodec reuses its buffer as soon as the capture thread releases it.
            ByteBuffer region=source.duplicate();
            region.limit(offset+length).position(offset);
            bytes=ByteBuffer.allocate(length);
            bytes.put(region).flip();
            this.timeUs=timeUs;
            this.flags=flags;
        }
    }

    private final ArrayDeque<Frame> queue=new ArrayDeque<>();
    // A new MP4 must start with a sync sample, even if the link failed mid-GOP.
    private final ArrayDeque<Frame> history=new ArrayDeque<>();
    private final Thread worker;
    private final long graceNs;
    private long deadlineNs;
    private long recoverThroughUs;
    private volatile boolean recovering;
    private boolean reset;
    private int pendingBytes;
    private int historyBytes;
    private boolean closing;
    private IOException failure;
    int peakBytes,peakFrames,waits;

    UsbFrameWriter(Sink sink) {
        this(sink,GRACE_MS);
    }

    UsbFrameWriter(Sink sink,int graceMs) {
        graceNs=TimeUnit.MILLISECONDS.toNanos(graceMs);
        worker=new Thread(() -> run(sink),"USB MP4 writer");
        worker.start();
    }

    boolean buffering() { return recovering; }

    synchronized void check() throws IOException {
        if (failure!=null) throw failure;
        checkDeadline();
    }

    synchronized void disconnected() {
        if (closing || failure!=null) return;
        if (!recovering) {
            deadlineNs=System.nanoTime()+graceNs;
            recoverThroughUs=queue.isEmpty() ? -1 : queue.getFirst().timeUs;
        }
        recovering=true;
        reset=true;
        notifyAll();
    }

    private void checkDeadline() throws IOException {
        if (recovering && System.nanoTime()-deadlineNs>=0)
            throw new Offline();
    }

    synchronized void submit(ByteBuffer data,int offset,int size,long timeUs,int flags) throws IOException {
        if (size<=0 || size>MAX_BYTES) throw new IOException("USB · недопустимый размер кадра");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        boolean waited=false;
        while (true) {
            if (failure!=null) throw failure;
            if (closing) throw new IOException("USB · запись завершена");
            checkDeadline();
            if (queue.size()+history.size()<MAX_FRAMES && pendingBytes<=MAX_BYTES-size) break;
            if (recovering) throw new IOException("USB · буфер переподключения заполнен");
            if (!waited) { waits++; waited=true; }
            long left=deadline-System.nanoTime();
            if (left<=0) throw new IOException("USB · буфер заполнен, накопитель не успевает");
            try { TimeUnit.NANOSECONDS.timedWait(this,left); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
        queue.addLast(new Frame(data,offset,size,timeUs,flags));
        pendingBytes+=size;
        peakBytes=Math.max(peakBytes,pendingBytes);
        peakFrames=Math.max(peakFrames,queue.size()+history.size());
        notifyAll();
    }

    private void remember(Frame frame) {
        if ((frame.flags & 1)!=0) {
            history.clear();
            pendingBytes-=historyBytes;
            historyBytes=0;
        }
        if (historyBytes+frame.bytes.capacity()>MAX_BYTES/4 || history.size()>=100) {
            // A broken encoder may skip keyframes. Never grow the replay window indefinitely.
            pendingBytes-=historyBytes;
            history.clear();
            historyBytes=0;
        }
        if (history.isEmpty() && (frame.flags & 1)==0) pendingBytes-=frame.bytes.capacity();
        else {
            history.addLast(frame);
            historyBytes+=frame.bytes.capacity();
        }
    }

    private synchronized void retryDelay() throws InterruptedException {
        // New frames wake submitters, but must not cause a mount probe per frame.
        long next=System.nanoTime()+250_000_000L;
        long left;
        while (!closing && !reset && (left=next-System.nanoTime())>0)
            TimeUnit.NANOSECONDS.timedWait(this,left);
    }

    private void run(Sink sink) {
        try {
            boolean offline=false;
            long origin=0;
            while (true) {
                Frame frame;
                boolean detach;
                synchronized (this) {
                    while (queue.isEmpty() && !closing && !reset) wait();
                    detach=reset;
                    if (detach) {
                        reset=false;
                        while (!history.isEmpty()) queue.addFirst(history.removeLast());
                        historyBytes=0;
                    }
                    frame=queue.peekFirst();
                    if (!detach && frame==null) break;
                }
                if (detach) {
                    sink.disconnect();
                    offline=true;
                    retryDelay();
                    continue;
                }
                if (offline) {
                    if ((frame.flags & 1)==0) throw new IOException("USB · нет ключевого кадра в буфере");
                    synchronized (this) { checkDeadline(); }
                    try {
                        origin=frame.timeUs;
                        sink.reopen(origin);
                        offline=false;
                    } catch (IOException unavailable) {
                        synchronized (this) { if (closing) throw unavailable; }
                        retryDelay();
                        continue;
                    }
                }
                // Never hold the queue lock while the USB filesystem is busy.
                try {
                    sink.write(frame.bytes.duplicate(),frame.timeUs-origin,frame.flags);
                } catch (IOException | RuntimeException error) {
                    synchronized (this) {
                        if (closing || !sink.recoverable()) throw error;
                        disconnected();
                    }
                    continue;
                }
                synchronized (this) {
                    if (reset) continue; // Removal raced a write. Replay the in-flight sample too.
                    // Replaying a keyframe alone is not progress past a failed write.
                    if (frame.timeUs>=recoverThroughUs) recovering=false;
                    queue.removeFirst();
                    if (sink.recoverable()) remember(frame);
                    else pendingBytes-=frame.bytes.capacity();
                    notifyAll();
                }
            }
            sink.finish();
        } catch (Exception error) {
            synchronized (this) {
                failure=error instanceof IOException ? (IOException)error : new IOException("USB · "+error,error);
                queue.clear();
                notifyAll();
            }
            sink.abort();
        }
    }

    void finish() throws IOException {
        synchronized (this) {
            closing=true;
            notifyAll();
        }
        // Never stop/release the muxer while another thread is writing into it.
        boolean interrupted=false;
        while (worker.isAlive()) {
            try { worker.join(); }
            catch (InterruptedException e) { interrupted=true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failure!=null) throw failure;
        if (!queue.isEmpty()) throw new IOException("USB · запись не завершена");
    }
}
