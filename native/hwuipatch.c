// Places where HWUI's CPU pipeline does the work of an earlier frame again (HwuiPatch.java; docs/internals/rendering.md
// "What HWUI's CPU pipeline drew again"). Each is a virtual method of the library Robolectric ships, whose entry in the
// class's vtable is replaced by a function here that calls the original.
//
// The library exports none of the names, so they are read from its symbol table, and an entry is found by the function it
// points to. The layouts below are read from that one build's code, so any other build of it is left as it is: LIBRARY is
// the build they were checked against (scripts/hwui-patch-check.py says when Robolectric brings another).
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#ifdef __APPLE__
#include <mach-o/dyld.h>
#include <mach-o/loader.h>
#include <mach-o/nlist.h>
#include <mach/mach.h>
#include <math.h>
#include <os/lock.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>

#define PIPELINE "N7android10uirenderer12skiapipeline15SkiaCpuPipeline"
#define BLUR "20SkBlurMaskFilterImpl"
static const char *const NAMES[] = {
    "__ZTV" PIPELINE "E",
    "__Z" PIPELINE "16renderLayersImplERKNS0_16LayerUpdateQueueEb",
    "__ZN7android10uirenderer16LayerUpdateQueue5clearEv",
    "__ZTV" BLUR,
    "__ZNK" BLUR "10filterMaskEP13SkMaskBuilderRK6SkMaskRK8SkMatrixP8SkIPoint",
    "__ZN13SkMaskBuilder10AllocImageEmNS_9AllocTypeE",
    "__Z" PIPELINE "8getFrameEv",
    "__ZN7android10uirenderer12skiapipeline15SkiaCpuPipeline4drawERKNS0_12renderthread5FrameERK6SkRectS9_RKNS0_13LightGeometryEPNS0_16LayerUpdateQueueERKNS0_4RectEbRKNS0_9LightInfoERKNSt3__16vectorINS_2spINS0_10RenderNodeEEENSL_9allocatorISP_EEEEPNS0_19FrameInfoVisualizerERKNS3_26HardwareBufferRenderParamsERNSL_5mutexE",
    "__ZTV14SkBitmapDevice",
    "__ZN14SkBitmapDevice13drawImageRectEPK7SkImagePK6SkRectRS4_RK17SkSamplingOptionsRK7SkPaintN8SkCanvas17SrcRectConstraintE",
    "__ZTV16SkSurface_Raster",
    "__ZN16SkSurface_Raster18onNewImageSnapshotEPK7SkIRect",
    "__ZN7android10uirenderer16LayerUpdateQueue22enqueueLayerWithDamageEPNS0_10RenderNodeENS0_4RectE",
    "__ZNK13SkImageFilter12filterBoundsERK7SkIRectRK8SkMatrixNS_12MapDirectionEPS1_",
    "__ZNK14SkBitmapDevice13devClipBoundsEv",
    "__ZTVN7android6BitmapE",
};
// Its LC_UUID, which the linker makes from the contents.
static const uint8_t LIBRARY[16] = {0x4C, 0x4C, 0x44, 0xAA, 0x55, 0x55, 0x31, 0x44, 0xA1, 0x43, 0x5C, 0x91, 0xFE, 0xA9, 0x0A, 0x43};
enum {
  PIPELINE_VTABLE, RENDER_LAYERS, CLEAR_QUEUE, BLUR_VTABLE, FILTER_MASK, ALLOC_IMAGE, GET_FRAME, DRAW,
  DEVICE_VTABLE, DRAW_IMAGE, SURFACE_VTABLE, SNAPSHOT, ENQUEUE_LAYER, FILTER_BOUNDS, CLIP_BOUNDS, BITMAP_VTABLE, COUNT
};

// ---- The layer queue. CanvasContext queues each hardware layer whose content changed, and the pipeline draws the queued
// layers before the frame. The OpenGL and Vulkan pipelines then clear the queue; SkiaCpuPipeline.cpp does not
// (android-16.0.0_r1), so a layer that changed once was drawn again in every later frame. renderLayersImpl is what reads
// the queue, and SkiaPipeline::renderLayers clears it right after the same call.

static void (*render_layers)(void *pipeline, void *queue, bool opaque);
static void (*clear_queue)(void *queue);

static void render_kept_layers(void *pipeline, const void *queue, bool opaque);
static _Atomic(const void *) rendering;  // the queue being drawn

