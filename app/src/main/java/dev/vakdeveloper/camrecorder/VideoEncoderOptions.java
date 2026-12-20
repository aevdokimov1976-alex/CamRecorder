package dev.vakdeveloper.camrecorder;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecInfo.EncoderCapabilities;
import android.media.MediaCodecInfo.VideoCapabilities;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Range;
import android.util.Size;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** Android codec capabilities shared by recording and diagnostics. */
final class VideoEncoderOptions {
    private static final String AVC=MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String HEVC=MediaFormat.MIMETYPE_VIDEO_HEVC;
    private static final int CBR=EncoderCapabilities.BITRATE_MODE_CBR;
    private static final int VBR=EncoderCapabilities.BITRATE_MODE_VBR;
    static final int DEFAULT_MODE=-1;

    static final class Encoder {
        final String name, mime;
        final CodecCapabilities caps;
        final VideoCapabilities video;
        final boolean surface;
        final boolean pieDefaults;
        private final int acceleration;

        Encoder(MediaCodecInfo info,String mime) {
            name=info.getName();
            this.mime=mime;
            caps=info.getCapabilitiesForType(mime);
            video=caps.getVideoCapabilities();
            surface=Arrays.stream(caps.colorFormats).anyMatch(color -> color==CodecCapabilities.COLOR_FormatSurface);
            acceleration=acceleration(info);
            pieDefaults=surface && video!=null && isPieDefault(Build.VERSION.SDK_INT,Build.DEVICE,
                    name,mime,caps.profileLevels.length,video.getBitrateRange().getUpper());
        }

        boolean supportsMode(int mode) {
            EncoderCapabilities encoder=caps.getEncoderCapabilities();
            return encoder!=null && encoder.isBitrateModeSupported(mode);
        }

        List<Integer> modes() {
            List<Integer> result=new ArrayList<>(3);
            if (supportsMode(CBR)) result.add(CBR);
            if (supportsMode(VBR)) result.add(VBR);
            result.add(DEFAULT_MODE);
            return result;
        }

        private int preferredProfile(MediaFormat format) {
            // Surface input is SDR. On Pie keep AVC free of B frames with a baseline profile.
            int[] wanted=HEVC.equals(mime) ? new int[]{CodecProfileLevel.HEVCProfileMain} :
                    Build.VERSION.SDK_INT>=29
                        ? new int[]{CodecProfileLevel.AVCProfileHigh,CodecProfileLevel.AVCProfileMain,
                                CodecProfileLevel.AVCProfileBaseline,CodecProfileLevel.AVCProfileConstrainedBaseline}
                        : new int[]{CodecProfileLevel.AVCProfileBaseline,CodecProfileLevel.AVCProfileConstrainedBaseline};
            for (int profile:wanted) {
                for (CodecProfileLevel level:caps.profileLevels) {
                    if (level.profile!=profile) continue;
                    format.setInteger(MediaFormat.KEY_PROFILE,profile);
                    if (caps.isFormatSupported(format)) return profile;
                    break;
                }
            }
            return 0;
        }

        String capabilities() {
            StringBuilder out=new StringBuilder(label(mime)).append(" · ").append(name)
                    .append(" · ").append(acceleration==0?"аппаратный":acceleration==2?"программный":"тип не определён")
                    .append(" · ").append(surface?"Surface":"нет входа Surface");
            if (video!=null) out.append("\n    Ширина ").append(video.getSupportedWidths())
                    .append(" · высота ").append(video.getSupportedHeights())
                    .append(" · выравнивание ").append(video.getWidthAlignment()).append("×")
                    .append(video.getHeightAlignment()).append(" · кадр/с ").append(video.getSupportedFrameRates())
                    .append(" · бит/с ").append(video.getBitrateRange());
            List<String> modes=new ArrayList<>();
            for (int mode:new int[]{CBR,VBR,EncoderCapabilities.BITRATE_MODE_CQ})
                if (supportsMode(mode)) modes.add(modeName(mode));
            List<String> profiles=new ArrayList<>();
            for (CodecProfileLevel profile:caps.profileLevels)
                profiles.add(profileName(mime,profile.profile)+"/"+profile.level);
            if (!modes.isEmpty()) out.append("\n    Режимы битрейта · ").append(String.join(", ",modes));
            if (!profiles.isEmpty()) out.append("\n    Профили и уровни · ").append(String.join(", ",profiles));
            if (pieDefaults) out.append("\n    Профили не указаны · лимиты Android 9 · проверка при запуске");
            return out.toString();
        }
    }

    static final class Selection {
        final Encoder encoder;
        final Size size;
        final int fps, bitrate;
        final boolean direct;

        Selection(Encoder encoder,Size size,int fps,int bitrate) {
            this(encoder,size,fps,bitrate,false);
        }

