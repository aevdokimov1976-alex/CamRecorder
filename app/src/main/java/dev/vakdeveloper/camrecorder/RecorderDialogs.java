package dev.vakdeveloper.camrecorder;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import static dev.vakdeveloper.camrecorder.UiLanguage.show;

final class RecorderDialogs {
    private static final int EXPORT=407;
    private static SharedPreferences prefs(Activity a) { return a.getSharedPreferences("recorder",Context.MODE_PRIVATE); }
    private static CheckBox check(Activity a,LinearLayout parent,String name,String key,boolean initial) {
        CheckBox b=new CheckBox(a); b.setText(show(name)); b.setTextSize(17); b.setChecked(prefs(a).getBoolean(key,initial));
        parent.addView(b); return b;
    }
    private static Spinner number(Activity a, LinearLayout parent, String title,String key,int initial,Integer... options) {
        LinearLayout row=new LinearLayout(a); row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t=new TextView(a); t.setText(show(title)); t.setTextSize(16);
        row.addView(t,new LinearLayout.LayoutParams(0,-2,1));
        Spinner spinner=new Spinner(a);
        ArrayAdapter<Integer> adapter=new ArrayAdapter<>(a,android.R.layout.simple_spinner_item,options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item); spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0,adapter.getPosition(prefs(a).getInt(key,initial))));
        row.addView(spinner); parent.addView(row); return spinner;
    }
    static void settings(MainActivity a) {
        LinearLayout box=new LinearLayout(a); box.setOrientation(LinearLayout.VERTICAL);
        int padding=(int)(20*a.getResources().getDisplayMetrics().density);
        box.setPadding(padding,0,padding,0); ScrollView scroll=new ScrollView(a); scroll.addView(box);
        LinearLayout languageRow=new LinearLayout(a);
        languageRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView languageLabel=new TextView(a);
        languageLabel.setText(UiLanguage.english()?"App language":"Язык приложения");
        languageLabel.setTextSize(16);
        languageRow.addView(languageLabel,new LinearLayout.LayoutParams(0,-2,1));
        Spinner language=new Spinner(a);
        ArrayAdapter<String> languages=new ArrayAdapter<>(a,android.R.layout.simple_spinner_item,
                new String[]{"Русский","English"});
        languages.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        language.setAdapter(languages);
        language.setSelection(UiLanguage.english()?1:0);
        languageRow.addView(language);
        box.addView(languageRow);
        CheckBox updates=check(a,box,UiLanguage.english()?"Check for updates daily":"Проверять обновления раз в сутки","checkUpdates",true);
        boolean en=UiLanguage.english();
        Button channel=new Button(a);
        String[] choices=en?new String[]{"Stable","Beta"}:new String[]{"Стабильный","Тестовый"};
        String title=en?"Update channel":"Канал обновлений";
        Runnable refreshChannel=()->channel.setText(title+" · "+choices[prefs(a).getBoolean("beta",false)?1:0]);
        refreshChannel.run();
        channel.setOnClickListener(v -> new AlertDialog.Builder(a).setTitle(title)
            .setSingleChoiceItems(choices,prefs(a).getBoolean("beta",false)?1:0,(dialog,index)->{
                prefs(a).edit().putBoolean("beta",index==1).apply();
                refreshChannel.run();
                dialog.dismiss();
                AppUpdates.check(a,true);
            }).show());
        box.addView(channel);
        Button checkNow=new Button(a);
        checkNow.setText((UiLanguage.english()?"Check for updates":"Проверить обновления")+" · "+AppUpdates.version(a));
        checkNow.setOnClickListener(v -> AppUpdates.check(a,true));
        box.addView(checkNow);

        boolean captureActive=a.captureActive();
        CheckBox auto=check(a,box,"Автозапись по зажиганию · GWM Adapter","gwmAuto",false);
        if (!BootReceiver.supported(a)) auto.setVisibility(View.GONE);
        else {
            TextView help=new TextView(a);
            help.setText(show("Камеры H9 · запуск при включении зажигания, включая P. При выключении ролик сохраняется. Ожидание возобновляется после загрузки ГУ."));
            box.addView(help);
        }
        Spinner days=number(a,box,"Хранить на USB, дней","days",VideoArchive.DEFAULT_DAYS,1,2,3,4,5,6,7,10,14,21,30,60,90);
        CheckBox reserveHu=check(a,box,"Писать в память ГУ без доступной флешки",UsbRecording.FALLBACK_KEY,false);
        Spinner localLimit=number(a,box,"Архив в памяти ГУ, ГиБ",ClipStore.LOCAL_LIMIT_KEY,
                ClipStore.DEFAULT_LOCAL_GIB,1,2,4,8,16,32);
        Spinner minutes=number(a,box,"Длина ролика, мин","segmentMinutes",5,1,3,5);
        CheckBox directions=check(a,box,UiLanguage.english()?"Camera labels in video":"Подписи камер на видео","directions",true);
        CheckBox stamp=check(a,box,"Дата и время на видео","stamp",true);
        CheckBox warp=check(a,box,"Коррекция «рыбьего глаза» для 4 камер","warp",false);
        CheckBox hevc=check(a,box,"H.265, если доступен","hevc",false);
        CheckBox ignition=check(a,box,"Учитывать зажигание через Android Automotive","ignition",false);
        CheckBox park=check(a,box,"Записывать и в режиме P","park",false);
        park.setEnabled(ignition.isChecked());
        ignition.setOnCheckedChangeListener((v,checked) -> park.setEnabled(checked));
        CheckBox boot=check(a,box,"Запуск штатных камер H9 после загрузки ГУ","boot",false);
        if (!H9Camera.supported() || android.os.Build.VERSION.SDK_INT>29) boot.setVisibility(View.GONE);
        auto.setOnCheckedChangeListener((v,on) -> {
            if (on) { ignition.setChecked(false); boot.setChecked(false); }
            ignition.setEnabled(!on);
            boot.setEnabled(!on);
        });
        auto.setEnabled(!captureActive);
        ignition.setEnabled(!auto.isChecked() && !captureActive);
        park.setEnabled(ignition.isChecked() && !captureActive);
        boot.setEnabled(!auto.isChecked() && !captureActive);
        Spinner mbps=number(a,box,"Битрейт, Мбит/с","mbps",4,2,4,8);
        Spinner fps=number(a,box,"Частота, до кадров/с","fps",20,15,20,25);
        Spinner scale=number(a,box,"Масштаб записи, %","videoScale",100,100,75,50);
        TextView info=new TextView(a); info.setText(show("При отключении USB кадры остаются в оперативной памяти до 10 с. Затем запись приостанавливается до подключения флешки. Если включён резерв, запись продолжится в ГУ. «Остановить» отменяет ожидание.\n«Происшествие» копирует вчерашние и сегодняшние ролики до нажатия. Копии хранятся до ручного удаления."));
        if (captureActive) info.append(show("\nДлина ролика и параметры видео применятся при следующем запуске записи. Режим запуска можно изменить после остановки."));
        info.setPadding(0,padding/2,0,0); box.addView(info);
        if (((RecorderApp)a.getApplication()).accessProbe()) {
            Button usb=new Button(a);
            usb.setAllCaps(false);
            usb.setText(show(UsbFolder.configured(a)?"Сменить папку USB":"Настроить USB"));
            usb.setOnClickListener(view -> a.chooseUsb(null));
            box.addView(usb);
        }
        new AlertDialog.Builder(a).setTitle(show("Настройки записи")).setView(scroll).setNegativeButton(show("Отмена"),null)
            .setPositiveButton(show("Применить"),(d,i) -> {
                SharedPreferences.Editor edit=prefs(a).edit().putBoolean("checkUpdates",updates.isChecked())
                    .putInt("days",(Integer)days.getSelectedItem()).putBoolean("stamp",stamp.isChecked())
                    .putBoolean("directions",directions.isChecked())
                    .putBoolean("hevc",hevc.isChecked()).putBoolean("warp",warp.isChecked())
                    .putBoolean(UsbRecording.FALLBACK_KEY,reserveHu.isChecked())
                    .putInt(ClipStore.LOCAL_LIMIT_KEY,(Integer)localLimit.getSelectedItem())
                    .putInt("segmentMinutes",(Integer)minutes.getSelectedItem()).putInt("mbps",(Integer)mbps.getSelectedItem())
                    .putInt("fps",(Integer)fps.getSelectedItem()).putInt("videoScale",(Integer)scale.getSelectedItem());
                boolean canChangeMode=!captureActive && !a.captureActive();
                if (canChangeMode) edit.putBoolean("ignition",ignition.isChecked()).putBoolean("park",park.isChecked())
                    .putBoolean("boot",boot.isChecked()).putBoolean("gwmAuto",auto.isChecked());
                edit.apply();
                if (canChangeMode && auto.isChecked()) a.enableAuto();
                ArchiveService.kick(a);
                a.changeLanguage(language.getSelectedItemPosition()==1);
            }).show();
    }
    private static final class SavedClip {
        final String name, source;
        final long size;

        SavedClip(String name,String source,long size) {
            this.name=name;
            this.source=source;
            this.size=size;
        }
        boolean protectedClip() { return name.endsWith("-save.mp4"); }
        boolean sample(ClipStore store) { return store.samples().equals(new File(source).getParentFile()); }
        boolean local(ClipStore store) {
            return sample(store) || store.internal().equals(new File(source).getParentFile());
        }
    }

    static void archive(Activity a) {
        new Thread(() -> {
            Map<String,SavedClip> all=new HashMap<>();
            ClipStore store=new ClipStore(a);
            for (File file : store.completed())
                all.putIfAbsent(file.getName(), new SavedClip(file.getName(),file.getAbsolutePath(),file.length()));
            try {
                UsbFolder usb=UsbFolder.destination(a);
                if (usb!=null) {
                    for (ArchiveDirectory.Entry file : VideoArchive.archivedClips(usb))
                        all.putIfAbsent(file.name(),new SavedClip(file.name(),file.contentUri(),file.size()));
                }
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("CamRecorder","Список роликов USB",e);
            }
            List<SavedClip> files=new ArrayList<>(all.values());
            files.sort(Comparator.comparing(SavedClip::protectedClip).reversed()
                .thenComparing(clip -> clip.name,Comparator.reverseOrder()));
            java.time.format.DateTimeFormatter date=java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy  HH:mm:ss");
            String[] labels=new String[files.size()];
            for (int i=0;i<labels.length;i++) {
                SavedClip clip=files.get(i);
                String location=clip.sample(store)?"ГУ · пробный":clip.local(store)?"ГУ":"USB";
                labels[i]=show(location)+"  ·  "+show(clip.protectedClip()?"Защищён  ·  ":"")+date.format(VideoArchive.started(clip.name))+"  ·  "+
                    String.format(Locale.ROOT,show("%.1f МБ"),clip.size/1048576.0);
            }
            a.runOnUiThread(() -> {
                if (a.isDestroyed() || a.isFinishing()) return;
                AlertDialog.Builder dialog=new AlertDialog.Builder(a).setTitle(show("Архив")).setNegativeButton(show("Закрыть"),null);
                if (files.isEmpty()) dialog.setMessage(show("Завершённых роликов пока нет."));
                else dialog.setItems(labels,(d,i) -> {
                    SavedClip clip=files.get(i);
                    if (!clip.local(store)) { selectExport(a,clip); return; }
                    new AlertDialog.Builder(a).setTitle(labels[i])
                        .setMessage(show("Оригинал в ГУ будет удалён после проверки копии на USB.")+"\n"+clip.name)
                        .setPositiveButton(show("Перенести на USB"),(dialog1,which) -> {
                            try { ArchiveService.transfer(a,clip.name,clip.sample(store)); }
                            catch (RuntimeException e) {
                                Toast.makeText(a,show("Ошибка переноса · "+HardwareDiagnostics.error(e)),Toast.LENGTH_LONG).show();
                            }
                        })
                        .setNeutralButton(show("Сохранить как…"),(dialog1,which) -> selectExport(a,clip))
                        .setNegativeButton(show("Отмена"),null).show();
                });
                dialog.show();
            });
        },"List clips").start();
    }
    private static void selectExport(Activity a,SavedClip clip) {
        Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/mp4").putExtra(Intent.EXTRA_TITLE,clip.name);
        try {
            prefs(a).edit().putString("export",clip.source).apply();
            a.startActivityForResult(create,EXPORT);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(a,show("На ГУ отсутствует системный выбор файла"),Toast.LENGTH_LONG).show();
        }
    }
    static void exportResult(Activity a,int request,int result,Intent data) {
        if (request!=EXPORT) return;
        String path=prefs(a).getString("export",null); prefs(a).edit().remove("export").apply();
        if (result!=Activity.RESULT_OK || data==null || data.getData()==null || path==null) return;
        Uri uri=data.getData();
        Context app=a.getApplicationContext();
        new Thread(() -> {
            String message;
            if (uri.toString().equals(path)) return;
            try (InputStream in=path.startsWith("content://") ?
                        app.getContentResolver().openInputStream(Uri.parse(path)) : new FileInputStream(path);
                    OutputStream out=app.getContentResolver().openOutputStream(uri,"w")) {
                if (in==null || out==null) throw new IOException("Папка недоступна");
                byte[] bytes=new byte[256*1024]; int n;
                while ((n=in.read(bytes))!=-1) out.write(bytes,0,n);
                out.flush(); message="Копия сохранена";
            } catch (Exception e) { message="Ошибка экспорта: "+e.getMessage(); }
            final String text=show(message);
            a.runOnUiThread(() -> Toast.makeText(app,text,Toast.LENGTH_LONG).show());
        },"Export clip").start();
    }
}
