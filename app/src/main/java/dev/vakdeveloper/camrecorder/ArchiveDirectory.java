package dev.vakdeveloper.camrecorder;

import java.io.*;
import java.nio.file.Files;
import java.util.*;

/** Operations needed by the USB archive, for either a mounted path or a document tree. */
interface ArchiveDirectory {
    interface Entry {
        String name();
        default String contentUri() { return null; }
        long size() throws IOException;
        InputStream read() throws IOException;
        FileOutputStream write() throws IOException;
        boolean delete() throws IOException;
        Entry rename(String name) throws IOException;
    }

    List<Entry> files() throws IOException;
    ArchiveDirectory directory(String name) throws IOException;
    Entry find(String name) throws IOException;
    Entry create(String name, String mime) throws IOException;
    long freeBytes() throws IOException;
    long totalBytes();
    String temporaryName(String name);
    boolean mounted();

    final class Direct implements ArchiveDirectory {
        private final File folder;
        private final boolean requireExisting;

        Direct(File folder) { this(folder,false); }

        Direct(File folder, boolean requireExisting) {
            this.folder = folder;
            this.requireExisting = requireExisting;
        }

        File path() { return folder; }

        @Override public List<Entry> files() throws IOException {
            if (Files.isSymbolicLink(folder.toPath())) throw new IOException("Недоступна папка " + folder);
            if (!folder.isDirectory() && (requireExisting || (!folder.mkdirs() && !folder.isDirectory())))
                throw new IOException("Недоступна папка " + folder);
            File[] files = folder.listFiles();
            if (files == null) throw new IOException("Нет доступа к " + folder);
            List<Entry> result = new ArrayList<>();
            for (File file : files) {
                if (file.isFile() && !Files.isSymbolicLink(file.toPath())) result.add(new DirectEntry(file));
            }
            return result;
        }

        @Override public ArchiveDirectory directory(String name) throws IOException {
            File dir = new File(folder,name);
            if (Files.isSymbolicLink(dir.toPath())) throw new IOException("Недоступна папка " + dir);
            if (!folder.isDirectory() && requireExisting) throw new IOException("Недоступна папка " + folder);
            if (!dir.isDirectory() && !(requireExisting ? dir.mkdir() : dir.mkdirs()) && !dir.isDirectory())
                throw new IOException("Не удалось создать папку " + dir);
            return new Direct(dir,requireExisting);
        }

        @Override public Entry find(String name) throws IOException {
            File file = new File(folder,name);
            if (Files.isSymbolicLink(file.toPath())) throw new IOException("USB · недоступен файл " + name);
            if (!file.exists()) return null;
            if (!file.isFile()) throw new IOException("USB · имя уже занято " + name);
            return new DirectEntry(file);
        }

        @Override public Entry create(String name, String mime) throws IOException {
            File file = new File(folder,name);
            if (!file.createNewFile()) throw new IOException("USB · имя уже занято " + name);
            return new DirectEntry(file);
        }

        @Override public long freeBytes() { return folder.getUsableSpace(); }
        @Override public long totalBytes() { return folder.getTotalSpace(); }
        @Override public String temporaryName(String name) { return "." + name + ".copying"; }
        @Override public boolean mounted() { return folder.isDirectory(); }
    }

    final class DirectEntry implements Entry {
        private final File file;

        DirectEntry(File file) { this.file = file; }
        @Override public String name() { return file.getName(); }
        @Override public long size() { return file.length(); }
        @Override public InputStream read() throws IOException { return new FileInputStream(file); }
        @Override public FileOutputStream write() throws IOException { return new FileOutputStream(file); }
        @Override public boolean delete() { return !file.exists() || file.delete(); }
        @Override public Entry rename(String name) throws IOException {
            File target = new File(file.getParentFile(),name);
            if (target.exists() || Files.isSymbolicLink(target.toPath()) || !file.renameTo(target))
                throw new IOException("Не удалось завершить запись " + name);
            return new DirectEntry(target);
        }
    }
}