static void render_then_clear(void *pipeline, void *queue, bool opaque) {
  render_kept_layers(pipeline, queue, opaque);
  rendering = queue;
  render_layers(pipeline, queue, opaque);
  rendering = NULL;
  clear_queue(queue);
}

// ---- Blurred masks. Skia keeps the blur of a rectangle or a round rectangle, but a path drawn with a BlurMaskFilter
// (a box shadow with rounded corners, in some toolkits) is rasterized to a mask and blurred each time it is drawn. The blur
// depends on the mask's coverage, the filter and the matrix's scale, not on where the mask is, so its result is kept by
// those. A mask is stored the second time it is seen: a shadow that changes in each frame, or a screen drawn once, costs
// no memory.

typedef struct {
  int32_t left, top, right, bottom;
} Rect;
// SkMask, whose fields SkMaskBuilder writes.
typedef struct {
  uint8_t *image;
  Rect bounds;
  uint32_t row_bytes;
  uint8_t format;
} Mask;
enum { A8 = 1 };

typedef struct {
  uint64_t hash[2];  // of the coverage
  uint32_t filter[3];  // SkBlurMaskFilterImpl's sigma, style and whether it follows the matrix
  float matrix[4];  // without its translation
  int32_t width, height;
} Key;

typedef struct {
  Key key;
  uint64_t used;  // when, in ns; 0 for a free entry
  uint8_t *image;  // null until the second time
  size_t size;
  Rect bounds;  // from the source mask's top left corner
  uint32_t row_bytes;
  int32_t margin[2];
} Blurred;

enum { ENTRIES = 128 };
#define LIMIT ((size_t)16 << 20)
#define UNUSED_NS 2000000000ull  // an entry no frame asked for in this long goes when another is stored

static bool (*filter_mask)(const void *filter, Mask *dst, const Mask *src, const float *matrix, int32_t *margin);
static uint8_t *(*alloc_image)(size_t size, int zeroed);
static os_unfair_lock lock = OS_UNFAIR_LOCK_INIT;  // HWUI's render thread, and any thread with a bitmap Canvas
static Blurred blurred[ENTRIES];
static size_t stored;
static uint64_t hits, misses;

static uint64_t mix(uint64_t a, uint64_t b) {
  __uint128_t product = (__uint128_t)a * b;
  return (uint64_t)product ^ (uint64_t)(product >> 64);
}

// What came before stays in the state even where a product is zero.
static uint64_t step(uint64_t state, uint64_t x, uint64_t y) {
  return mix(state ^ x, y) + (state << 23 | state >> 41);
}

static void hash_coverage(const Mask *mask, int32_t width, int32_t height, uint64_t *out) {
  uint64_t a = 0x9e3779b97f4a7c15ull, b = 0xd6e8feb86659fd93ull;
  for (int32_t y = 0; y < height; y++) {
    const uint8_t *row = mask->image + (size_t)y * mask->row_bytes;
    int32_t x = 0;
    uint64_t v[2];
    for (; x + 16 <= width; x += 16) {
      memcpy(v, row + x, 16);
      a = step(a, v[0], v[1] ^ 0xa0761d6478bd642full);
      b = step(b, v[1], v[0] ^ 0xe7037ed1a0b428dbull);
    }
    v[0] = v[1] = 0;
    memcpy(v, row + x, (size_t)(width - x));
    a = step(a, v[0] ^ (uint64_t)y, v[1] ^ 0xa0761d6478bd642full);
    b = step(b, v[1] ^ (uint64_t)y, v[0] ^ 0xe7037ed1a0b428dbull);
  }
  out[0] = a;
  out[1] = b;
}

static void drop(Blurred *entry) {
  if (entry->image) stored -= entry->size;
  free(entry->image);
  memset(entry, 0, sizeof *entry);
}

static Blurred *find_blurred(const Key *key) {
  for (int i = 0; i < ENTRIES; i++) {
    if (blurred[i].used && !memcmp(&blurred[i].key, key, sizeof *key)) return &blurred[i];
  }
  return NULL;
}

// Room for `size` more bytes: what no frame asks for any more goes first, then the longest unused.
static void make_room(size_t size, uint64_t now, const Blurred *keep) {
  for (int i = 0; i < ENTRIES; i++) {
    if (&blurred[i] != keep && blurred[i].used && blurred[i].used + UNUSED_NS < now) drop(&blurred[i]);
  }
  while (stored + size > LIMIT) {
    Blurred *oldest = NULL;
    for (int i = 0; i < ENTRIES; i++) {
      if (&blurred[i] != keep && blurred[i].image && (!oldest || blurred[i].used < oldest->used)) oldest = &blurred[i];
    }
    if (!oldest) return;
    drop(oldest);
  }
}

