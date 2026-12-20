#include <android/hardware_buffer.h>
#include <GLES2/gl2.h>
#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>

// Qualcomm AIS 4.6, LP64 client shipped in GW V35 3B11.
// Only input enumeration, stream lifetime and client-owned capture buffers are used.
enum { MAX_INPUTS=16, MAX_CHANNELS=4, SLOT_COUNT=4, TIMEOUT=6 };
enum { UYVY=0x07080102, RGB888=0x07080300, NV12=0x07080402, NV21=0x07080101 };
typedef struct { uint32_t flags, version; const char *name; uint64_t reserved[2]; } Init;
typedef struct {
    uint32_t id;
    uint8_t metadata[160];
    uint32_t width, height;
    float fps;
    uint8_t modes[112];
    uint32_t format;
    uint8_t other_formats[24];
} Input;
typedef struct { uint32_t width, height, stride, size; intptr_t fd; } Plane;
typedef struct { Plane plane[3]; uint32_t count, reserved; } Buffer;
typedef struct { uint32_t format; Buffer *items; uint32_t count, flags; } BufferList;
typedef struct { uint32_t index; uint32_t metadata[11]; } Frame;
typedef struct { int version, num_fds, num_ints; int data[]; } NativeHandle;

_Static_assert(sizeof(Input)==316 && offsetof(Input,format)==288, "AIS input ABI");
_Static_assert(sizeof(Buffer)==80 && offsetof(Buffer,count)==72, "AIS buffer ABI");
_Static_assert(sizeof(BufferList)==24 && sizeof(Frame)==48, "AIS frame ABI");

typedef struct {
    int (*initialize)(const Init *);
    int (*uninitialize)(void);
    int (*query_inputs)(Input *,uint32_t,uint32_t *);
    void *(*open)(uint32_t);
    int (*close)(void *);
    int (*s_buffers)(void *,const BufferList *);
    int (*start)(void *);
    int (*stop)(void *);
    int (*get_frame)(void *,Frame *,uint64_t,uint32_t);
    int (*release_frame)(void *,uint32_t);
    const NativeHandle *(*native_handle)(const AHardwareBuffer *);
} Api;
typedef struct {
    Input spec;
    void *handle;
    AHardwareBuffer *memory[SLOT_COUNT];
    Buffer buffers[SLOT_COUNT];
    BufferList list;
    void *pixels[SLOT_COUNT];
    int streaming, uploaded;
} Channel;
typedef struct {
    void *library, *window;
    Api api;
    int initialized, count;
    Channel cameras[MAX_CHANNELS];
} Session;

