#include "quickjs_version.h"
#include "quickjs.h"

const char *quickjs_version() {
    return JS_GetVersion();
}