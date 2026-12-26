# apksim for Linux, headless, for CI: linux/amd64 (APKs' x86_64 native libraries) or linux/arm64 (their arm64-v8a
# ones), each built natively for its CPU. amd64 also runs on Apple Silicon under Rosetta, but arm64 runs there natively
# and is much faster. Build with scripts/docker-build.sh [TAG] [--platform linux/arm64], which stages the context.
FROM eclipse-temurin:24-jdk AS native
# Opt-in libx264 High Profile H.264 encoder (`--build-arg ENABLE_X264=1`, GPL; off in the public Apache-2.0 image).
ARG ENABLE_X264=0
# Retry apt-get across transient Ubuntu mirror syncs (404 / Packages.gz size mismatch).
# Installed in one step (including FFmpeg build tools) so apt-get update runs once and stays cached across code changes.
RUN for i in 1 2 3 4 5 6; do \
      rm -rf /var/lib/apt/lists/* && \
      apt-get -o Acquire::Retries=5 -o Acquire::http::No-Cache=true update && \
      apt-get -o Acquire::Retries=5 -o Acquire::http::No-Cache=true install -y --no-install-recommends \
        gcc libc6-dev unzip zip libopenh264-dev libvpx-dev libopus-dev libexpat1-dev \
        curl ca-certificates xz-utils make $([ "$(uname -m)" = x86_64 ] && echo nasm) \
        $([ "$ENABLE_X264" = 1 ] && echo libx264-dev) && break; \
      [ "$i" -lt 6 ] || exit 1; \
      sleep 5; \
    done && \
    rm -rf /var/lib/apt/lists/*
# H.264 decoding for MediaCodec and libwebrtc (native/linux/avdecoder_linux.c): FFmpeg's libavcodec with only the decoders named in
# VIDEO_DECODERS and libswscale, built from the pinned release's source and linked statically into libvtdecoder.so below
# (LGPL 2.1+, see THIRD-PARTY-NOTICES.md). Before COPY native so a change to apksim's own code does not rebuild it.
# nasm is for x86_64's assembly (arm64's is assembled by gcc); pthreads is the C library's.
# h264 by default: the published image ships no HEVC decoder (its patent licensing is the less settled of the two).
# `--build-arg VIDEO_DECODERS=h264,hevc,vp9` adds HEVC and VP9 to an image you build yourself; MediaCodec lists what is there.
ARG VIDEO_DECODERS=h264
# AAC and MP3 decoding for MediaCodec (native/linux/avaudio_linux.c, libsimaudio.so below), from the same FFmpeg build:
# `--build-arg AUDIO_DECODERS=aac,mp3float` (the default; mp3float is FFmpeg's name for its MP3 decoder). Empty leaves the
# library out, and with it the Opus decoder and the AAC encoder below. The parsers (aac, aac_latm,
# mpegaudio) are small and always built.
ARG AUDIO_DECODERS=aac,mp3float
# MediaCodec's AAC encoder (the same library): `--build-arg AUDIO_ENCODERS=` leaves it out, and MediaCodecList then has none.
ARG AUDIO_ENCODERS=aac
ARG FFMPEG_VERSION=7.1.5
ARG FFMPEG_SHA256=de668509caf9e35e3cd162473441fdb29538c6d96ed080292b3cf9e6fc5d558f
RUN mkdir /tmp/ffmpeg && cd /tmp/ffmpeg && \
    curl -fsSL -o ffmpeg.tar.xz "https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz" && \
    echo "$FFMPEG_SHA256  ffmpeg.tar.xz" | sha256sum -c - && \
    tar xf ffmpeg.tar.xz && cd "ffmpeg-$FFMPEG_VERSION" && \
    ./configure --prefix=/opt/ffmpeg --disable-everything --disable-programs --disable-doc --disable-network \
      --disable-autodetect --disable-debug --disable-avdevice --disable-avformat --disable-avfilter --disable-swresample \
      --enable-pic --enable-static --disable-shared --enable-pthreads \
      --enable-decoder="$VIDEO_DECODERS${AUDIO_DECODERS:+,$AUDIO_DECODERS}" ${AUDIO_ENCODERS:+--enable-encoder="$AUDIO_ENCODERS"} \
      --enable-parser="$VIDEO_DECODERS,aac,aac_latm,mpegaudio" --enable-bsf=vp9_superframe_split --enable-swscale && \
    make -j"$(nproc)" && make install && \
    cd / && rm -rf /tmp/ffmpeg
WORKDIR /src
COPY native native
# Natives: the ELF loader and bionic shim (the window, Metal and VideoToolbox parts are macOS-only).
RUN mkdir -p /opt/apksim/work/runtime/icu && \
    gcc -O2 -shared -fPIC -D_GNU_SOURCE -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libelfloader.so native/elfloader.c native/linux/bionic_linux.c native/bionic_common.c native/bionic_signals.c native/bionic_libc.c native/bionic_fts.c native/bionic_wchar.c native/linux/jnibridge_linux.c native/jnigraphics.c native/nativegl.c native/externaltex.c native/hwbuffer.c native/assets.c native/alooper.c native/atrace.c native/sharedmem.c native/crashnotes.c native/rawsyscalls.c native/nativeactivity.c -ldl -lm -lpthread && \
    # A thread's slot for libraries that use the thread pointer themselves (Go's), opened by libelfloader.so on arm64.
    gcc -O2 -Wall -shared -fPIC -o /opt/apksim/work/runtime/librawslot.so native/linux/rawslot.c && \
    # Unused heap pages given back while idle (HeapTrim.java).
    gcc -O2 -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libheaptrim.so native/heaptrim.c -ldl && \
    if [ "$(uname -m)" = x86_64 ]; then gcc -O2 -Wall -shared -fPIC -D_GNU_SOURCE -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libhwuipatch.so native/hwuipatch.c -ldl -lm -lpthread; fi && \
    gcc -O2 -Wall -shared -fPIC -D_GNU_SOURCE -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -fno-delete-null-pointer-checks -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libdevicepaths.so native/devicepaths.c -ldl && \
    # android.util.Xml.parse with a SAX handler (NativeExpat.java): Android's ExpatParser over the distribution's Expat (libexpat1 below).
    gcc -O2 -Wall -shared -fPIC -Wl,-z,defs -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libexpatparser.so native/expatparser.c -lexpat && \
    # apksim serve's H.264 stream: OpenH264 (and opt-in libx264 when ENABLE_X264=1), opened at run time.
    # -O3: its BGRA->I420 loops are written for the vectorizer (checked below).
    if [ "$ENABLE_X264" = 1 ]; then \
      gcc -O3 -Wall -shared -fPIC -DAPKSIM_WITH_X264=1 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
        -o /opt/apksim/work/runtime/libh264enc.so native/linux/h264enc_linux.c native/linux/h264enc_x264.c -ldl; \
    else \
      gcc -O3 -Wall -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
        -o /opt/apksim/work/runtime/libh264enc.so native/linux/h264enc_linux.c -ldl; \
    fi && \
    # apksim serve's VP9 stream: libvpx (BSD-3-Clause), opened at run time (libvpx9 below).
    gcc -O3 -Wall -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libvp9enc.so native/linux/vp9enc_linux.c -ldl && \
    # apksim serve's sound as Opus for tabs that ask: libopus (BSD-3-Clause), opened at run time (libopus0 below).
    gcc -O2 -Wall -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libaudioenc.so native/linux/opusenc_linux.c -ldl && \
    # Warm launches (Standby.java; on Linux for apksim serve by default, else opt-in, APKSIM_STANDBY=1): the standby's socket
    # hand-off and the launcher's client, the same sources as the Mac's.
    gcc -O2 -Wall -shared -fPIC -D_GNU_SOURCE -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
      -o /opt/apksim/work/runtime/libstandby.so native/standby.c && \
    gcc -O2 -Wall -D_GNU_SOURCE -o /opt/apksim/work/runtime/apksim-client native/apksim-client.c
# The H.264 encoder, checked with native/linux/h264enc_bench.c (its code compiled in, frames decoded with the FFmpeg
# above, not shipped): on synthetic frames driven as FrameStream drives it, a keyframe with SPS and PPS whenever one is
# asked for and none otherwise, every frame decoding at once, refined still frames sharp, the BGRA->I420 conversion
# exactly the reference's, and a phone-size encoder opening at 20000 and 100000 kbps (beam's default, --bitrate's most)
# with a keyframe that decodes. The check must be able to fail; the library exports only its JNI functions and links no
# OpenH264 or FFmpeg (OpenH264 is opened at run time).
RUN FF=/opt/ffmpeg && L=/opt/apksim/work/runtime/libh264enc.so && \
    if [ "$ENABLE_X264" = 1 ]; then \
      gcc -O3 -Wall -DAPKSIM_WITH_X264=1 -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I$FF/include -o /tmp/h264enc_bench \
        native/linux/h264enc_bench.c native/linux/h264enc_x264.c $FF/lib/libavcodec.a $FF/lib/libavutil.a -ldl -lm -lpthread && \
      APKSIM_H264_ENCODER=openh264 /tmp/h264enc_bench --selftest && \
      APKSIM_H264_ENCODER=x264 /tmp/h264enc_bench --selftest; \
    else \
      gcc -O3 -Wall -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I$FF/include -o /tmp/h264enc_bench \
        native/linux/h264enc_bench.c $FF/lib/libavcodec.a $FF/lib/libavutil.a -ldl -lm -lpthread && \
      /tmp/h264enc_bench --selftest; \
    fi && \
    ! H264ENC_MIN_PSNR=99 /tmp/h264enc_bench --selftest >/dev/null 2>&1 && \
    ! ldd $L | grep -E 'libopenh264|libx264|libav' && \
    ! nm -D --defined-only $L | awk '{print $3}' | grep -vE '^(Java_dev_apksim_video_H264Encoder_|_init$|_fini$|_edata$|_end$|__bss_start$)' && \
    rm /tmp/h264enc_bench && \
    V=/opt/apksim/work/runtime/libvp9enc.so && \
    gcc -O3 -Wall -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -o /tmp/vp9enc_check native/linux/vp9enc_check.c -ldl && \
    /tmp/vp9enc_check && \
    ! ldd $V | grep -E 'libvpx|libav' && \
    ! nm -D --defined-only $V | awk '{print $3}' | grep -vE '^(Java_dev_apksim_video_Vp9Encoder_|_init$|_fini$|_edata$|_end$|__bss_start$)' && \
    rm /tmp/vp9enc_check && \
    # The Opus encoder, checked with native/linux/opusenc_check.c (its code compiled in, decoded back with libopus): a
    # tone's pitch, level and SINAD per channel, every packet's TOC, the bit rate on noise. It must be able to fail
    # (OPUSENC_MIN_SNR=99); the library exports only its JNI functions and links no libopus (opened at run time).
    O=/opt/apksim/work/runtime/libaudioenc.so && \
    gcc -O2 -Wall -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -o /tmp/opusenc_check native/linux/opusenc_check.c -ldl -lopus -lm && \
    /tmp/opusenc_check && \
    ! OPUSENC_MIN_SNR=99 /tmp/opusenc_check >/dev/null 2>&1 && \
    ! ldd $O | grep -E 'libopus' && \
    ! nm -D --defined-only $O | awk '{print $3}' | grep -vE '^(Java_dev_apksim_video_OpusEncoder_|_init$|_fini$|_edata$|_end$|__bss_start$)' && \
    rm /tmp/opusenc_check
# MediaCodec's and libwebrtc's video decoders: libvtdecoder.so (dev.apksim.video.VideoToolbox's natives on libavcodec). FFmpeg's archives
# are linked in with their symbols private (an APK may bring its own FFmpeg), so only the JNI functions are exported.
# The decoder is checked here on a clip per codec (B-frames and reordering, pts, size, colours, I420, a reset), which is not
# shipped; a codec left out of VIDEO_DECODERS must not open.
COPY media /tmp/media
RUN FF=/opt/ffmpeg && L=/opt/apksim/work/runtime/libvtdecoder.so && \
    gcc -O2 -shared -fPIC -fvisibility=hidden -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I$FF/include \
      -o $L native/linux/avdecoder_linux.c \
      -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,--gc-sections -Wl,-z,defs -Wl,-z,noexecstack \
      $FF/lib/libavcodec.a $FF/lib/libswscale.a $FF/lib/libavutil.a -lm -lpthread && \
    strip --strip-unneeded $L && \
    gcc -O2 -Wall -I$FF/include -o /tmp/avdecoder_check native/linux/avdecoder_check.c \
      $FF/lib/libavcodec.a $FF/lib/libswscale.a $FF/lib/libavutil.a -lm -lpthread && \
    /tmp/avdecoder_check /tmp/media/clip.h264 h264 640 360 && \
    case ",$VIDEO_DECODERS," in \
      *,hevc,*) /tmp/avdecoder_check /tmp/media/clip.h265 h265 640 360 ;; \
      *) /tmp/avdecoder_check --absent h265 ;; \
    esac && \
    # the checks must be able to fail: a wrong size is a failure, and H.264 is not absent
    ! /tmp/avdecoder_check --absent h264 && \
    ! /tmp/avdecoder_check /tmp/media/clip.h264 h264 641 360 2>/dev/null && \
    ! ldd $L | grep -E 'libav|libsw' && \
    ! nm -D --defined-only $L | awk '{print $3}' | grep -vE '^(Java_dev_apksim_video_VideoToolbox_|_init$|_fini$|_edata$|_end$|__bss_start$)' && \
    ls -l $L && rm -rf /tmp/avdecoder_check
# MediaCodec's audio codecs: libsimaudio.so, the Linux half of dev.apksim.video.SimAudio (the Mac's is native/audio.m).
# Same static, private-symbol link as above, checked on a tone per codec (frames, rate, channels, pitch, a reset); a decoder
# left out of AUDIO_DECODERS must not open, and with none the library is not built (SimAudio then lists no audio codecs,
# encoder and Opus included). The AAC encoder's tones are decoded back where the AAC decoder is built too; Opus is libopus0's, opened at run time (libopus-dev is here for the check alone).
RUN FF=/opt/ffmpeg && L=/opt/apksim/work/runtime/libsimaudio.so && \
    if [ -n "$AUDIO_DECODERS" ]; then \
      gcc -O2 -shared -fPIC -fvisibility=hidden -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I$FF/include \
        -o $L native/linux/avaudio_linux.c \
        -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -Wl,--gc-sections -Wl,-z,defs -Wl,-z,noexecstack \
        $FF/lib/libavcodec.a $FF/lib/libavutil.a -lm -lpthread -ldl && \
      strip --strip-unneeded $L && \
      gcc -O2 -Wall -DAUDEC_CHECK_OPUS -I$FF/include -o /tmp/avaudio_check native/linux/avaudio_check.c $FF/lib/libavcodec.a $FF/lib/libavutil.a -lopus -lm -lpthread -ldl && \
      case ",$AUDIO_DECODERS," in *,aac,*) /tmp/avaudio_check /tmp/media/clip.aac aac 44100 2 ;; *) /tmp/avaudio_check --absent aac ;; esac && \
      case ",$AUDIO_DECODERS," in *,mp3float,*|*,mp3,*) /tmp/avaudio_check /tmp/media/clip.mp3 mp3 44100 2 ;; *) /tmp/avaudio_check --absent mp3 ;; esac && \
      ! /tmp/avaudio_check /tmp/media/clip.aac aac 48000 2 2>/dev/null && \
      case ",$AUDIO_ENCODERS," in *,aac,*) /tmp/avaudio_check --encode 44100 2 128000 && /tmp/avaudio_check --encode 16000 1 32000 && /tmp/avaudio_check --encode 48000 2 96000 ;; *) ! /tmp/avaudio_check --encode 44100 2 128000 ;; esac && \
      /tmp/avaudio_check --opus && \
      ! ldd $L | grep -E 'libav|libsw|libopus' && \
      ! nm -D --defined-only $L | awk '{print $3}' | grep -vE '^(Java_dev_apksim_video_SimAudio_|_init$|_fini$|_edata$|_end$|__bss_start$)' && \
      ls -l $L; \
    fi && \
    rm -rf /tmp/media /tmp/avaudio_check
# The runtime's class path: work/lib with the runtime's own libraries relocated (scripts/build.sh, relocate-libs.java).
# Copied after native builds so Java/lib changes keep every C and FFmpeg layer cached.
COPY lib /opt/apksim/work/runtime/lib
# Robolectric's native runtime (Android's HWUI, Skia, SQLite for Linux), fonts and ICU data, unpacked once.
# The newest of each, should an older one be left in work/runtime/lib; the others go.
RUN cd /opt/apksim/work && ALL="$(ls runtime/lib/android-all-instrumented-*.jar | sort -V | tail -1)" && \
    DIST="$(ls runtime/lib/nativeruntime-dist-compat-*.jar | sort -V | tail -1)" && \
    for J in runtime/lib/nativeruntime-dist-compat-*.jar; do [ "$J" = "$DIST" ] || rm "$J"; done && \
    # Robolectric's runtime for this CPU (x86_64 or aarch64; aarch64 from nativeruntime-dist-compat 1.0.20) must be there.
    test -n "$(unzip -l "$DIST" "native/linux/$(uname -m)/*" | grep nativeruntime)" && \
    for JAR in "$ALL" "$DIST"; do \
      unzip -q -o "$JAR" 'fonts/*' 'hyphen-data/*' -d runtime 2>/dev/null || true; \
      unzip -q -o -j "$JAR" "native/linux/$(uname -m)/*" -d runtime 2>/dev/null || true; \
    done && \
    unzip -q -o -p "$ALL" "$(unzip -l "$ALL" | awk '{print $4}' | grep '^icu/icudt' | head -1)" > runtime/icu/icudt.dat && \
    # Now unpacked, they need not ship twice: the compat jar is not on the classpath, and android-all keeps its classes
    # and framework resources but drops natives for other platforms, fonts and ICU data.
    rm "$DIST" && zip -q -d "$ALL" 'native/*' 'fonts/*' 'icu/*' 'hyphen-data/*'

# What changes with every commit starts here (docker-build.sh --prefetch pulls what is above it ahead).
FROM native AS build
COPY apksim.jar /opt/apksim/work/apksim.jar
# Flatten framework jar trampolines (B2) and strip duplicate .class entries from android-all-instrumented-*.jar
# (keeping resources.arsc, res/, AndroidManifest.xml there for Robolectric's dependency.dir) so the image stays compact.
RUN cd /opt/apksim/work && ALL="$(ls runtime/lib/android-all-instrumented-*.jar | sort -V | tail -1)" && \
    CP="apksim.jar:$(ls runtime/lib/*.jar | tr '\n' ':')" && \
    java -XX:+UseSerialGC -Xmx2g -XX:TieredStopAtLevel=1 -cp "$CP" dev.apksim.FrameworkFlattener \
      "$ALL" runtime/android-all-flat.jar apksim.jar runtime/lib && \
    zip -q -d "$ALL" '*.class' && rm -f runtime/android-all-flat.jar.stamp
# Both Robolectric libraries (android-all's libandroid_runtime and nativeruntime-dist-compat) must be unpacked for this CPU.
RUN cd /opt/apksim/work/runtime && test -e libandroid_runtime.so && test -e librobolectric-nativeruntime.so

FROM eclipse-temurin:24-jre AS packages
ARG ENABLE_X264=0
LABEL org.opencontainers.image.source=https://github.com/aglose/apksim \
      org.opencontainers.image.url=https://apksim.dev/ \
      org.opencontainers.image.documentation=https://apksim.dev/latest/linux-and-docker/ \
      org.opencontainers.image.description="apksim: run Android APKs and their instrumented tests headless, no emulator" \
      org.opencontainers.image.licenses=Apache-2.0
# GLES for test runs that render offscreen (dev.apksim.gl): Mesa's software EGL and GLES, on EGL's surfaceless platform
# (no display server), where pbuffers work. Python for scripts/instrument.py (a whole suite in one container),
# snapshot.py (screenshot tests, docs/snapshots.md), drive.py and journey.py (docs/replay.md). OpenH264 for `apksim serve`'s H.264 stream,
# libvpx for its VP9 stream, libopus for its sound as Opus. Expat for Android's SAX parser (libexpatparser.so). What
# `apksim maestro` needs (grpcio, adb, the Maestro CLI) is left to an image built on this one (docs/linux-docker.md
# "Maestro in Docker").
# tzdata-legacy: the older zone names a device has too (US/Pacific, Asia/Calcutta), which Ubuntu keeps apart (DevicePaths.tzdata).
# tini: `apksim serve` as PID 1 runs under it, which reaps the instances its warm standby becomes (issue 561).
# Retry apt-get across transient Ubuntu mirror syncs (404 / Packages.gz size mismatch).
# APT_CACHE_WEEK (ISO week, passed by docker-build.sh) busts this layer weekly so cached builds do not ship stale packages.
ARG APT_CACHE_WEEK=0
RUN : "apt-cache-week=$APT_CACHE_WEEK" && \
    for i in 1 2 3 4 5 6; do \
      rm -rf /var/lib/apt/lists/* && \
      apt-get -o Acquire::Retries=5 -o Acquire::http::No-Cache=true update && \
      apt-get -o Acquire::Retries=5 -o Acquire::http::No-Cache=true install -y --no-install-recommends \
        libegl1 libgles2 libegl-mesa0 libgl1-mesa-dri python3 libopenh264-7 libvpx9 libopus0 libexpat1 tini tzdata-legacy $([ "$ENABLE_X264" = 1 ] && echo libx264-164) && break; \
      [ "$i" -lt 6 ] || exit 1; \
      sleep 5; \
    done && \
    rm -rf /var/lib/apt/lists/*

# For CI only: a build of this stage has the two stages above unpacked, by a step that is never cached.
FROM packages AS ci-prefetch
ARG CI_PREFETCH=
RUN --mount=type=bind,from=native,source=/opt/apksim,target=/mnt : "$CI_PREFETCH"

FROM packages AS runtime
ENV EGL_PLATFORM=surfaceless
# State (startup cache, class cache, app data) stays in the image's own work/, also when work/release marks a version.
ENV APKSIM_HOME=/opt/apksim/work
COPY --from=build /opt/apksim /opt/apksim
COPY apksim /opt/apksim/apksim
COPY LICENSE NOTICE THIRD-PARTY-NOTICES.md /opt/apksim/
# docker/scripts.list lists them.
COPY scripts/ /opt/apksim/scripts/
COPY apksim.jar /opt/apksim/work/apksim.jar

# For CI only (docker-build.sh --classes; no other target builds it): the translated classes of the APKs in the build
# context `ci-apks`, NAME.apk with its NAME-androidTest.apk where there is one, for scripts/ci-load-image.sh to put in
# the image its checks run in. A stage of its own beside the last one, so it is filled while that one trains.
FROM runtime AS ci-classes-fill
RUN --mount=type=bind,from=ci-apks,target=/apks \
    for APK in /apks/*.apk; do \
      case "$APK" in *-androidTest.apk) continue ;; esac; \
      TEST="${APK%.apk}-androidTest.apk"; [ -e "$TEST" ] || TEST=; \
      APKSIM_STANDBY=0 /opt/apksim/apksim --prepare "$APK" $TEST || exit 1; \
    done && \
    test -n "$(find /opt/apksim/work/cache/classes -name '*.pack')"
FROM scratch AS ci-classes
COPY --from=ci-classes-fill /opt/apksim/work/cache/classes /classes

# The image.
FROM runtime
# The JVM's ahead-of-time cache holds the framework for any APK; it must be built by this JVM, in this folder.
# Of the cache training leaves, only the framework's inflated resource table stays (cache/framework, 17 MB, named by
# its content: MappedResources maps it), so a container without a cache volume does not inflate and write it each run.
# APKSIM_APK_AOT=0: no cache of the test app's own classes, which would go with the rest.
ARG TRAIN=1
RUN --mount=type=bind,source=train.apk,target=/tmp/train.apk \
    if [ "$TRAIN" = 1 ]; then APKSIM_APK_AOT=0 /opt/apksim/scripts/train.sh /tmp/train.apk; fi && \
    if [ -d /opt/apksim/work/cache ]; then find /opt/apksim/work/cache -mindepth 1 -maxdepth 1 ! -name framework -exec rm -rf {} +; fi && \
    rm -rf /opt/apksim/work/tmp/* /opt/apksim/work/train-*.log /opt/apksim/work/app.aotconf
# A release build names its version (`apksim --version` and the label); set after training, which it does not change.
ARG VERSION=
LABEL org.opencontainers.image.version=$VERSION dev.apksim.jni.context-loader=1
# The cache is stamped with the release it was built for (the launcher compares app.aot.release with work/release).
RUN if [ -n "$VERSION" ]; then echo "$VERSION" > /opt/apksim/work/release; [ ! -f /opt/apksim/work/app.aot ] || cp /opt/apksim/work/release /opt/apksim/work/app.aot.release; fi
ENV PATH=/opt/apksim:/opt/apksim/scripts:$PATH
WORKDIR /work
ENTRYPOINT ["apksim"]
