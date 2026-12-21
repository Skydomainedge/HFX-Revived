#include <jni.h>
#include <cstdlib>
#include <android/log.h>
#include <cerrno>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <string>

#define LOG_TAG "JNI_MEMORY"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::string receive_path(JNIEnv *env,jbyteArray bytes) {
    std::string value(env->GetArrayLength(bytes),'\0');
    env->GetByteArrayRegion(bytes,0,value.size(),reinterpret_cast<jbyte *>(&value[0]));
    return value;
}

extern "C" JNIEXPORT jint JNICALL
Java_top_weixiansen574_hybridfilexfer_ReceiveFileNative_setModified(
        JNIEnv *,jclass,jint descriptor,jlong modified) {
    if(modified<0)return EINVAL;
    struct timespec times[2]={{0,UTIME_OMIT},
            {static_cast<time_t>(modified/1000),static_cast<long>((modified%1000)*1000000)}};
    return futimens(descriptor,times)==0?0:errno;
}

extern "C" JNIEXPORT jint JNICALL
Java_top_weixiansen574_hybridfilexfer_ReceiveFileNative_finish(
        JNIEnv *env,jclass,jboolean publish,jint from,jbyteArray target,
        jlong dir_device,jlong dir_inode,jlong device,jlong inode) {
    std::string dest=receive_path(env,target);
    struct stat d{},f{};
    int result=0;
    if(fstat(from,&d)!=0 || fstatat(from,"data",&f,AT_SYMLINK_NOFOLLOW)!=0)result=errno;
    else if(d.st_dev!=static_cast<dev_t>(dir_device) || d.st_ino!=static_cast<ino_t>(dir_inode)
            || f.st_dev!=static_cast<dev_t>(device) || f.st_ino!=static_cast<ino_t>(inode)
            || !S_ISREG(f.st_mode))result=ESTALE;
    else if(publish) {
        // Atomic no-replace on the actual Android filesystem; unsupported capability stays red.
        if(syscall(SYS_renameat2,from,"data",AT_FDCWD,dest.c_str(),1)!=0)result=errno;
    } else if(unlinkat(from,"data",0)!=0)result=errno;
    return result;
}
//我不会c++，代码由ChatGPT生成
extern "C"
JNIEXPORT jobject JNICALL
Java_top_weixiansen574_hybridfilexfer_NativeMemory_allocateLargeBuffer(JNIEnv *env, jclass clazz,
                                                                       jint size) {
    void *buffer = malloc(size);
    if (!buffer) {
        LOGE("malloc failed! Requested size: %d", size);
        return nullptr;
    }
    return env->NewDirectByteBuffer(buffer, size);
}

extern "C"
JNIEXPORT void JNICALL
Java_top_weixiansen574_hybridfilexfer_NativeMemory_freeBuffer(JNIEnv *env, jclass clazz,
                                                              jobject byteBuffer) {
    void *buffer = env->GetDirectBufferAddress(byteBuffer);
    if (buffer) {
        free(buffer);
        //LOGE("Buffer freed successfully");
    }
}
