package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.util.Size;
import java.util.*;

final class H9Camera {
    private static final String loadError;
    static {
        String problem=null;
        try { System.loadLibrary("h9"); }
        catch (UnsatisfiedLinkError e) { problem=e.getMessage(); }
        loadError=problem;
    }
    private long session;
    private int[] spec;
    private int[] frames;
    private final Context context;
    H9Camera(Context context) { this.context=context; }
    static boolean supported() { return loadError==null; }
    static String availability() {
        if (!supported()) return "Модуль H9 не загружен — "+loadError;
        try {
            checkClient();
            return "Клиент QCarCam 4.6 загружен. Доступ к кадрам проверяется отдельно.";
        } catch (RuntimeException | LinkageError e) {
            return "Ошибка загрузки клиента QCarCam — "+e.getMessage();
        }
    }
    private static String formatName(int format) {
        String name;
        switch (format) {
            case 0x07080102: name="UYVY"; break;
            case 0x07080402: name="NV12"; break;
            case 0x07080101: name="NV21"; break;
            case 0x07080300: name="RGB888"; break;
            default: name="неизвестный формат";
        }
        return name+" (0x"+Integer.toHexString(format)+")";
    }
    // Persist the enumeration before the first driver open, even if the process
    // terminates in the vendor client. This callback runs on the capture worker.
    private void onInputs(int[] inputs) {
        StringBuilder out=new StringBuilder("Обнаружено входов AIS — ").append(inputs.length/4);
        for (int i=0;i<inputs.length;i+=4) {
            out.append("\n  ID ").append(inputs[i]).append(" · ").append(inputs[i+1]).append("×")
               .append(inputs[i+2]).append(" · ").append(formatName(inputs[i+3]));
        }
        context.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit().putString("aisInputs",out.toString())
            .putString("hardwareReport","QCarCam · список входов получен, запуск камер не подтверждён").commit();
    }
    private void report(String text) {
        context.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit().putString("hardwareReport",text).apply();
    }
    List<Size> open() {
        context.getSharedPreferences("recorder",Context.MODE_PRIVATE).edit()
            .remove("aisInputs").putLong("aisTime",System.currentTimeMillis())
            .putString("hardwareReport","QCarCam · начато подключение к AIS, результат пока не получен").commit();
        try {
            session=connect();
            spec=channels(session);
            frames=new int[spec.length/4];
            List<Size> sizes=new ArrayList<>();
            StringBuilder message=new StringBuilder("QCarCam · входы");
            for (int i=0; i<spec.length; i+=4) {
                Size size=new Size(spec[i+1],spec[i+2]);
                sizes.add(size);
                message.append("\n").append(spec[i]).append(" · ").append(size)
                       .append(" · 0x").append(Integer.toHexString(spec[i+3]));
            }
            report(message.toString());
            return sizes;
        } catch (RuntimeException e) {
            report("QCarCam: "+e.getMessage()); close(); throw e;
        }
    }
    boolean upload(int channel, int texture) {
        boolean received=uploadFrame(session,channel,texture);
        if (received) frames[channel]++;
        return received;
    }
    int inputId(int channel) { return spec[4*channel]; }
    int pixelMode(int channel) {
        switch (spec[4*channel+3]) {
            case 0x07080102: return 1; // UYVY
            case 0x07080402: return 2; // NV12
            case 0x07080101: return 3; // NV21
            default: return 0; // RGB888
        }
    }
    void close() {
        if (session==0) return;
        disconnect(session);
        session=0;
        if (frames!=null) {
            StringBuilder report=new StringBuilder("Последний сеанс QCarCam");
            for (int i=0;i<frames.length;i++) {
                int p=i*4;
                report.append("\nВход ").append(spec[p]).append(" · ").append(spec[p+1]).append("×").append(spec[p+2])
                    .append(" · 0x").append(Integer.toHexString(spec[p+3])).append(" · кадров ").append(frames[i]);
            }
            report(report.toString());
        }
    }
    private static native void checkClient();
    private native long connect();
    private static native int[] channels(long session);
    private static native boolean uploadFrame(long session,int channel,int texture);
    private static native void disconnect(long session);
}