static bool filter_mask_once(const void *filter, Mask *dst, const Mask *src, const float *matrix, int32_t *margin) {
  int64_t width = (int64_t)src->bounds.right - src->bounds.left, height = (int64_t)src->bounds.bottom - src->bounds.top;
  if (!src->image || src->format != A8 || width <= 0 || height <= 0 || width > src->row_bytes
      || (size_t)(width * height) > LIMIT
      || matrix[6] != 0 || matrix[7] != 0 || matrix[8] != 1) {  // with perspective the blur depends on where the mask is
    return filter_mask(filter, dst, src, matrix, margin);
  }
  Key key;
  memset(&key, 0, sizeof key);
  hash_coverage(src, (int32_t)width, (int32_t)height, key.hash);
  memcpy(key.filter, (const char *)filter + 12, 9);  // after the vtable and the reference count
  const int parts[4] = {0, 1, 3, 4};
  for (int i = 0; i < 4; i++) key.matrix[i] = matrix[parts[i]];
  key.width = (int32_t)width;
  key.height = (int32_t)height;
  uint64_t now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);

  os_unfair_lock_lock(&lock);
  Blurred *entry = find_blurred(&key);
  bool seen = entry != NULL;
  if (entry) entry->used = now;
  if (entry && entry->image) {
    dst->image = alloc_image(entry->size, 0);
    memcpy(dst->image, entry->image, entry->size);
    dst->bounds = (Rect){entry->bounds.left + src->bounds.left, entry->bounds.top + src->bounds.top,
                         entry->bounds.right + src->bounds.left, entry->bounds.bottom + src->bounds.top};
    dst->row_bytes = entry->row_bytes;
    dst->format = A8;
    if (margin) memcpy(margin, entry->margin, sizeof entry->margin);
    hits++;
    os_unfair_lock_unlock(&lock);
    return true;
  }
  misses++;
  os_unfair_lock_unlock(&lock);

  int32_t border[2] = {0, 0};
  if (!filter_mask(filter, dst, src, matrix, border)) return false;
  if (margin) memcpy(margin, border, sizeof border);
  if (!dst->image || dst->format != A8) return true;
  size_t size = (size_t)(dst->bounds.bottom - dst->bounds.top) * dst->row_bytes;

  os_unfair_lock_lock(&lock);
  entry = find_blurred(&key);  // another thread may have been here
  if (!entry) {
    entry = &blurred[0];
    for (int i = 0; i < ENTRIES && entry->used; i++) {
      if (blurred[i].used < entry->used) entry = &blurred[i];
    }
    drop(entry);
    entry->key = key;
    entry->used = now;
  } else if (seen && !entry->image && size <= LIMIT) {
    make_room(size, now, entry);
    uint8_t *image = malloc(size);
    if (image) {
      memcpy(image, dst->image, size);
      entry->image = image;
      entry->size = size;
      entry->bounds = (Rect){dst->bounds.left - src->bounds.left, dst->bounds.top - src->bounds.top,
                             dst->bounds.right - src->bounds.left, dst->bounds.bottom - src->bounds.top};
      entry->row_bytes = dst->row_bytes;
      memcpy(entry->margin, border, sizeof border);
      stored += size;
    }
  }
  os_unfair_lock_unlock(&lock);
  return true;
}

// ---- Frames in which only a TextureView's picture changed (PictureFrames.java). Its bitmap got new pixels in place, which
// HWUI does not know, and such a frame is to repaint only where the bitmap is on the screen. That is known from the last
// whole frame: every draw of a watched bitmap comes by draw_image, with the device it is drawn on.
//
// A hardware layer may have the bitmap in it too: a view that blurs what is behind it draws all of that into a layer the
// size of the window, and shows the part behind itself. The layer then keeps the old picture (`kept` has the layer and
// where the picture is in it) as long as nothing the screen shows of the layer depends on it, the reach of its effect
// included, and is drawn again before the next whole frame. When the screen does show it, or the bitmap is drawn on
// anything else, the bitmap is not `alone`: the caller has the view drawn again instead.
//
// The caller marks the frame by recording a node of one pixel anew. When the damage HWUI collected is that pixel and no
// more, nothing else changed; with any other damage, or a new surface, the whole screen is drawn as always.

