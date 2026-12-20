package dev.vakdeveloper.camrecorder;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Handler;
import android.util.Size;
import android.view.Surface;
import java.util.*;

final class CameraInputs {
    static final class Choice {
        final ArrayList<String> ids;
        Choice(Collection<String> ids) { this.ids = new ArrayList<>(ids); }
        @Override public String toString() {
            if (ids.size()==1 && ids.get(0).equals("H9")) return "H9 · Штатные камеры";
            return (ids.size() == 1 ? "Камера " : "Общий кадр · ") + String.join(" + ", ids);
        }
    }

    static List<Choice> choices(CameraManager manager) throws CameraAccessException {
        List<Choice> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 30) {
            for (Set<String> group : manager.getConcurrentCameraIds()) {
                List<String> sorted = new ArrayList<>(group);
                Collections.sort(sorted);
                if (sorted.size() >= 2) out.add(new Choice(sorted.subList(0, Math.min(4, sorted.size()))));
            }
            Collections.sort(out, (a,b) -> Integer.compare(b.ids.size(), a.ids.size()));
        }
        for (String id : manager.getCameraIdList()) out.add(new Choice(Collections.singletonList(id)));
        return out;
    }

    static Size imageSize(CameraCharacteristics chars, boolean multi) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
        if (sizes == null || sizes.length == 0) throw new IllegalStateException("Камера не выдаёт видеопоток");
        int maxW = multi ? 640 : 1280, maxH = multi ? 480 : 720;
        Size best = null, smallest = sizes[0];
        for (Size size : sizes) {
            int area = size.getWidth() * size.getHeight();
            if (area < smallest.getWidth() * smallest.getHeight()) smallest = size;
            if (size.getWidth() <= maxW && size.getHeight() <= maxH &&
                (best == null || area > best.getWidth() * best.getHeight())) best = size;
        }
        return best == null ? smallest : best;
    }

    interface Fail { void run(String reason); }
    private final CameraManager manager;
    private final Handler handler;
    private final Fail fail;
    private final List<CameraDevice> devices = new ArrayList<>();
    private final List<CameraCaptureSession> sessions = new ArrayList<>();
    private boolean closed;

    CameraInputs(Context context, Handler handler, Fail fail) {
        manager = context.getSystemService(CameraManager.class);
        this.handler = handler;
        this.fail = fail;
    }

    void open(List<String> ids, List<Surface> surfaces) throws CameraAccessException {
        // For a concurrent camera set Android requires all devices to open before session configuration.
        CameraDevice[] opened = new CameraDevice[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            final int index = i;
            String id = ids.get(i);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    if (closed) { device.close(); return; }
                    opened[index] = device;
                    devices.add(device);
                    if (devices.size() != opened.length) return;
                    try {
                        for (int j = 0; j < opened.length; j++) configure(opened[j], surfaces.get(j));
                    } catch (Exception e) { fail.run("Настройка видеопотока: " + e.getMessage()); }
                }
                @Override public void onDisconnected(CameraDevice device) {
                    device.close();
                    if (!closed) fail.run("Отключена камера " + id + ". Проверьте доступность штатной системы.");
                }
                @Override public void onError(CameraDevice device, int error) {
                    device.close();
                    if (!closed) fail.run("Камера " + id + " недоступна (Camera2, код " + error + ")");
                }
            }, handler);
        }
    }

    private void configure(CameraDevice device, Surface input) throws CameraAccessException {
        device.createCaptureSession(Collections.singletonList(input), new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession session) {
                if (closed) { session.close(); return; }
                sessions.add(session);
                try {
                    CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    request.addTarget(input);
                    session.setRepeatingRequest(request.build(), null, handler);
                } catch (Exception e) { fail.run("Запуск камеры: " + e.getMessage()); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession session) {
                session.close();
                if (!closed) fail.run("Прошивка отклонила конфигурацию камеры " + device.getId());
            }
        }, handler);
    }

    void close() {
        closed = true;
        for (CameraCaptureSession session : sessions) session.close();
        for (CameraDevice device : devices) device.close();
    }
}
