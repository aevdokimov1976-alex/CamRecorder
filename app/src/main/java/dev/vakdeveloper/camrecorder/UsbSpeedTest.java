package dev.vakdeveloper.camrecorder;

import java.io.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit test only. Never run archive rotation or overwrite an existing file. */
final class UsbSpeedTest {
    static final AtomicBoolean running=new AtomicBoolean();
    private static final int BLOCK=256*1024, COUNT=64;

    static String run(ArchiveDirectory usb,int mbps) throws IOException {
        if (usb==null || !usb.mounted()) throw new IOException("Подключите флешку");
        if (usb.freeBytes()<BLOCK*COUNT+(32L<<20)) throw new IOException("Для теста нужно 48 МиБ на USB");
        byte[] data=new byte[BLOCK], check=new byte[BLOCK];
        new Random().nextBytes(data);
        String name=".cam-speed-"+UUID.randomUUID()+".tmp";
        ArchiveDirectory.Entry temp=usb.create(name,"application/octet-stream");
        boolean cleaned=false;
        String summary;
        try {
            long elapsed=0,writeMax=0,syncMax=0;
            int slow=0;
            try (FileOutputStream stream=temp.write()) {
                long start=System.nanoTime();
                for (int i=0;i<COUNT;i++) {
                    data[0]=(byte)i;
                    long t=System.nanoTime();
                    stream.write(data);
                    long written=System.nanoTime();
                    writeMax=Math.max(writeMax,written-t);
                    if ((i+1)%16==0) {
                        stream.getFD().sync();
                        syncMax=Math.max(syncMax,System.nanoTime()-written);
                    }
                    if (System.nanoTime()-t>=200_000_000L) slow++;
                }
                elapsed=System.nanoTime()-start;
            }
            try (DataInputStream in=new DataInputStream(temp.read())) {
                for (int i=0;i<COUNT;i++) {
                    data[0]=(byte)i;
                    in.readFully(check);
                    if (!Arrays.equals(data,check)) throw new IOException("USB · ошибка проверки данных");
                }
                if (in.read()!=-1) throw new IOException("USB · ошибка проверки данных");
            }
            double speed=BLOCK*COUNT*1000.0/Math.max(1L,elapsed);
            summary=String.format(Locale.ROOT,
                    "16 МиБ · %.2f МБ/с · для видео %.2f МБ/с\nЗапись 256 КиБ, макс. %.1f мс · sync / 4 МиБ, макс. %.1f мс\nБлоков от 200 мс · %d / %d · чтение проверено",
                    speed,mbps/8.0,writeMax/1e6,syncMax/1e6,slow,COUNT);
        } finally {
            try { cleaned=temp.delete(); } catch (IOException | RuntimeException ignored) { }
        }
        return cleaned?summary:summary+"\nНе удалось удалить "+name;
    }
}
