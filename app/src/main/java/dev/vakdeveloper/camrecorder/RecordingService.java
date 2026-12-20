package dev.vakdeveloper.camrecorder;

import android.app.*;
import android.content.*;
import android.hardware.camera2.CameraManager;
import android.os.*;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import java.util.*;

public final class RecordingService extends Service {
    static final String START="dev.vakdeveloper.camrecorder.START", STOP="dev.vakdeveloper.camrecorder.STOP",
            SAVE="dev.vakdeveloper.camrecorder.SAVE";
    private final LocalBinder binder=new LocalBinder();
    final class LocalBinder extends Binder { RecordingService service() { return RecordingService.this; } }
    static final String CHANNEL="camera-recording";
    private HandlerThread thread;
    private Handler worker;
    private ClipStore store;
    private CameraInputs cameras;
    private H9Camera h9;
    private DriveMonitor monitor;
    private GwmIgnition ignition;
    private GwmIgnition.Listener currentListener;
    private volatile boolean automatic;
    private final BroadcastReceiver shutdown=new BroadcastReceiver() {
        @Override public void onReceive(Context context,Intent intent) {
            if (!Intent.ACTION_SHUTDOWN.equals(intent.getAction()) || !active) return;
            PendingResult pending=goAsync();
            worker.postAtFrontOfQueue(() -> {
                try { finish("Запись остановлена",true); }
                finally { pending.finish(); }
            });
        }
    };
    private volatile boolean checking;
    private boolean sampleMode;
    private String sampleEncoder="";
    private List<String> checkIds;
    private final Runnable retryArchive = new Runnable() {
        @Override public void run() {
            if (!active || checking) return;
            ArchiveService.retry(RecordingService.this);
            worker.postDelayed(this, 60000);
        }
    };
    private SegmentEncoder encoder;
    private VideoCanvas canvas;
    private Surface preview;
    private volatile String status="Готов к записи";
    private volatile boolean active, recording;
    private long lastFrame, startedAt;
    private Intent currentStart;
    private boolean waitingUsb;
    private final Runnable usbRetry=new Runnable() {
        @Override public void run() {
            if (!waitingUsb || !active || checking || currentStart==null || canvas!=null) return;
            if (!RecorderStorage.hasMountedUsb(RecordingService.this) && !UsbRecording.fallback(RecordingService.this)) {
                worker.postDelayed(this,1500);
                return;
            }
            waitingUsb=false;
            start(currentStart);
        }
    };
    private final BroadcastReceiver storage=new BroadcastReceiver() {
        @Override public void onReceive(Context context,Intent intent) {
            if (!active || checking || currentStart==null || intent.getData()==null) return;
            if (Intent.ACTION_MEDIA_MOUNTED.equals(intent.getAction())) {
                if (waitingUsb) {
                    worker.removeCallbacks(usbRetry);
                    worker.post(usbRetry);
                }
            } else if (encoder!=null) encoder.ejected(intent.getData().getPath());
        }
    };
    private int interruptions;
    private final Runnable reconnect = () -> {
        if (active && !checking && currentStart != null && canvas == null) start(currentStart);
    };
    private int fps;
    private long nextStorageCheck;
    private long nextTick;
    private CaptureTiming timing;
    private String displayDetail="";

    @Override public void onCreate() {
        super.onCreate();
        store=new ClipStore(this);
        updateChannel();
        thread=new HandlerThread("Camera recording"); thread.start(); worker=new Handler(thread.getLooper());
        registerReceiver(shutdown,new IntentFilter(Intent.ACTION_SHUTDOWN));
        IntentFilter media=new IntentFilter();
        media.addDataScheme("file");
        media.addAction(Intent.ACTION_MEDIA_EJECT);
        media.addAction(Intent.ACTION_MEDIA_REMOVED);
        media.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        media.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        media.addAction(Intent.ACTION_MEDIA_MOUNTED);
        registerReceiver(storage,media,null,worker);
    }
    @Override public IBinder onBind(Intent intent) { return binder; }
    String status() { return status; }
    boolean automatic() { return automatic; }
    boolean active() { return active; }
    boolean recording() { return recording; }
    boolean testing() { return checking; }
    // A preview or a short sample only runs while the activity is bound.
    // No foreground service restart or notification teardown during the test.
    void check(ArrayList<String> ids,boolean sample) {
        if (active) return;
        active=true;
        checking=true;
        sampleMode=sample;
        sampleEncoder="";
        status=sample ? "Подготовка MP4 в памяти ГУ…" : "Подключение камер…";
        Intent intent=new Intent().putStringArrayListExtra("ids",ids).putExtra("check",true);
        worker.post(() -> arm(intent));
    }
    void stopCheck() {
        if (checking) worker.post(() -> { if (checking) finish("Проверка прервана",false); });
    }
    void preview(Surface surface) {
        worker.post(() -> {
            preview=surface;
            if (canvas!=null) canvas.preview(surface);
        });
    }

