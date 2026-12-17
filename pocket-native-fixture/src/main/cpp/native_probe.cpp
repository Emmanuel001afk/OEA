#include <jni.h>

extern "C" JNIEXPORT jint JNICALL
Java_org_oeatest_nativefixture_NativeProbe_conventional(JNIEnv*, jclass) { return 41; }

static jint registered(JNIEnv*, jclass) { return 42; }

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass probe = env->FindClass("org/oeatest/nativefixture/NativeProbe");
    if (probe == nullptr) return JNI_ERR;
    JNINativeMethod methods[] = {{const_cast<char*>("registered"), const_cast<char*>("()I"), reinterpret_cast<void*>(registered)}};
    int result = env->RegisterNatives(probe, methods, 1);
    env->DeleteLocalRef(probe);
    return result == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
