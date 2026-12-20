package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import static dev.vakdeveloper.camrecorder.VideoArchive.*;

public final class ClipStore {
    static final int DEFAULT_LOCAL_GIB = 2;
    static final String LOCAL_LIMIT_KEY = "localGiB";
    private static final long FREE_MARGIN = 512L * 1024 * 1024;
    private static final Object LOCK = new Object();
    private static final Set<File> ACTIVE = new HashSet<>();
    private final Context context;

    public static final class Clip {
        public final File file;
        private final long openedAt = SystemClock.elapsedRealtime();

        private Clip(File file) {
            this.file = file;
        }
    }

    public ClipStore(Context context) {
        this.context = context.getApplicationContext();
    }

    File internal() {
        return new File(context.getFilesDir(), "clips");
    }

    File samples() { return new File(context.getFilesDir(),"samples"); }

    public File[] directories() {
        ArrayList<File> dirs = new ArrayList<>();
        dirs.add(internal());
        dirs.add(samples());
        for (RecorderStorage.Drive drive : RecorderStorage.drives(context)) {
            for (File dir : drive.paths) {
                if (!dirs.contains(dir) && (dir.isDirectory() || RecorderStorage.available(dir))) dirs.add(dir);
            }
        }
        return dirs.toArray(new File[0]);
    }

    public List<File> completed() {
        List<File> files = new ArrayList<>();
        for (File dir : directories()) {
            File[] entries = dir.listFiles();
            if (entries != null) files.addAll(clips(entries));
        }
        files.sort(Comparator.comparing(File::getName).reversed());
        return files;
    }

    void recover() {
        synchronized (LOCK) {
            File[] entries = internal().listFiles();
            if (entries != null) recoverInterrupted(entries);
        }
    }

    static int localLimitGiB(Context context) {
        return context.getSharedPreferences("recorder", Context.MODE_PRIVATE)
            .getInt(LOCAL_LIMIT_KEY, DEFAULT_LOCAL_GIB);
    }

    Clip beginInternal(int minutes, int bitrate) throws IOException {
        synchronized (LOCK) {
            File dir = internal();
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                throw new IOException("Не удалось создать каталог в памяти ГУ");
            long expected = bitrate * 60L * minutes / 8;
            reserveInternal(dir, localLimitGiB(context) * (1L << 30), expected + expected / 10, FREE_MARGIN);
            return createClip(dir);
        }
    }

    // A diagnostic run must not evict footage to make room for a test.
    Clip beginSample() throws IOException {
        synchronized (LOCK) {
            File dir=samples();
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
                throw new IOException("Память ГУ · не удалось открыть "+dir);
            if (dir.getUsableSpace()<FREE_MARGIN+16L*1024*1024)
                throw new IOException("Мало места в памяти ГУ");
            return createClip(dir);
        }
    }

    static String partialName() {
        return partialName(LocalDateTime.now());
    }

    static String partialName(LocalDateTime start) {
        String timestamp = start.format(DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS",Locale.US));
        String id = UUID.randomUUID().toString().replace("-", "");
        return "cam_" + timestamp + "_" + id + ".partial.mp4";
    }

    private Clip createClip(File dir) throws IOException {
        File file = new File(dir, partialName());
        if (!file.createNewFile()) throw new IOException("Не удалось создать файл для записи");
        ACTIVE.add(file);
        return new Clip(file);
    }

    private static void recoverInterrupted(File[] entries) {
        for (File file : entries) {
            String name = file.getName();
            if (SAVE_MARKER.matcher(name).matches()) {
                File partial = new File(file.getParentFile(), name.substring(0, name.length() - 5));
                if (!partial.exists()) file.delete();
                continue;
            }
            if (!PARTIAL.matcher(file.getName()).matches() || ACTIVE.contains(file) || !file.isFile()) continue;
            File marker = markerFor(file);
            long duration = mediaDuration(file);
            if (duration > 0) {
                // Preserve playable clips after a process or power interruption.
                File target = finalName(file, duration, marker.exists());
                if (!target.exists() && file.renameTo(target)) marker.delete();
            } else if (!marker.exists()) {
                // Only unfinished files created by this recorder use this exact pattern.
                file.delete();
            }
        }
    }

    private static long mediaDuration(File file) {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getAbsolutePath());
            String value = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? 0 : Long.parseLong(value);
        } catch (RuntimeException ignored) {
            return 0;
        } finally {
            try {
                reader.release();
            } catch (Exception ignored) { }
        }
    }

    private static File finalName(File partial, long durationMs, boolean protect) {
        String name = partial.getName();
        String base = name.substring(0, name.length() - ".partial.mp4".length());
        return new File(partial.getParentFile(), base + "_" + durationMs + "ms" + (protect ? "-save" : "") + ".mp4");
    }

    private static File markerFor(File partial) {
        return new File(partial.getParentFile(), partial.getName() + ".keep");
    }

    public File finish(Clip clip, boolean transfer) throws IOException {
        File target;
        synchronized (LOCK) {
            requireActive(clip);
            if (clip.file.length() == 0) throw new IOException("Запись не содержит данных");
            // Flush the muxer trailer before the HU can go to sleep.
            try (java.io.RandomAccessFile file=new java.io.RandomAccessFile(clip.file,"rw")) {
                file.getFD().sync();
            }
            long duration = mediaDuration(clip.file);
            if (duration <= 0) duration = Math.max(1, SystemClock.elapsedRealtime() - clip.openedAt);
            target = finalName(clip.file, duration, false);
            if (target.exists() || !clip.file.renameTo(target)) throw new IOException("Не удалось завершить ролик");
            ACTIVE.remove(clip.file);
            if (transfer) {
                try {
                    // Check actual file sizes once the muxer has written its trailer.
                    enforceInternalLimit(internal(), localLimitGiB(context) * (1L << 30), 0, FREE_MARGIN, target);
                } catch (IOException e) {
                    // Retain the completed recording and let USB transfer free room.
                    // Admission of the next segment will check the limit again.
                    android.util.Log.w("CamRecorder", "Проверка лимита архива в ГУ", e);
                }
            }
        }
        if (transfer) {
            context.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit().putString("lastClosed",
                    HardwareDiagnostics.time(System.currentTimeMillis())+" · "+target.getName()).apply();
            ArchiveService.kick(context);
        }
        return target;
    }

    private static void requireActive(Clip clip) throws IOException {
        if (clip == null || !ACTIVE.contains(clip.file)) throw new IOException("Уже завершённый ролик");
    }

    public void discard(Clip clip) {
        synchronized (LOCK) {
            if (clip != null && ACTIVE.remove(clip.file)) clip.file.delete();
        }
    }

    void recoverOnNextMount(Clip clip) {
        synchronized (LOCK) {
            if (clip != null) ACTIVE.remove(clip.file);
        }
    }
}
