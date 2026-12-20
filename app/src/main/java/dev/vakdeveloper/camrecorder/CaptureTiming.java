package dev.vakdeveloper.camrecorder;

import java.util.Locale;

/** Each stage has one writer. Read all stages only after the USB writer has joined. */
final class CaptureTiming {
    static final class Stage {
        long totalNs, maxNs, slow, calls;

        void since(long startNs) { add(System.nanoTime()-startNs); }
        void add(long ns) {
            calls++;
            totalNs+=ns;
            maxNs=Math.max(maxNs,ns);
            if (ns>=200_000_000L) slow++;
        }
        void append(StringBuilder out,String label) {
            if (calls==0) return;
            out.append(String.format(Locale.ROOT,"\n  %s · %.1f / %.1f / %d / %d",
                    label,totalNs/1e6/calls,maxNs/1e6,slow,calls));
        }
    }

    final Stage storage=new Stage(), camera=new Stage(), draw=new Stage(), submit=new Stage(),
            preview=new Stage(), dequeue=new Stage(), mux=new Stage(), late=new Stage(), gaps=new Stage();
    final Stage fragments=new Stage(), enqueue=new Stage(), muxStart=new Stage(), drain=new Stage(), sync=new Stage();
    int peakBytes,peakFrames,waits;

    String report() {
        StringBuilder out=new StringBuilder("\n  Среднее, мс / максимум, мс / от 200 мс / всего");
        gaps.append(out,"Интервалы кадров MP4");
        camera.append(out,"Камеры и загрузка текстур");
        draw.append(out,"Отрисовка видео");
        submit.append(out,"Передача кадра кодеру");
        dequeue.append(out,"Получение буфера кодера");
        enqueue.append(out,"Передача в буфер USB");
        muxStart.append(out,"Подготовка MP4 на USB");
        mux.append(out,fragments.calls>0?"Запись в fMP4":"Запись в MediaMuxer");
        fragments.append(out,"Синхронизация фрагментов USB");
        drain.append(out,"Ожидание очереди USB при закрытии");
        sync.append(out,"Синхронизация и переименование USB");
        if (enqueue.calls>0) out.append(String.format(Locale.ROOT,
                "\n  Пик буфера USB · %.2f МиБ · кадров %d · ожиданий места · %d",
                peakBytes/1048576.0,peakFrames,waits));
        storage.append(out,"Проверка накопителя");
        preview.append(out,"Предпросмотр");
        late.append(out,"Опоздание цикла");
        return out.toString();
    }
}