static void fail(JNIEnv *env,const char *msg) {
    jclass error=(*env)->FindClass(env,"java/lang/IllegalStateException");
    if (error) (*env)->ThrowNew(env,error,msg);
}
static void result_error(JNIEnv *env,const char *op,int id,int result) {
    char message[200];
    snprintf(message,sizeof(message),"AIS 4.6 · %s · input=%d · code=%d",op,id,result);
    fail(env,message);
}
static void release_session(Session *s) {
    if (!s) return;
    for (int i=s->count-1;i>=0;i--) {
        Channel *c=&s->cameras[i];
        if (c->streaming) s->api.stop(c->handle);
        if (c->handle) s->api.close(c->handle);
        for (int j=0;j<SLOT_COUNT;j++) {
            if (c->pixels[j]) munmap(c->pixels[j],c->buffers[j].plane[0].size);
            if (c->memory[j]) AHardwareBuffer_release(c->memory[j]);
        }
    }
    if (s->initialized) s->api.uninitialize();
    free(s);
}
// Keep one process-wide reference. Vendor threads can still be exiting after
// uninitialize returns. Do not unmap their code between preview and recording.
static void *library_handle(void **slot,const char *name) {
    static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
    pthread_mutex_lock(&lock);
    if (!*slot) *slot=dlopen(name,RTLD_NOW|RTLD_LOCAL);
    void *handle=*slot;
    pthread_mutex_unlock(&lock);
    return handle;
}
static int bind_client(JNIEnv *env, Session *s) {
    static void *library, *window;
    s->library=library_handle(&library,"libais_client.so");
    if (!s->library) { fail(env,dlerror()); return 0; }
#define IMPORT(name) do { \
    s->api.name=dlsym(s->library,"qcarcam_" #name); \
    if (!s->api.name) { fail(env,"AIS: missing qcarcam_" #name); return 0; } \
} while (0)
    IMPORT(initialize); IMPORT(uninitialize); IMPORT(query_inputs);
    IMPORT(open); IMPORT(close); IMPORT(s_buffers); IMPORT(start); IMPORT(stop);
    IMPORT(get_frame); IMPORT(release_frame);
#undef IMPORT
    s->window=library_handle(&window,"libnativewindow.so");
    if (s->window) s->api.native_handle=dlsym(s->window,"AHardwareBuffer_getNativeHandle");
    if (!s->api.native_handle) { fail(env,"AIS: AHardwareBuffer_getNativeHandle unavailable"); return 0; }
    return 1;
}
// Loading the client verifies the ABI without claiming any camera or starting AIS.
JNIEXPORT void JNICALL Java_dev_vakdeveloper_camrecorder_H9Camera_checkClient(JNIEnv *env,jclass cls) {
    Session *s=calloc(1,sizeof(*s));
    if (!s) { fail(env,"AIS: memory"); return; }
    bind_client(env,s);
    release_session(s);
}
static int setup_buffers(JNIEnv *env,Session *s,Channel *c) {
    uint32_t w=c->spec.width,h=c->spec.height,fmt=c->spec.format;
    if (!w || !h || w>4096 || h>2160 || (w&1) || (h&1)) {
        result_error(env,"geometry",c->spec.id,-1); return 0;
    }
    if (fmt!=UYVY && fmt!=RGB888 && fmt!=NV12 && fmt!=NV21) {
        result_error(env,"unsupported pixel format",c->spec.id,(int)fmt); return 0;
    }
    uint32_t stride=w*(fmt==UYVY ? 2 : fmt==RGB888 ? 3 : 1);
    uint32_t bytes=stride*h;
    if (fmt==NV12 || fmt==NV21) bytes+=bytes/2;
    bytes=(bytes+4095u)&~4095u;
    AHardwareBuffer_Desc desc={.width=bytes, .height=1, .layers=1,
        .format=AHARDWAREBUFFER_FORMAT_BLOB,
        .usage=AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN|AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN};
    for (int i=0;i<SLOT_COUNT;i++) {
        int rc=AHardwareBuffer_allocate(&desc,&c->memory[i]);
        if (rc!=0) { result_error(env,"allocate",c->spec.id,rc); return 0; }
        const NativeHandle *handle=s->api.native_handle(c->memory[i]);
        if (!handle || handle->num_fds<1 || handle->data[0]<0) {
            result_error(env,"buffer handle",c->spec.id,-1); return 0;
        }
        c->buffers[i].plane[0]=(Plane){w,h,stride,bytes,handle->data[0]};
        c->buffers[i].count=1;
        // AIS exports the plane from byte zero of the fd. A gralloc CPU view can
        // start at a different offset, which shifts the RGB triplets.
        void *pixels=mmap(NULL,bytes,PROT_READ,MAP_SHARED,handle->data[0],0);
        if (pixels!=MAP_FAILED) c->pixels[i]=pixels;
    }
    c->list=(BufferList){fmt,c->buffers,SLOT_COUNT,0};
    int rc=s->api.s_buffers(c->handle,&c->list);
    if (rc!=0) {
        c->list.flags=0x10; // OS handle flag supported by the alternate buffer API
        rc=s->api.s_buffers(c->handle,&c->list);
    }
    if (rc!=0) { result_error(env,"qcarcam_s_buffers",c->spec.id,rc); return 0; }
    return 1;
}
static int discover(JNIEnv *env,Session *s,jobject camera) {
    Init init={.version=0x406, .name="CamRecorder"};
    int rc=s->api.initialize(&init);
    if (rc!=0) { result_error(env,"qcarcam_initialize",-1,rc); return 0; }
    s->initialized=1;
    Input inputs[MAX_INPUTS]={0};
    uint32_t total=0, returned=0;
    rc=s->api.query_inputs(NULL,0,&total);
    if (rc!=0) { result_error(env,"qcarcam_query_inputs (count)",-1,rc); return 0; }
    if (total>MAX_INPUTS) {
        char msg[128];
        snprintf(msg,sizeof(msg),"AIS: %u inputs reported (supported limit %d)",total,MAX_INPUTS);
        fail(env,msg); return 0;
    }
    if (total) {
        rc=s->api.query_inputs(inputs,total,&returned);
        if (rc!=0) { result_error(env,"qcarcam_query_inputs",-1,rc); return 0; }
        if (returned>total) { fail(env,"AIS: input count changed during query"); return 0; }
    }
    // Retain the advertised formats even if a subsequent open or allocation fails.
    jint values[MAX_INPUTS*4];
    for (uint32_t i=0;i<returned;i++) {
        values[4*i]=inputs[i].id;
        values[4*i+1]=inputs[i].width;
        values[4*i+2]=inputs[i].height;
        values[4*i+3]=inputs[i].format;
    }
    jclass type=(*env)->GetObjectClass(env,camera);
    if (!type) return 0;
    jmethodID capture=(*env)->GetMethodID(env,type,"onInputs","([I)V");
    if (!capture) return 0;
    jintArray list=(*env)->NewIntArray(env,returned*4);
    if (!list) return 0;
    (*env)->SetIntArrayRegion(env,list,0,returned*4,values);
    if ((*env)->ExceptionCheck(env)) return 0;
    (*env)->CallVoidMethod(env,camera,capture,list);
    if ((*env)->ExceptionCheck(env)) return 0;
    if (!returned) { fail(env,"AIS: qcarcam_query_inputs returned 0 inputs"); return 0; }
    // Keep the enumeration order independent of the physical position of the lenses.
    for (int id=4;id<=8;id++) {
        if (id==8 && s->count) break;
        for (uint32_t j=0;j<returned;j++) {
            if (inputs[j].id==(uint32_t)id) {
                s->cameras[s->count++].spec=inputs[j];
                break;
            }
        }
    }
    if (!s->count) {
        char msg[200]="AIS: no AVM input 4-8. Available:";
        for (uint32_t j=0;j<returned;j++) {
            size_t n=strlen(msg);
            snprintf(msg+n,sizeof(msg)-n," %u",inputs[j].id);
        }
        fail(env,msg); return 0;
    }
    for (int i=0;i<s->count;i++) {
        Channel *c=&s->cameras[i];
        c->handle=s->api.open(c->spec.id);
        if (!c->handle) {
            char msg[128];
            snprintf(msg,sizeof(msg),"AIS 4.6 · qcarcam_open · input=%u · NULL",c->spec.id);
            fail(env,msg); return 0;
        }
        if (!setup_buffers(env,s,c)) return 0;
        rc=s->api.start(c->handle);
        if (rc!=0) { result_error(env,"qcarcam_start",c->spec.id,rc); return 0; }
        c->streaming=1;
    }
    return 1;
}

JNIEXPORT jlong JNICALL Java_dev_vakdeveloper_camrecorder_H9Camera_connect(JNIEnv *env,jobject camera) {
    Session *s=calloc(1,sizeof(*s));
    if (!s) { fail(env,"AIS: memory"); return 0; }
    if (!bind_client(env,s) || !discover(env,s,camera)) { release_session(s); return 0; }
    return (jlong)(intptr_t)s;
}
JNIEXPORT jintArray JNICALL Java_dev_vakdeveloper_camrecorder_H9Camera_channels(JNIEnv *env,jclass cls,jlong token) {
    Session *s=(Session *)(intptr_t)token;
    jint spec[MAX_CHANNELS*4];
    for (int i=0;i<s->count;i++) {
        const Input *in=&s->cameras[i].spec;
        spec[4*i]=in->id; spec[4*i+1]=in->width; spec[4*i+2]=in->height; spec[4*i+3]=in->format;
    }
    jintArray result=(*env)->NewIntArray(env,s->count*4);
    if (result) (*env)->SetIntArrayRegion(env,result,0,s->count*4,spec);
    return result;
}

static int upload(Channel *c,GLuint texture,void *data) {
    GLenum type=GL_RGBA;
    int width=c->spec.width,height=c->spec.height;
    switch (c->spec.format) {
        case UYVY: width/=2; break;
        case RGB888: type=GL_RGB; break;
        case NV12: case NV21: type=GL_LUMINANCE; height+=height/2; break;
    }
    glBindTexture(GL_TEXTURE_2D,texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT,1);
    if (!c->uploaded) {
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
        glTexImage2D(GL_TEXTURE_2D,0,type,width,height,0,type,GL_UNSIGNED_BYTE,data);
        c->uploaded=1;
    } else glTexSubImage2D(GL_TEXTURE_2D,0,0,0,width,height,type,GL_UNSIGNED_BYTE,data);
    return glGetError();
}
JNIEXPORT jboolean JNICALL Java_dev_vakdeveloper_camrecorder_H9Camera_uploadFrame(
        JNIEnv *env,jclass cls,jlong token,jint index,jint texture) {
    Session *s=(Session *)(intptr_t)token;
    if (!s || index<0 || index>=s->count) { fail(env,"AIS: channel"); return JNI_FALSE; }
    Channel *c=&s->cameras[index];
    Frame frame={0};
    int rc=s->api.get_frame(c->handle,&frame,1000000ULL,0);
    if (rc==TIMEOUT) return JNI_FALSE;
    if (rc!=0) { result_error(env,"qcarcam_get_frame",c->spec.id,rc); return JNI_FALSE; }
    if (frame.index>=SLOT_COUNT) { result_error(env,"frame index",c->spec.id,frame.index); return JNI_FALSE; }
    void *data=NULL;
    AHardwareBuffer *buffer=c->memory[frame.index];
    rc=AHardwareBuffer_lock(buffer,AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,-1,NULL,&data);
    if (!rc) {
        if (c->pixels[frame.index]) data=c->pixels[frame.index];
        rc=data ? upload(c,texture,data) : -1;
        int unlock=AHardwareBuffer_unlock(buffer,NULL);
        if (!rc) rc=unlock;
    }
    int release=s->api.release_frame(c->handle,frame.index);
    if (rc) result_error(env,"frame upload",c->spec.id,rc);
    else if (release) result_error(env,"qcarcam_release_frame",c->spec.id,release);
    return rc==0 && release==0;
}
JNIEXPORT void JNICALL Java_dev_vakdeveloper_camrecorder_H9Camera_disconnect(JNIEnv *env,jclass cls,jlong token) {
    release_session((Session *)(intptr_t)token);
}