        Selection(Encoder encoder,Size size,int fps,int bitrate,boolean direct) {
            this.encoder=encoder;
            this.size=size;
            this.fps=fps;
            this.bitrate=bitrate;
            this.direct=direct;
        }

        MediaFormat format(int mode, boolean setProfile) {
            MediaFormat format=baseFormat(mode);
            if (setProfile) {
                int profile=encoder.preferredProfile(baseFormat(mode));
                if (profile!=0) format.setInteger(MediaFormat.KEY_PROFILE,profile);
            }
            return format;
        }

        private MediaFormat baseFormat(int mode) {
            MediaFormat format=MediaFormat.createVideoFormat(encoder.mime,size.getWidth(),size.getHeight());
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE,bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE,fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1);
            if (Build.VERSION.SDK_INT>=29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES,0);
            if (mode!=DEFAULT_MODE) format.setInteger(MediaFormat.KEY_BITRATE_MODE,mode);
            return format;
        }

        String parameters() {
            return String.format(Locale.ROOT,"%s · %d×%d · %d кадр/с · %.2f Мбит/с",
                    label(encoder.mime),size.getWidth(),size.getHeight(),fps,bitrate/1000000.0);
        }
    }

    static List<Encoder> discover() {
        List<Encoder> result=new ArrayList<>();
        for (MediaCodecInfo info:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String type:info.getSupportedTypes()) {
                if (!AVC.equals(type) && !HEVC.equals(type)) continue;
                try {
                    result.add(new Encoder(info,type));
                } catch (RuntimeException e) {
                    android.util.Log.w("CamRecorder","Invalid codec capabilities: "+info.getName(),e);
                }
            }
        }
        return result;
    }

    // Pie MediaCodecInfo.VideoCapabilities.applyLevelLimits starts at Level 1
    // when OMX supplies no profile/level pairs. Only probe this known SA8155 case.
    static boolean isPieDefault(int api,String device,String name,String mime,int profiles,int maxBitrate) {
        if (api!=28 || !device.startsWith("sa8155") || profiles!=0) return false;
        return (AVC.equals(mime) && "OMX.qcom.video.encoder.avc".equals(name) && maxBitrate==64000)
                || (HEVC.equals(mime) && "OMX.qcom.video.encoder.hevc".equals(name) && maxBitrate==128000);
    }

    static Size scaled(Size source,int percent) {
        if (percent!=75 && percent!=50) return source;
        return new Size(Math.max(2,alignDown(source.getWidth()*percent/100,2)),
                Math.max(2,alignDown(source.getHeight()*percent/100,2)));
    }

    static List<Size> probeSizes(Size source,int widthAlignment,int heightAlignment) {
        LinkedHashSet<Size> sizes=new LinkedHashSet<>();
        // Keep the camera layout, then retry on macroblock boundaries and at lower scales.
        int width=alignDown(source.getWidth(),Math.max(2,widthAlignment));
        int height=alignDown(source.getHeight(),Math.max(2,heightAlignment));
        if (width>0 && height>0) sizes.add(new Size(width,height));
        for (int step=4;step>=2;step--) {
            int w=alignDown(source.getWidth()*step/4,Math.max(16,widthAlignment));
            int h=alignDown(source.getHeight()*step/4,Math.max(16,heightAlignment));
            if (w>0 && h>0) sizes.add(new Size(w,h));
        }
        return new ArrayList<>(sizes);
    }

    static List<Selection> candidates(Size source,int fps,int bitrate,boolean preferHevc) {
        List<Selection> result=new ArrayList<>();
        for (Encoder encoder:discover()) {
            if (!encoder.surface || encoder.video==null || (!preferHevc && HEVC.equals(encoder.mime))) continue;
            try {
                if (encoder.pieDefaults) {
                    VideoCapabilities v=encoder.video;
                    for (Size size:probeSizes(source,v.getWidthAlignment(),v.getHeightAlignment())) {
                        if (size.getWidth()>=v.getSupportedWidths().getLower() &&
                                size.getHeight()>=v.getSupportedHeights().getLower())
                            result.add(new Selection(encoder,size,fps,bitrate,true));
                    }
                }
                addSizes(result,encoder,source,fps,bitrate);
            } catch (RuntimeException e) {
                android.util.Log.w("CamRecorder","Cannot negotiate codec: "+encoder.name,e);
            }
        }
        // Prefer a full-size AVC to a reduced HEVC. The Level 1 defaults are
        // emergency options only, after the regular software encoder.
        result.sort(Comparator.comparing((Selection s) -> s.encoder.pieDefaults && !s.direct)
                .thenComparingInt(s -> s.encoder.acceleration)
                .thenComparing(Comparator.comparingInt((Selection s) -> s.fps).reversed())
                .thenComparing(Comparator.comparingLong(
                        (Selection s) -> (long)s.size.getWidth()*s.size.getHeight()).reversed())
                .thenComparing(s -> !HEVC.equals(s.encoder.mime)));
        return result;
    }

    private static void addSizes(List<Selection> result,Encoder encoder,Size source,int wantedFps,int wantedBitrate) {
        VideoCapabilities video=encoder.video;
        int alignment=video.getWidthAlignment();
        Range<Integer> widths=video.getSupportedWidths();
        int minimum=alignUp(widths.getLower(),alignment);
        int maximum=alignDown(widths.clamp(source.getWidth()),alignment);
        maximum=Math.max(minimum,maximum);
        int bitrate=video.getBitrateRange().clamp(wantedBitrate);
        // Keep smaller candidates in case the advertised configuration fails on vendor firmware.
        for (int attempt=0;attempt<3 && maximum>=minimum;attempt++) {
            Selection best=bestSize(encoder,source,wantedFps,bitrate,minimum,maximum,alignment);
            if (best==null) break;
            result.add(best);
            maximum=alignDown(best.size.getWidth()*3/4,alignment);
        }
    }

    private static Selection bestSize(Encoder encoder,Size source,int wantedFps,int bitrate,int minWidth,
                                      int maxWidth,int alignment) {
        VideoCapabilities video=encoder.video;
        int heightAlignment=video.getHeightAlignment();
        Selection best=null;
        double bestScale=0;
        for (int width=maxWidth;width>=minWidth;width-=alignment) {
            Range<Integer> heights;
            try {
                heights=video.getSupportedHeightsFor(width);
            } catch (IllegalArgumentException e) {
                continue;
            }
            int proportional=(int)Math.round(width*(double)source.getHeight()/source.getWidth());
            int height=Math.max(alignUp(heights.getLower(),heightAlignment),
                    alignDown(heights.clamp(proportional),heightAlignment));
            if (!video.isSizeSupported(width,height)) continue;
            Range<Double> rates=video.getSupportedFrameRatesFor(width,height);
            int fps=sustainableFps(video,width,height,rates,wantedFps);
            if (fps<1 || !video.areSizeAndRateSupported(width,height,fps)) continue;
            double scale=Math.min((double)width/source.getWidth(),(double)height/source.getHeight());
            if (best==null || fps>best.fps || (fps==best.fps && scale>bestScale)) {
                best=new Selection(encoder,new Size(width,height),fps,bitrate);
                bestScale=scale;
            }
            if (best.fps==wantedFps && (double)(width-alignment)/source.getWidth()<bestScale) break;
        }
        return best;
    }

    private static int sustainableFps(VideoCapabilities video,int width,int height,Range<Double> rates,int wantedFps) {
        double ceiling=rates.getUpper();
        if (wantedFps>=rates.getLower()) {
            Range<Double> measured=video.getAchievableFrameRatesFor(width,height);
            if (measured!=null && measured.getUpper()>=Math.ceil(rates.getLower()))
                ceiling=Math.min(ceiling,measured.getUpper());
        }
        return Math.min(wantedFps,(int)Math.floor(ceiling));
    }

    private static int alignDown(int n,int step) { return n/step*step; }
    private static int alignUp(int n,int step) { return alignDown(n+step-1,step); }

    private static int acceleration(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT>=29) {
            if (info.isHardwareAccelerated()) return 0;
            return info.isSoftwareOnly()?2:1;
        }
        String name=info.getName().toLowerCase(Locale.ROOT);
        if (name.startsWith("omx.qcom.") || name.startsWith("c2.qti.")) return 0;
        if (name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("omx.ffmpeg."))
            return 2;
        return 1;
    }

    static String label(String mime) { return HEVC.equals(mime)?"H.265":"H.264"; }

    static String modeName(int mode) {
        if (mode==CBR) return "CBR";
        if (mode==VBR) return "VBR";
        if (mode==EncoderCapabilities.BITRATE_MODE_CQ) return "CQ";
        return "по умолчанию";
    }

    static String profileName(String mime,int profile) {
        if (HEVC.equals(mime)) {
            if (profile==CodecProfileLevel.HEVCProfileMain) return "Main";
            if (profile==CodecProfileLevel.HEVCProfileMain10) return "Main 10";
        } else {
            if (profile==CodecProfileLevel.AVCProfileHigh) return "High";
            if (profile==CodecProfileLevel.AVCProfileMain) return "Main";
            if (profile==CodecProfileLevel.AVCProfileBaseline) return "Baseline";
            if (profile==CodecProfileLevel.AVCProfileConstrainedBaseline) return "Constrained Baseline";
        }
        return Integer.toString(profile);
    }
}