typedef struct {
  float left, top, right, bottom;
} FloatRect;
typedef struct {
  int32_t width, height, age;
  void *surface;
} Frame;
typedef struct {
  uint64_t parts[3];
} DrawResult;
typedef struct {
  void *returned[3];  // a smart pointer, which C++ returns in memory; so does C for a struct over 16 bytes
} Snapshot;
typedef struct {
  int32_t left, top, right, bottom;
} IntRect;
typedef struct {
  char *node;
  FloatRect damage;
} Entry;
typedef struct {
  Entry *begin, *end, *room;
} Queue;
typedef struct {
  const void *pixels;  // null for a free entry
  bool elsewhere;  // since it is watched
  FloatRect shown;  // in the last whole frame; empty when it was not
} Watched;
enum { WATCHED = 8 };
static const FloatRect MARK = {0, 0, 1, 1};

static Frame (*get_frame)(void *pipeline);
static DrawResult (*draw)(void *pipeline, const Frame *frame, const FloatRect *clip, const FloatRect *dirty, const void *light,
                          void *layers, const void *content, bool opaque, const void *shadow, const void *nodes, void *profiler,
                          const void *params, void *mutex);
static void (*draw_image)(void *device, const void *image, const FloatRect *src, const FloatRect *dst, const void *sampling,
                          const void *paint, int constraint);
static Snapshot (*snapshot)(void *surface, const int32_t *part);
static void (*enqueue_layer)(void *queue, void *node, FloatRect damage);
static IntRect (*filter_bounds)(const void *filter, const IntRect *src, const float *matrix, int direction, const void *input);
static IntRect (*clip_bounds)(const void *device);
static const void *bitmap_class;  // what an android::Bitmap starts with
static os_unfair_lock watch_lock = OS_UNFAIR_LOCK_INIT;  // the main thread, HWUI's render thread and threads with a Canvas
static Watched watched[WATCHED];
static _Atomic(const void *) screen;  // the pixels frames are drawn into
static _Atomic bool picture_frame;  // the frame to come only has new pictures
static FloatRect repaint;
static _Atomic bool backdrop;  // the last whole frame blurred what is behind a view, from the screen's own pixels
static _Atomic uint64_t picture_frames;
static Queue kept, spare;  // layers with a watched bitmap in them, and where; the queue holds a reference to each
static bool kept_old;  // they miss a picture
static _Atomic bool copied;  // a picture was changed in place since the last frame
static bool forget_kept;  // no bitmap is watched now
static _Atomic bool kept_seen;  // the last whole frame shows a watched bitmap by one of them
static _Atomic(pthread_t) frame_thread;  // while it draws a whole frame of the screen

// SkSurface_Raster's bitmap at 0x48, SkBitmapDevice's at 0x138 and SkImage_Raster's at 0x30, and the pixels 8 into each.
static const void *pixels_at(const void *object, size_t bitmap) { return *(const void *const *)((const char *)object + bitmap + 8); }

static bool is_screen(const void *pipeline) {
  const void *surface = *(const void *const *)((const char *)pipeline + 0xa0);
  return surface && screen && pixels_at(surface, 0x48) == screen;
}

static bool is_empty(const FloatRect *r) { return !(r->left < r->right && r->top < r->bottom); }

static Watched *find_watched(const void *pixels) {
  for (int i = 0; i < WATCHED; i++) {
    if (watched[i].pixels == pixels) return &watched[i];
  }
  return NULL;
}

static Frame get_frame_kept(void *pipeline) {
  Frame frame = get_frame(pipeline);
  if (picture_frame && is_screen(pipeline)) frame.age = 1;  // the buffer still has the last frame: HWUI says what is damaged
  return frame;
}

