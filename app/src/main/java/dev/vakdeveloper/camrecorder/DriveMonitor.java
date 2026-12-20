package dev.vakdeveloper.camrecorder;

import android.content.*;
import android.os.*;
import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Optional read-only Android Automotive property service. Some head units omit android.car. */
final class DriveMonitor implements ServiceConnection {
    interface Listener {
        void state(String pauseReason);
        void unavailable(String reason);
    }
    private static final int IGNITION_STATE=0x11400409, GEAR_SELECTION=0x11400400;
    private final Handler handler;
    private final Listener listener;
    private Consumer<String> inspection;
    private RecorderApp app;
    private final boolean park;
    private Object car, properties;
    private Method getProperty;
    private boolean closed;
    private final Runnable timeout=() -> unavailable("Нет соединения с Android Automotive");

    DriveMonitor(Handler handler, Listener listener,boolean park) {
        this.handler=handler; this.listener=listener; this.park=park;
    }
    static void inspect(Context context, Handler handler, Consumer<String> result) {
        DriveMonitor monitor=new DriveMonitor(handler,null,false);
        monitor.app=(RecorderApp)context.getApplicationContext();
        monitor.inspection=result;
        monitor.connect(context);
    }
    void connect(Context context) {
        try {
            Class<?> type=Class.forName("android.car.Car");
            car=type.getMethod("createCar",Context.class,ServiceConnection.class,Handler.class)
                .invoke(null,context,this,handler);
            if (car==null) { unavailable("Служба автомобиля недоступна"); return; }
            handler.postDelayed(timeout,inspection==null ? 12000 : 4000);
            type.getMethod("connect").invoke(car);
        } catch (ClassNotFoundException e) {
            unavailable("Приложению недоступна библиотека android.car");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            unavailable("Не удалось подключиться к android.car"+causeForReport(e));
        }
    }
    private String causeForReport(Throwable e) {
        if (inspection==null) return "";
        return " ("+HardwareDiagnostics.error(e.getCause()==null ? e : e.getCause())+")";
    }
    @Override public void onServiceConnected(ComponentName name,IBinder binder) {
        handler.post(() -> {
            if (closed) return;
            handler.removeCallbacks(timeout);
            try {
                properties=car.getClass().getMethod("getCarManager",String.class).invoke(car,"property");
                getProperty=properties.getClass().getMethod("getProperty",Class.class,int.class,int.class);
                if (inspection!=null) {
                    report("Зажигание — "+signal(IGNITION_STATE)+"\nСелектор КПП — "+signal(GEAR_SELECTION)
                        + app.additionalSignals(properties,getProperty));
                    return;
                }
                read.run();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                unavailable("Служба свойств автомобиля недоступна"+causeForReport(e));
            }
        });
    }
    private int value(int id) throws ReflectiveOperationException {
        Object v=getProperty.invoke(properties,Integer.class,id,0);
        if (v==null || (int)v.getClass().getMethod("getStatus").invoke(v)!=0) return 0;
        return (int)v.getClass().getMethod("getValue").invoke(v);
    }
    private String signal(int id) {
        try {
            Object sample=getProperty.invoke(properties,Integer.class,id,0);
            if (sample==null) return "служба вернула null";
            int status=(int)sample.getClass().getMethod("getStatus").invoke(sample);
            if (status!=0) return "значение недоступно · статус "+status;
            Object data=sample.getClass().getMethod("getValue").invoke(sample);
            if (!(data instanceof Integer)) return "значение не получено";
            int raw=(int)data;
            if (raw==0) return "не определено (0)";
            if (id==IGNITION_STATE) {
                String[] modes={"", "LOCK", "OFF", "ACC", "ON", "START"};
                if (raw>0 && raw<modes.length) return modes[raw]+" ("+raw+")";
            } else {
                switch (raw) {
                    case 1: return "N (1)";
                    case 2: return "R (2)";
                    case 4: return "P (4)";
                    case 8: return "D (8)";
                }
            }
            return "получено значение "+raw;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return "недоступно"+causeForReport(e);
        }
    }
    private void report(String text) {
        close();
        inspection.accept(text);
    }
    private final Runnable read=new Runnable() {
        @Override public void run() {
            if (closed) return;
            try {
                int ignition=value(IGNITION_STATE);
                if (ignition<1 || ignition>5) { unavailable("ГУ не сообщает зажигание"); return; }
                String reason=null;
                if (ignition<4) reason="Ожидание зажигания";
                else if (!park) {
                    int gear=value(GEAR_SELECTION);
                    if (gear==0) { unavailable("ГУ не сообщает положение КПП"); return; }
                    if (gear==4) reason="Пауза в режиме P";
                }
                listener.state(reason);
                if (!closed) handler.postDelayed(this,1500);
            } catch (ReflectiveOperationException | RuntimeException e) { unavailable("ГУ не разрешило чтение зажигания или КПП"); }
        }
    };
    @Override public void onServiceDisconnected(ComponentName name) { handler.post(() -> unavailable("Потеряна связь с автомобилем")); }
    private void unavailable(String reason) {
        if (closed) return;
        if (inspection!=null) report(reason+". Зажигание и КПП недоступны.");
        else listener.unavailable(reason+". Отключите учёт зажигания для ручного запуска.");
    }
    void close() {
        closed=true; handler.removeCallbacks(read); handler.removeCallbacks(timeout);
        if (car!=null) {
            try { car.getClass().getMethod("disconnect").invoke(car); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { }
        }
    }
}
