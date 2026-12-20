package dev.vakdeveloper.camrecorder;

import android.content.*;
import android.content.pm.*;
import android.os.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One read-only snapshot of the published adapter service (GW V35 3B11). */
final class GwmRead implements ServiceConnection {
    static final String GET=GwmAdapter.GET;
    private static final AtomicBoolean READING=new AtomicBoolean();
    private final Context context;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final Consumer<String> callback;
    private boolean bound,done;
    private final Runnable timeout=() -> finish("Нет ответа за 4 с");

    GwmRead(Context c,Consumer<String> callback) {
        context=c.getApplicationContext(); this.callback=callback;
    }
    void start() { ui.post(this::bind); }
    private void bind() {
        if (!AccessApp.granted(context,GET)) { finish("GET_DATA не выдано. Запрос к GWM пропущен."); return; }
        try {
            bound=context.bindService(GwmAdapter.intent(context),this,Context.BIND_AUTO_CREATE);
            if (bound) ui.postDelayed(timeout,4000);
            else finish("ГУ не разрешило подключение к GwmAdapterService");
        } catch (PackageManager.NameNotFoundException e) { finish("GwmAdapterService не найдена"); }
        catch (RuntimeException e) { finish(HardwareDiagnostics.error(e)); }
    }
    @Override public void onServiceConnected(ComponentName name,IBinder service) {
        if (done) return;
        if (!GwmAdapter.COMPONENT.equals(name) || service==null) { finish("Неизвестная служба"); return; }
        if (!READING.compareAndSet(false,true)) { finish("Предыдущий запрос ещё выполняется"); return; }
        new Thread(() -> {
            try {
                String answer=read(service);
                ui.post(() -> finish(answer));
            } catch (Exception | LinkageError e) {
                ui.post(() -> finish(HardwareDiagnostics.error(e)));
            } finally { READING.set(false); }
        },"GWM read").start();
    }
    @Override public void onServiceDisconnected(ComponentName n) { finish("Соединение прервано"); }
    @Override public void onNullBinding(ComponentName n) { finish("Служба не выдала интерфейс"); }
    @Override public void onBindingDied(ComponentName n) { finish("Соединение закрыто службой"); }
    private void finish(String text) {
        if (done) return;
        done=true;
        ui.removeCallbacks(timeout);
        if (bound) {
            try { context.unbindService(this); } catch (RuntimeException ignored) { }
        }
        callback.accept(text);
    }
    private String read(IBinder service) throws RemoteException {
        List<String> keys=new ArrayList<>(Arrays.asList("power_mode","power_mode_vld","gear_status","current_gear","engine_state","engine_speed"));
        if (AccessApp.granted(context,AccessApp.SPEED)) keys.add("vehicle_speed");
        if (AccessApp.granted(context,AccessApp.ENERGY)) keys.add("remain_fuel_percentage");
        String[] ids=new String[keys.size()];
        for (int i=0;i<ids.length;i++) ids[i]="car.basic."+keys.get(i);
        String[] data=GwmAdapter.read(context,service,ids);
        if (data==null) return "Служба подключена, getData вернул null";
        if (data.length!=ids.length) return "Размер ответа отличается от запроса · "+data.length+" из "+ids.length;
        StringBuilder s=new StringBuilder("GwmAdapterService · исходные значения");
        int count=0;
        for (int i=0;i<data.length;i++) {
            s.append("\n").append(keys.get(i)).append(" — ");
            String raw=data[i]==null?"":data[i].trim();
            if (raw.isEmpty() || raw.equalsIgnoreCase("null")) s.append("нет данных");
            else {
                count++;
                s.append(raw.substring(0,Math.min(raw.length(),120)).replaceAll("\\p{Cntrl}"," "));
            }
        }
        if (count<ids.length) s.append("\nКэш может заполняться при первом запросе. Нажмите «Обновить» через несколько секунд.");
        return s.toString();
    }
}
