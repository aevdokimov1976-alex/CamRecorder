package dev.vakdeveloper.camrecorder;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.os.Environment;
import android.widget.Toast;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.function.Consumer;

final class DiagnosticExport {
    static final int REQUEST=408;
    private static String fileName() {
        String time=new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.ROOT).format(new Date());
        return "CamRecorder_Diagnostics_"+time+".txt";
    }
    private static byte[] encode(String report) {
        return ("\ufeff"+UiLanguage.show(report).replace("\n","\r\n")+"\r\n").getBytes(StandardCharsets.UTF_8);
    }

    static void toRemovable(Activity a,String report,Consumer<String> done) {
        new Thread(() -> {
            boolean accessProbe=((RecorderApp)a.getApplication()).accessProbe();
            if (!accessProbe || UsbFolder.configured(a)) {
                try {
                    ArchiveDirectory selected = ArchiveService.destination(a);
                    if (selected == null) {
                        done.accept(accessProbe?"Выбранная флешка отключена. Подключите её или выберите папку USB.":
                                "Подключите флешку");
                    } else {
                        ArchiveDirectory diagnostics=selected.directory("Diagnostics");
                        String name=saveReport(diagnostics,report);
                        String saved=diagnostics instanceof ArchiveDirectory.Direct?
                                new File(((ArchiveDirectory.Direct)diagnostics).path(),name).getPath():
                                "Diagnostics/"+name;
                        done.accept("Отчёт сохранён и проверен\n"+saved);
                    }
                } catch (IOException | RuntimeException e) {
                    done.accept("Ошибка записи в выбранную папку USB · "+HardwareDiagnostics.error(e));
                }
                return;
            }
            List<RecorderStorage.Drive> drives=RecorderStorage.drives(a);
            if (drives.isEmpty()) {
                done.accept("Нет подключённых съёмных томов для записи. Проверьте подключение или нажмите «Сохранить как…».");
            } else if (drives.size()==1) {
                writeDrive(a,drives.get(0),report,done);
            } else {
                String[] labels=new String[drives.size()];
                for (int i=0;i<labels.length;i++) {
                    RecorderStorage.Drive d=drives.get(i);
                    labels[i]=d.name+(d.root==null?"":"\n"+d.root);
                }
                a.runOnUiThread(() -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    new AlertDialog.Builder(a).setTitle(UiLanguage.show("Выберите накопитель"))
                        .setItems(labels,(dialog,i) -> new Thread(() -> writeDrive(a,drives.get(i),report,done),"Save USB report").start())
                        .setOnCancelListener(dialog -> done.accept(null))
                        .setNegativeButton(UiLanguage.show("Отмена"),(dialog,i) -> done.accept(null)).show();
                });
            }
        },"Find report volume").start();
    }

    private static void writeDrive(Context app,RecorderStorage.Drive drive,String report,Consumer<String> done) {
        StringBuilder errors=new StringBuilder(drive.name+" · подключён, сохранить отчёт не удалось.");
        List<File> candidates=new ArrayList<>(drive.paths);
        if (drive.root!=null && RecorderStorage.shared(app)) {
            File publicPath=new File(drive.root,RecorderApp.publicDir(app));
            if (candidates.remove(publicPath)) candidates.add(0,publicPath);
        }
        for (File dir:candidates) {
            boolean mounted=false;
            for (RecorderStorage.Drive current:RecorderStorage.drives(app))
                if (current.paths.contains(dir)) mounted=true;
            if (!mounted) continue;
            try {
                File diagnostics=new File(dir,"Diagnostics");
                RecorderStorage.ensureFolder(diagnostics,drive.root);
                File saved=writeVerified(diagnostics,encode(report));
                done.accept("Отчёт сохранён и проверен\n"+saved);
                return;
            } catch (IOException | RuntimeException e) {
                errors.append("\n").append(dir).append(" · ").append(HardwareDiagnostics.error(e));
            }
        }
        if (RecorderStorage.legacy() && !RecorderStorage.shared(app))
            errors.append("\nДоступ к общим папкам не выдан.");
        done.accept(errors+"\nВыберите папку USB для доступа на запись или сохраните TXT в память ГУ.");
    }

    static void toLocal(Context app,String report,Consumer<String> done) {
        new Thread(() -> {
            String warning="";
            if (RecorderStorage.shared(app)) {
                try {
                    File downloads=Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    File saved=save(new File(downloads,RecorderApp.publicDir(app)),report);
                    done.accept("Отчёт сохранён и проверен\n"+saved);
                    return;
                } catch (IOException | RuntimeException e) {
                    warning="Загрузки недоступны · "+HardwareDiagnostics.error(e)+"\n";
                }
            }
            try {
                File saved=save(new File(app.getFilesDir(),"Diagnostics"),report);
                done.accept(warning+"Копия сохранена в закрытой папке приложения.\n"+saved+
                    "\nДля передачи используйте «Копировать» или «Сохранить как…».");
            } catch (IOException | RuntimeException e) {
                done.accept(warning+"Ошибка записи в память ГУ · "+HardwareDiagnostics.error(e));
            }
        },"Save local report").start();
    }

    private static File save(File dir,String report) throws IOException {
        RecorderStorage.ensureFolder(dir,null);
        return writeVerified(dir,encode(report));
    }

    private static synchronized File writeVerified(File directory,byte[] bytes) throws IOException {
        String name=fileName();
        File target=new File(directory,name);
        for (int i=1;target.exists();i++) target=new File(directory,name.replace(".txt","_"+i+".txt"));
        File temp=File.createTempFile(".diagnostics-",".tmp",directory);
        try {
            try (FileOutputStream stream=new FileOutputStream(temp)) {
                stream.write(bytes);
                stream.getFD().sync();
            }
            try (DataInputStream input=new DataInputStream(new FileInputStream(temp))) {
                byte[] copy=new byte[bytes.length];
                input.readFully(copy);
                if (input.read()!=-1 || !Arrays.equals(bytes,copy)) throw new IOException("Содержимое файла повреждено");
            }
            if (target.exists() || !temp.renameTo(target)) throw new IOException("Не удалось завершить сохранение отчёта");
            return target;
        } finally { if (temp.exists()) temp.delete(); }
    }

    private static String saveReport(ArchiveDirectory dir, String report) throws IOException {
        String name = fileName();
        String tempName = "cam-report-"+UUID.randomUUID()+".txt";
        byte[] bytes = encode(report);
        ArchiveDirectory.Entry temp = dir.create(tempName,"text/plain");
        boolean saved = false;
        try {
            try (FileOutputStream out = temp.write()) {
                out.write(bytes);
                out.getFD().sync();
            }
            if (dir.find(name) != null) name = name.replace(".txt","_"+UUID.randomUUID()+".txt");
            ArchiveDirectory.Entry target = temp.rename(name);
            saved = true;
            try (DataInputStream in = new DataInputStream(target.read())) {
                byte[] copy = new byte[bytes.length];
                in.readFully(copy);
                if (in.read()!=-1 || !Arrays.equals(bytes,copy)) throw new IOException("Содержимое отчёта повреждено");
            }
            return name;
        } finally {
            if (!saved) {
                try { temp.delete(); } catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    static boolean choose(Activity a) {
        Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE,fileName());
        try {
            a.startActivityForResult(create,REQUEST);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            Toast.makeText(a,UiLanguage.show("Выбор файла недоступен. Используйте «TXT на USB» или «TXT в ГУ»."),Toast.LENGTH_LONG).show();
            return false;
        }
    }

    static void toDocument(Activity a,Uri uri,String report) {
        Context app=a.getApplicationContext();
        new Thread(() -> {
            String message;
            try (OutputStream stream=app.getContentResolver().openOutputStream(uri,"wt")) {
                if (stream==null) throw new IOException("Папка недоступна");
                stream.write(encode(report));
                stream.flush();
                message="Отчёт сохранён в выбранной папке";
            } catch (IOException | RuntimeException e) { message="Ошибка экспорта. "+HardwareDiagnostics.error(e); }
            String result=message;
            a.runOnUiThread(() -> Toast.makeText(app,result,Toast.LENGTH_LONG).show());
        },"Save report document").start();
    }
}
