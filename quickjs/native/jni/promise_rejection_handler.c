#include <jni.h>
#include "promise_rejection_handler.h"
#include "jni_globals.h"
#include "jni_globals_generated.h"
#include "js_value_to_jobject.h"

void promise_rejection_handler(JSContext *ctx, JSValue promise,
                               JSValue reason,
                               bool is_handled, void *opaque) {
    JNIEnv *env = get_jni_env();
    if (env == NULL) {
        return;
    }
    jobject host = (jobject) opaque;
    if (!is_handled) {
        jobject j_reason = js_value_to_jobject(env, ctx, reason);
        (*env)->CallVoidMethod(env, host,
                               method_quick_js_set_unhandled_promise_rejection(env),
                               j_reason);
        if (j_reason != NULL) {
            (*env)->DeleteLocalRef(env, j_reason);
        }
    } else {
        (*env)->CallVoidMethod(env, host,
                               method_quick_js_clear_handled_promise_rejection(env));
    }
}
