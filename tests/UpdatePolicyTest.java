package dev.vakdeveloper.camrecorder;

import static dev.vakdeveloper.camrecorder.UpdatePolicy.accepts;

public class UpdatePolicyTest {
    public static void main(String[] args) {
        String stable="1.1.0", beta="1.2.0-beta.1";
        if (!accepts(31,"1.1.0-beta.1",32,stable,false) ||
            !accepts(32,stable,32,beta,true) ||
            !accepts(32,beta,32,stable,false) ||
            !accepts(32,beta,32,beta+"0",true) ||
            accepts(32,beta+"0",32,beta,true) ||
            accepts(32,stable,32,stable,true) ||
            accepts(32,stable,33,beta,false) ||
            accepts(32,beta,30,"1.0.1",false)) throw new AssertionError();
        System.out.println("UpdatePolicy OK");
    }
}