static DrawResult draw_changed(void *pipeline, const Frame *frame, const FloatRect *clip, const FloatRect *dirty, const void *light,
                               void *layers, const void *content, bool opaque, const void *shadow, const void *nodes, void *profiler,
                               const void *params, void *mutex) {
  FloatRect all = {0, 0, frame->width, frame->height};
  bool on_screen = is_screen(pipeline);
  if (on_screen) {
    if (copied) kept_old = true;
    copied = false;
    if (picture_frame && !memcmp(clip, &MARK, sizeof MARK)) {
      clip = dirty = &repaint;
      picture_frames++;
    } else {
      clip = dirty = &all;
      backdrop = kept_seen = false;
      os_unfair_lock_lock(&watch_lock);
      bool any = false;
      for (int i = 0; i < WATCHED; i++) {
        memset(&watched[i].shown, 0, sizeof watched[i].shown);
        any |= watched[i].pixels != NULL;
      }
      os_unfair_lock_unlock(&watch_lock);
      frame_thread = pthread_self();
      if (!any) forget_kept = true;
    }
  }
  DrawResult result = draw(pipeline, frame, clip, dirty, light, layers, content, opaque, shadow, nodes, profiler, params, mutex);
  frame_thread = NULL;
  // The original reports no swap, so CanvasContext takes the surface for a new one, and all of it for damaged, in each frame.
  // Its flag for that (0x25d) is taken back here; reporting a swap would also have it skip frames that come close together.
  if (on_screen) ((char *)light)[0x25d - 0x24c] = false;
  return result;
}

// A RenderNode's image filter is at 0x120, its stretch at 0x138 and 0x13c, its display list at 0x3f0, with the matrix it
// was last drawn with at 0x160, and its layer's surface behind 0x4c0.
static const void *layer_pixels(const char *node) {
  const void *const *layer = *(const void *const *const *)(node + 0x4c0);
  return layer && *layer ? pixels_at(*layer, 0x48) : NULL;
}

static void render_kept_layers(void *pipeline, const void *queue, bool opaque) {
  if (!frame_thread) return;
  if (kept_old) {
    rendering = &kept;
    render_layers(pipeline, &kept, opaque);
    rendering = NULL;
    kept_old = false;
  }
  // Where a layer is about to be drawn anew, the picture is noted again if it is still there.
  for (const Entry *q = ((const Queue *)queue)->begin; q != ((const Queue *)queue)->end; q++) {
    for (Entry *e = kept.begin; e != kept.end; e++) {
      if (e->node == q->node && q->damage.left <= e->damage.left && q->damage.top <= e->damage.top
          && q->damage.right >= e->damage.right && q->damage.bottom >= e->damage.bottom) e->damage = (FloatRect){0};
    }
  }
  // Only those stay that still have a layer with the picture in it.
  for (const Entry *e = kept.begin; e != kept.end && !forget_kept; e++) {
    if (!is_empty(&e->damage) && layer_pixels(e->node)) enqueue_layer(&spare, e->node, e->damage);
  }
  clear_queue(&kept);
  Queue empty = kept;
  kept = spare;
  spare = empty;
  forget_kept = false;
}

static FloatRect map_rect(const float *m, const FloatRect *r) {
  FloatRect out = {0};
  for (int c = 0; c < 4; c++) {
    float x = c & 1 ? r->right : r->left, y = c >> 1 ? r->bottom : r->top;
    float px = m[0] * x + m[1] * y + m[2], py = m[3] * x + m[4] * y + m[5];
    if (c == 0) out = (FloatRect){px, py, px, py};
    if (px < out.left) out.left = px;
    if (py < out.top) out.top = py;
    if (px > out.right) out.right = px;
    if (py > out.bottom) out.bottom = py;
  }
  return (FloatRect){out.left - 1, out.top - 1, out.right + 1, out.bottom + 1};
}

static bool meet(FloatRect *a, float left, float top, float right, float bottom) {
  if (left > a->left) a->left = left;
  if (top > a->top) a->top = top;
  if (right < a->right) a->right = right;
  if (bottom < a->bottom) a->bottom = bottom;
  return !is_empty(a);
}

