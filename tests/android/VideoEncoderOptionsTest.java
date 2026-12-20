package dev.vakdeveloper.camrecorder;

import android.util.Size;
import java.util.Arrays;
import java.util.List;

// Compile with VideoEncoderOptions.java and android.jar, dex both classes and run
// adb shell CLASSPATH=/data/local/tmp/encoder-test.jar app_process / dev.vakdeveloper.camrecorder.VideoEncoderOptionsTest
public final class VideoEncoderOptionsTest {
    private static final String H9="sa8155_v35_p11ovs";
    private static final String AVC="OMX.qcom.video.encoder.avc";
    private static final String HEVC="OMX.qcom.video.encoder.hevc";

    public static void main(String[] args) {
        if (!VideoEncoderOptions.isPieDefault(28,H9,AVC,"video/avc",0,64000)
                || !VideoEncoderOptions.isPieDefault(28,H9,HEVC,"video/hevc",0,128000)
                || VideoEncoderOptions.isPieDefault(28,H9,AVC,"video/avc",1,64000)
                || VideoEncoderOptions.isPieDefault(28,H9,AVC,"video/avc",0,64000000)
                || VideoEncoderOptions.isPieDefault(28,H9,"OMX.google.h264.encoder","video/avc",0,64000)
                || VideoEncoderOptions.isPieDefault(29,H9,HEVC,"video/hevc",0,128000)
                || VideoEncoderOptions.isPieDefault(28,"other",HEVC,"video/hevc",0,128000))
            throw new AssertionError("Unexpected Level 1 detection");

        List<Size> sizes=VideoEncoderOptions.probeSizes(new Size(2560,1920),2,2);
        for (int i=0;i<3;i++) {
            if (!sizes.get(i).equals(VideoEncoderOptions.scaled(sizes.get(0),100-i*25)))
                throw new AssertionError("Scale "+i);
        }
        if (!sizes.equals(Arrays.asList(new Size(2560,1920),new Size(1920,1440),new Size(1280,960))))
            throw new AssertionError(sizes);
        List<Size> odd=VideoEncoderOptions.probeSizes(new Size(1051,777),4,8);
        if (!odd.get(0).equals(new Size(1048,776))) throw new AssertionError(odd);
        for (Size size:odd) {
            if (size.getWidth()%4!=0 || size.getHeight()%8!=0 || size.getWidth()>1051 || size.getHeight()>777)
                throw new AssertionError(size);
        }
        System.out.println("PASS "+sizes);
    }
}
