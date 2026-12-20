package dev.vakdeveloper.camrecorder;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Append-only fMP4. A checkpoint is advanced only after force(true) succeeds.
 * Incomplete groups stay in RAM until the next keyframe or a normal close. */
final class FragmentedMp4 {
    private static final int FREE=0x66726565, MAGIC=0x43414d31, HEADER=32;
    private static final int MAX_DATA=5*1024*1024;
    private final byte[] init;
    private static final class Payload extends ByteArrayOutputStream {
        Payload() { super(512*1024); }
        void copyTo(ByteBuffer dest) { dest.put(buf,0,count); }
    }
    private final Payload payload=new Payload();
    private final DataOutputStream data=new DataOutputStream(payload);
    private final long[] pts=new long[160];
    private final int[] sizes=new int[pts.length],flags=new int[pts.length];
    private int count,sequence;
    private long committed,previous,attempted;
    private byte[] lastMark,lastGroup;
    private FileChannel file;
    private final CaptureTiming.Stage sync;

    FragmentedMp4(Mp4Video video,String name,FileChannel file,CaptureTiming.Stage sync) throws IOException {
        this.init=video.header(name);
        this.file=file;
        this.sync=sync;
    }

    void sample(ByteBuffer input,long timeUs,boolean key) throws IOException {
        if (key && count>0 && (sequence==0 || timeUs-pts[0]>=1_500_000L)) flush(timeUs);
        if (count==0 && !key) throw new Mp4Video.InvalidSample("keyframe");
        if (count>=pts.length || input.remaining()>MAX_DATA-payload.size())
            throw new Mp4Video.InvalidSample("keyframe interval");
        byte[] a;
        if (input.hasArray() && input.remaining()==input.array().length) a=input.array();
        else { a=new byte[input.remaining()]; input.get(a); }
        int before=payload.size();
        Mp4Video.split(a,(start,n) -> { data.writeInt(n); data.write(a,start,n); });
        sizes[count]=payload.size()-before;
        pts[count]=timeUs;
        flags[count]=key?0x02000000:0x01010000;
        count++;
    }

    private byte[] fragment(long endUs) throws IOException {
        // mfhd + one traf (tfhd, tfdt, trun). Offsets are relative to moof.
        int moof=88+12*count;
        ByteBuffer b=ByteBuffer.allocate(moof+8+payload.size());
        b.putInt(moof).putInt(0x6d6f6f66);
        b.putInt(16).putInt(0x6d666864).putInt(0).putInt(sequence+1);
        b.putInt(moof-24).putInt(0x74726166);
        b.putInt(16).putInt(0x74666864).putInt(0x20000).putInt(1);
        b.putInt(20).putInt(0x74666474).putInt(0x01000000).putLong(pts[0]);
        b.putInt(20+12*count).putInt(0x7472756e).putInt(0x701).putInt(count).putInt(moof+8);
        for (int i=0;i<count;i++) {
            long duration=(i+1==count?endUs:pts[i+1])-pts[i];
            if (duration<=0 || duration>Integer.MAX_VALUE) throw new Mp4Video.InvalidSample("timestamp");
            b.putInt((int)duration).putInt(sizes[i]).putInt(flags[i]);
        }
        b.putInt(payload.size()+8).putInt(0x6d646174);
        payload.copyTo(b);
        return b.array();
    }

    private static void write(FileChannel file,ByteBuffer b) throws IOException {
        while (b.hasRemaining()) if (file.write(b)<=0) throw new IOException("USB · write");
    }

    void flush(long endUs) throws IOException {
        if (count==0) return;
        byte[] group=fragment(endUs);
        CRC32 crc=new CRC32();
        crc.update(group);
        // A standard ignorable free box lets the archive validate abandoned files.
        ByteBuffer mark=ByteBuffer.allocate(HEADER);
        mark.putInt(HEADER).putInt(FREE).putInt(MAGIC).putInt(sequence+1)
            .putInt(group.length).putInt((int)crc.getValue()).putLong(endUs).flip();
        long start=sequence==0?init.length:committed;
        attempted=start+HEADER+group.length;
        if (sequence==0) write(file,ByteBuffer.wrap(init));
        write(file,mark);
        write(file,ByteBuffer.wrap(group));
        long before=System.nanoTime();
        file.force(true);
        sync.since(before);
        previous=start;
        lastMark=mark.array();
        lastGroup=group;
        committed=attempted;
        sequence++;
        payload.reset();
        count=0;
    }