// Whether [image] drawn on [device] with [m] at [dst] may be a kept layer, and what it shows depends on the picture in it.
// A layer's node is drawn right after it noted its matrix, so another matrix is another image; so is an app's Bitmap.
static bool shows_kept_layer(const char *image, const char *device, const float *m, const FloatRect *dst) {
  const void *const *pixel_ref = *(const void *const *const *)(image + 0x30);
  if (pixel_ref && *pixel_ref == bitmap_class) return false;
  const float *global = (const float *)(device + 0x78);  // the device's place in its canvas, by columns
  for (const Entry *e = kept.begin; e != kept.end; e++) {
    const char *list = *(const char *const *)(e->node + 0x3f0);
    if (is_empty(&e->damage) || !list || !layer_pixels(e->node)) continue;
    const float *at = (const float *)(list + 0x160);
    if (at[0] != m[0] || at[1] != m[1] || at[3] != m[3] || at[4] != m[4] || at[2] != m[2] + global[12] || at[5] != m[5] + global[13]) continue;
    if (pixels_at(device, 0x138) != screen || m[6] != 0 || m[7] != 0 || m[8] != 1) {
      // Into another layer, which may well be left as it is in the next whole frame.
      for (int i = 0; i < WATCHED; i++) watched[i].elsewhere = true;
      return true;
    }
    if (*(const float *)(e->node + 0x138) != 0 || *(const float *)(e->node + 0x13c) != 0) return true;
    FloatRect reach = e->damage;
    const void *filter = *(const void *const *)(e->node + 0x120);
    if (filter) {
      static const float identity[10] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
      IntRect r = filter_bounds(filter, &(IntRect){floorf(reach.left), floorf(reach.top), ceilf(reach.right), ceilf(reach.bottom)},
                                identity, 0, NULL);
      reach = (FloatRect){r.left, r.top, r.right, r.bottom};
    }
    if (!meet(&reach, dst->left, dst->top, dst->right, dst->bottom)) continue;
    reach = map_rect(m, &reach);
    IntRect clip = clip_bounds(device);
    if (meet(&reach, clip.left, clip.top, clip.right, clip.bottom)) return true;
  }
  return false;
}

static void draw_image_seen(void *device, const void *image, const FloatRect *src, const FloatRect *dst, const void *sampling,
                            const void *paint, int constraint) {
  const void *pixels = pixels_at(image, 0x30), *target = pixels_at(device, 0x138);
  const float *m = (const float *)((const char *)device + 0xf8);  // SkDevice's local to device matrix
  bool in_frame = frame_thread && pthread_equal(frame_thread, pthread_self());
  os_unfair_lock_lock(&watch_lock);
  Watched *w = pixels ? find_watched(pixels) : NULL;
  if (w) {
    FloatRect at = map_rect(m, dst);
    bool flat = m[6] == 0 && m[7] == 0 && m[8] == 1;
    const Queue *queue = in_frame ? rendering : NULL;
    const Entry *e = queue ? queue->begin : NULL;
    while (queue && e != queue->end && layer_pixels(e->node) != target) e++;
    if (flat && target == screen && !queue) {
      if (is_empty(&w->shown)) w->shown = at;
      if (at.left < w->shown.left) w->shown.left = at.left;
      if (at.top < w->shown.top) w->shown.top = at.top;
      if (at.right > w->shown.right) w->shown.right = at.right;
      if (at.bottom > w->shown.bottom) w->shown.bottom = at.bottom;
    } else if (flat && queue && e != queue->end) {
      enqueue_layer(&kept, e->node, at);
    } else {
      w->elsewhere = true;
    }
  } else if (in_frame && !kept_seen && kept.begin != kept.end && shows_kept_layer(image, device, m, dst)) {
    kept_seen = true;
  }
  os_unfair_lock_unlock(&watch_lock);
  draw_image(device, image, src, dst, sampling, paint, constraint);
}

// A backdrop blur takes what is drawn so far from its canvas's surface. A tail call, as only the caller has the result's room.
static Snapshot snapshot_seen(void *surface, const int32_t *part) {
  if (screen && pixels_at(surface, 0x48) == screen) backdrop = true;
  __attribute__((musttail)) return snapshot(surface, part);
}

// A Bitmap's native object starts with its android::Bitmap, an SkPixelRef: width, height, pixels and row bytes.
typedef struct {
  char base[0x1c];
  int32_t width, height;
  uint8_t *pixels;
  size_t row_bytes;
} PixelRef;
static const PixelRef *pixel_ref(jlong bitmap) { return bitmap ? *(const PixelRef *const *)(intptr_t)bitmap : NULL; }

// ---- Installing them.

