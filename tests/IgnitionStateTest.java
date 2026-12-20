package dev.vakdeveloper.camrecorder;

import static dev.vakdeveloper.camrecorder.IgnitionState.Mode.*;

public final class IgnitionStateTest {
    private static void expect(IgnitionState.Mode actual,IgnitionState.Mode expected) {
        if (actual!=expected) throw new AssertionError("expected "+expected+" got "+actual);
    }
    public static void main(String[] args) {
        IgnitionState state=new IgnitionState();
        for (String[] invalid:new String[][]{null,{},{"2"},{null,"1"},{"2",null},{"2","0"},
                {"2","-1"},{"4","1"},{"-1","1"},{"2","1","1"},{"","1"}})
            expect(state.update(invalid,0),UNKNOWN);
        expect(state.update(new String[]{"1","1"},10),ACC);
        expect(state.update(new String[]{"2","1"},1000),ON);
        expect(state.update(new String[]{"3","1"},1300),CRANK);
        expect(state.update(new String[]{"2","1"},1500),ON);
        expect(state.update(new String[]{"0","0"},3500),ON);
        expect(state.update(null,7499),ON);
        expect(state.update(null,7500),UNKNOWN);
        expect(state.update(new String[]{"2","1"},8000),ON);
        expect(state.update(new String[]{"0","1"},8020),OFF);
        expect(state.update(new String[]{"2","1"},8500),ON);
        expect(state.update(new String[]{"1","1"},9000),ACC);
        expect(state.update(null,1000000),UNKNOWN);
        for (IgnitionState.Mode mode:IgnitionState.Mode.values())
            if (IgnitionState.capture(mode)!=(mode==ON || mode==CRANK)) throw new AssertionError(mode);
        System.out.println("IgnitionState OK");
    }
}
