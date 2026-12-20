package dev.vakdeveloper.camrecorder;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Container invariants only. Synthetic NAL units are not decodable video. */
public final class FragmentedMp4Test {
    private static final String NAME="unique.partial.mp4";
    private static final long PERIOD=50000;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void record(Path path,boolean interrupt) throws IOException {
        ByteBuffer csd=ByteBuffer.wrap(new byte[]{0,0,0,1,103,66,0,31,0,0,0,1,104,1});
        Mp4Video video=new Mp4Video(false,640,480,csd);
        try (RandomAccessFile disk=new RandomAccessFile(path.toFile(),"rw")) {
            disk.setLength(0);
            FileChannel f=disk.getChannel();
            FragmentedMp4 movie=new FragmentedMp4(video,NAME,f,new CaptureTiming.Stage());
            for (int i=0;i<120;i++) {
                boolean key=i%20==0;
                byte[] data={0,0,0,1,(byte)(key?101:65),(byte)i};
                if (interrupt && i==60) {
                    // Failed flush right before a keyframe. Replay that sample once.
                    try (RandomAccessFile other=new RandomAccessFile(path.toFile(),"rw")) {
                        check(movie.resume(other.getChannel()));
                    }
                    try {
                        movie.sample(ByteBuffer.wrap(data),i*PERIOD,key);
                        throw new AssertionError("closed channel accepted");
                    } catch (ClosedChannelException expected) {}
                    disk.seek(disk.length());
                    disk.write(new byte[47]);
                    check(movie.resume(f));
                }
                if (interrupt && i==85) {
                    disk.setLength(disk.length()-33);
                    check(movie.resume(f));
                }
                movie.sample(ByteBuffer.wrap(data),i*PERIOD,key);
            }
            movie.flush(120*PERIOD);
        }
    }

    public static void main(String[] args) throws Exception {
        Path path=Files.createTempFile("cam-test-", ".mp4");
        try {
            record(path,false);
            byte[] reference=Files.readAllBytes(path);
            record(path,true);
            check(Arrays.equals(reference,Files.readAllBytes(path)));
            try (RandomAccessFile disk=new RandomAccessFile(path.toFile(),"rw")) {
                FileChannel f=disk.getChannel();
                check(FragmentedMp4.recover(f,"other.partial.mp4")==0);
                check(FragmentedMp4.recover(f,NAME)==6000);
                disk.setLength(reference.length-1);
                check(FragmentedMp4.recover(f,NAME)==5000);
                check(disk.length()<reference.length-1);
                check(FragmentedMp4.recover(f,NAME)==5000);
                disk.seek(disk.length()-1);
                disk.write(123);
                byte[] damaged=Files.readAllBytes(path);
                check(FragmentedMp4.recover(f,NAME)==0);
                check(Arrays.equals(damaged,Files.readAllBytes(path)));
                disk.seek(0);
                disk.write(new byte[128]);
                check(FragmentedMp4.recover(f,NAME)==0);
                check(disk.length()==damaged.length);
            }
            byte[] lengths=new byte[304];
            ByteBuffer.wrap(lengths).putInt(300);
            Mp4Video.split(lengths,(offset,n)->check(offset==4 && n==300));
            System.out.println("FragmentedMp4Test OK");
        } finally { Files.deleteIfExists(path); }
    }
}
