package dev.vakdeveloper.camrecorder;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.*;

public class RecorderApp extends Application {
    boolean accessProbe() { return false; }
    void permissions(android.app.Activity activity) { }
    String additionalSignals(Object manager,java.lang.reflect.Method get) { return ""; }
    void inspect(android.os.Handler worker,java.util.function.Consumer<String> finish) {
        DriveMonitor.inspect(this,worker,finish);
    }
    static String publicDir(Context context) {
        return ((RecorderApp)context.getApplicationContext()).accessProbe() ? "CamRecorder04" : "CamRecorder";
    }
    private static final String LAST_ERROR="failure.txt";
    @Override public void onCreate() {
        super.onCreate();
        UiLanguage.initialize(this);
        IntentFilter media=new IntentFilter();
        media.addDataScheme("file");
        media.addAction(Intent.ACTION_MEDIA_EJECT);
        media.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        media.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        media.addAction(Intent.ACTION_MEDIA_REMOVED);
        media.addAction(Intent.ACTION_MEDIA_MOUNTED);
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context context,Intent intent) {
                String action=intent.getAction();
                if (action==null || intent.getData()==null) return;
                remember(context,"volumeEvents",action.replace("android.intent.action.","")+
                        " · "+intent.getData().getLastPathSegment(),10);
            }
        },media);
        Thread.UncaughtExceptionHandler system=Thread.getDefaultUncaughtExceptionHandler();
        if (system==null) return;
        Thread.setDefaultUncaughtExceptionHandler((thread,failure) -> {
            try (PrintWriter writer=new PrintWriter(openFileOutput(LAST_ERROR,MODE_PRIVATE))) {
                writer.println(HardwareDiagnostics.time(System.currentTimeMillis())+" · "+thread.getName());
                failure.printStackTrace(writer);
            } catch (Throwable ignored) { }
            finally { system.uncaughtException(thread,failure); }
        });
    }
    static void captureError(Context context,String stage,Exception error) {
        String trace=Log.getStackTraceString(error);
        remember(context,"captureErrors",stage+"\n"+trace.substring(0,Math.min(trace.length(),1800)).trim(),4);
    }
    static synchronized void remember(Context context,String key,String detail,int limit) {
        SharedPreferences prefs=context.getSharedPreferences("recorder",MODE_PRIVATE);
        SharedPreferences.Editor edit=prefs.edit();
        for (int i=limit-1;i>0;i--) edit.putString(key+i,prefs.getString(key+(i-1),null));
        edit.putString(key+0,HardwareDiagnostics.time(System.currentTimeMillis())+" · "+detail).apply();
    }
    static void appendEvents(StringBuilder out,SharedPreferences prefs,String key,String title) {
        for (int i=0;prefs.contains(key+i);i++) {
            if (i==0) out.append("\n\n").append(title);
            out.append("\n").append(prefs.getString(key+i,""));
        }
    }
    static void stage(Context context,String text) {
        Log.i("CamRecorder",text);
        context.getSharedPreferences("recorder",MODE_PRIVATE).edit()
            .putString("stage",HardwareDiagnostics.time(System.currentTimeMillis())+" · "+text).commit();
    }
    static String lastError(Context context) {
        try (BufferedReader in=new BufferedReader(new InputStreamReader(context.openFileInput(LAST_ERROR),"UTF-8"))) {
            char[] log=new char[3200];
            int n=in.read(log);
            return n>0 ? new String(log,0,n).trim() : "";
        } catch (IOException e) { return ""; }
    }
}
