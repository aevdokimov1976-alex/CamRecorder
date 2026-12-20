package dev.vakdeveloper.camrecorder;

import android.app.*;
import android.content.Context;
import android.content.pm.*;
import android.os.*;
import android.widget.*;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Consumer;

public final class AccessApp extends RecorderApp {
    private static final String CAR="android.car.permission.";
    static final String SPEED=CAR+"CAR_SPEED", ENERGY=CAR+"CAR_ENERGY";
    private static final String[] REQUESTABLE={SPEED,ENERGY,CAR+"CAR_POWER",CAR+"CAR_POWERTRAIN",
        CAR+"CAR_INFO",CAR+"CAR_EXTERIOR_ENVIRONMENT",CAR+"CAR_ENERGY_PORTS",GwmRead.GET};
    private static final String[] KEY={GwmRead.GET,CAR+"CAR_POWER",CAR+"CAR_POWERTRAIN",SPEED,ENERGY,
        CAR+"CAR_INFO",CAR+"CAR_EXTERIOR_ENVIRONMENT",CAR+"CAR_ENERGY_PORTS",
        "com.gwm.android.adapter.permission.SET_DATA",CAR+"CAR_ENGINE_DETAILED",CAR+"CAR_VENDOR_EXTENSION"};
    @Override boolean accessProbe() { return true; }
    static boolean granted(Context c,String name) {
        return c.checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED;
    }
    @Override void permissions(Activity activity) {
        List<String> ask=new ArrayList<>();
        for (String name:REQUESTABLE) {
            try {
                PermissionInfo info=getPackageManager().getPermissionInfo(name,0);
                if (info.getProtection()==PermissionInfo.PROTECTION_DANGEROUS && !granted(this,name)) ask.add(name);
            } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        }
        AlertDialog.Builder prompt=new AlertDialog.Builder(activity).setTitle("Дополнительные разрешения");
        if (ask.isEmpty()) {
            prompt.setMessage("ГУ не предлагает дополнительных разрешений для выдачи. Выданные права и ограничения указаны в отчёте.")
                .setPositiveButton("Закрыть",null).show();
            return;
        }
        String reason="Для разовой диагностики можно запросить следующие данные.";
        if (ask.contains(SPEED)) reason+="\n\nСкорость · CAR_SPEED. На Android 9 запрос может называться «Местоположение». Координаты приложение не читает.";
        if (ask.contains(ENERGY)) reason+="\n\nУровень топлива · CAR_ENERGY.";
        for (String name:ask) if (!name.equals(SPEED) && !name.equals(ENERGY))
            reason+="\n\nДополнительное право этой прошивки · "+name;
        reason+="\n\nПроверка камер и сохранение работают независимо от этого выбора.";
        prompt.setMessage(reason).setNegativeButton("Отмена",null).setPositiveButton("Запросить",(dialog,which) -> {
            try { activity.requestPermissions(ask.toArray(new String[0]),44); }
            catch (RuntimeException e) { Toast.makeText(activity,HardwareDiagnostics.error(e),Toast.LENGTH_LONG).show(); }
        }).show();
    }

    @Override String additionalSignals(Object properties,Method get) {
        StringBuilder s=new StringBuilder();
        read(s,properties,get,"Передача КПП",0x11400401,Integer.class,"CAR_POWERTRAIN","");
        read(s,properties,get,"Стояночный тормоз",0x11200402,Boolean.class,"CAR_POWERTRAIN","");
        read(s,properties,get,"Скорость",0x11600207,Float.class,"CAR_SPEED"," м/с");
        read(s,properties,get,"Топливо",0x11600307,Float.class,"CAR_ENERGY"," мл");
        read(s,properties,get,"Лючок бака открыт",0x11200308,Boolean.class,"CAR_ENERGY_PORTS","");
        read(s,properties,get,"Температура снаружи",0x11600703,Float.class,"CAR_EXTERIOR_ENVIRONMENT"," °C");
        read(s,properties,get,"Ночной режим",0x11200407,Boolean.class,"CAR_EXTERIOR_ENVIRONMENT","");
        read(s,properties,get,"Модель",0x11100102,String.class,"CAR_INFO","");
        return s.toString();
    }
    private void read(StringBuilder s,Object mgr,Method method,String label,int id,Class<?> type,String permission,String unit) {
        s.append("\n").append(label).append(" — ");
        try {
            if (!granted(this,CAR+permission)) { s.append("нет права ").append(permission); return; }
            Object sample=method.invoke(mgr,type,id,0);
            if (sample==null) { s.append("служба вернула null"); return; }
            int code=(Integer)sample.getClass().getMethod("getStatus").invoke(sample);
            if (code!=0) { s.append("статус ").append(code); return; }
            Object value=sample.getClass().getMethod("getValue").invoke(sample);
            if (!type.isInstance(value)) { s.append("нет значения"); return; }
            if (type==Boolean.class) s.append((Boolean)value?"да":"нет");
            else s.append(value).append(unit);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            s.append(HardwareDiagnostics.error(e.getCause()==null?e:e.getCause()));
        }
    }

