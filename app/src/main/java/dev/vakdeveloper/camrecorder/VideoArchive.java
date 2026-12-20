package dev.vakdeveloper.camrecorder;

import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;

/** USB archive and local retention for closed clips. */
final class VideoArchive {
    static final int DEFAULT_DAYS = 7;
    private static final Object LOCAL_FILES = new Object();
    private static final Set<String> USB_ACTIVE = new HashSet<>();
    private static final Set<File> COPYING = new HashSet<>();
    private static final long MARGIN = 32L << 20;
    private static final String PREFIX = "cam_[0-9]{8}_[0-9]{6}_[0-9]{3}_[0-9a-f]{32}";
    static final Pattern FINISHED = Pattern.compile(PREFIX + "_([0-9]{1,12})ms(-save)?\\.mp4");
    static final Pattern PARTIAL = Pattern.compile(PREFIX + "\\.partial\\.mp4");
    static final Pattern SAVE_MARKER = Pattern.compile(PREFIX + "\\.partial\\.mp4\\.keep");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS", Locale.US)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final Pattern JOB = Pattern.compile("incident_[0-9]{8}_[0-9]{6}_[0-9]{3}\\.request");
    private final File internal;
    private final ArchiveDirectory usb;
    private final int days;
    private final LocalDateTime now;
    private final Progress progress;
    private final byte[] buffer = new byte[256 * 1024];

    interface Progress { void show(String message); }

    VideoArchive(File internal, File usb, int days, LocalDateTime now, Progress progress) {
        this(internal, usb == null ? null : new ArchiveDirectory.Direct(usb), days, now, progress);
    }

    static VideoArchive forDestination(File internal, ArchiveDirectory usb, int days, LocalDateTime now, Progress progress) {
        return new VideoArchive(internal, usb, days, now, progress);
    }

    private VideoArchive(File internal, ArchiveDirectory usb, int days, LocalDateTime now, Progress progress) {
        this.internal = internal;
        this.usb = usb;
        this.days = Math.max(1, days);
        this.now = now;
        this.progress = progress;
    }

    static void request(File dir, LocalDateTime at) throws IOException {
        ensureDir(dir);
        File job = new File(dir, "incident_" + STAMP.format(at) + ".request");
        synchronized (LOCAL_FILES) {
            if (!job.createNewFile() && !job.isFile()) throw new IOException("Не удалось сохранить запрос");
        }
    }

