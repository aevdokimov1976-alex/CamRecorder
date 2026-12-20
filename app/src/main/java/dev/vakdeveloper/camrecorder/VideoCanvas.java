package dev.vakdeveloper.camrecorder;

import android.graphics.*;
import android.opengl.*;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;
import java.nio.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** One GL thread owns the input textures, encoder window and detachable preview window. */
final class VideoCanvas {
    private static final int OES = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
    private static final String VERT =
        "attribute vec2 pos; attribute vec2 uv; varying vec2 p; void main(){p=uv;gl_Position=vec4(pos,0.,1.);}";
    private static final String VIDEO =
        "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 p; uniform samplerExternalOES tex; uniform mat4 matrix; uniform float warp;" +
        "void main(){vec2 r=2.*p-1.; vec2 q=0.5+0.5*r*(1.+warp)/(1.+warp*dot(r,r));gl_FragColor=texture2D(tex,(matrix*vec4(q,0.,1.)).xy);}";
    private static final String LABEL =
        "precision mediump float; varying vec2 p; uniform sampler2D tex; void main(){gl_FragColor=texture2D(tex,vec2(p.x,1.-p.y));}";
    private static final String NATIVE_VIDEO =
        "precision highp float; varying vec2 p; uniform sampler2D tex; uniform float warp;" +
        "uniform int mode; uniform vec2 frameSize;" +
        "void main(){vec2 r=2.*p-1.; vec2 q=0.5+0.5*r*(1.+warp)/(1.+warp*dot(r,r));" +
        "q.y=1.-q.y; if(any(lessThan(q,vec2(0.)))||any(greaterThan(q,vec2(1.)))){gl_FragColor=vec4(0.,0.,0.,1.);return;}" +
        "vec4 raw=texture2D(tex,q); if(mode==0){gl_FragColor=raw;return;}" +
        "vec2 px=min(floor(q*frameSize),frameSize-1.); float y; vec2 uv;" +
        "if(mode==1){y=mod(px.x,2.)<1.?raw.g:raw.a;uv=raw.rb;}" +
        "else{vec2 sz=frameSize*vec2(1.,1.5);y=texture2D(tex,(px+0.5)/sz).r;" +
        "vec2 pair=floor(px/2.)*vec2(2.,1.)+vec2(0.5,frameSize.y+0.5);" +
        "uv=vec2(texture2D(tex,pair/sz).r,texture2D(tex,(pair+vec2(1.,0.))/sz).r);if(mode==3)uv=uv.yx;}" +
        "uv-=vec2(0.501961); y=1.16438*(y-0.062745);" +
        "gl_FragColor=vec4(y+1.59603*uv.y,y-0.39176*uv.x-0.81297*uv.y,y+2.01723*uv.x,1.);}";
    private H9Camera h9;
    private final FloatBuffer positions = buf(-1,-1,1,-1,-1,1,1,1);
    private final FloatBuffer coords = buf(0,0,1,0,0,1,1,1);
    private final List<Channel> channels = new ArrayList<>();
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface record = EGL14.EGL_NO_SURFACE, preview = EGL14.EGL_NO_SURFACE;
    private int video, label, labelTex, width, height;
    private Bitmap labelBitmap;
    private Canvas labelCanvas;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    private long lastLabel = -1;
    private boolean warp, stamp, recordDirections;
    private int[] directions;
    // Map H9 inputs to screen cells, keeping each input paired with its pixel format.
    private static final int[] CELL = {2,1,0,3};
    private boolean encoding;

    static Size layoutSize(List<Size> inputs) {
        int width=0,height=0;
        for (Size input:inputs) {
            width=Math.max(width,input.getWidth());
            height=Math.max(height,input.getHeight());
        }
        int columns=columns(inputs.size());
        int rows=(inputs.size()+columns-1)/columns;
        return new Size(width*columns,height*rows);
    }

    private static int columns(int count) { return count==1?1:2; }

