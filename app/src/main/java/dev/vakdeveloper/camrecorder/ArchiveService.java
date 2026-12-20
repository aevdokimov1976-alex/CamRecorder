package dev.vakdeveloper.camrecorder;

import android.app.*;
import android.content.*;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.io.*;
import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** Separate foreground lifetime so Stop can release the cameras while the last MP4 is copied. */
public final class ArchiveService extends Service {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "USB archive"));
    private static final String CHANNEL = "video-archive";
    private static final int ID = 5;
    static volatile String status = "";
    private static volatile boolean transferring;
    static boolean busy() { return transferring; }

    static void transfer(Context context,String name,boolean sample) {
        context.startForegroundService(new Intent(context,ArchiveService.class)
                .putExtra("moveClip",name).putExtra("sample",sample));
    }

    static void kick(Context context) {
        try {
            context.startForegroundService(new Intent(context, ArchiveService.class));
        } catch (RuntimeException e) {
            status = "Перенос отложен · " + HardwareDiagnostics.error(e);
            Log.w("CamRecorder", status, e);
        }
    }

    static void retry(Context context) {
        if (!transferring && VideoArchive.pending(new File(context.getFilesDir(), "clips"))) kick(context);
    }

    public static final class Mounted extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent intent) {
            if (Intent.ACTION_MEDIA_MOUNTED.equals(intent.getAction())) kick(c);
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notice(String message) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(UiLanguage.show("CamRecorder · архив"))
                .setContentText(UiLanguage.show(message)).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 5, new Intent(this, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, UiLanguage.show("Перенос на USB"),
                NotificationManager.IMPORTANCE_LOW));
        transferring = true;
        String selected=intent==null?null:intent.getStringExtra("moveClip");
        boolean sample=selected!=null && intent.getBooleanExtra("sample",false);
        if (selected!=null) status="Перенос на USB";
        startForeground(ID, notice("Проверка архива"));
        IO.execute(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            Context app = getApplicationContext();
            SharedPreferences prefs = app.getSharedPreferences("recorder", MODE_PRIVATE);
            try {
                ClipStore store = new ClipStore(app);
                store.recover();
                ArchiveDirectory usb = destination(app);
                UsbRecording.recover(app,usb);
                if (selected!=null) {
                    File local=sample?store.samples():store.internal();
                    VideoArchive.forDestination(local,usb,VideoArchive.DEFAULT_DAYS,LocalDateTime.now(),s -> {})
                            .moveSelected(selected);
                    status="Ролик перенесён на USB · SHA-256 OK";
                    return;
                }
                VideoArchive.forDestination(store.internal(), usb, prefs.getInt("days", VideoArchive.DEFAULT_DAYS),
                        LocalDateTime.now(), message -> {
                            status = message;
                            if (message.startsWith("Происшествие · ") && !message.contains(" из "))
                                prefs.edit().putString("lastIncident", message).apply();
                            manager.notify(ID, notice(message));
                        }).run();
            } catch (Exception e) {
                status = (selected==null?"Перенос отложен · ":"Ошибка переноса · ") + HardwareDiagnostics.error(e);
                Log.w("CamRecorder", status, e);
            } finally {
                prefs.edit().putString("lastArchive", status).apply();
                String result=status;
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (selected!=null) android.widget.Toast.makeText(app,UiLanguage.show(result),
                            android.widget.Toast.LENGTH_LONG).show();
                    if (stopSelfResult(id)) transferring = false;
                });
            }
        });
        return START_REDELIVER_INTENT;
    }

    static ArchiveDirectory destination(Context app) throws IOException {
        if (!((RecorderApp)app.getApplicationContext()).accessProbe()) return recordsDestination(app);
        if (UsbFolder.configured(app)) return UsbFolder.destination(app);
        String reason = null;
        for (RecorderStorage.Drive drive : RecorderStorage.drives(app)) {
            for (File path : drive.paths) {
                String probe = RecorderStorage.probe(path,drive.root);
                if (RecorderStorage.VERIFIED.equals(probe)) return new ArchiveDirectory.Direct(path);
                if (reason == null || path.isDirectory()) reason = probe;
            }
            if (reason == null) reason = "каталог недоступен";
        }
        if (reason != null) throw new IOException("USB · " + reason + " · откройте настройку USB");
        return null;
    }

    private static ArchiveDirectory recordsDestination(Context app) throws IOException {
        IOException failure=null;
        for (RecorderStorage.Drive drive:RecorderStorage.drives(app)) {
            try {
                return RecorderStorage.openRecords(drive);
            } catch (IOException e) {
                if (failure==null) failure=e;
            }
        }
        if (failure!=null) throw failure;
        if (RecorderStorage.hasMountedUsb(app)) throw new IOException("Флешка доступна только для чтения");
        return null;
    }
}
