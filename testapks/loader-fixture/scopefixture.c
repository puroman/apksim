// Where an import is looked up: in the libraries of the global group (linked with -z global), in the library that asks,
// what it needs (DT_NEEDED) and what those need, as Android's linker does it, and never in a library the app loaded
// beside them. A weak import nothing there defines is NULL, which is how a library asks whether the process has a
// function (jemalloc's sdallocx: apksim answered with a variable of that name in another library, and the call jumped
// into its data).
// One library for each part (build.sh): libscopeneeded.so (NEEDED); libscopeother.so (OTHER), which nobody of the app's
// needs but libscopeloose.so (LOOSE), which calls what are its variables: there a device would jump into its data;
// libscopeglobal.so (GLOBAL), of the global group; and libscopeuser.so, which needs the first. libscopelate.so (LATE)
// is the app's too, and loaded because a plugin's libscopeplugin.so needs it, beside the plugin's own libscopeother.so.
#include <jni.h>
#include <stddef.h>

#if defined(NEEDED)
int scope_shared(void) { return 1; }
int scope_needed(void) { return 2; }
int scope_first(void) { return 2; }
#elif defined(GLOBAL)
int scope_everywhere(void) { return 3; }
int scope_first(void) { return 3; }
#elif defined(OTHER)
void *scope_hook = NULL;
void *scope_only_data = NULL;
void *scope_typed = NULL;
void *scope_shown = NULL;
int scope_function(void) { return 999; }
int scope_shared(void) { return 999; }
int scope_needed(void) { return 999; }
#elif defined(OTHER_AS_LINKED)  // the libscopeother.so that libscopeloose.so is linked against: a function by then
int scope_typed(void) { return 1; }
#elif defined(LOOSE)
int scope_only_data(void);
int scope_hook(void) __attribute__((weak));
int scope_typed(void) __attribute__((weak));
int scope_shown(void) __attribute__((weak));
// Asked whether it is there, and then called, the one must be answered as the other. The stub's answer is -1.
JNIEXPORT jint JNICALL Java_dev_apksim_composeapp_ScopeFixture_callWhatIsData(JNIEnv *env, jclass c) {
  return scope_hook ? scope_hook() : scope_only_data();
}
// Functions of which only the address is taken, as for a call through a pointer: whether each is there.
JNIEXPORT jboolean JNICALL Java_dev_apksim_composeapp_ScopeFixture_hasTyped(JNIEnv *env, jclass c) { return scope_typed != NULL; }
JNIEXPORT jboolean JNICALL Java_dev_apksim_composeapp_ScopeFixture_hasShown(JNIEnv *env, jclass c) { return scope_shown != NULL; }
#elif defined(LATE)
int scope_function(void) __attribute__((weak));
JNIEXPORT jboolean JNICALL Java_dev_apksim_composeapp_ScopeFixture_lateFindsThePlugins(JNIEnv *env, jclass c) { return scope_function != NULL; }
#elif defined(PLUGIN)
int scope_function(void);
JNIEXPORT jint JNICALL Java_dev_apksim_plugin_PluginNative_scope(JNIEnv *env, jclass c) { return scope_function(); }
#else
int scope_shared(void);
int scope_needed(void) __attribute__((weak));
int scope_hook(void) __attribute__((weak));
int scope_function(void) __attribute__((weak));
int scope_everywhere(void) __attribute__((weak));
int scope_first(void);

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_ScopeFixture_check(JNIEnv *env, jclass c) {
  const char *r = scope_shared() != 1              ? "a function of the library it needs is another library's"
                  : !scope_needed                  ? "a weak import the library it needs defines is NULL"
                  : scope_needed() != 2            ? "a weak import is another library's, not the needed one's"
                  : scope_hook                     ? "a weak function is a variable of a library nobody needs"
                  : scope_function                 ? "a weak function is that of a library nobody needs"
                  : !scope_everywhere              ? "a weak function of a library of the global group is NULL"
                  : scope_first() != 3             ? "a function of the global group is that of the library it needs"
                                                   : "ok";
  return (*env)->NewStringUTF(env, r);
}
#endif
