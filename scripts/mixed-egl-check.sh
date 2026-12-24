#!/bin/bash
# A plain launch, where Java's EGL is normally a stand-in. The app hands EGL14 handles
# to an NDK render thread. A successful eglSwapBuffers alone says nothing about the view.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd -P)"
source "$ROOT/scripts/jdk.sh"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
tools="$sdk/build-tools/36.0.0"
android="$sdk/platforms/android-35/android.jar"
ndk=${ANDROID_NDK_HOME:-$sdk/ndk/27.1.12297006}
cc="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android28-clang"
if [[ ! -x "$cc" || ! -f "$android" || ! -x "$tools/d8" ]]; then
  echo "SKIP: mixed EGL needs the Mac Android NDK, platform 35 and build-tools 36.0.0"
  exit 0
fi
if ! "$ROOT/scripts/gles.sh" "$ROOT" dir >/dev/null; then
  echo "SKIP: mixed EGL needs ANGLE"
  exit 0
fi
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
export APKSIM_HOME="$(pwd -P)/state" APKSIM_STANDBY=0 APKSIM_NO_PIN=1 APKSIM_NO_TRAIN=1 APKSIM_APK_AOT=0
mkdir -p "$APKSIM_HOME" lib/arm64-v8a
cat > AndroidManifest.xml <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="test.mixed">
  <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35"/>
  <application android:theme="@android:style/Theme.Material.Light.NoActionBar">
    <activity android:name=".Probe" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
      </intent-filter>
    </activity>
  </application>
</manifest>
XML
cat > Probe.java <<'JAVA'
package test.mixed;
import android.opengl.*;
import android.view.TextureView;
import static android.opengl.EGL14.*;

public class Probe extends android.app.Activity {
  private static native String draw(long display, long context, long surface);
  @Override protected void onCreate(android.os.Bundle state) {
    super.onCreate(state);
    System.loadLibrary("mixed");
    TextureView view = new TextureView(this);
    setContentView(view);
    view.layout(0, 0, 32, 32);
    view.draw(new android.graphics.Canvas());
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(display, new int[1], 0, new int[1], 0);
    if ("".equals(eglQueryString(display, EGL_VERSION))) {
      System.err.println("MIXED stand-in");
      return;
    }
    EGLConfig[] configs = new EGLConfig[1];
    int[] attrs = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    eglChooseConfig(display, attrs, 0, configs, 0, 1, new int[1], 0);
    EGLContext context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT,
        new int[]{EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE}, 0);
    EGLSurface surface = eglCreateWindowSurface(display, configs[0], view.getSurfaceTexture(), new int[]{EGL_NONE}, 0);
    // The first swap takes the new size. The second draw must still work through the same handle.
    view.getSurfaceTexture().setDefaultBufferSize(48, 48);
    Thread worker = new Thread(() -> System.err.println("MIXED draw=" +
        draw(display.getNativeHandle(), context.getNativeHandle(), surface.getNativeHandle())));
    worker.start();
    try { worker.join(10000); } catch (InterruptedException e) { throw new AssertionError(e); }
    if (worker.isAlive()) throw new AssertionError("render thread stuck");
    android.graphics.Bitmap b = view.getBitmap(32, 32);
    System.err.println("MIXED pixel=" + (b == null ? "null" : Integer.toHexString(b.getPixel(8, 8))));
    eglDestroyContext(display, context);
    eglTerminate(display);
  }
}
JAVA
cat > probe.c <<'C'
#include <jni.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <stdio.h>
#define CHECK(call) do { if (!(call)) { \
  char msg[180]; snprintf(msg, sizeof msg, "%s failed (0x%x)", #call, eglGetError()); \
  return (*env)->NewStringUTF(env, msg); \
} } while (0)

JNIEXPORT jstring JNICALL Java_test_mixed_Probe_draw(JNIEnv *env, jclass cls, jlong d, jlong c, jlong s) {
  EGLDisplay display = (EGLDisplay)d;
  EGLContext context = (EGLContext)c;
  EGLSurface surface = (EGLSurface)s;
  EGLint id, width;
  CHECK(eglQueryContext(display, context, EGL_CONFIG_ID, &id));
  for (int i = 0; i < 2; ++i) {
    CHECK(eglMakeCurrent(display, surface, surface, context));
    CHECK(eglGetCurrentSurface(EGL_DRAW) == surface);
    glClearColor(1 - i, i, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    CHECK(eglQuerySurface(display, surface, EGL_WIDTH, &width));
    CHECK(width == (i ? 48 : 32));
    CHECK(eglSwapBuffers(display, surface));
    CHECK(eglGetCurrentSurface(EGL_DRAW) == surface);
    CHECK(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT));
  }
  CHECK(eglDestroySurface(display, surface));
  return (*env)->NewStringUTF(env, "ok");
}
C
"$cc" -shared -fPIC -Wl,-z,max-page-size=16384 probe.c -lEGL -lGLESv2 -o lib/arm64-v8a/libmixed.so
"$JDK/bin/javac" --release 8 -Xlint:-options -cp "$android" -d . Probe.java
JAVA_HOME="$JDK" "$tools/d8" --min-api 28 --lib "$android" test/mixed/Probe.class
"$tools/aapt2" link -I "$android" --manifest AndroidManifest.xml -o probe.apk
zip -q probe.apk classes.dex lib/arm64-v8a/libmixed.so
for mode in default on off; do
  args=(--headless --exit-after-first-frame)
  if [[ "$mode" != default ]]; then args+=(--gles "$mode"); fi
  echo "== mixed EGL ($mode)"
  "$ROOT/apksim" "${args[@]}" "$PWD/probe.apk" >probe.log 2>&1 || { cat probe.log; exit 1; }
  grep '^MIXED ' probe.log || { cat probe.log; exit 1; }
  if [[ "$mode" == off ]]; then
    grep -qx 'MIXED stand-in' probe.log
  else
    grep -qx 'MIXED draw=ok' probe.log
    grep -qx 'MIXED pixel=ff00ff00' probe.log
  fi
done
