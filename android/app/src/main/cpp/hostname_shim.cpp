// Overrides gethostname() for libndi.so, which uses it as the NDI machine name
// ("MACHINE (source)"). On Android it would otherwise be "LOCALHOST".
//
// This library is linked with -z global (DF_1_GLOBAL) and loaded before libndi.so, so the
// dynamic linker resolves libndi's gethostname import here before reaching libc.
#include <jni.h>
#include <dlfcn.h>
#include <cerrno>
#include <cstring>
#include <unistd.h>

static char g_hostName[64];

extern "C" __attribute__((visibility("default"))) int gethostname(char* name, size_t len) {
    if (g_hostName[0]) {
        const size_t n = strlen(g_hostName);
        if (n + 1 > len) {
            errno = ENAMETOOLONG;
            return -1;
        }
        memcpy(name, g_hostName, n + 1);
        return 0;
    }
    using Fn = int (*)(char*, size_t);
    static Fn real = reinterpret_cast<Fn>(dlsym(RTLD_NEXT, "gethostname"));
    if (!real) {
        errno = ENOSYS;
        return -1;
    }
    return real(name, len);
}

extern "C" JNIEXPORT void JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeSetHostName(JNIEnv* env, jclass, jstring name) {
    const char* chars = env->GetStringUTFChars(name, nullptr);
    strncpy(g_hostName, chars, sizeof(g_hostName) - 1);
    g_hostName[sizeof(g_hostName) - 1] = '\0';
    env->ReleaseStringUTFChars(name, chars);
}
