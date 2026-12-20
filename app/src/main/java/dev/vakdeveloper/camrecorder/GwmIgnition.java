package dev.vakdeveloper.camrecorder;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Binding and deadlines run on the main looper. Blocking Binder reads never run
 * on the UI or encoder thread. At most one vendor request may be outstanding. */
final class GwmIgnition implements ServiceConnection {
    interface Listener { void changed(IgnitionState.Mode mode,String details); }
    private static final String[] KEYS={"car.basic.power_mode","car.basic.power_mode_vld"};
    private static final ExecutorService IO=Executors.newSingleThreadExecutor(r -> new Thread(r,"GWM power"));
    private static final AtomicBoolean BUSY=new AtomicBoolean();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Context app;
    private final Listener listener;
    private final IgnitionState state=new IgnitionState();
    private IBinder service;
    private boolean bound,closed;
    private long bindTime;
    private IgnitionState.Mode sent;
    private String last="",problem="Ожидание GWM Adapter";
    private final Runnable poll=this::poll;

    GwmIgnition(Context context,Listener listener) {
        app=context.getApplicationContext();
        this.listener=listener;
    }
    void start() { main.post(poll); }
    void close() {
        main.post(() -> { closed=true; main.removeCallbacks(poll); unbind(); });
    }
    private void unbind() {
        service=null;
        if (bound) {
            try { app.unbindService(this); } catch (RuntimeException ignored) { }
            bound=false;
        }
    }
    private void bind(long now) {
        unbind();
        bindTime=now;
        try {
            if (app.checkSelfPermission(GwmAdapter.GET)!=PackageManager.PERMISSION_GRANTED) {
                problem="Нет разрешения GET_DATA";
                return;
            }
            bound=app.bindService(GwmAdapter.intent(app),this,Context.BIND_AUTO_CREATE);
            problem=bound?"Ожидание GWM Adapter":"Служба GWM недоступна";
        } catch (PackageManager.NameNotFoundException e) { problem="GwmAdapterService не найдена"; }
        catch (RuntimeException e) { problem=HardwareDiagnostics.error(e); }
    }
    @Override public void onServiceConnected(ComponentName name,IBinder binder) {
        if (closed || !bound || !GwmAdapter.COMPONENT.equals(name)) return;
        service=binder;
        problem="Нет ответа GWM";
        main.removeCallbacks(poll);
        main.post(poll);
    }
    @Override public void onServiceDisconnected(ComponentName n) {
        service=null;
        problem="Потеряна связь с GWM";
        bindTime=SystemClock.elapsedRealtime();
    }
    @Override public void onBindingDied(ComponentName n) { onServiceDisconnected(n); unbind(); }
    @Override public void onNullBinding(ComponentName n) { onBindingDied(n); }

    private void poll() {
        if (closed) return;
        long now=SystemClock.elapsedRealtime();
        if (service==null && (sent==null || now-bindTime>=5000)) bind(now);
        // Also ticks if the remote transaction never returns.
        publish(null,now);
        IBinder target=service;
        if (target!=null && BUSY.compareAndSet(false,true)) {
            IO.execute(() -> {
                try {
                    String[] data=GwmAdapter.read(app,target,KEYS);
                    main.post(() -> {
                        long received=SystemClock.elapsedRealtime();
                        if (closed || service!=target || received-now>2000) return;
                        problem=IgnitionState.decode(data)==IgnitionState.Mode.UNKNOWN ?
                            "Нет достоверного сигнала · "+Arrays.toString(data) : "Нет ответа GWM";
                        publish(data,received);
                    });
                } catch (Exception | LinkageError e) {
                    main.post(() -> {
                        if (closed || service!=target) return;
                        problem=HardwareDiagnostics.error(e);
                        unbind();
                        bindTime=SystemClock.elapsedRealtime();
                    });
                } finally { BUSY.set(false); }
            });
        }
        main.postDelayed(poll,service==null ? 1000 : 500);
    }
    private void publish(String[] data,long now) {
        IgnitionState.Mode mode=state.update(data,now);
        String detail=mode==IgnitionState.Mode.UNKNOWN ? problem :
            "power_mode="+mode.code+", power_mode_vld=1";
        if (mode!=sent || !detail.equals(last)) {
            sent=mode;
            last=detail;
            listener.changed(mode,detail);
        }
    }
}