// The addresses of NAMES in a loaded image; none when it is not LIBRARY.
static void find_names(const struct mach_header_64 *image, intptr_t slide, uintptr_t *found) {
  const struct symtab_command *symtab = NULL;
  const struct segment_command_64 *linkedit = NULL;
  bool known = false;
  const struct load_command *command = (const void *)(image + 1);
  for (uint32_t i = 0; i < image->ncmds; i++, command = (const void *)((const char *)command + command->cmdsize)) {
    if (command->cmd == LC_SYMTAB) symtab = (const void *)command;
    if (command->cmd == LC_UUID) known = !memcmp(((const struct uuid_command *)command)->uuid, LIBRARY, sizeof LIBRARY);
    const struct segment_command_64 *segment = (const void *)command;
    if (command->cmd == LC_SEGMENT_64 && !strcmp(segment->segname, SEG_LINKEDIT)) linkedit = segment;
  }
  if (!known || !symtab || !linkedit) return;
  const char *file = (const char *)(linkedit->vmaddr + slide - linkedit->fileoff);
  const struct nlist_64 *symbols = (const void *)(file + symtab->symoff);
  const char *strings = file + symtab->stroff;
  int left = COUNT;
  for (uint32_t i = 0; i < symtab->nsyms && left; i++) {
    if ((symbols[i].n_type & N_STAB) || (symbols[i].n_type & N_TYPE) != N_SECT) continue;
    const char *name = strings + symbols[i].n_un.n_strx;
    for (int n = 0; n < COUNT; n++) {
      if (!found[n] && !strcmp(name, NAMES[n])) {
        found[n] = symbols[i].n_value + slide;
        left--;
      }
    }
  }
}

// Points the vtable's entry for `method` at `replacement`. A C++ vtable starts with an offset and the type's info.
static bool replace(uintptr_t vtable, uintptr_t method, void *replacement) {
  if (!vtable || !method) return false;
  uintptr_t *entry = (uintptr_t *)vtable + 2;
  for (int i = 0; *entry != method; i++, entry++) {
    if (i == 40) return false;
  }
  vm_address_t page = (vm_address_t)entry & ~(vm_address_t)(vm_page_size - 1);
  if (vm_protect(mach_task_self(), page, vm_page_size, false, VM_PROT_READ | VM_PROT_WRITE | VM_PROT_COPY)) return false;
  __atomic_store_n(entry, (uintptr_t)replacement, __ATOMIC_RELEASE);
  vm_protect(mach_task_self(), page, vm_page_size, false, VM_PROT_READ);
  return true;
}

static jint install(void) {
  uintptr_t found[COUNT] = {0};
  for (uint32_t i = 0; i < _dyld_image_count() && !found[PIPELINE_VTABLE]; i++) {
    const char *name = _dyld_get_image_name(i);
    if (name && strstr(name, "libandroid_runtime")) {
      find_names((const void *)_dyld_get_image_header(i), _dyld_get_image_vmaddr_slide(i), found);
    }
  }
  jint done = 0;
  render_layers = (void (*)(void *, void *, bool))found[RENDER_LAYERS];
  clear_queue = (void (*)(void *))found[CLEAR_QUEUE];
  if (clear_queue && replace(found[PIPELINE_VTABLE], found[RENDER_LAYERS], render_then_clear)) done |= 1;
  filter_mask = (bool (*)(const void *, Mask *, const Mask *, const float *, int32_t *))found[FILTER_MASK];
  alloc_image = (uint8_t *(*)(size_t, int))found[ALLOC_IMAGE];
  if (alloc_image && replace(found[BLUR_VTABLE], found[FILTER_MASK], filter_mask_once)) done |= 2;
  *(uintptr_t *)&get_frame = found[GET_FRAME];
  *(uintptr_t *)&draw = found[DRAW];
  *(uintptr_t *)&draw_image = found[DRAW_IMAGE];
  *(uintptr_t *)&snapshot = found[SNAPSHOT];
  *(uintptr_t *)&enqueue_layer = found[ENQUEUE_LAYER];
  *(uintptr_t *)&filter_bounds = found[FILTER_BOUNDS];
  *(uintptr_t *)&clip_bounds = found[CLIP_BOUNDS];
  bitmap_class = (const void *)(found[BITMAP_VTABLE] + 2 * sizeof(void *));  // past the offset to the top and the type
  // In this order: with only some of them in place nothing is repainted in part, as no bitmap is watched then.
  if (enqueue_layer && filter_bounds && clip_bounds && (done & 1) && replace(found[SURFACE_VTABLE], found[SNAPSHOT], snapshot_seen)
      && replace(found[DEVICE_VTABLE], found[DRAW_IMAGE], draw_image_seen) && replace(found[PIPELINE_VTABLE], found[DRAW], draw_changed)
      && replace(found[PIPELINE_VTABLE], found[GET_FRAME], get_frame_kept)) done |= 4;
  return done;
}