    @Override public int onStartCommand(Intent intent,int flags,int id) {
        Intent request=intent==null && BootReceiver.enabled(this) ? BootReceiver.request(this) : intent;
        String action = request==null ? "" : request.getAction();
        if (SAVE.equals(action)) {
            java.time.LocalDateTime at = java.time.LocalDateTime.now();
            worker.post(() -> {
                try {
                    VideoArchive.request(store.internal(), at);
                    ArchiveService.status = "Происшествие · запрос сохранён";
                    if (encoder != null && !checking) encoder.requestCut();
                    ArchiveService.kick(this);
                } catch (Exception e) {
                    ArchiveService.status = "Происшествие · " + message(e);
                }
                if (!active) stopSelf(id);
            });
        } else if (START.equals(action)) {
            if (!active) {
                automatic=BootReceiver.enabled(this);
                status=automatic?"Подключение GWM Adapter…":"Подключение камер…";
                startForeground(1,notice(status));
                active=true;
                worker.post(() -> arm(request));
            }
        } else if (STOP.equals(action)) {
            if (automatic) getSharedPreferences("recorder",MODE_PRIVATE).edit().putBoolean("gwmAuto",false).apply();
            worker.post(() -> finish(checking ? "Проверка прервана пользователем" : "Запись остановлена",true));
            return START_NOT_STICKY;
        } else if (!active) stopSelf(id);
        return automatic ? START_STICKY : START_NOT_STICKY;
    }
    private void announce(String text) {
        status=text;
        getSystemService(NotificationManager.class).notify(1,notice(text));
    }
    private void powerChanged(Intent source,IgnitionState.Mode mode,String detail) {
        boolean on=IgnitionState.capture(mode);
        String time=HardwareDiagnostics.time(System.currentTimeMillis());
        SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
        String event=time+" · "+mode+" · "+detail;
        SharedPreferences.Editor edit=prefs.edit().putString("lastPower",event);
        if (on) {
            if (currentStart==null) {
                interruptions=0;
                edit.putString("lastIgnitionOn",event).apply();
                announce("Зажигание включено · подключение камер");
                start(source);
                return;
            }
        } else {
            String pause=mode==IgnitionState.Mode.UNKNOWN ? "GWM · "+detail :
                (mode==IgnitionState.Mode.ACC ? "ACC" : "Зажигание выключено")+" · ожидание запуска";
            if (currentStart!=null) {
                status="Завершение последнего ролика…";
                String result=releaseCapture(pause);
                if (!pause.equals(result)) edit.putString("lastCaptureError",time+" · "+result);
                edit.putString("lastIgnitionStop",event+" · "+result);
                pause=result;
            }
            announce(pause);
        }
        edit.apply();
    }
    private void updateChannel() {
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL,UiLanguage.show("Запись с камер"),NotificationManager.IMPORTANCE_LOW));
    }

    void refreshNotification() {
        worker.post(() -> {
            updateChannel();
            if (active && !checking) {
                getSystemService(NotificationManager.class).notify(1,notice(status.split("\\n",2)[0]));
            }
        });
    }

    private Notification notice(String text) {
        int f=PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT;
        return new Notification.Builder(this,CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online).setContentTitle(UiLanguage.show(automatic?"CamRecorder · по зажиганию":"CamRecorder"))
            .setContentText(UiLanguage.show(text)).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),f))
            .addAction(new Notification.Action.Builder(null,UiLanguage.show("Происшествие"),PendingIntent.getService(this,1,new Intent(this,RecordingService.class).setAction(SAVE),f)).build())
            .addAction(new Notification.Action.Builder(null,UiLanguage.show(automatic?"Отключить автозапись":"Стоп"),PendingIntent.getService(this,2,new Intent(this,RecordingService.class).setAction(STOP),f)).build()).build();
    }
    private void arm(Intent intent) {
        if (!active) return;
        checking=intent.getBooleanExtra("check",false);
        interruptions=0;
        SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
        if (checking) {
            checkIds=intent.getStringArrayListExtra("ids");
            if (checkIds==null || checkIds.isEmpty()) { finish("Источник не выбран",true); return; }
            if (sampleMode) prefs.edit().putString("mp4Test",HardwareDiagnostics.time(System.currentTimeMillis())+
                    " · Пробная запись начата, результат пока не получен").commit();
            // Persist the start before entering the vendor client, even if the process exits there.
            prefs.edit().putLong("checkTime",System.currentTimeMillis())
                .putString("checkSource",new CameraInputs.Choice(checkIds).toString()+(sampleMode?" · MP4 в ГУ":" · без записи"))
                .putString("lastCheck","Проверка начата, итог пока не получен").remove("checkFrames").commit();
            startedAt=0;
        }
        if (!checking) {
            ArchiveService.kick(this);
            worker.postDelayed(retryArchive,60000);
        }
        if (automatic && !checking) {
            GwmIgnition.Listener listener=new GwmIgnition.Listener() {
                @Override public void changed(IgnitionState.Mode mode,String detail) {
                    worker.post(() -> {
                        if (active && ignition!=null && currentListener==this) powerChanged(intent,mode,detail);
                    });
                }
            };
            currentListener=listener;
            ignition=new GwmIgnition(this,listener);
            ignition.start();
            return;
        }
        if (checking || !prefs.getBoolean("ignition",false)) { start(intent); return; }
        status="Подключение к автомобилю…";
        monitor=new DriveMonitor(worker,new DriveMonitor.Listener() {
            @Override public void state(String pause) {
                if (pause==null) {
                    if (canvas==null && currentStart==null) start(intent);
                } else if (!status.equals(pause)) {
                    String result=releaseCapture(pause);
                    if (!result.equals(pause)) { finish(result,true); return; }
                    status=pause;
                    getSystemService(NotificationManager.class).notify(1,notice(pause));
                }
            }
            @Override public void unavailable(String reason) { finish(reason,true); }
        },prefs.getBoolean("park",false));
        monitor.connect(this);
    }
    private void start(Intent intent) {
        currentStart=intent;
        try {
            ArrayList<String> ids=intent.getStringArrayListExtra("ids");
            if (ids==null || ids.isEmpty()) throw new IllegalStateException("Нет доступных камер");
            if (!checking && !UsbRecording.fallback(this) && !RecorderStorage.hasMountedUsb(this)) {
                waitForUsb(null);
                return;
            }
            SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
            if (!checking || sampleMode) {
                encoder=new SegmentEncoder(this,store,prefs.getInt("segmentMinutes",5),
                        prefs.getInt("mbps",4)*1000000);
            }
            status="Подключение камер…";
            RecorderApp.stage(this,"Подключение камер");
            List<Size> sizes;
            if (ids.size()==1 && ids.get(0).equals("H9")) {
                h9=new H9Camera(this);
                sizes=h9.open();
            } else {
                CameraManager manager=getSystemService(CameraManager.class);
                sizes=new ArrayList<>();
                for (String id:ids) sizes.add(CameraInputs.imageSize(manager.getCameraCharacteristics(id),ids.size()>1));
            }
            fps=prefs.getInt("fps",20);
            Size sourceSize=VideoCanvas.layoutSize(sizes);
            Size videoSize=sourceSize;
            if (encoder!=null) {
                boolean preferHevc=prefs.getBoolean("hevc",false);
                RecorderApp.stage(this,"Запуск видеокодера и открытие файла");
                sourceSize=VideoEncoderOptions.scaled(sourceSize,prefs.getInt("videoScale",100));
                if (sampleMode) {
                    encoder.startSample(sourceSize,fps,preferHevc);
                    sampleEncoder=encoder.configuration();
                } else encoder.start(sourceSize,fps,preferHevc);
                videoSize=encoder.size();
                fps=encoder.fps();
            }
            canvas=new VideoCanvas();
            canvas.open(encoder==null?null:encoder.input(),videoSize.getWidth(),videoSize.getHeight(),
                    prefs.getBoolean("stamp",true),prefs.getBoolean("warp",false),prefs.getBoolean("directions",true));
            List<Surface> inputs=canvas.inputs(sizes,worker,h9);
            canvas.preview(preview);
            if (h9==null) {
                cameras=new CameraInputs(this,worker,reason -> captureFailure(reason));
                cameras.open(ids,inputs);
            }
            lastFrame=SystemClock.elapsedRealtime(); startedAt=lastFrame;
            nextStorageCheck=startedAt;
            timing=new CaptureTiming();
            nextTick=0;
            worker.post(tick);
        } catch (Exception e) { error(e); }
    }
    private final Runnable tick=new Runnable() {
        @Override public void run() {
            if (!active || canvas==null) return;
            long now=SystemClock.elapsedRealtime();
            try {
                if (encoder!=null) {
                    // Remount deadlines also apply while Camera2 or the codec is stalled.
                    encoder.checkWriter();
                    timing=encoder.timing;
                }
                if (nextTick>0) timing.late.add(Math.max(0,now-nextTick)*1_000_000L);
                if (encoder!=null && now>=nextStorageCheck) {
                    long start=System.nanoTime();
                    encoder.checkStorage();
                    timing.storage.since(start);
                    nextStorageCheck=now+1000;
                }
                try {
                    if (encoder!=null) encoder.drain();
                    if (canvas.render(System.nanoTime(),encoder==null?timing:encoder.timing)) {
                        lastFrame=now;
                        if (checking && !sampleMode) status="Проверка · кадры получены";
                        if (encoder!=null) {
                            encoder.drain();
                            encoder.checkStartup(now);
                        }
                    }
                } catch (android.media.MediaCodec.CodecException | SegmentEncoder.RejectedOutput e) {
                    if (encoder==null || !encoder.retryBeforeFirstFrame(canvas,e)) throw e;
                    fps=encoder.fps();
                    if (sampleMode) sampleEncoder=encoder.configuration();
                    startedAt=lastFrame=SystemClock.elapsedRealtime();
                    nextTick=0;
                    worker.post(this);
                    return;
                }
                if (now-lastFrame>8000 && (encoder==null || !encoder.buffering())) {
                    if (automatic || checking || interruptions >= 3)
                        throw new IllegalStateException("Нет кадров с одного или нескольких входов");
                    String retry="Нет кадров · повторное подключение " + (++interruptions) + " из 3";
                    Intent source=currentStart;
                    status=releaseCapture(retry);
                    if (!retry.equals(status)) { finish(status,true); return; }
                    currentStart=source;
                    Log.w("CamRecorder",retry);
                    getSystemService(NotificationManager.class).notify(1,notice(retry));
                    worker.postDelayed(reconnect,3000L*interruptions);
                    return;
                }
                if (now-startedAt>60000 && now-lastFrame<1000) interruptions=0;
                if (checking) {
                    if (sampleMode) {
                        if (encoder.hasFrames()) {
                            recording=true;
                            status="Пробная запись · память ГУ · "+Math.min(10,(now-startedAt)/1000)+" из 10 с";
                        }
                        if (now-startedAt>=10000) {
                            if (!encoder.hasFrames()) throw new IllegalStateException("Кодек не выдал видеоданные");
                            finish(now-lastFrame<2000 ? "Пробная запись завершена" : "Поток прервался",false);
                            return;
                        }
                    } else if (now-startedAt>15000) {
                        finish(now-lastFrame<2000 ? "Проверка завершена. Видеопоток получен." :
                                "Проверка завершена. К концу проверки поток прервался.",true);
                        return;
                    }
                } else if (encoder.hasFrames()) {
                    recording=true;
                    String detail=encoder.detail();
                    if (!detail.equals(displayDetail)) {
                        displayDetail=detail;
                        getSystemService(NotificationManager.class).notify(1,notice(detail));
                    }
                    long seconds=(now-startedAt)/1000;
                    status=detail+String.format(Locale.ROOT,"  ·  %02d:%02d:%02d",seconds/3600,(seconds/60)%60,seconds%60);
                } else if (now-startedAt>12000) throw new IllegalStateException("Кодек не выдал видеоданные");
                long end=SystemClock.elapsedRealtime();
                nextTick=Math.max(end+1,now+(1000+fps-1)/fps);
                worker.postDelayed(this,nextTick-end);
            } catch (Exception e) { error(e); }
        }
    };
    private void error(Exception e) {
        if (!checking && currentStart!=null && usbTimeout(e)) {
            waitForUsb(null);
            return;
        }
        Log.w("CamRecorder","Recording",e);
        RecorderApp.captureError(this,encoder!=null && encoder.hasFrames()?"Запись видео":"Запуск записи",e);
        if (!checking && currentStart!=null && e instanceof UsbRecording.Unavailable) {
            waitForUsb(message(e));
            return;
        }
        captureFailure((checking ? "Проверка не пройдена. " : "Запись остановлена. ")+message(e));
    }

    private static boolean usbTimeout(Throwable error) {
        for (Throwable cause=error;cause!=null;cause=cause.getCause())
            if (cause instanceof UsbFrameWriter.Offline) return true;
        return false;
    }

    private void waitForUsb(String reason) {
        Intent requested=currentStart;
        String pause="Ожидание USB · запись возобновится автоматически";
        String result=releaseCapture(pause);
        currentStart=requested;
        waitingUsb=true;
        boolean mounted=RecorderStorage.hasMountedUsb(this);
        if (reason!=null && mounted) pause+=" · "+reason;
        RecorderApp.remember(this,"usbRecovery",result,8);
        announce(pause);
        worker.postDelayed(usbRetry,mounted?5000:1000);
    }

    private void captureFailure(String reason) {
        if (!automatic || currentStart==null) { finish(reason,true); return; }
        // AIS and storage may become available later than the ignition signal.
        Intent source=currentStart;
        String failure=releaseCapture(reason);
        currentStart=source;
        int seconds=Math.min(60,3 << Math.min(5,interruptions++));
        getSharedPreferences("recorder",MODE_PRIVATE).edit().putString("lastCaptureError",
                HardwareDiagnostics.time(System.currentTimeMillis())+" · "+failure).apply();
        announce("Повтор через "+seconds+" с · "+failure);
        worker.postDelayed(reconnect,seconds*1000L);
    }
    private static String message(Exception e) {
        return e.getMessage()==null ? e.getClass().getSimpleName() : e.getMessage();
    }
    private String releaseCapture(String result) {
        worker.removeCallbacks(tick);
        worker.removeCallbacks(reconnect);
        worker.removeCallbacks(usbRetry);
        waitingUsb=false;
        currentStart=null;
        recording=false;
        // Release the vehicle cameras before waiting for pending USB writes.
        if (cameras!=null) RecorderApp.stage(this,"Отключение камер");
        try { if (cameras!=null) cameras.close(); } catch (RuntimeException e) { Log.w("CamRecorder","Camera close",e); }
        cameras=null;
        try { if (canvas!=null) canvas.close(); } catch (RuntimeException e) { Log.w("CamRecorder","EGL close",e); }
        canvas=null;
        if (h9!=null) {
            try { h9.close(); } catch (RuntimeException | LinkageError e) { result+=" · QCarCam · "+HardwareDiagnostics.error(e); }
            h9=null;
        }
        if (encoder!=null) {
            status="Завершение MP4";
            if (!automatic) RecorderApp.stage(this,"Завершение MP4");
            try {
                encoder.close();
                if (sampleMode && !sampleEncoder.isEmpty()) {
                    RecorderApp.stage(this,"Повторное открытие MP4");
                    result+="\n"+encoder.verifySample()+"\n"+sampleEncoder;
                }
            } catch (Exception e) {
                if (usbTimeout(e)) {
                    result+=" · Кадры из буфера USB не сохранены";
                } else {
                    RecorderApp.captureError(this,"Завершение MP4",e);
                    result+="\nОшибка MP4 · "+message(e);
                }
            }
        }
        encoder=null; displayDetail="";
        return result;
    }
    private void finish(String result,boolean stopService) {
        if (!active) return;
        worker.removeCallbacks(retryArchive);
        boolean wasCheck=checking;
        if (monitor!=null) { monitor.close(); monitor=null; }
        if (ignition!=null) { ignition.close(); ignition=null; currentListener=null; }
        String stats=checking && canvas!=null && startedAt>0
            ? canvas.statistics(checkIds,SystemClock.elapsedRealtime()-startedAt) : "";
        SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
        if (checking) prefs.edit().putString("lastCheck",result+" · завершение сеанса")
            .putString("checkFrames",stats).commit();
        status=releaseCapture(result);
        if (checking) {
            SharedPreferences.Editor edit=prefs.edit().putString("lastCheck",status).putString("checkFrames",stats);
            if (sampleMode) edit.putString("mp4Test",HardwareDiagnostics.time(System.currentTimeMillis())+" · "+status);
            edit.commit();
            sampleMode=false;
            checking=false;
            checkIds=null;
        } else if (active && stopService && !"Запись остановлена".equals(status)) {
            getSharedPreferences("recorder",MODE_PRIVATE).edit()
                .putString("lastCaptureError",HardwareDiagnostics.time(System.currentTimeMillis())+" · "+status).apply();
        }
        if (stopService && !wasCheck) {
            RecorderApp.stage(this,"Завершение фоновой записи");
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        RecorderApp.stage(this,wasCheck?"Проверка окончена · ресурсы освобождены":"Запись окончена · ресурсы освобождены");
        automatic=false;
        active=false;
    }
    @Override public void onDestroy() {
        unregisterReceiver(storage);
        unregisterReceiver(shutdown);
        worker.post(() -> { finish(status,false); thread.quitSafely(); });
        super.onDestroy();
    }
}
