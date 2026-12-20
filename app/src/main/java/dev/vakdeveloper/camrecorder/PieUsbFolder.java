package dev.vakdeveloper.camrecorder;

import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Pie can list an attached USB volume but omit it from getExternalFilesDirs(). */
final class PieUsbFolder {
    private static final String INTERFACE = "android.os.storage.IStorageManager";
    // Android 9 IStorageManager.aidl: mkdirs(String callingPkg, String path) = 34.
    // Verified TRANSACTION_mkdirs = 35 in 3B11 build 80. Never use this ABI on other APIs.
    private static final int MKDIRS = IBinder.FIRST_CALL_TRANSACTION + 34;
    private static final ConcurrentHashMap<File,String> attempts = new ConcurrentHashMap<>();

    static synchronized void prepare(RecorderStorage.Drive drive) {
        File files = drive.expectedFiles;
        if (Build.VERSION.SDK_INT != 28 || files == null ||
                Files.isDirectory(files.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        String result = create(drive, files);
        attempts.put(files, HardwareDiagnostics.time(System.currentTimeMillis()) + " · " + result);
        android.util.Log.i("CamRecorder", "mount.mkdirs · " + files + " · " + result);
    }

    // Explicit diagnostics only. Test the service even on a drive prepared on a PC.
    static synchronized String diagnostic(RecorderStorage.Drive drive, boolean verified) {
        File files = drive.expectedFiles;
        if (Build.VERSION.SDK_INT != 28 || files == null) return null;
        String attempt = attempts.get(files);
        if (attempt != null) return attempt;
        if (!verified || !files.equals(drive.appFiles)) return null;
        File test = new File(files, "cam-check-" + UUID.randomUUID());
        String result = create(drive, test);
        if (Files.isDirectory(test.toPath(), LinkOption.NOFOLLOW_LINKS) && !test.delete())
            result += " · Не удалось убрать пробную папку · " + test;
        return "Проверка в готовой папке · " + result;
    }

    private static String create(RecorderStorage.Drive drive, File target) {
        try {
            // Only the app's own files directory on the mounted volume. The service
            // checks the calling UID and allowed paths, and delegates creation to vold.
            if (!drive.root.isDirectory() || !target.getCanonicalFile().equals(target.getAbsoluteFile()))
                throw new IOException("Папка недоступна · " + target);
            IBinder mount = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "mount");
            if (mount == null || !INTERFACE.equals(mount.getInterfaceDescriptor()))
                throw new IOException("mount недоступен");
            mkdirs(mount, drive.packageName, target);
            return Files.isDirectory(target.toPath(), LinkOption.NOFOLLOW_LINKS)
                    ? "Папка создана" : "Папка не появилась";
        } catch (ReflectiveOperationException | RemoteException | IOException | RuntimeException e) {
            return HardwareDiagnostics.error(e);
        }
    }

    private static void mkdirs(IBinder mount, String packageName, File files)
            throws RemoteException, IOException {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(INTERFACE);
            request.writeString(packageName);
            request.writeString(files.getAbsolutePath());
            if (!mount.transact(MKDIRS, request, reply, 0))
                throw new IOException("mount.mkdirs недоступен");
            reply.readException();
        } finally {
            reply.recycle();
            request.recycle();
        }
    }
}