// Once: bit 0 when the layer queue is cleared, bit 1 when blurred masks are kept, bit 2 when a picture can be repainted alone.
JNIEXPORT jint JNICALL Java_dev_apksim_HwuiPatch_nativeInstall(JNIEnv *env, jclass cls) { return install(); }

// Blurs answered from the kept masks, blurs computed, and the kept masks' bytes.
JNIEXPORT jlongArray JNICALL Java_dev_apksim_HwuiPatch_nativeBlurs(JNIEnv *env, jclass cls) {
  os_unfair_lock_lock(&lock);
  jlong values[3] = {(jlong)hits, (jlong)misses, (jlong)stored};
  os_unfair_lock_unlock(&lock);
  jlongArray out = (*env)->NewLongArray(env, 3);
  if (out) (*env)->SetLongArrayRegion(env, out, 0, 3, values);
  return out;
}

// The buffer the screen's frames are drawn into.
JNIEXPORT void JNICALL Java_dev_apksim_HwuiPatch_nativeScreen(JNIEnv *env, jclass cls, jobject buffer) {
  screen = (*env)->GetDirectBufferAddress(env, buffer);
}

// Whether there was room to watch the bitmap.
JNIEXPORT jboolean JNICALL Java_dev_apksim_HwuiPatch_nativeWatch(JNIEnv *env, jclass cls, jlong bitmap) {
  const PixelRef *ref = pixel_ref(bitmap);
  if (!ref || !ref->pixels) return false;
  os_unfair_lock_lock(&watch_lock);
  Watched *w = find_watched(ref->pixels);
  if (!w) w = find_watched(NULL);
  if (w) *w = (Watched){.pixels = ref->pixels};
  os_unfair_lock_unlock(&watch_lock);
  return w != NULL;
}

JNIEXPORT void JNICALL Java_dev_apksim_HwuiPatch_nativeForget(JNIEnv *env, jclass cls, jlong bitmap) {
  const PixelRef *ref = pixel_ref(bitmap);
  if (!ref || !ref->pixels) return;
  os_unfair_lock_lock(&watch_lock);
  Watched *w = find_watched(ref->pixels);
  if (w) w->pixels = NULL;
  os_unfair_lock_unlock(&watch_lock);
}

// Where the last whole frame showed the bitmap (left, top, right, bottom; empty when it did not); null when it was drawn
// anywhere else since it is watched. With no frame under way.
JNIEXPORT jfloatArray JNICALL Java_dev_apksim_HwuiPatch_nativeAlone(JNIEnv *env, jclass cls, jlong bitmap) {
  const PixelRef *ref = pixel_ref(bitmap);
  if (!ref || !ref->pixels || backdrop || kept_seen) return NULL;
  os_unfair_lock_lock(&watch_lock);
  Watched *w = find_watched(ref->pixels);
  bool alone = w && !w->elsewhere;
  FloatRect shown = alone ? w->shown : (FloatRect){0};
  os_unfair_lock_unlock(&watch_lock);
  jfloatArray out = alone ? (*env)->NewFloatArray(env, 4) : NULL;
  if (out) (*env)->SetFloatArrayRegion(env, out, 0, 4, (const jfloat *)&shown);
  return out;
}

// Gives one bitmap another's pixels; both are 32 bits a pixel. False when they do not have the same size.
JNIEXPORT jboolean JNICALL Java_dev_apksim_HwuiPatch_nativeCopy(JNIEnv *env, jclass cls, jlong to, jlong from) {
  const PixelRef *a = pixel_ref(to), *b = pixel_ref(from);
  if (!a || !b || !a->pixels || !b->pixels || a->width != b->width || a->height != b->height) return false;
  for (int32_t y = 0; y < a->height; y++) memcpy(a->pixels + y * a->row_bytes, b->pixels + y * b->row_bytes, (size_t)a->width * 4);
  copied = true;
  return true;
}

// The next frame repaints only this part, unless HWUI finds that more changed; nothing (right <= left): a whole frame.
JNIEXPORT void JNICALL Java_dev_apksim_HwuiPatch_nativeRepaint(JNIEnv *env, jclass cls, jint left, jint top, jint right, jint bottom) {
  repaint = (FloatRect){left, top, right, bottom};
  picture_frame = left < right;
}

JNIEXPORT jlong JNICALL Java_dev_apksim_HwuiPatch_nativePictureFrames(JNIEnv *env, jclass cls) { return (jlong)picture_frames; }
#endif
