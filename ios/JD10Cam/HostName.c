// NDI® uses gethostname() as the machine part of a source name ("MACHINE (source)").
// On iOS that is a generic value, so the app provides its own. libndi_ios.a is linked statically,
// so its reference to gethostname resolves to this definition at link time.
#include <errno.h>
#include <string.h>
#include <sys/sysctl.h>
#include <unistd.h>

static char g_host_name[64];

void jd10cam_set_host_name(const char *name) {
    strncpy(g_host_name, name, sizeof(g_host_name) - 1);
    g_host_name[sizeof(g_host_name) - 1] = '\0';
}

int gethostname(char *name, size_t len) {
    if (g_host_name[0]) {
        size_t n = strlen(g_host_name);
        if (n + 1 > len) { errno = ENAMETOOLONG; return -1; }
        memcpy(name, g_host_name, n + 1);
        return 0;
    }
    int mib[2] = { CTL_KERN, KERN_HOSTNAME };
    size_t size = len;
    return sysctl(mib, 2, name, &size, NULL, 0);
}