    private static byte[] read(FileChannel f,long pos,int n) throws IOException {
        ByteBuffer b=ByteBuffer.allocate(n);
        f.position(pos);
        while (b.hasRemaining()) if (f.read(b)<=0) throw new EOFException();
        return b.array();
    }

    private static boolean valid(FileChannel f,long start,int size,int checksum) throws IOException {
        CRC32 crc=new CRC32();
        ByteBuffer buf=ByteBuffer.allocate(65536);
        f.position(start);
        while (size>0) {
            buf.clear().limit(Math.min(size,buf.capacity()));
            int n=f.read(buf);
            if (n<=0) return false;
            crc.update(buf.array(),0,n);
            size-=n;
        }
        return (int)crc.getValue()==checksum;
    }

    private static boolean matches(FileChannel f,long at,byte[] expected,int length) throws IOException {
        ByteBuffer buf=ByteBuffer.allocate(Math.min(length,65536));
        f.position(at);
        int pos=0;
        while (pos<length) {
            buf.clear().limit(Math.min(length-pos,buf.capacity()));
            int n=f.read(buf);
            if (n<=0) return false;
            for (int i=0;i<n;i++) if (buf.array()[i]!=expected[pos++]) return false;
        }
        return true;
    }

    boolean resume(FileChannel next) throws IOException {
        long size=next.size();
        if (size<previous || size>attempted) return false;
        if (!matches(next,0,init,(int)Math.min(size,init.length))) return false;
        if (sequence>0) {
            // A device cache may lose the tail even after a successful force().
            // Only append missing bytes if every surviving byte of this group matches.
            int marker=(int)Math.min(size-previous,HEADER);
            int bytes=(int)Math.min(Math.max(0,size-previous-HEADER),lastGroup.length);
            if (!matches(next,previous,lastMark,marker) ||
                    !matches(next,previous+marker,lastGroup,bytes)) return false;
            if (size<committed) {
                next.position(size);
                write(next,ByteBuffer.wrap(lastMark,marker,HEADER-marker));
                write(next,ByteBuffer.wrap(lastGroup,bytes,lastGroup.length-bytes));
                next.force(true);
            }
        }
        // An interrupted write is still in payload. Only rewind that uncommitted tail.
        if (size>committed) next.truncate(committed);
        next.position(committed);
        file=next;
        return true;
    }

    // Only accept this recorder's new format, with the original unique name in its header.
    // A short final write is discarded. Never modify legacy MediaMuxer partial files.
    static long recover(FileChannel f,String name) throws IOException {
        long size=f.size();
        byte[] identity=name.getBytes(StandardCharsets.US_ASCII);
        int prefix=28+12+identity.length;
        if (size<prefix+8) return 0;
        byte[] header=read(f,0,prefix+8);
        ByteBuffer b=ByteBuffer.wrap(header);
        if (b.getInt(0)!=28 || b.getInt(4)!=0x66747970 || b.getInt(28)!=prefix-28 ||
                b.getInt(32)!=FREE || b.getInt(36)!=MAGIC || b.getInt(prefix+4)!=0x6d6f6f76 ||
                !Arrays.equals(identity,Arrays.copyOfRange(header,40,prefix))) return 0;
        int moov=b.getInt(prefix);
        if (moov<100 || moov>65536) return 0;
        long pos=prefix+moov,endUs=0;
        int seq=0;
        while (pos+HEADER<=size) {
            ByteBuffer mark=ByteBuffer.wrap(read(f,pos,HEADER));
            if (mark.getInt()!=HEADER || mark.getInt()!=FREE || mark.getInt()!=MAGIC ||
                    mark.getInt()!=++seq) return 0;
            int bytes=mark.getInt(),sum=mark.getInt();
            long end=mark.getLong();
            if (bytes<108 || bytes>MAX_DATA+8192 || end<=endUs) return 0;
            if (pos+HEADER+bytes>size) break;
            if (!valid(f,pos+HEADER,bytes,sum)) return 0;
            pos+=HEADER+bytes;
            endUs=end;
        }
        if (endUs==0 || f.size()!=size) return 0;
        if (size!=pos) f.truncate(pos);
        f.force(true);
        return Math.max(1,endUs/1000);
    }
}