    static boolean pending(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File file : files)
            if (JOB.matcher(file.getName()).matches() || FINISHED.matcher(file.getName()).matches()) return true;
        return false;
    }

    static LocalDateTime started(File file) {
        return started(file.getName());
    }

    static LocalDateTime started(String name) {
        return LocalDateTime.parse(name.substring(4,23), STAMP);
    }

    private static LocalDateTime ended(File file) {
        return ended(file.getName());
    }

    private static LocalDateTime ended(String name) {
        Matcher match = FINISHED.matcher(name);
        if (!match.matches()) throw new IllegalArgumentException("Некорректное имя ролика");
        return started(name).plus(Duration.ofMillis(Long.parseLong(match.group(1))));
    }

    private static void ensureDir(File dir) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("Недоступен каталог " + dir);
    }

    private static File[] list(File dir) throws IOException {
        File[] entries = dir.listFiles();
        if (entries == null) throw new IOException("Нет доступа к " + dir);
        Arrays.sort(entries, Comparator.comparing(File::getName));
        return entries;
    }

    static List<File> clips(File[] entries) {
        List<File> result = new ArrayList<>();
        for (File f : entries) {
            if (!FINISHED.matcher(f.getName()).matches() || !f.isFile() || Files.isSymbolicLink(f.toPath())) continue;
            try { ended(f); result.add(f); } catch (DateTimeException ignored) { }
        }
        return result;
    }

    private static boolean eligible(String name, LocalDateTime since, LocalDateTime at) {
        return !started(name).isAfter(at) && ended(name).isAfter(since);
    }

    static List<ArchiveDirectory.Entry> archivedClips(ArchiveDirectory dir) throws IOException {
        List<ArchiveDirectory.Entry> result = new ArrayList<>();
        for (ArchiveDirectory.Entry entry : dir.files()) {
            if (!FINISHED.matcher(entry.name()).matches()) continue;
            try { ended(entry.name()); result.add(entry); } catch (DateTimeException ignored) { }
        }
        result.sort(Comparator.comparing(ArchiveDirectory.Entry::name));
        return result;
    }

    private static LocalDateTime incidentTime(File job) {
        return LocalDateTime.parse(job.getName().substring(9,28), STAMP);
    }

    static boolean isUsbActive(String name) {
        synchronized (USB_ACTIVE) { return USB_ACTIVE.contains(name); }
    }

    static void usbActive(String name, boolean active) {
        synchronized (USB_ACTIVE) {
            if (active) USB_ACTIVE.add(name);
            else USB_ACTIVE.remove(name);
        }
    }

    private static boolean usbPending(LocalDateTime since, LocalDateTime at) {
        synchronized (USB_ACTIVE) {
            for (String name : USB_ACTIVE) {
                LocalDateTime start = started(name);
                if (!start.isAfter(at) && start.isAfter(since.minusMinutes(10))) return true;
            }
        }
        return false;
    }

    private void incident(File job, File[] local, List<ArchiveDirectory.Entry> dispensable) throws IOException {
        LocalDateTime at = incidentTime(job);
        LocalDateTime since = at.toLocalDate().minusDays(1).atStartOfDay();
        // A cut may still be waiting for the next keyframe. The close schedules another pass.
        for (File f : local) {
            if (PARTIAL.matcher(f.getName()).matches() && !started(f).isAfter(at)
                    && started(f).isAfter(since.minusMinutes(10))) {
                progress.show("Происшествие · ждём завершения ролика");
                return;
            }
        }
        if (usbPending(since,at)) {
            progress.show("Происшествие · ждём завершения ролика");
            return;
        }
        String folderName = "Incident_" + at.toLocalDate();
        Map<String,ArchiveDirectory.Entry> selected = new TreeMap<>(Comparator.reverseOrder());
        for (ArchiveDirectory.Entry entry : archivedClips(usb))
            if (eligible(entry.name(), since, at)) selected.put(entry.name(), entry);
        for (File file : clips(list(internal)))
            if (eligible(file.getName(), since, at))
                selected.put(file.getName(), new ArchiveDirectory.DirectEntry(file));
        if (!selected.isEmpty()) {
            ArchiveDirectory folder = usb.directory(folderName);
            int index = 0;
            for (ArchiveDirectory.Entry entry : selected.values()) {
                progress.show("Происшествие · " + (++index) + " из " + selected.size());
                makeRoom(entry, folder, dispensable);
                copy(entry, folder);
            }
        }
        if (!job.delete()) throw new IOException("Не удалось завершить запрос");
        progress.show(selected.isEmpty() ? "Происшествие · записей за два дня нет" :
                "Происшествие · " + folderName + " · файлов " + selected.size());
    }

    private static boolean protectedClip(File f) {
        return f.getName().endsWith("-save.mp4");
    }

    void run() throws IOException {
        ensureDir(internal);
        File[] local = list(internal);
        List<File> queued = clips(local);
        boolean hasJob = false;
        for (File f : local) if (JOB.matcher(f.getName()).matches()) hasJob = true;
        if (usb == null) {
            progress.show((hasJob ? "Происшествие · " : "") + "Ожидание USB · в ГУ " + queued.size());
            return;
        }
        List<ArchiveDirectory.Entry> archived = archivedClips(usb);
        if (hasJob) {
            // Any pending two-day window and all more recent recordings must survive
            // space reclamation until their independent copies have been verified.
            LocalDateTime earliest = now.toLocalDate().minusDays(1).atStartOfDay();
            for (File job : local) {
                if (!JOB.matcher(job.getName()).matches()) continue;
                LocalDateTime first = incidentTime(job).toLocalDate().minusDays(1).atStartOfDay();
                if (first.isBefore(earliest)) earliest = first;
            }
            List<ArchiveDirectory.Entry> dispensable = new ArrayList<>();
            for (ArchiveDirectory.Entry entry : archived)
                if (!ended(entry.name()).isAfter(earliest)) dispensable.add(entry);
            Set<ArchiveDirectory.Entry> removedForIncident = new HashSet<>(dispensable);
            for (File job : local) {
                if (!JOB.matcher(job.getName()).matches()) continue;
                incident(job, local, dispensable);
                if (job.exists()) return;
            }
            removedForIncident.removeAll(dispensable);
            archived.removeAll(removedForIncident);
        }
        LocalDateTime cutoff = now.minusDays(days);
        Iterator<ArchiveDirectory.Entry> entries = archived.iterator();
        while (entries.hasNext()) {
            ArchiveDirectory.Entry entry = entries.next();
            if (entry.name().endsWith("-save.mp4") || ended(entry.name()).isAfter(cutoff)) continue;
            if (hasRequest()) return;
            if (!entry.delete()) throw new IOException("USB · не удалось удалить старый ролик");
            entries.remove();
        }
        int moved = 0;
        for (File file : queued) {
            if (hasRequest()) return;
            if (!hasJob) progress.show("На USB · " + (moved + 1) + " из " + queued.size());
            if (move(file, archived)) moved++;
        }
        if (!hasJob) progress.show(moved == 0 ? "USB подключён" : "На USB перенесено · " + moved);
    }

    void moveSelected(String name) throws IOException {
        if (usb==null || !usb.mounted()) throw new IOException("Подключите флешку");
        if (!FINISHED.matcher(name).matches()) throw new IOException("Некорректное имя ролика");
        File source=new File(internal,name);
        // Manual transfers must not reclaim space by deleting unrelated footage.
        if (Files.isSymbolicLink(source.toPath()) || !move(source,Collections.emptyList()))
            throw new IOException("Ролик уже перенесён или недоступен в ГУ");
    }

    private boolean move(File file, List<ArchiveDirectory.Entry> archived) throws IOException {
        synchronized (LOCAL_FILES) {
            if (!file.isFile()) return false; // Local rotation already removed this clip.
            if (!COPYING.add(file)) throw new IOException("Ролик уже переносится");
        }
        try {
            ArchiveDirectory.Entry source = new ArchiveDirectory.DirectEntry(file);
            makeRoom(source, usb, archived);
            copy(source, usb);
            synchronized (LOCAL_FILES) {
                if (!usb.mounted() || usb.find(file.getName())==null)
                    throw new IOException("Флешка отключена");
                // A new incident may need both archives. Its request stays queued.
                if (!file.delete()) throw new IOException("Копия проверена · не удалось удалить оригинал из ГУ");
            }
            return true;
        } finally {
            synchronized (LOCAL_FILES) {
                COPYING.remove(file);
            }
        }
    }

    static void reserveUsb(File internal, ArchiveDirectory usb, long segmentBytes) throws IOException {
        long required = segmentBytes + MARGIN;
        long free = usb.freeBytes();
        if (free >= required) return;
        if (usb.totalBytes() < required) throw new IOException("Флешка слишком мала для ролика");
        synchronized (LOCAL_FILES) {
            List<LocalDateTime> incidents = new ArrayList<>();
            if (internal.isDirectory()) {
                for (File file : list(internal))
                    if (JOB.matcher(file.getName()).matches()) incidents.add(incidentTime(file));
            }
            List<ArchiveDirectory.Entry> remove = new ArrayList<>();
            for (ArchiveDirectory.Entry entry : archivedClips(usb)) {
                if (entry.name().endsWith("-save.mp4") || neededForIncident(entry.name(),incidents)) continue;
                remove.add(entry);
                free += entry.size();
                if (free >= required) break;
            }
            if (free < required) throw new IOException("На USB мало места для ролика");
            for (ArchiveDirectory.Entry entry : remove)
                if (!entry.delete()) throw new IOException("Не удалось освободить место на USB");
        }
    }

    /** Reserve room for a segment using only closed, ordinary local clips. */
    static void reserveInternal(File dir, long limit, long needed, long freeMargin) throws IOException {
        enforceInternalLimit(dir, limit, needed, freeMargin, null);
    }

    static void enforceInternalLimit(File dir, long limit, long needed, long freeMargin, File keep) throws IOException {
        synchronized (LOCAL_FILES) {
            File[] entries = list(dir);
            List<File> completed = clips(entries);
            long used = 0;
            for (File file : completed) used += file.length();
            List<LocalDateTime> incidents = new ArrayList<>();
            for (File file : entries) {
                if (PARTIAL.matcher(file.getName()).matches() && !Files.isSymbolicLink(file.toPath())) {
                    used += file.length();
                }
                if (JOB.matcher(file.getName()).matches()) incidents.add(incidentTime(file));
            }
            long deficit = Math.max(used + needed - limit, freeMargin + needed - dir.getUsableSpace());
            if (deficit <= 0) return;

            // Plan the whole deletion first. If a segment cannot fit, keep the footage.
            List<File> remove = new ArrayList<>();
            for (File file : completed) {
                if (file.equals(keep) || protectedClip(file) || COPYING.contains(file) || neededForIncident(file.getName(), incidents)) continue;
                remove.add(file);
                deficit -= file.length();
                if (deficit <= 0) break;
            }
            if (deficit > 0) throw new IOException(
                "Мало места в ГУ в пределах лимита. Подключите USB или увеличьте лимит.");
            for (File file : remove) {
                if (!file.delete()) throw new IOException("ГУ · не удалось удалить старый ролик");
            }
        }
    }

    private static boolean neededForIncident(String name, List<LocalDateTime> incidents) {
        for (LocalDateTime at : incidents) {
            if (eligible(name, at.toLocalDate().minusDays(1).atStartOfDay(), at)) return true;
        }
        return false;
    }

    private void makeRoom(ArchiveDirectory.Entry source, ArchiveDirectory dir,
                          List<ArchiveDirectory.Entry> oldestFirst) throws IOException {
        if (dir.find(source.name()) != null) return;
        ArchiveDirectory.Entry temp = dir.find(dir.temporaryName(source.name()));
        if (temp != null && !temp.delete()) throw new IOException("USB · не удалось повторить перенос");
        long required = source.size() + MARGIN;
        long free = usb.freeBytes();
        if (free >= required) return;
        if (source.size() <= 0 || usb.totalBytes() < required)
            throw new IOException("USB недоступен или слишком мал");
        long reclaimable = 0;
        List<ArchiveDirectory.Entry> remove = new ArrayList<>();
        for (ArchiveDirectory.Entry old : oldestFirst) {
            if (old.name().endsWith("-save.mp4") || old.size() <= 0) continue;
            remove.add(old);
            reclaimable += old.size();
            if (free + reclaimable >= required) break;
        }
        if (free + reclaimable < required) throw new IOException("USB · освободите место для копии");
        for (ArchiveDirectory.Entry old : remove) {
            if (dir == usb && hasRequest()) throw new IOException("Приоритет у происшествия");
            if (!old.delete()) throw new IOException("USB · не удалось освободить место");
            oldestFirst.remove(old);
        }
    }

    private boolean hasRequest() throws IOException {
        String[] names = internal.list((dir,name) -> JOB.matcher(name).matches());
        if (names == null) throw new IOException("Память ГУ недоступна");
        return names.length != 0;
    }

    private byte[] read(ArchiveDirectory.Entry file, OutputStream out) throws IOException {
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        try (InputStream in = file.read()) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (out != null) out.write(buffer, 0, n);
                hash.update(buffer, 0, n);
            }
        }
        return hash.digest();
    }

    private void copy(ArchiveDirectory.Entry source, ArchiveDirectory dir) throws IOException {
        String name = source.name();
        long size = source.size();
        if (size <= 0) throw new IOException("Недоступен ролик " + name);
        ArchiveDirectory.Entry target = dir.find(name);
        if (target != null) {
            if (size != target.size() || !Arrays.equals(read(source, null), read(target, null)))
                throw new IOException("USB · уже есть другой файл с этим именем");
            return;
        }
        if (dir.freeBytes() < size + MARGIN) throw new IOException("На USB мало места · освободите место для копии");
        ArchiveDirectory.Entry temp = dir.create(dir.temporaryName(name), "video/mp4");
        boolean published = false;
        try {
            byte[] original;
            try (FileOutputStream out = temp.write()) {
                original = read(source, out);
                out.getFD().sync();
            }
            boolean document = temp.contentUri() != null;
            if (temp.size() != size || (!document && !Arrays.equals(original, read(temp, null))))
                throw new IOException("USB · копия не прошла проверку");
            if (dir.find(name) != null) throw new IOException("USB · имя уже занято " + name);
            ArchiveDirectory.Entry completed = temp.rename(name);
            published = true;
            if (completed.size() != size || (document && !Arrays.equals(original, read(completed, null))))
                throw new IOException("USB · не удалось подтвердить перенос");
        } finally {
            if (!published) {
                try { temp.delete(); } catch (IOException | RuntimeException ignored) { }
            }
        }
    }
}