    private static class Channel {
        int tex,frames;
        Size size;
        SurfaceTexture texture;
        Surface surface;
        boolean dirty, seen;
        long received;
        final float[] matrix = new float[16];
    }
    private static FloatBuffer buf(float... data) {
        FloatBuffer b = ByteBuffer.allocateDirect(data.length*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(data).position(0);
        return b;
    }
    private static void check(boolean ok, String step) {
        if (!ok) throw new IllegalStateException(step + " (EGL 0x" + Integer.toHexString(EGL14.eglGetError()) + ")");
    }
    private static int shader(int kind, String source) {
        int s = GLES20.glCreateShader(kind);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetShaderInfoLog(s));
        return s;
    }
    private static int program(String frag) {
        int p = GLES20.glCreateProgram();
        int v = shader(GLES20.GL_VERTEX_SHADER, VERT), f = shader(GLES20.GL_FRAGMENT_SHADER, frag);
        GLES20.glAttachShader(p,v); GLES20.glAttachShader(p,f); GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(v); GLES20.glDeleteShader(f);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,ok,0);
        if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(p));
        return p;
    }
    private static int texture(int type) {
        int[] id = new int[1]; GLES20.glGenTextures(1,id,0); GLES20.glBindTexture(type,id[0]);
        GLES20.glTexParameteri(type,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(type,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(type,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(type,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
        return id[0];
    }
    void open(Surface encoder, int w, int h, boolean stamp, boolean warp, boolean recordDirections) {
        this.recordDirections=recordDirections;
        width=w; height=h; this.stamp=stamp; this.warp=warp; encoding=encoder!=null;
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] val=new int[2];
        check(EGL14.eglInitialize(display,val,0,val,1),"eglInitialize");
        int[] attrs={EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,
            EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT|(encoding?0:EGL14.EGL_PBUFFER_BIT),EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
            0x3142,1,EGL14.EGL_NONE}; // EGL_RECORDABLE_ANDROID
        EGLConfig[] configs=new EGLConfig[1];
        check(EGL14.eglChooseConfig(display,attrs,0,configs,0,1,val,0) && val[0]>0,"eglChooseConfig");
        config=configs[0];
        context=EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,
            new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
        record=encoding ? window(encoder) : EGL14.eglCreatePbufferSurface(display,config,
            new int[]{EGL14.EGL_WIDTH,1,EGL14.EGL_HEIGHT,1,EGL14.EGL_NONE},0);
        current(record);
        video=program(VIDEO);
        if (stamp) {
            label=program(LABEL); labelTex=texture(GLES20.GL_TEXTURE_2D);
            labelBitmap=Bitmap.createBitmap(355,40,Bitmap.Config.ARGB_8888);
            labelCanvas=new Canvas(labelBitmap);
            paint.setTypeface(Typeface.MONOSPACE); paint.setTextSize(27); paint.setColor(Color.WHITE);
        }
    }
    private EGLSurface window(Surface surface) {
        EGLSurface win=EGL14.eglCreateWindowSurface(display,config,surface,new int[]{EGL14.EGL_NONE},0);
        check(win != EGL14.EGL_NO_SURFACE,"eglCreateWindowSurface");
        return win;
    }
    private void current(EGLSurface win) { check(EGL14.eglMakeCurrent(display,win,win,context),"eglMakeCurrent"); }
    void detachEncoder() {
        check(EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT),
                "eglMakeCurrent");
        EGL14.eglDestroySurface(display,record);
        record=EGL14.EGL_NO_SURFACE;
    }
    void attachEncoder(Surface encoder,Size size) {
        record=window(encoder);
        current(record);
        width=size.getWidth();
        height=size.getHeight();
    }
    List<Surface> inputs(List<Size> sizes, Handler handler, H9Camera h9) {
        this.h9=h9;
        if (h9!=null) {
            GLES20.glDeleteProgram(video);
            video=program(NATIVE_VIDEO);
            if (sizes.size()==4) prepareDirections();
        }
        List<Surface> result = new ArrayList<>();
        for (Size size : sizes) {
            Channel c=new Channel(); channels.add(c);
            c.size=size;
            if (h9!=null) {
                c.tex=texture(GLES20.GL_TEXTURE_2D);
                continue;
            }
            c.tex=texture(OES); c.texture=new SurfaceTexture(c.tex);
            c.texture.setDefaultBufferSize(size.getWidth(),size.getHeight());
            c.texture.setOnFrameAvailableListener(t -> { c.dirty=true; c.received=SystemClock.elapsedRealtime(); },handler);
            c.surface=new Surface(c.texture); result.add(c.surface);
        }
        return result;
    }
    void preview(Surface surface) {
        current(record);
        if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,preview);
        preview=EGL14.EGL_NO_SURFACE;
        if (surface != null && surface.isValid()) {
            try { preview=window(surface); } catch (RuntimeException ignored) { /* View is being detached. */ }
        }
    }
    boolean render(long pts,CaptureTiming timing) throws SegmentEncoder.RejectedOutput {
        current(record);
        boolean fresh=false, complete=true;
        long now=SystemClock.elapsedRealtime();
        for (int i=0;i<channels.size();i++) {
            Channel c=channels.get(i);
            if (h9!=null && h9.upload(i,c.tex)) {
                c.frames++;
                c.seen=true; c.received=now; fresh=true;
            } else if (c.dirty) {
                c.texture.updateTexImage(); c.texture.getTransformMatrix(c.matrix);
                c.frames++;
                c.seen=true; c.dirty=false; fresh=true;
            }
            complete &= c.seen && now-c.received<2000;
        }
        timing.camera.since(pts);
        if (!fresh || !complete) return false;
        long start=System.nanoTime();
        if (stamp) updateStamp();
        if (encoding) {
            draw(width,height,recordDirections);
            timing.draw.since(start);
            start=System.nanoTime();
            EGLExt.eglPresentationTimeANDROID(display,record,pts);
            if (!EGL14.eglSwapBuffers(display,record))
                throw new SegmentEncoder.RejectedOutput("Отправка кадра в кодек (EGL 0x"
                        +Integer.toHexString(EGL14.eglGetError())+")");
            timing.submit.since(start);
        }
        if (preview != EGL14.EGL_NO_SURFACE) {
            start=System.nanoTime();
            int[] wh=new int[2];
            if (EGL14.eglMakeCurrent(display,preview,preview,context) &&
                EGL14.eglQuerySurface(display,preview,EGL14.EGL_WIDTH,wh,0) &&
                EGL14.eglQuerySurface(display,preview,EGL14.EGL_HEIGHT,wh,1)) {
                draw(wh[0],wh[1],true);
                if (!EGL14.eglSwapBuffers(display,preview)) preview(null);
            } else preview(null);
            timing.preview.since(start);
        }
        return true;
    }
    String statistics(List<String> ids,long elapsedMs) {
        StringBuilder out=new StringBuilder(String.format(Locale.ROOT,"Длительность %.1f с",elapsedMs/1000.0));
        for (int i=0;i<channels.size();i++) {
            Channel c=channels.get(i);
            String id=h9==null ? ids.get(i) : String.valueOf(h9.inputId(i));
            out.append("\nВход ").append(id).append(" · ").append(c.size)
                .append(" · кадров ").append(c.frames);
            if (elapsedMs>0) out.append(String.format(Locale.ROOT," · %.1f кадр/с",c.frames*1000.0/elapsedMs));
        }
        return out.toString();
    }
    private void prepareDirections() {
        if (!stamp) label=program(LABEL);
        String[] names=UiLanguage.english()
            ? new String[]{"Front","Right","Rear","Left"}
            : new String[]{"спереди","справа","сзади","слева"};
        directions=new int[names.length];
        Bitmap bitmap=Bitmap.createBitmap(144,40,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(bitmap);
        Paint text=new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.WHITE);
        text.setTextSize(27);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        for (int i=0;i<names.length;i++) {
            bitmap.eraseColor(0xb0202728);
            canvas.drawText(names[i],72,29,text);
            directions[i]=texture(GLES20.GL_TEXTURE_2D);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0);
        }
        bitmap.recycle();
    }

    private void updateStamp() {
        long epoch=System.currentTimeMillis()/1000;
        if (epoch==lastLabel) return;
        lastLabel=epoch; labelBitmap.eraseColor(0xb0202728);
        labelCanvas.drawText(date.format(new Date(epoch*1000)),12,29,paint);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,labelTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,labelBitmap,0);
    }
    private void use(int p) {
        GLES20.glUseProgram(p);
        int pos=GLES20.glGetAttribLocation(p,"pos"), uv=GLES20.glGetAttribLocation(p,"uv");
        GLES20.glEnableVertexAttribArray(pos); GLES20.glEnableVertexAttribArray(uv);
        GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,0,positions);
        GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,0,coords);
    }
    private void draw(int w, int h, boolean showDirections) {
        GLES20.glClearColor(0,0,0,1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int n=channels.size(), cols=columns(n), rows=(n+cols-1)/cols;
        use(video);
        for (int i=0;i<n;i++) {
            Channel c=channels.get(i);
            int cellW=w/cols, cellH=h/rows;
            double scale=Math.min((double)cellW/c.size.getWidth(),(double)cellH/c.size.getHeight());
            int vw=(int)(scale*c.size.getWidth()), vh=(int)(scale*c.size.getHeight());
            int cell=directions==null?i:CELL[i];
            int x=(cell%cols)*cellW+(cellW-vw)/2;
            int y=(rows-1-cell/cols)*cellH+(cellH-vh)/2;
            GLES20.glViewport(x,y,vw,vh);
            if (h9==null) GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(video,"matrix"),1,false,c.matrix,0);
            else {
                GLES20.glUniform1i(GLES20.glGetUniformLocation(video,"mode"),h9.pixelMode(i));
                GLES20.glUniform2f(GLES20.glGetUniformLocation(video,"frameSize"),c.size.getWidth(),c.size.getHeight());
            }
            GLES20.glUniform1f(GLES20.glGetUniformLocation(video,"warp"),warp && n==4 ? 0.22f:0f);
            GLES20.glBindTexture(h9==null?OES:GLES20.GL_TEXTURE_2D,c.tex);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
            if (directions!=null && showDirections) {
                int lh=Math.max(1,Math.min(vh/12,vw/24));
                use(label);
                GLES20.glViewport(x+vw/50,y+vh-vh/40-lh,Math.max(1,lh*144/40),lh);
                GLES20.glEnable(GLES20.GL_BLEND);
                GLES20.glBlendFunc(GLES20.GL_ONE,GLES20.GL_ONE_MINUS_SRC_ALPHA);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,directions[cell]);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
                GLES20.glDisable(GLES20.GL_BLEND);
                use(video);
            }
        }
        if (stamp) {
            use(label); int lw=Math.max(1,w*16/100);
            GLES20.glViewport(w/100,h/60,lw,Math.max(1,lw*40/355));
            GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE,GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,labelTex); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
            GLES20.glDisable(GLES20.GL_BLEND);
        }
    }
    void close() {
        for (Channel c:channels) {
            if (c.surface!=null) c.surface.release();
            if (c.texture!=null) { c.texture.setOnFrameAvailableListener(null); c.texture.release(); }
        }
        if (display!=EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
            if (preview!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,preview);
            if (record!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,record);
            if (context!=EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display,context);
            EGL14.eglReleaseThread(); EGL14.eglTerminate(display);
        }
        if (labelBitmap!=null) labelBitmap.recycle();
    }
}
