package dev.vakdeveloper.camrecorder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class UsbFrameWriterTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void waitFor(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5,TimeUnit.SECONDS)) throw new IOException("Timeout");
        } catch (InterruptedException e) { throw new IOException(e); }
    }

    private static class Drive implements UsbFrameWriter.Sink {
        final CountDownLatch written=new CountDownLatch(1), missing=new CountDownLatch(1);
        final List<Integer> samples=new ArrayList<>();
        volatile boolean available;
        long origin;
        int opens;
        @Override public boolean recoverable() { return true; }
        @Override public void reopen(long timeUs) throws IOException {
            if (!available) {
                missing.countDown();
                throw new IOException("no USB");
            }
            opens++;
            origin=timeUs;
            samples.clear();
        }
        @Override public void write(ByteBuffer data,long pts,int flags) throws IOException {
            int index=data.getInt();
            if (samples.isEmpty()) check(flags==1 && pts==0);
            check(pts==index*50_000L-origin);
            samples.add(index);
            if (index==7) written.countDown();
        }
    }

    private static void send(UsbFrameWriter writer,int from,int until) throws IOException {
        ByteBuffer codec=ByteBuffer.allocate(4);
        for (int i=from;i<until;i++)
            writer.submit(codec.putInt(0,i),0,4,i*50_000L,i%5==0?1:0);
    }

    private static void testReconnect(boolean ioError) throws Exception {
        Drive drive=new Drive() {
            @Override public void write(ByteBuffer data,long pts,int flags) throws IOException {
                if (ioError && opens==0 && data.getInt(0)==8) {
                    data.getInt(); // A failed write may consume the input buffer.
                    throw new IOException("EIO");
                }
                super.write(data,pts,flags);
            }
        };
        UsbFrameWriter writer=new UsbFrameWriter(drive);
        send(writer,0,8);
        waitFor(drive.written);
        if (ioError) send(writer,8,9);
        else writer.disconnected();
        waitFor(drive.missing);
        check(writer.buffering());
        send(writer,ioError?9:8,168);
        drive.available=true;
        writer.finish();
        check(!writer.buffering() && drive.opens==1 && drive.origin==250_000);
        check(drive.samples.size()==163);
        for (int i=5;i<168;i++) check(drive.samples.get(i-5)==i);
    }

    private static void testTimeout() throws Exception {
        Drive drive=new Drive();
        UsbFrameWriter writer=new UsbFrameWriter(drive,700);
        send(writer,0,8);
        waitFor(drive.written);
        writer.disconnected();
        waitFor(drive.missing);
        Thread.sleep(750);
        try { send(writer,8,9); throw new AssertionError(); }
        catch (UsbFrameWriter.Offline expected) { check(drive.opens==0); }
        try { writer.finish(); throw new AssertionError(); }
        catch (IOException expected) { check(drive.opens==0); }
    }

    public static void main(String[] args) throws Exception {
        testReconnect(false);
        testReconnect(true);
        testTimeout();
        CountDownLatch started=new CountDownLatch(1), release=new CountDownLatch(1);
        List<Long> pts=new ArrayList<>();
        UsbFrameWriter writer=new UsbFrameWriter((data,time,flags) -> {
            started.countDown();
            waitFor(release);
            if (data.remaining()!=4 || data.getInt()!=pts.size() || flags!=(time==0?1:0))
                throw new IOException("Incorrect sample, offset or key flag");
            pts.add(time);
        });
        ByteBuffer codec=ByteBuffer.allocateDirect(32);
        try {
            for (int i=0;i<40;i++) {
                codec.putInt(7,i);
                writer.submit(codec,7,4,i*50000L,i==0?1:0);
                if (i==0) waitFor(started);
            }
            check(writer.peakFrames==40 && writer.peakBytes==160 && codec.position()==0);
            codec.putInt(7,-1);
        } finally {
            release.countDown();
            writer.finish();
        }
        check(pts.size()==40);
        for (int i=0;i<40;i++) check(pts.get(i)==i*50000L);

        UsbFrameWriter failed=new UsbFrameWriter((data,time,flags) -> { throw new IOException("EIO"); });
        failed.submit(codec,0,4,0,1);
        try { failed.finish(); throw new AssertionError(); }
        catch (IOException expected) { check(expected.getMessage().contains("EIO")); }

        CountDownLatch blocked=new CountDownLatch(1);
        UsbFrameWriter full=new UsbFrameWriter((data,time,flags) -> waitFor(blocked));
        try {
            for (int i=0;i<UsbFrameWriter.MAX_FRAMES;i++) full.submit(codec,0,1,i,0);
            try { full.submit(codec,0,1,501,0); throw new AssertionError(); }
            catch (IOException expected) { check(full.waits==1 && full.peakFrames==UsbFrameWriter.MAX_FRAMES); }
        } finally {
            blocked.countDown();
            full.finish();
        }
        System.out.println("USB queue PASS");
    }
}
