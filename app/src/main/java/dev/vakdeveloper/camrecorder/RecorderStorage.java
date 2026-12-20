package dev.vakdeveloper.camrecorder;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.*;

/** Resolve only volumes that Android reports as mounted and removable. */
final class RecorderStorage {
    static final String RECORDS = "Records";
    private static final String NO_APP_FOLDER = "Android не предоставил папку приложения на флешке";

    static boolean hasMountedUsb(Context context) {
        StorageManager manager=context.getSystemService(StorageManager.class);
        if (manager==null) return false;
        for (StorageVolume volume:manager.getStorageVolumes()) {
            String state=volume.getState();
            if (!volume.isPrimary() && volume.isRemovable() && !volume.isEmulated() &&
                    (Environment.MEDIA_MOUNTED.equals(state) || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state))) return true;
        }
        return false;
    }

    static ArchiveDirectory.Direct openRecords(Drive drive) throws IOException {
        File parent=drive.appFiles!=null?drive.appFiles:drive.expectedFiles;
        if (parent==null) throw new IOException(NO_APP_FOLDER);
        File path=new File(parent,RECORDS);
        // Ask Pie to prepare the parents before falling back to direct creation.
        if (drive.appFiles==null && legacy()) PieUsbFolder.prepare(drive);
        File base=drive.appFiles==null?drive.root:parent;
        try {
            ensureFolder(path,base);
        } catch (IOException | RuntimeException e) {
            throw new IOException("Не удалось подготовить папку приложения на флешке · "+path+
                    " · "+HardwareDiagnostics.error(e),e);
        }
        String probe=probeExisting(path);
        if (!VERIFIED.equals(probe)) throw new IOException(path+" · "+probe);
        return new ArchiveDirectory.Direct(path,true);
    }

    static boolean legacy() { return Build.VERSION.SDK_INT==28; }
    static boolean shared(Context c) {
        return legacy() && c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED;
    }
    static final class Drive {
        final String name;
        final String packageName;
        final File root;
        final File expectedFiles;
        File appFiles;
        final List<File> paths=new ArrayList<>();
        Drive(String name,File root,String packageName) {
            this.name=name;
            this.packageName=packageName;
            this.root=root;
            this.expectedFiles=root==null?null:new File(root,"Android/data/"+packageName+"/files");
        }
        void add(File f) { if (f!=null && !paths.contains(f)) paths.add(f); }
    }

    private static boolean belongs(StorageManager sm,StorageVolume volume,File root,File dir) {
        if (dir==null) return false;
        try {
            if (root!=null && dir.getCanonicalPath().startsWith(root.getCanonicalPath()+File.separator)) return true;
        } catch (IOException | RuntimeException ignored) { }
        try {
            StorageVolume owner=sm.getStorageVolume(dir);
            return volume.equals(owner) || (owner!=null && volume.getUuid()!=null &&
                    volume.getUuid().equalsIgnoreCase(owner.getUuid()));
        } catch (RuntimeException ignored) { return false; }
    }

    private static File[] externalFiles(Context context,String type) {
        try {
            File[] dirs=context.getExternalFilesDirs(type);
            if (dirs!=null) return dirs;
        } catch (RuntimeException e) {
            android.util.Log.w("CamRecorder","getExternalFilesDirs("+type+")",e);
        }
        return new File[0];
    }

    // Some API 28 builds expose the volume to one Context directory API only.
    // Let Android provision the package directory where apps cannot create parents.
    private static void alternateDirs(Context app,StorageManager sm,StorageVolume v,Drive drive) {
        if (drive.appFiles!=null) drive.add(new File(drive.appFiles,"Movies/CamRecorder"));
        try {
            for (File media:app.getExternalMediaDirs()) {
                if (belongs(sm,v,drive.root,media)) drive.add(new File(media,"CamRecorder"));
            }
        } catch (RuntimeException ignored) { }
    }

    private static File rootOf(StorageManager manager,StorageVolume volume) {
        if (Build.VERSION.SDK_INT>=30) return volume.getDirectory();
        // The API 28 head unit can publish a volume without an external-files dir.
        if (legacy()) {
            for (String method:new String[]{"getPathFile","getPath"}) {
                try {
                    Object value=StorageVolume.class.getMethod(method).invoke(volume);
                    File root=value instanceof File ? (File)value : value instanceof String ? new File((String)value) : null;
                    if (root!=null && root.isAbsolute() && root.getParent()!=null) return root;
                } catch (ReflectiveOperationException | RuntimeException ignored) { }
            }
        }
        String id=volume.getUuid();
        if (id!=null && id.matches("[A-Za-z0-9_-]+")) {
            File root=new File("/storage",id);
            if (volume.equals(manager.getStorageVolume(root))) return root;
        }
        File[] roots=new File("/storage").listFiles();
        if (roots!=null) for (File f:roots) {
            if (volume.equals(manager.getStorageVolume(f))) return f;
        }
        return null;
    }

    static List<Drive> drives(Context c) {
        List<Drive> out=new ArrayList<>();
        StorageManager sm=c.getSystemService(StorageManager.class);
        if (sm==null) return out;
        boolean accessProbe=((RecorderApp)c.getApplicationContext()).accessProbe();
        File[] appDirs=externalFiles(c,null);
        File[] movies=accessProbe?externalFiles(c,Environment.DIRECTORY_MOVIES):null;
        try {
            for (StorageVolume v:sm.getStorageVolumes()) {
                if (v.isPrimary() || !v.isRemovable() || v.isEmulated() ||
                        !Environment.MEDIA_MOUNTED.equals(v.getState())) continue;
                File root=null;
                try { root=rootOf(sm,v); } catch (RuntimeException ignored) { }
                Drive drive=new Drive(v.getDescription(c),root,c.getPackageName());
                out.add(drive);
                for (File dir:appDirs) {
                    if (belongs(sm,v,root,dir) && Files.isDirectory(dir.toPath(),LinkOption.NOFOLLOW_LINKS)) {
                        drive.appFiles=dir;
                        break;
                    }
                }
                if (drive.appFiles==null && drive.expectedFiles!=null &&
                        Files.isDirectory(drive.expectedFiles.toPath(),LinkOption.NOFOLLOW_LINKS)) {
                    drive.appFiles=drive.expectedFiles;
                }
                if (drive.appFiles==null && (accessProbe || legacy())) {
                    if (movies==null) movies=externalFiles(c,Environment.DIRECTORY_MOVIES);
                    for (File movie:movies) {
                        if (!belongs(sm,v,root,movie)) continue;
                        File files=movie.getParentFile();
                        if (files!=null && Files.isDirectory(files.toPath(),LinkOption.NOFOLLOW_LINKS)) {
                            drive.appFiles=files;
                            break;
                        }
                    }
                }
                if (!accessProbe) {
                    if (drive.appFiles!=null) {
                        File scoped=new File(drive.appFiles,RECORDS);
                        if (Files.isDirectory(scoped.toPath(),LinkOption.NOFOLLOW_LINKS)) drive.add(scoped);
                    }
                    continue;
                }
                for (File movie:movies) {
                    if (belongs(sm,v,root,movie)) drive.add(new File(movie,"CamRecorder"));
                }
                if (legacy() && root!=null && root.isDirectory()) {
                    File prepared=new File(root,"Android/data/"+c.getPackageName()+"/files/Movies/CamRecorder");
                    if (prepared.isDirectory()) drive.add(prepared);
                    File publicPath=new File(root,RecorderApp.publicDir(c));
                    if (shared(c) || publicPath.isDirectory()) drive.add(publicPath);
                    drive.add(prepared);
                }
                if (legacy()) alternateDirs(c,sm,v,drive);
            }
        } catch (RuntimeException e) { android.util.Log.w("CamRecorder","USB",e); }
        return out;
    }

    static boolean available(File dir) {
        File f=dir;
        while (f!=null && !f.exists()) f=f.getParentFile();
        return f!=null && f.isDirectory() && f.canWrite() && f.canRead();
    }

    static final String VERIFIED="запись и чтение проверены";

    static void ensureFolder(File directory, File mount) throws IOException {
        if (mount == null) {
            Files.createDirectories(directory.toPath());
            return;
        }
        // The mount point belongs to Android. Never recreate it after eject.
        java.nio.file.Path base = mount.toPath().normalize();
        if (!Files.readAttributes(base, java.nio.file.attribute.BasicFileAttributes.class).isDirectory())
            throw new IOException("Папка недоступна · "+mount);
        java.nio.file.Path target = directory.toPath().normalize();
        if (!target.startsWith(base)) throw new IOException("Папка вне флешки");
        java.nio.file.Path current = base;
        for (java.nio.file.Path name : base.relativize(target)) {
            current = current.resolve(name);
            // Existing directories can be usable even if their parent forbids mkdir.
            if (Files.isDirectory(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                Files.createDirectory(current);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                if (!Files.isDirectory(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw e;
            }
        }
    }

    static String probe(File directory, File mount) {
        try {
            ensureFolder(directory,mount);
            return probeExisting(directory);
        } catch (IOException | RuntimeException e) { return HardwareDiagnostics.error(e); }
    }

    static String probeExisting(File directory) {
        File f=null;
        try {
            f=File.createTempFile("h9check-", ".tmp",directory);
            try (FileOutputStream out=new FileOutputStream(f)) {
                out.write(0x39);
                out.getFD().sync();
            }
            try (FileInputStream in=new FileInputStream(f)) {
                if (in.read()!=0x39 || in.read()!=-1) return "ошибка чтения";
            }
            if (!f.delete()) return "не удалось удалить пробный файл";
            f=null;
            return VERIFIED;
        } catch (IOException | RuntimeException e) { return HardwareDiagnostics.error(e); }
        finally { if (f!=null) f.delete(); }
    }

    static String describe(Context app) {
        StringBuilder out=new StringBuilder();
        File internal=new File(app.getFilesDir(),"clips");
        out.append("Память ГУ · ").append(probe(internal,null))
           .append(String.format(Locale.ROOT," · свободно %.1f ГиБ",app.getFilesDir().getUsableSpace()/1073741824.0));
        boolean accessProbe=((RecorderApp)app.getApplicationContext()).accessProbe();
        if (accessProbe && legacy()) out.append("\nДоступ к общим папкам Android 9 — ").append(shared(app)?"выдан":"не выдан");
        StorageManager manager=app.getSystemService(StorageManager.class);
        int count=0;
        for (StorageVolume v:manager.getStorageVolumes()) {
            if (!v.isRemovable()) continue;
            count++;
            if (!Environment.MEDIA_MOUNTED.equals(v.getState())) out.append("\n").append(v.getDescription(app))
                .append(" · ").append(Environment.MEDIA_MOUNTED_READ_ONLY.equals(v.getState())?"только чтение":v.getState());
        }
        if (count==0) out.append("\nСъёмные тома не обнаружены");
        for (Drive d:drives(app)) {
            out.append("\n").append(d.name).append(" · подключён · ").append(d.root==null?"путь не выдан":d.root);
            if (!accessProbe) {
                boolean verified=false;
                try {
                    ArchiveDirectory.Direct archive=openRecords(d);
                    verified=true;
                    out.append("\n  ").append(archive.path()).append(" · ").append(VERIFIED);
                } catch (IOException | RuntimeException e) {
                    out.append("\n  ").append(HardwareDiagnostics.error(e));
                }
                String attempt=PieUsbFolder.diagnostic(d,verified);
                if (attempt!=null) out.append("\n  mount.mkdirs · ").append(attempt);
                continue;
            }
            if (d.paths.isEmpty()) out.append("\n  Каталог для записи не найден");
            for (File path:d.paths) {
                String result=probe(path,d.root);
                out.append("\n  ").append(path).append(" · ").append(result);
                if (VERIFIED.equals(result)) break;
            }
        }
        return out.toString();
    }
}