    private static String level(PermissionInfo p) {
        String base;
        switch (p.getProtection()) {
            case PermissionInfo.PROTECTION_NORMAL:base="normal";break;
            case PermissionInfo.PROTECTION_DANGEROUS:base="dangerous";break;
            case PermissionInfo.PROTECTION_SIGNATURE:base="signature";break;
            default:base="уровень "+p.getProtection();
        }
        if ((p.getProtectionFlags()&PermissionInfo.PROTECTION_FLAG_PRIVILEGED)!=0) base+="|privileged";
        return base+" (0x"+Integer.toHexString(p.protectionLevel)+")";
    }
    private String row(String name,Set<String> requested) {
        String prefix=name.startsWith(CAR)?name.substring(CAR.length()):name;
        try {
            PermissionInfo info=getPackageManager().getPermissionInfo(name,0);
            String state=granted(this,name)?"выдано":requested.contains(name)?"не выдано":"не запрашивали";
            return prefix+" — "+state+" · "+level(info);
        } catch (PackageManager.NameNotFoundException e) { return prefix+" — не найдено на ГУ"; }
        catch (RuntimeException e) { return prefix+" — "+HardwareDiagnostics.error(e); }
    }
    private String[] inventory() throws PackageManager.NameNotFoundException {
        PackageManager pm=getPackageManager();
        PackageInfo mine=pm.getPackageInfo(getPackageName(),PackageManager.GET_PERMISSIONS);
        Set<String> requested=new TreeSet<>();
        if (mine.requestedPermissions!=null) Collections.addAll(requested,mine.requestedPermissions);
        StringBuilder key=new StringBuilder("ПРАВА ПРИЛОЖЕНИЯ");
        for (String name:KEY) key.append("\n").append(row(name,requested));
        key.append("\nКнопка «Разрешения» показывает доступные запросы.");
        StringBuilder other=new StringBuilder("\n\nПРОЧИЕ ЗАПРОШЕННЫЕ ПРАВА");
        requested.stream().filter(n -> !Arrays.asList(KEY).contains(n)).forEach(n -> other.append("\n").append(row(n,requested)));
        // Scope to vehicle permission definitions. No list of user-installed apps is logged.
        Set<String> names=new TreeSet<>();
        try {
            for (PackageInfo pkg:pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
                if (pkg.permissions==null) continue;
                for (PermissionInfo p:pkg.permissions) {
                    String n=p.name;
                    if (n!=null && (n.startsWith("android.car.") || n.startsWith("com.gwm.") ||
                        n.startsWith("com.beantechs."))) names.add(n);
                }
            }
            other.append("\n\nОБЪЯВЛЕНО НА ГУ · ").append(names.size())
                .append("\nВидимые определения android.car, com.gwm и com.beantechs");
            for (String name:names) {
                other.append('\n').append(name);
                try {
                    PermissionInfo p=pm.getPermissionInfo(name,0);
                    other.append(" · ").append(level(p)).append(" · ").append(p.packageName);
                    if (granted(this,name)) other.append(" · выдано");
                } catch (PackageManager.NameNotFoundException ignored) { other.append(" · нет описания"); }
            }
        } catch (RuntimeException e) { other.append("\nОшибка перечня · ").append(HardwareDiagnostics.error(e)); }
        return new String[]{key.toString(),other.toString()};
    }

    @Override void inspect(Handler worker,Consumer<String> finish) {
        String[] list;
        try { list=inventory(); }
        catch (Exception | LinkageError e) { list=new String[]{HardwareDiagnostics.error(e),""}; }
        new Snapshot(worker,finish,list).start();
    }
    private final class Snapshot {
        final Handler worker,main=new Handler(Looper.getMainLooper());
        final Consumer<String> result;
        final String[] inventory;
        String android,gwm;
        boolean sent;
        final Runnable deadline=() -> send(true);
        Snapshot(Handler worker,Consumer<String> result,String[] inventory) {
            this.worker=worker;this.result=result;this.inventory=inventory;
        }
        void start() {
            main.postDelayed(deadline,5700);
            new GwmRead(AccessApp.this,s -> { gwm=s;send(false); }).start();
            try {
                DriveMonitor.inspect(AccessApp.this,worker,s -> main.post(() -> { android=s;send(false); }));
            } catch (RuntimeException | LinkageError e) {
                main.post(() -> { android=HardwareDiagnostics.error(e);send(false); });
            }
        }
        void send(boolean force) {
            if (sent || (!force && (android==null || gwm==null))) return;
            sent=true;
            main.removeCallbacks(deadline);
            result.accept("\nGWM ADAPTER\n"+(gwm==null?"Нет ответа":gwm)+
                "\n\nANDROID AUTOMOTIVE\n"+(android==null?"Нет ответа":android)+
                "\n\n"+inventory[0]+inventory[1]);
        }
    }
}
