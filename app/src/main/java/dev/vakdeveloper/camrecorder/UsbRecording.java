package dev.vakdeveloper.camrecorder;

import android.content.Context;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;

import java.io.*;

final class UsbRecording {
    static final String FALLBACK_KEY = "recordInHuWithoutUsb";

    static final class Unavailable extends IOException {
        Unavailable(String reason, Throwable cause) { super(reason,cause); }
    }

    private final ArchiveDirectory directory;
    private final ArchiveDirectory.Entry entry;
    private FileChannel output;

    private UsbRecording(ArchiveDirectory directory, ArchiveDirectory.Entry entry) {
        this.directory=directory;
        this.entry=entry;
    }

    static boolean fallback(Context app) {
        return app.getSharedPreferences("recorder",Context.MODE_PRIVATE).getBoolean(FALLBACK_KEY,false);
    }

    static UsbRecording begin(Context app, File internal, String name, long estimate) throws IOException {
        try {
            ArchiveDirectory usb=ArchiveService.destination(app);
            if (usb==null) throw new Unavailable("Подключите флешку или разрешите запись в ГУ",null);
            VideoArchive.reserveUsb(internal,usb,estimate);
            UsbRecording clip=new UsbRecording(usb,usb.create(name,"video/mp4"));
            try {
                clip.output=clip.entry.write().getChannel();
                VideoArchive.usbActive(name,true);
                return clip;
            } catch (IOException | RuntimeException error) {
                clip.abort(false);
                throw error;
            }
        } catch (Unavailable e) {
            throw e;
        } catch (IOException | RuntimeException error) {
            throw new Unavailable("USB · "+HardwareDiagnostics.error(error),error);
        }
    }

    FileChannel channel() { return output; }
    String name() { return entry.name(); }

    void detach() {
        if (output!=null) {
            try { output.close(); } catch (IOException ignored) {}
            output=null;
        }
    }

    private static FileChannel existing(File file) throws IOException {
        return FileChannel.open(file.toPath(),StandardOpenOption.READ,StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
    }

    boolean resume(FragmentedMp4 movie) throws IOException {
        if (!(directory instanceof ArchiveDirectory.Direct) || !mounted()) return false;
        File file=new File(((ArchiveDirectory.Direct)directory).path(),name());
        if (!file.isFile()) return false;
        FileChannel next=existing(file);
        try {
            if (movie==null ? next.size()!=0 : !movie.resume(next)) return false;
            output=next;
            return true;
        } finally { if (output!=next) next.close(); }
    }

    private static String completed(String name,long durationMs) {
        return name.substring(0,name.length()-".partial.mp4".length())+"_"+durationMs+"ms.mp4";
    }

    static void recover(Context context,ArchiveDirectory directory) throws IOException {
        if (!(directory instanceof ArchiveDirectory.Direct)) return;
        File folder=((ArchiveDirectory.Direct)directory).path();
        for (ArchiveDirectory.Entry entry:directory.files()) {
            String name=entry.name();
            if (!VideoArchive.PARTIAL.matcher(name).matches() || VideoArchive.isUsbActive(name)) continue;
            try {
                long ms;
                try (FileChannel f=existing(new File(folder,name))) {
                    ms=FragmentedMp4.recover(f,name);
                }
                if (ms==0) continue;
                String result=entry.rename(completed(name,ms)).name();
                RecorderApp.remember(context,"usbRecovery","Закрыт прерванный MP4 · "+result,8);
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("CamRecorder","USB recovery · "+name,error);
            }
        }
    }

    boolean mounted() { return directory.mounted(); }
    boolean onVolume(String root) {
        return root!=null && directory instanceof ArchiveDirectory.Direct &&
                ((ArchiveDirectory.Direct)directory).path().toPath().startsWith(root);
    }
    String finish(long durationMs) throws IOException {
        try {
            output.force(true);
            output.close();
            output=null;
            if (entry.size()<=0) throw new IOException("Пустой ролик USB");
            String name=completed(entry.name(),durationMs);
            if (directory.find(name)!=null) throw new IOException("Имя файла на USB уже занято");
            return entry.rename(name).name();
        } catch (IOException | RuntimeException e) {
            throw new Unavailable("Не удалось закрыть MP4 на USB · "+HardwareDiagnostics.error(e),e);
        } finally { releaseOutput(); }
    }

    void abort(boolean hadVideo) {
        releaseOutput();
        if (!hadVideo) {
            try { entry.delete(); } catch (IOException | RuntimeException ignored) { }
        }
    }

    private void releaseOutput() {
        detach();
        VideoArchive.usbActive(entry.name(),false);
    }
}
