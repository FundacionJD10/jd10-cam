// Exposes the NDI® SDK C API (and the host-name override) to Swift.
#include <Processing.NDI.Lib.h>

/// Sets the name NDI uses as its machine name ("MACHINE (source)"). Call before NDIlib_initialize.
void jd10cam_set_host_name(const char *name);
