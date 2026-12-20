package dev.vakdeveloper.camrecorder;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.*;
import android.os.*;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.*;
import android.widget.*;
import java.util.*;
import static dev.vakdeveloper.camrecorder.UiLanguage.show;

public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final int USB_PERMISSIONS_SETTINGS=410;
    private static final int BG=0xff101b21, PANEL=0xff1d3037, TEXT=0xffedf6f7;
    private static final int ACCENT=0xff82e3c8, DIM=0xffa2b8bf, STOP=0xffffa78e;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private RecordingService service;
    private TextView status, hint, archiveStatus;
    private Button toggle, incident, settings, source;
    private SurfaceView view;
    private final List<CameraInputs.Choice> options=new ArrayList<>();
    private int selected;
    private Dialog diagnosticDialog;
    private String pendingReport;
    private String pendingUsbReport;
    private Runnable afterStorage;
    private final ServiceConnection connection=new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name,IBinder binder) {
            service=((RecordingService.LocalBinder)binder).service();
            surfaceCreated(view.getHolder());
            if (!service.active()) BootReceiver.resumeAuto(MainActivity.this);
            update();
        }
        @Override public void onServiceDisconnected(ComponentName name) { service=null; }
    };
    private final Runnable poll=new Runnable() {
        @Override public void run() { update(); ui.postDelayed(this,400); }
    };
    private int dp(int v) { return Math.round(v*getResources().getDisplayMetrics().density); }
    private TextView label(String s,int size,int color) {
        TextView v=new TextView(this); v.setText(show(s)); v.setTextSize(size); v.setTextColor(color);
        v.setGravity(Gravity.CENTER_VERTICAL); return v;
    }
    private void tint(Button b,int color) {
        GradientDrawable bg=new GradientDrawable(); bg.setCornerRadius(dp(13)); bg.setColor(color);
        b.setBackground(bg); b.setTextColor(color==PANEL?TEXT:BG);
    }
    private Button button(String title,View.OnClickListener click) {
        Button b=new Button(this); b.setAllCaps(false); b.setText(show(title)); b.setTextSize(16);
        b.setMinHeight(dp(52)); b.setMinimumHeight(dp(52)); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(14),dp(5),dp(14),dp(5)); tint(b,PANEL); b.setOnClickListener(click);
        return b;
    }
    private LinearLayout.LayoutParams flex(int w,int h,float weight) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(w,h,weight); p.setMargins(dp(4),dp(4),dp(4),dp(4)); return p;
    }
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(UiLanguage.localized(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state!=null) {
            pendingReport=state.getString("pendingReport");
            pendingUsbReport=state.getString("pendingUsbReport");
        }
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG); root.setPadding(dp(12),dp(6),dp(12),dp(8));
        LinearLayout top=new LinearLayout(this); top.setGravity(Gravity.CENTER_VERTICAL);
        status=label("Подключение…",16,DIM);
        status.setMaxLines(2);
        source=button("Камера",v -> choose());
        top.addView(source,flex(-2,-2,0)); top.addView(status,flex(0,-2,1));
        root.addView(top);
        FrameLayout monitor=new FrameLayout(this); monitor.setBackgroundColor(0xff050a0e);
        view=new SurfaceView(this); view.getHolder().addCallback(this);
        monitor.addView(view,new FrameLayout.LayoutParams(-1,-1));
        hint=label("",18,DIM); hint.setGravity(Gravity.CENTER); hint.setPadding(dp(18),0,dp(18),0);
        hint.setBackgroundColor(0xff0b1318); monitor.addView(hint,new FrameLayout.LayoutParams(-1,-1));
        root.addView(monitor,flex(-1,0,1));
        archiveStatus=label("",15,DIM);
        archiveStatus.setMaxLines(2);
        archiveStatus.setPadding(dp(6),0,dp(6),0);
        root.addView(archiveStatus);
        HorizontalScrollView actions=new HorizontalScrollView(this); actions.setFillViewport(true);
        LinearLayout row=new LinearLayout(this); actions.addView(row);
        toggle=button("Начать запись",v -> toggle());
        incident=button("Происшествие",v -> {
            ArchiveService.status="Происшествие · подготовка копии…";
            send(RecordingService.SAVE);
            update();
        });
        tint(incident,STOP);
        settings=button("Настройки",v -> RecorderDialogs.settings(this));
        for (Button b:new Button[]{toggle,incident,settings,button("Архив",v -> RecorderDialogs.archive(this)),
                button(probe()?"Доступ ГУ":"Диагностика",v -> diagnostics())}) row.addView(b,flex(-2,-1,1));
        root.addView(actions); setContentView(root);
        refresh();
        if (probe()) {
            if (state==null) ui.post(() -> { if (!isFinishing() && !isDestroyed() && diagnosticDialog==null) diagnostics(); });
        } else if (!UiLanguage.selected(this)) {
            new AlertDialog.Builder(this).setTitle(show("Язык приложения · App language"))
                .setItems(new String[]{"Русский","English"},(dialog,item) -> changeLanguage(item == 1))
                .setCancelable(false).show();
        } else if (!allowed() && (state==null || state.getBoolean("languageChanged"))) {
            requestCamera();
        } else if (state==null && Build.VERSION.SDK_INT>=33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},2);
        }
    }

    boolean foreground;
    @Override protected void onPause(){ foreground=false; super.onPause(); }
    @Override protected void onResume() {
        foreground=true;
        super.onResume();
        if (!probe() && UiLanguage.selected(this) && allowed()) AppUpdates.check(this,false);
    }

    private boolean languageChanged;

    void changeLanguage(boolean english) {
        if (UiLanguage.selected(this) && UiLanguage.english()==english) return;
        if (!UiLanguage.select(this,english)) {
            Toast.makeText(this,english?"Could not save the language":"Не удалось сохранить язык",Toast.LENGTH_LONG).show();
            return;
        }
        languageChanged=true;
        if (service!=null) service.refreshNotification();
        recreate();
    }

    private boolean probe() { return ((RecorderApp)getApplication()).accessProbe(); }
    private boolean allowed() { return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED; }
    private void requestCamera() {
        String[] permissions=Build.VERSION.SDK_INT>=33 ? new String[]{Manifest.permission.CAMERA,Manifest.permission.POST_NOTIFICATIONS} : new String[]{Manifest.permission.CAMERA};
        requestPermissions(permissions,1);
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] results) {
        super.onRequestPermissionsResult(code,names,results);
        if (code==44) { diagnostics(); return; }
        if (code==3) {
            Runnable task=afterStorage;
            afterStorage=null;
            if (task!=null && !isFinishing() && !isDestroyed()) task.run();
        } else {
            refresh();
            if (code==1 && allowed()) BootReceiver.resumeAuto(this);
        }
    }
    private void withStorage(Runnable task) {
        if (!probe() || !RecorderStorage.legacy() || RecorderStorage.shared(this)) { task.run(); return; }
        if (afterStorage!=null) return;
        afterStorage=task;
        try {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE},3);
        } catch (RuntimeException e) {
            afterStorage=null;
            task.run();
        }
    }
    private void refresh() {
        options.clear();
        if (H9Camera.supported()) options.add(new CameraInputs.Choice(Collections.singletonList("H9")));
        try { options.addAll(CameraInputs.choices(getSystemService(CameraManager.class))); }
        catch (CameraAccessException | RuntimeException e) { android.util.Log.w("CamRecorder","Camera list",e); }
        String last=getSharedPreferences("recorder",MODE_PRIVATE).getString("source","");
        selected=0;
        for (int i=0;i<options.size();i++) if (options.get(i).toString().equals(last)) selected=i;
        source.setText(show(options.isEmpty()?"Обновить камеры":options.get(selected).toString()));
        update();
    }
    private void choose() {
        refresh();
        if (options.isEmpty()) { diagnostics(); return; }
        String[] labels=new String[options.size()];
        for(int i=0;i<labels.length;i++) labels[i]=show(options.get(i).toString());
        new AlertDialog.Builder(this).setTitle(show("Источник видео")).setSingleChoiceItems(labels,selected,(d,i) -> {
            selected=i; source.setText(labels[i]);
            getSharedPreferences("recorder",MODE_PRIVATE).edit().putString("source",options.get(i).toString()).apply();
            d.dismiss(); update();
        }).setNegativeButton(show("Закрыть"),null).show();
    }
    boolean captureActive() { return service!=null && service.active(); }

    void enableAuto() {
        getSharedPreferences("recorder",MODE_PRIVATE).edit().remove("source").apply();
        refresh();
        if (allowed()) BootReceiver.resumeAuto(this);
        else requestCamera();
    }
    private void toggle() {
        if (service==null) return;
        if (service.active()) {
            if (service.testing()) service.stopCheck(); else send(RecordingService.STOP);
            return;
        }
        if (!allowed()) { requestCamera(); return; }
        if (BootReceiver.enabled(this)) { enableAuto(); return; }
        if (options.isEmpty()) { refresh(); if (options.isEmpty()) { diagnostics(); return; } }
        startVideo();
    }
    private void startVideo() {
        if (service==null || service.active() || options.isEmpty()) return;
        if (!allowed()) { requestCamera(); return; }
        Intent intent=new Intent(this,RecordingService.class).setAction(RecordingService.START)
            .putStringArrayListExtra("ids",options.get(selected).ids);
        startForegroundService(intent);
    }
    private void test(Dialog dialog,boolean sample) {
        if (service==null || service.active() || options.isEmpty()) return;
        if (!allowed()) { requestCamera(); return; }
        dialog.dismiss();
        service.check(new ArrayList<>(options.get(selected).ids),sample);
        update();
    }
    private void send(String action) {
        startService(new Intent(this,RecordingService.class).setAction(action));
    }
    private void update() {
        boolean busy=service!=null && service.active(), rec=service!=null && service.recording();
        String info=service==null?"Подключение…":service.status();
        String line=busy && service.automatic() && !rec ? "Автозапись · GWM Adapter" : info.split("\n",2)[0];
        line=show(line);
        if (!line.contentEquals(status.getText())) status.setText(line);
        status.setTextColor(rec?ACCENT:DIM);
        toggle.setEnabled(service!=null);
        String action=busy?(service.automatic()?"Отключить автозапись":"Остановить"):allowed()?"Начать запись":"Разрешить камеру";
        action=show(action);
        if (!action.contentEquals(toggle.getText()) || toggle.getTag()==null) {
            toggle.setTag(action); toggle.setText(action); tint(toggle,busy?STOP:ACCENT);
        }
        SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
        String progress=ArchiveService.status;
        if (progress.isEmpty()) progress=prefs.getString("lastArchive","Перенос на USB после закрытия ролика");
        String lastIncident=prefs.getString("lastIncident","");
        if (!lastIncident.isEmpty() && !progress.startsWith("Происшествие")) progress+="   ·   "+lastIncident;
        progress=show(progress);
        if (!progress.contentEquals(archiveStatus.getText())) archiveStatus.setText(progress);
        boolean canReport=service!=null && !service.testing();
        incident.setEnabled(canReport); incident.setAlpha(canReport?1f:0.45f);
        source.setEnabled(!busy); hint.setVisibility(rec || (busy && info.equals("Проверка · кадры получены"))?View.GONE:View.VISIBLE);
        if (busy) hint.setText(show(info));
        else if (!allowed()) hint.setText(show("Разрешите доступ к камере для записи видео"));
        else if (options.isEmpty()) hint.setText(show("Нет доступных видеовходов. Откройте диагностику."));
        else if (!info.equals("Готов к записи") && !info.equals("Запись остановлена")) hint.setText(show(info));
        else hint.setText(show("Ролики по "+prefs.getInt("segmentMinutes",5)+" мин · хранение на USB "+
            prefs.getInt("days",VideoArchive.DEFAULT_DAYS)+" дн.\nПосле запуска можно свернуть приложение"));
    }
    private void diagnostics() {
        if (isFinishing() || isDestroyed()) return;
        if (diagnosticDialog!=null) diagnosticDialog.dismiss();
        Dialog dialog=new Dialog(this,android.R.style.Theme_Material_NoActionBar);
        diagnosticDialog=dialog;
        dialog.setOnDismissListener(d -> { if (diagnosticDialog==dialog) diagnosticDialog=null; });
        LinearLayout body=new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(BG); body.setPadding(dp(12),dp(6),dp(12),dp(8));
        LinearLayout header=new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(label(probe()?"Доступ ГУ · 0.4":"Диагностика",22,TEXT),flex(0,-2,1));
        if (probe()) header.addView(button("Разрешения",v -> ((RecorderApp)getApplication()).permissions(this)),flex(-2,-2,0));
        header.addView(button("Обновить",v -> diagnostics()),flex(-2,-2,0));
        header.addView(button("Закрыть",v -> dialog.dismiss()),flex(-2,-2,0));
        body.addView(header);
        TextView detail=label("Проверяю оборудование ГУ…",16,TEXT);
        detail.setTextIsSelectable(true);
        detail.setPadding(dp(16),dp(12),dp(16),dp(12));
        detail.setLineSpacing(dp(3),1f);
        ScrollView scroll=new ScrollView(this);
        scroll.setBackgroundColor(0xff0b1318); scroll.addView(detail);
        body.addView(scroll,flex(-1,0,1));
        HorizontalScrollView actions=new HorizontalScrollView(this);
        actions.setFillViewport(true);
        LinearLayout row=new LinearLayout(this); actions.addView(row);
        Button speed=button("Скорость USB",v -> checkUsbSpeed(dialog));
        speed.setEnabled(false);
        if (!probe()) row.addView(speed,flex(-2,-1,1));
        if ((service==null || !service.active()) && !options.isEmpty()) {
            row.addView(button("Камеры · 15 с",v -> test(dialog,false)),flex(-2,-1,1));
            row.addView(button("MP4 в ГУ · 10 с",v -> test(dialog,true)),flex(-2,-1,1));
        }
        Button usb=button("TXT на USB",null);
        tint(usb,ACCENT);
        Button local=button("TXT в ГУ",null);
        Button save=button("Сохранить как…",null);
        Button copy=button("Копировать",null);
        for (Button b:new Button[]{usb,local,save,copy}) {
            b.setEnabled(false); b.setAlpha(.45f); row.addView(b,flex(-2,-1,1));
        }
        body.addView(actions); dialog.setContentView(body); dialog.show();
        String selectedName=options.isEmpty()?"нет доступных источников":options.get(selected).toString();
        HardwareDiagnostics.scan(this,selectedName,service==null?"нет связи с записью":service.status(),report -> {
            if (!dialog.isShowing() || isDestroyed()) return;
            detail.setText(highlight(show(report)));
            speed.setEnabled(true);
            for (Button b:new Button[]{usb,local,save,copy}) { b.setEnabled(true); b.setAlpha(1); }
            usb.setOnClickListener(v -> export(usb,report,true));
            local.setOnClickListener(v -> export(local,report,false));
            save.setOnClickListener(v -> { if (DiagnosticExport.choose(this)) pendingReport=report; });
            copy.setOnClickListener(v -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(show("Диагностика"),show(report)));
                Toast.makeText(this,show("Отчёт скопирован"),Toast.LENGTH_SHORT).show();
            });
        });
    }
    private void checkUsbSpeed(Dialog dialog) {
        if (captureActive() || ArchiveService.busy() || !UsbSpeedTest.running.compareAndSet(false,true)) {
            Toast.makeText(this,show("Дождитесь окончания записи, переноса или теста USB"),Toast.LENGTH_LONG).show();
            return;
        }
        Context app=getApplicationContext();
        SharedPreferences prefs=getSharedPreferences("recorder",MODE_PRIVATE);
        AlertDialog wait=new AlertDialog.Builder(this).setTitle(show("Скорость USB"))
                .setMessage(show("Запись и проверка 16 МиБ…")).setNegativeButton(show("Скрыть"),null).show();
        new Thread(() -> {
            String result;
            try {
                ArchiveDirectory usb=ArchiveService.destination(app);
                String drive=usb instanceof ArchiveDirectory.Direct?
                        ((ArchiveDirectory.Direct)usb).path().getAbsolutePath()+"\n":"";
                result=drive+UsbSpeedTest.run(usb,prefs.getInt("mbps",4));
            } catch (Exception e) {
                result="Ошибка теста USB · "+HardwareDiagnostics.error(e);
            } finally { UsbSpeedTest.running.set(false); }
            String text=HardwareDiagnostics.time(System.currentTimeMillis())+" · "+result;
            prefs.edit().putString("usbSpeed",text).apply();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                boolean visible=wait.isShowing();
                wait.dismiss();
                if (!dialog.isShowing()) return;
                diagnostics();
                if (visible) new AlertDialog.Builder(this).setTitle(show("Скорость USB"))
                        .setMessage(show(text)).setPositiveButton(show("Закрыть"),null).show();
            });
        },"USB speed test").start();
    }
    private void export(Button b,String report,boolean usb) {
        CharSequence title=b.getText();
        b.setEnabled(false);
        boolean before=RecorderStorage.shared(this);
        withStorage(() -> {
            b.setText(show("Сохранение…"));
            java.util.function.Consumer<String> done=message -> runOnUiThread(() -> {
                b.setEnabled(true);
                b.setText(title);
                if (message==null || isFinishing() || isDestroyed()) return;
                AlertDialog.Builder result=new AlertDialog.Builder(this).setTitle(show("Экспорт диагностики"))
                    .setMessage(show(message)).setPositiveButton(show("Закрыть"),null);
                if (probe() && usb && !message.startsWith("Отчёт сохранён"))
                    result.setNeutralButton(show("Настроить USB"),(d,i) -> chooseUsb(report));
                result.show();
            });
            if (before!=RecorderStorage.shared(this)) {
                HardwareDiagnostics.scan(this,options.isEmpty()?"нет доступных источников":options.get(selected).toString(),
                    service==null?"нет связи с записью":service.status(),updated -> {
                        if (isDestroyed() || isFinishing()) return;
                        if (usb) DiagnosticExport.toRemovable(this,updated,done);
                        else DiagnosticExport.toLocal(getApplicationContext(),updated,done);
                    });
            } else if (usb) DiagnosticExport.toRemovable(this,report,done);
            else DiagnosticExport.toLocal(getApplicationContext(),report,done);
        });
    }
    void chooseUsb(String report) {
        if (!probe()) return;
        pendingUsbReport=report;
        if (UsbFolder.configured(this)) openUsbPicker();
        else withStorage(this::checkDirectUsb);
    }

    private void checkDirectUsb() {
        new Thread(() -> {
            String failure=null;
            String path=null;
            try {
                Context app=getApplicationContext();
                ArchiveDirectory usb=ArchiveService.destination(app);
                if (usb==null) failure="Подключите флешку";
                else {
                    usb.directory("Diagnostics");
                    if (usb instanceof ArchiveDirectory.Direct) path=((ArchiveDirectory.Direct)usb).path().getPath();
                }
            } catch (java.io.IOException | RuntimeException e) {
                failure=HardwareDiagnostics.error(e);
            }
            String reason=failure;
            String readyPath=path;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (reason!=null) {
                    if ("Подключите флешку".equals(reason)) {
                        Toast.makeText(this,show(reason),Toast.LENGTH_LONG).show();
                    } else if (!UsbFolder.choose(this)) showUsbAccessHelp(reason);
                    return;
                }
                ArchiveService.kick(this);
                String report=pendingUsbReport;
                pendingUsbReport=null;
                if (report!=null) {
                    exportUsbReport(report);
                } else {
                    String message="USB готов к записи. Папка для записи доступна.";
                    if (readyPath!=null) message+="\n\n"+readyPath;
                    new AlertDialog.Builder(this).setTitle(show("Доступ к флешке"))
                        .setMessage(show(message))
                        .setNeutralButton(show("Выбрать папку USB"),(dialog,index) -> openUsbPicker())
                        .setPositiveButton(show("Закрыть"),null).show();
                }
            });
        },"Check USB folder").start();
    }

    private void openUsbPicker() {
        if (!UsbFolder.choose(this)) usbPickerUnavailable();
    }

    void usbPickerUnavailable() { showUsbAccessHelp(null); }

    private void showUsbAccessHelp(String reason) {
        if (isFinishing() || isDestroyed()) return;
        String message="На ГУ недоступен системный выбор папки USB.\n"
                +"Распакуйте USB-архив в корень флешки или сохраните диагностику в память ГУ.";
        if (reason!=null) message+="\n\n"+reason;
        AlertDialog.Builder help=new AlertDialog.Builder(this).setTitle(show("Доступ к флешке"))
                .setMessage(show(message)).setPositiveButton(show("Закрыть"),null);
        if (probe() && RecorderStorage.legacy() && !RecorderStorage.shared(this)) {
            help.setNeutralButton(show("Разрешения Android"),(d,i) -> {
                Intent settingsIntent=new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package",getPackageName(),null));
                try { startActivityForResult(settingsIntent,USB_PERMISSIONS_SETTINGS); }
                catch (ActivityNotFoundException | SecurityException e) {
                    Toast.makeText(this,show("Откройте разрешения приложения в настройках ГУ"),Toast.LENGTH_LONG).show();
                }
            });
        }
        help.show();
    }

    private void exportUsbReport(String report) {
        DiagnosticExport.toRemovable(this,report,message -> runOnUiThread(() -> {
            if (message!=null && !isDestroyed() && !isFinishing()) new AlertDialog.Builder(this)
                .setTitle(show("Экспорт диагностики")).setMessage(show(message)).setPositiveButton(show("Закрыть"),null).show();
        }));
    }
    private void usbResult(int result, Intent data) {
        String report=pendingUsbReport;
        pendingUsbReport=null;
        if (result!=RESULT_OK || data==null) return;
        new Thread(() -> {
            try {
                String volume=UsbFolder.configure(getApplicationContext(),data);
                ArchiveService.kick(getApplicationContext());
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    Toast.makeText(this,show(volume+" · папки созданы, доступ сохранён"),Toast.LENGTH_LONG).show();
                    if (report!=null) exportUsbReport(report);
                });
            } catch (java.io.IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    new AlertDialog.Builder(this).setTitle(show("Доступ к флешке"))
                        .setMessage(show(HardwareDiagnostics.error(e))).setPositiveButton(show("Закрыть"),null).show();
                });
            }
        },"Configure USB folder").start();
    }

    private SpannableString highlight(String report) {
        SpannableString text=new SpannableString(report);
        int start=0;
        for (String line:report.split("\n")) {
            if (!line.isEmpty() && line.equals(line.toUpperCase(Locale.ROOT)) && !line.equals(line.toLowerCase(Locale.ROOT)))
                text.setSpan(new ForegroundColorSpan(ACCENT),start,start+line.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            start+=line.length()+1;
        }
        return text;
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("languageChanged",languageChanged);
        out.putString("pendingReport",pendingReport);
        out.putString("pendingUsbReport",pendingUsbReport);
    }
    @Override protected void onDestroy() {
        if (diagnosticDialog!=null) diagnosticDialog.dismiss();
        super.onDestroy();
    }
    @Override protected void onStart() {
        super.onStart(); ArchiveService.kick(this); bindService(new Intent(this,RecordingService.class),connection,BIND_AUTO_CREATE); ui.post(poll);
    }
    @Override protected void onStop() {
        ui.removeCallbacks(poll);
        if (service!=null) { service.stopCheck(); service.preview(null); }
        unbindService(connection); service=null; super.onStop();
    }
    @Override public void surfaceCreated(SurfaceHolder h) { if (service!=null && h.getSurface().isValid()) service.preview(h.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder h,int f,int w,int height) { surfaceCreated(h); }
    @Override public void surfaceDestroyed(SurfaceHolder h) { if (service!=null) service.preview(null); }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request==USB_PERMISSIONS_SETTINGS) {
            if (probe() && RecorderStorage.shared(this)) checkDirectUsb();
        } else if (request==UsbFolder.REQUEST) {
            usbResult(result,data);
        } else if (request==DiagnosticExport.REQUEST) {
            if (result==RESULT_OK && data!=null && data.getData()!=null && pendingReport!=null)
                DiagnosticExport.toDocument(this,data.getData(),pendingReport);
            pendingReport=null;
        } else RecorderDialogs.exportResult(this,request,result,data);
    }
}
