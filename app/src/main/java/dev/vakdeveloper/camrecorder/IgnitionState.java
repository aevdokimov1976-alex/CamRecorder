package dev.vakdeveloper.camrecorder;

/** Uses monotonic elapsed time, including time spent asleep. */
final class IgnitionState {
    enum Mode {
        UNKNOWN(-1), OFF(0), ACC(1), ON(2), CRANK(3);
        final int code;
        Mode(int code) { this.code=code; }
    }
    static final long TIMEOUT_MS=6000;
    private Mode current=Mode.UNKNOWN;
    private long lastValid;

    static Mode decode(String[] data) {
        if (data==null || data.length!=2 || data[0]==null || data[1]==null || !"1".equals(data[1].trim())) return Mode.UNKNOWN;
        switch (data[0].trim()) {
            case "0": return Mode.OFF;
            case "1": return Mode.ACC;
            case "2": return Mode.ON;
            case "3": return Mode.CRANK;
            default: return Mode.UNKNOWN;
        }
    }
    Mode update(String[] data,long now) {
        Mode sample=decode(data);
        if (sample!=Mode.UNKNOWN) {
            current=sample;
            lastValid=now;
        } else if (now-lastValid>=TIMEOUT_MS) current=Mode.UNKNOWN;
        return current;
    }
    static boolean capture(Mode mode) {
        return mode==Mode.ON || mode==Mode.CRANK;
    }
}
