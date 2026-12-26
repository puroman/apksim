// Places where HWUI's CPU pipeline does the work of an earlier frame again (HwuiPatch.java; docs/internals/rendering.md
// "What HWUI's CPU pipeline drew again"). Each is a virtual method of the library Robolectric ships, whose entry in the
// class's vtable is replaced by a function here that calls the original.
//
// The library exports none of the names. Use its symbol table on macOS and the offsets in linux/hwui.h on x86_64 Linux.
// The layouts below come from one build per host. Other builds are left alone. LIBRARY or BUILD_ID identifies
// the build they were checked against (scripts/hwui-patch-check.py says when Robolectric brings another).
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#if defined(__APPLE__) || (defined(__linux__) && defined(__x86_64__))
#ifdef __APPLE__
#include <mach-o/dyld.h>
#include <mach-o/loader.h>
#include <mach-o/nlist.h>
#include <mach/mach.h>
#include <os/lock.h>
enum { SURFACE_OFFSET = 0xa0, FILTER_PATH_SIZE = 636 };
#else
#define os_unfair_lock pthread_mutex_t
#define OS_UNFAIR_LOCK_INIT PTHREAD_MUTEX_INITIALIZER
#define os_unfair_lock_lock pthread_mutex_lock
#define os_unfair_lock_unlock pthread_mutex_unlock
enum { SURFACE_OFFSET = 0xb0, FILTER_PATH_SIZE = 768 };
#endif
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>

static uint64_t uptime_ns(void) {
#ifdef __APPLE__
  return clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
#else
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (uint64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
#endif
}

#ifdef __APPLE__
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
    "__ZNK16SkMaskFilterBase10filterPathERK9SkPathRawRK8SkMatrixRK12SkRasterClipP9SkBlitterN11SkStrokeRec9InitStyleEP15SkResourceCache",
    "__ZN13SkMaskBuilder9FreeImageEPv",
};
// Its LC_UUID, which the linker makes from the contents.
static const uint8_t LIBRARY[16] = {0x4C, 0x4C, 0x44, 0xAA, 0x55, 0x55, 0x31, 0x44, 0xA1, 0x43, 0x5C, 0x91, 0xFE, 0xA9, 0x0A, 0x43};
#endif
enum {
  PIPELINE_VTABLE, RENDER_LAYERS, CLEAR_QUEUE, BLUR_VTABLE, FILTER_MASK, ALLOC_IMAGE, GET_FRAME, DRAW,
  DEVICE_VTABLE, DRAW_IMAGE, SURFACE_VTABLE, SNAPSHOT, ENQUEUE_LAYER, FILTER_BOUNDS, CLIP_BOUNDS, BITMAP_VTABLE, FILTER_PATH, FREE_IMAGE, COUNT
};

// ---- The layer queue. CanvasContext queues each hardware layer whose content changed, and the pipeline draws the queued
// layers before the frame. The OpenGL and Vulkan pipelines then clear the queue; SkiaCpuPipeline.cpp does not
// (android-16.0.0_r1), so a layer that changed once was drawn again in every later frame. renderLayersImpl is what reads
// the queue, and SkiaPipeline::renderLayers clears it right after the same call.

static void (*render_layers)(void *pipeline, void *queue, bool opaque);
static void (*clear_queue)(void *queue);

static void render_kept_layers(void *pipeline, const void *queue, bool opaque);
static void draw_parts(void *queue);
static _Atomic(const void *) rendering;  // the queue being drawn

static void render_then_clear(void *pipeline, void *queue, bool opaque) {
  render_kept_layers(pipeline, queue, opaque);
  draw_parts(queue);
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
  uint8_t *source;  // the coverage it is the blur of, row after row, when a path was drawn; else null
  int32_t at[2], whole[2];  // where that is in the mask of the whole path, and how large that one is
} Blurred;

enum { ENTRIES = 128 };
#define LIMIT ((size_t)16 << 20)
#define UNUSED_NS 2000000000ull  // an entry no frame asked for in this long goes when another is stored

static bool (*filter_mask)(const void *filter, Mask *dst, const Mask *src, const float *matrix, int32_t *margin);
static uint8_t *(*alloc_image)(size_t size, int zeroed);
static os_unfair_lock lock = OS_UNFAIR_LOCK_INIT;  // HWUI's render thread, and any thread with a bitmap Canvas
static Blurred blurred[ENTRIES];
static size_t stored;
static uint64_t hits, misses, part_hits, part_blurs;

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
  if (entry->source) stored -= (size_t)entry->key.width * (size_t)entry->key.height;
  free(entry->image);
  free(entry->source);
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

// A path that the clip cuts. SkMaskFilterBase::filterPath, which draws a path with a mask filter, asks the filter how far
// it reaches (with a mask that has the whole path's bounds and no image), rasterizes the path where the clip grown by that
// has it, has that part blurred and draws the blur inside the clip. A shadow that scrolls over the edge of the window, or
// under a layer drawn in part, so has another part blurred in every frame. Inside the clip that blur is the blur of the
// whole mask: a pixel of it depends on the coverage within the reach, which the part has, and beyond the whole there is
// none. So a part takes its blur from a kept source that has it, at the place it has in the whole.
//
// Skia rasterizes a path that the clip cuts a little differently (some tens of pixels at the round corners, by up to a
// quarter of full coverage, on one app), so the coverage is compared, and the blur is computed anew, by Skia, around the
// places that differ: of the coverage within twice the reach of such a place, which is right within the reach of it, and
// no pixel further away depends on it. A part that differs in too many places is blurred as before.
//
// Only that caller's masks are taken so, since only there is nothing drawn of the blur's rim, which is not the whole's;
// and only with the reach that Skia grows the clip by, 128 px at most.
enum { MAX_REACH = 128, MAX_WHOLE = 1 << 20, BOXES = 8, CELL = 16 };
static uintptr_t filter_path;
static void (*free_image)(void *image);
static _Thread_local struct {
  const void *filter;
  Rect whole;
} asked;  // the last mask without an image, on this thread

static int32_t least(int32_t a, int32_t b) { return a < b ? a : b; }
static int32_t most(int32_t a, int32_t b) { return a > b ? a : b; }

// Where the coverage of `src` is not that of the entry's source `left`, `top` into it: up to BOXES rectangles, places near
// each other in one. -1 when blurring around them would be more than a third of blurring it all.
static int differing(const Key *key, const Mask *src, const Blurred *e, int32_t left, int32_t top, Rect *boxes) {
  int32_t mx = e->margin[0], my = e->margin[1];
  int64_t limit = ((int64_t)key->width + 2 * mx) * (key->height + 2 * my) / 3;
  int count = 0;
  for (int32_t y = 0; y < key->height; y++) {
    const uint8_t *a = src->image + (size_t)y * src->row_bytes, *b = e->source + (size_t)(top + y) * (size_t)e->key.width + left;
    if (!memcmp(a, b, (size_t)key->width)) continue;
    for (int32_t x = 0; x < key->width; x += CELL) {
      int32_t end = least(x + CELL, key->width);
      if (!memcmp(a + x, b + x, (size_t)(end - x))) continue;
      int i = 0;
      while (i < count && (x > boxes[i].right + 2 * mx || end < boxes[i].left - 2 * mx || y > boxes[i].bottom + 2 * my)) i++;
      if (i == BOXES) return -1;
      if (i == count) boxes[count++] = (Rect){x, y, end, y + 1};
      boxes[i] = (Rect){least(boxes[i].left, x), boxes[i].top, most(boxes[i].right, end), y + 1};
      int64_t area = 0;
      for (int n = 0; n < count; n++) {
        area += (int64_t)(least(boxes[n].right + 2 * mx, key->width) - most(boxes[n].left - 2 * mx, 0))
            * (least(boxes[n].bottom + 2 * my, key->height) - most(boxes[n].top - 2 * my, 0));
      }
      if (area > limit) return -1;
    }
  }
  return count;
}

// The entry whose source has `src`, which is `at` in a whole mask of size `whole`, with the fewest places that differ.
static Blurred *find_source(const Key *key, const Mask *src, const int32_t *at, const int32_t *whole, int32_t *x, int32_t *y,
                            Rect *boxes, int *count) {
  Blurred *best = NULL;
  for (int i = 0; i < ENTRIES && (!best || *count); i++) {
    Blurred *e = &blurred[i];
    if (!e->used || !e->image || !e->source || e->whole[0] != whole[0] || e->whole[1] != whole[1]
        || memcmp(e->key.filter, key->filter, sizeof key->filter) || memcmp(e->key.matrix, key->matrix, sizeof key->matrix)) continue;
    int32_t left = at[0] - e->at[0], top = at[1] - e->at[1], mx = e->margin[0], my = e->margin[1];
    if (left < 0 || top < 0 || left + key->width > e->key.width || top + key->height > e->key.height) continue;
    // The blur is the source with the reach on each side, as SkBlurMask::BoxBlur makes it for the normal style.
    if (mx < 0 || my < 0 || mx > MAX_REACH || my > MAX_REACH || e->bounds.left != -mx || e->bounds.top != -my
        || e->bounds.right != e->key.width + mx || e->bounds.bottom != e->key.height + my
        || e->row_bytes != (uint32_t)(e->key.width + 2 * mx)) continue;
    Rect found[BOXES];
    int n = differing(key, src, e, left, top, found);
    if (n < 0 || (best && n >= *count)) continue;
    best = e;
    *x = left;
    *y = top;
    *count = n;
    memcpy(boxes, found, sizeof found);
  }
  return best;
}

// Skia's blur around each box, into `image`: the blur of `src` with `mx`, `my` on each side and `row` bytes a row.
static bool blur_boxes(const void *filter, const Mask *src, const float *matrix, const Key *key, const Rect *boxes, int count,
                       int32_t mx, int32_t my, uint8_t *image, uint32_t row) {
  for (int i = 0; i < count; i++) {
    Rect b = boxes[i];
    Rect from = {most(b.left - 2 * mx, 0), most(b.top - 2 * my, 0), least(b.right + 2 * mx, key->width), least(b.bottom + 2 * my, key->height)};
    Mask part = {src->image + (size_t)from.top * src->row_bytes + from.left,
                 {src->bounds.left + from.left, src->bounds.top + from.top, src->bounds.left + from.right, src->bounds.top + from.bottom},
                 src->row_bytes, A8};
    Mask blur;
    memset(&blur, 0, sizeof blur);
    if (!filter_mask(filter, &blur, &part, matrix, NULL)) return false;
    bool ok = blur.image && blur.format == A8 && blur.bounds.left == part.bounds.left - mx && blur.bounds.top == part.bounds.top - my
        && blur.bounds.right == part.bounds.right + mx && blur.bounds.bottom == part.bounds.bottom + my;
    // What is within the reach of the box, of the blur and the image alike; the blur starts the reach before `from`.
    int32_t left = b.left - mx, right = least(b.right + mx, key->width + mx), bottom = least(b.bottom + my, key->height + my);
    for (int32_t y = b.top - my; ok && y < bottom; y++) {
      memcpy(image + (size_t)(y + my) * row + (size_t)(left + mx),
             blur.image + (size_t)(y - from.top + my) * blur.row_bytes + (size_t)(left - from.left + mx), (size_t)(right - left));
    }
    free_image(blur.image);
    if (!ok) return false;
  }
  return true;
}

static bool filter_mask_once(const void *filter, Mask *dst, const Mask *src, const float *matrix, int32_t *margin) {
  uintptr_t from = (uintptr_t)__builtin_return_address(0);
  int64_t width = (int64_t)src->bounds.right - src->bounds.left, height = (int64_t)src->bounds.bottom - src->bounds.top;
  if (!src->image || src->format != A8 || width <= 0 || height <= 0 || width > src->row_bytes
      || (size_t)(width * height) > LIMIT
      || matrix[6] != 0 || matrix[7] != 0 || matrix[8] != 1) {  // with perspective the blur depends on where the mask is
    if (!src->image && margin) {
      asked.filter = filter;
      asked.whole = src->bounds;
    }
    return filter_mask(filter, dst, src, matrix, margin);
  }
  Key key;
  memset(&key, 0, sizeof key);
  memcpy(key.filter, (const char *)filter + 12, 9);  // after the vtable and the reference count
  const int parts[4] = {0, 1, 3, 4};
  for (int i = 0; i < 4; i++) key.matrix[i] = matrix[parts[i]];
  key.width = (int32_t)width;
  key.height = (int32_t)height;
  uint64_t now = uptime_ns();
  // A path's mask: all of the one asked about just before, or the part of it that the clip has.
  int64_t all[2] = {(int64_t)asked.whole.right - asked.whole.left, (int64_t)asked.whole.bottom - asked.whole.top};
  bool path = filter_path && free_image && from - filter_path < FILTER_PATH_SIZE && !margin && asked.filter == filter
      && asked.whole.left <= src->bounds.left && asked.whole.top <= src->bounds.top && asked.whole.right >= src->bounds.right
      && asked.whole.bottom >= src->bounds.bottom && all[0] <= MAX_WHOLE && all[1] <= MAX_WHOLE;
  const int32_t at[2] = {path ? src->bounds.left - asked.whole.left : 0, path ? src->bounds.top - asked.whole.top : 0};
  const int32_t whole[2] = {path ? (int32_t)all[0] : 0, path ? (int32_t)all[1] : 0};
  asked.filter = NULL;

  if (path) {
    os_unfair_lock_lock(&lock);
    int32_t x = 0, y = 0;
    Rect boxes[BOXES];
    int count = 0;
    Blurred *source = find_source(&key, src, at, whole, &x, &y, boxes, &count);
    uint32_t row = source ? (uint32_t)(key.width + 2 * source->margin[0]) : 0;
    int32_t rows = source ? key.height + 2 * source->margin[1] : 0;
    uint8_t *image = source ? alloc_image((size_t)row * (size_t)rows, 0) : NULL;
    if (image) {
      for (int32_t r = 0; r < rows; r++) memcpy(image + (size_t)r * row, source->image + (size_t)(y + r) * source->row_bytes + x, row);
      if (!blur_boxes(filter, src, matrix, &key, boxes, count, source->margin[0], source->margin[1], image, row)) {
        free_image(image);
        image = NULL;
      }
    }
    if (image) {
      dst->image = image;
      dst->bounds = (Rect){src->bounds.left - source->margin[0], src->bounds.top - source->margin[1],
                           src->bounds.right + source->margin[0], src->bounds.bottom + source->margin[1]};
      dst->row_bytes = row;
      dst->format = A8;
      source->used = now;
      hits++;
      if (key.width != source->key.width || key.height != source->key.height) part_hits++;
      if (count) part_blurs++;
      os_unfair_lock_unlock(&lock);
      return true;
    }
    os_unfair_lock_unlock(&lock);
  }
  hash_coverage(src, (int32_t)width, (int32_t)height, key.hash);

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
    size_t area = (size_t)(width * height);
    make_room(size + (path ? area : 0), now, entry);
    uint8_t *image = malloc(size);
    if (image) {
      uint8_t *source = path ? malloc(area) : NULL;
      if (source) {
        for (int32_t r = 0; r < key.height; r++) memcpy(source + (size_t)r * (size_t)width, src->image + (size_t)r * src->row_bytes, (size_t)width);
        entry->source = source;
        memcpy(entry->at, at, sizeof at);
        memcpy(entry->whole, whole, sizeof whole);
        stored += area;
      }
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
#ifdef __APPLE__
static Snapshot (*snapshot)(void *surface, const int32_t *part);
#else
static void *(*snapshot)(void *result, void *surface, const int32_t *part);
#endif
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
  const void *surface = *(const void *const *)((const char *)pipeline + SURFACE_OFFSET);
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

static bool meet(FloatRect *a, float left, float top, float right, float bottom);

// ---- Layers the screen shows a part of. A view that blurs what is behind it draws all of that into a layer the size of
// the window and shows the part behind itself (blur libraries do, from Android 12 on), and a page that scrolls damages all
// of every such layer: with six of them the page was drawn seven times a frame. What a frame takes from a layer is known
// when the layer's picture is drawn: where it goes, cut by the clip, and what the layer's filter reads for that. The next
// whole frame of the screen draws that part of the layer's damage and no more, and `valid` is where the layer still is as
// its display list has it. A frame that took more than that (the view moved, the layer went into another layer or to
// another renderer) is drawn again once it is over, with the layer whole and all the layers it had queued, and the layer
// stays whole for WHOLE_FRAMES frames.
// Not for a layer whose effect may read any part of it (HwuiPatch.wholeLayers), and a layer drawn in part is drawn whole
// once it rests (`cut`).
typedef struct {
  char *node;  // `held` has a reference
  const void *surface;
  IntRect need;  // what the last whole frame took from it, when `known`
  IntRect valid;  // where it is up to date
  IntRect seen;  // what this frame took so far
  int whole;  // whole frames it is still drawn whole in
  bool known;
  uint64_t cut;  // when what it shows was last drawn with less than its damage for a clip; 0: not since it was whole
  uint64_t since;  // and when first since it was whole
} Part;
enum { PARTS = 16, WHOLE_FRAMES = 30, RENDERED = 76 };
static const uint64_t REST = 100 * 1000000ull;  // a cut layer left alone this long is drawn whole
// So is one that frames keep cutting (something moves on under it) once it was not whole for this long, each layer a
// few frames after the one before it: a page that scrolls on for seconds draws one more layer whole now and then.
static const uint64_t LONGEST = 5000 * 1000000ull, APART = 48 * 1000000ull;

static const IntRect ALL = {-(1 << 28), -(1 << 28), 1 << 28, 1 << 28};
static const FloatRect ALL_OF_IT = {0, 0, 1 << 28, 1 << 28};  // the queue cuts it to the layer
static Part parts[PARTS];
static Queue held, held_next, queued;  // `queued`: what the frame under way had to draw, as it came
static _Atomic(pthread_t) drawing;  // HWUI's render thread while it draws a frame, of any renderer
static bool whole_frame;  // of the screen
static bool again;  // the frame is being drawn again
static _Atomic bool parts_off;
static _Atomic uint64_t cut_first;  // since when the cut layer that rests longest does (rests_from); 0 with none
static _Atomic uint64_t cut_now, part_limits;  // layers that are cut, and those made whole after LONGEST
static _Atomic bool settle;  // the next whole frame of the screen draws whole the cut layers that rest
static _Atomic uint64_t part_layers, part_agains;

static bool none(IntRect r) { return r.left >= r.right || r.top >= r.bottom; }
static IntRect both(IntRect a, IntRect b) {
  return (IntRect){a.left > b.left ? a.left : b.left, a.top > b.top ? a.top : b.top, a.right < b.right ? a.right : b.right,
                   a.bottom < b.bottom ? a.bottom : b.bottom};
}
static IntRect either(IntRect a, IntRect b) {
  if (none(a)) return b;
  if (none(b)) return a;
  return (IntRect){a.left < b.left ? a.left : b.left, a.top < b.top ? a.top : b.top, a.right > b.right ? a.right : b.right,
                   a.bottom > b.bottom ? a.bottom : b.bottom};
}
static bool within(IntRect a, IntRect b) {
  return none(a) || (a.left >= b.left && a.top >= b.top && a.right <= b.right && a.bottom <= b.bottom);
}

static const void *layer_surface(const char *node) {
  const void *const *layer = *(const void *const *const *)(node + 0x4c0);
  return layer ? *layer : NULL;
}
static bool stretched(const char *node) { return *(const float *)(node + 0x138) != 0 || *(const float *)(node + 0x13c) != 0; }

// Since when a cut layer counts as left alone: its last cut, or REST before it was cut for LONGEST.
static uint64_t rests_from(const Part *p) {
  uint64_t limit = p->since + LONGEST - REST + (uint64_t)(p - parts) * APART;
  return p->cut < limit ? p->cut : limit;
}

// A frame starts. Layers that are gone give their places back.
static void parts_begin(void) {
  bool gone = false;
  for (Part *p = parts; p != parts + PARTS; p++) {
    if (!p->node) continue;
    p->seen = (IntRect){0};
    if (layer_surface(p->node) != p->surface) {
      p->node = NULL;
      gone = true;
    }
  }
  if (!gone) return;
  for (Part *p = parts; p != parts + PARTS; p++) {
    if (p->node) enqueue_layer(&held_next, p->node, MARK);
  }
  clear_queue(&held);
  Queue empty = held;
  held = held_next;
  held_next = empty;
}

// The layers a frame is about to draw. In a whole frame of the screen: of each, the part of its damage the last one took.
static void draw_parts(void *layers) {
  Queue *queue = layers;
  if (!pthread_equal(drawing, pthread_self())) return;
  if (!again) {
    for (Entry *e = queue->begin; e != queue->end; e++) enqueue_layer(&queued, e->node, e->damage);
  }
  if (!whole_frame) return;
  uint64_t now = uptime_ns();
  if (settle) {
    settle = false;
    for (Part *p = parts; p != parts + PARTS; p++) {
      if (!p->node || !p->cut || (now - rests_from(p) < REST && !parts_off)) continue;
      if (now - p->cut < REST) part_limits++;
      enqueue_layer(queue, p->node, ALL_OF_IT);
      p->valid = ALL;
      p->cut = 0;
      if (!p->whole) p->whole = 1;
    }
  }
  if (parts_off) return;
  for (Entry *e = queue->begin; e != queue->end; e++) {
    const char *layer = *(const char *const *)(e->node + 0x4c0);
    if (!layer || !*(const void *const *)layer) continue;
    Part *p = NULL, *spare = NULL;
    for (Part *q = parts; q != parts + PARTS; q++) {
      if (q->node == e->node) p = q;
      if (!q->node && !spare) spare = q;
    }
    bool fresh = !layer[RENDERED] || (p && p->surface != *(const void *const *)layer);  // a new layer is all damage
    if (!p) {
      if (!spare) continue;
      p = spare;
      fresh = true;
      enqueue_layer(&held, e->node, MARK);
    }
    if (fresh) *p = (Part){.node = e->node, .surface = *(const void *const *)layer, .valid = ALL};
    if (p->whole) {
      p->whole--;
      continue;
    }
    if (!p->known || stretched(p->node)) continue;
    IntRect damage = {floorf(e->damage.left), floorf(e->damage.top), ceilf(e->damage.right), ceilf(e->damage.bottom)};
    IntRect part = both(damage, p->need);
    if (!memcmp(&part, &damage, sizeof part)) continue;
    // A shape that the clip cuts gets edges a touch off those of the whole shape (Skia clips them before it rounds them),
    // so what is drawn here may differ by a level in a few pixels until the layer is drawn whole (see `settle`).
    if (!none(part)) {
      if (!p->cut) p->since = now;
      p->cut = now;
    }
    // Not nothing: renderLayerImpl returns false for a layer with no damage in its bounds, which ends the pass.
    if (none(part)) part = (IntRect){damage.left, damage.top, damage.left + 1, damage.top + 1};
    e->damage = (FloatRect){part.left, part.top, part.right, part.bottom};
    p->valid = both(p->valid, p->need);
    part_layers++;
  }
}

// An image is drawn on a device: a layer's picture when it is the one the layer's node has kept (0x4e8, what its filter
// made of the layer) or has the layer's own pixels.
static void part_drawn(const char *device, const char *image, const float *m, const FloatRect *dst) {
  if (!pthread_equal(drawing, pthread_self())) return;
  for (Part *p = parts; p != parts + PARTS; p++) {
    if (!p->node || (*(const char *const *)(p->node + 0x4e8) != image && pixels_at(image, 0x30) != pixels_at(p->surface, 0x48))) continue;
    IntRect took = ALL;
    if (pixels_at(device, 0x138) == screen && m[1] == 0 && m[3] == 0 && m[6] == 0 && m[7] == 0 && m[8] == 1 && m[0] > 0 && m[4] > 0) {
      IntRect clip = clip_bounds(device);
      FloatRect part = *dst;
      if (!meet(&part, (clip.left - m[2]) / m[0] - 1, (clip.top - m[5]) / m[4] - 1, (clip.right - m[2]) / m[0] + 1, (clip.bottom - m[5]) / m[4] + 1)) {
        took = (IntRect){0};
      } else {
        took = (IntRect){floorf(part.left) - 1, floorf(part.top) - 1, ceilf(part.right) + 1, ceilf(part.bottom) + 1};
        const void *filter = *(const void *const *)(p->node + 0x120);
        if (filter) {
          static const float identity[10] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
          took = filter_bounds(filter, &took, identity, 1, NULL);  // what the filter reads for it
          took = (IntRect){took.left - 2, took.top - 2, took.right + 2, took.bottom + 2};
        }
      }
    }
    p->seen = either(p->seen, took);
    return;
  }
}

// The frame is drawn. True when it showed of a layer what was not up to date: those layers are queued whole, and after
// them all that the frame had queued, for the frame to be drawn again.
static bool parts_end(void *layers) {
  bool more = false;
  uint64_t first = 0, cut = 0;
  for (Part *p = parts; p != parts + PARTS; p++) {
    if (!p->node) continue;
    if (stretched(p->node)) p->seen = ALL;  // drawn by a shader, which no device tells from another
    if (!within(p->seen, p->valid)) {
      enqueue_layer(layers, p->node, ALL_OF_IT);
      p->valid = ALL;
      p->known = false;
      p->cut = 0;
      if (p->whole < WHOLE_FRAMES) p->whole = WHOLE_FRAMES;
      more = true;
    } else if (whole_frame) {
      p->need = p->seen;
      p->known = true;
    }
    p->seen = (IntRect){0};
    if (!p->cut) continue;
    cut++;
    if (!first || rests_from(p) < first) first = rests_from(p);
  }
  cut_first = first;
  cut_now = cut;
  if (more) {
    for (Entry *e = queued.begin; e != queued.end; e++) enqueue_layer(layers, e->node, e->damage);
    part_agains++;
  }
  clear_queue(&queued);
  return more;
}

static DrawResult draw_changed(void *pipeline, const Frame *frame, const FloatRect *clip, const FloatRect *dirty, const void *light,
                               void *layers, const void *content, bool opaque, const void *shadow, const void *nodes, void *profiler,
                               const void *params, void *mutex) {
  FloatRect all = {0, 0, frame->width, frame->height};
  bool on_screen = is_screen(pipeline);
  if (on_screen) {
    if (copied) kept_old = true;
    copied = false;
    if (picture_frame && !settle && !memcmp(clip, &MARK, sizeof MARK)) {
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
  whole_frame = on_screen && clip == &all;
  parts_begin();
  drawing = pthread_self();
  DrawResult result = draw(pipeline, frame, clip, dirty, light, layers, content, opaque, shadow, nodes, profiler, params, mutex);
  // Again while it showed of a layer what was not up to date. Once, as a rule: those layers are whole then.
  for (int i = 0; i < PARTS && parts_end(layers); i++) {
    again = true;
    result = draw(pipeline, frame, clip, dirty, light, layers, content, opaque, shadow, nodes, profiler, params, mutex);
  }
  again = false;
  clear_queue(layers);
  drawing = 0;
  frame_thread = 0;
  // The original reports no swap, so CanvasContext takes the surface for a new one, and all of it for damaged, in each frame.
  // Reset that flag 17 bytes after LightGeometry starts on both platforms. Reporting a swap would also have it skip
  // frames that come close together.
  if (on_screen) ((char *)light)[17] = false;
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
  part_drawn(device, image, m, dst);
  draw_image(device, image, src, dst, sampling, paint, constraint);
}

// A backdrop blur takes what is drawn so far from its canvas's surface. A tail call, as only the caller has the result's room.
#ifdef __APPLE__
static Snapshot snapshot_seen(void *surface, const int32_t *part) {
  if (screen && pixels_at(surface, 0x48) == screen) backdrop = true;
  __attribute__((musttail)) return snapshot(surface, part);
}

#else
// SysV x86_64 passes the C++ return buffer as the first argument. Only one pointer fits.
static void *snapshot_seen(void *result, void *surface, const int32_t *part) {
  if (screen && pixels_at(surface, 0x48) == screen) backdrop = true;
  return snapshot(result, surface, part);
}
#endif

// A Bitmap's native object starts with its android::Bitmap, an SkPixelRef: width, height, pixels and row bytes.
typedef struct {
  char base[0x1c];
  int32_t width, height;
  uint8_t *pixels;
  size_t row_bytes;
} PixelRef;
static const PixelRef *pixel_ref(jlong bitmap) { return bitmap ? *(const PixelRef *const *)(intptr_t)bitmap : NULL; }

// ---- Installing them.

#ifdef __APPLE__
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

#else
#include "linux/hwui.h"
#endif

static jint install(void) {
  uintptr_t found[COUNT] = {0};
#ifdef __APPLE__
  for (uint32_t i = 0; i < _dyld_image_count() && !found[PIPELINE_VTABLE]; i++) {
    const char *name = _dyld_get_image_name(i);
    if (name && strstr(name, "libandroid_runtime")) {
      find_names((const void *)_dyld_get_image_header(i), _dyld_get_image_vmaddr_slide(i), found);
    }
  }
#else
  if (!dl_iterate_phdr(find_linux, found)) return 0;
#endif
  jint done = 0;
  render_layers = (void (*)(void *, void *, bool))found[RENDER_LAYERS];
  clear_queue = (void (*)(void *))found[CLEAR_QUEUE];
  if (clear_queue && replace(found[PIPELINE_VTABLE], found[RENDER_LAYERS], render_then_clear)) done |= 1;
  filter_mask = (bool (*)(const void *, Mask *, const Mask *, const float *, int32_t *))found[FILTER_MASK];
  alloc_image = (uint8_t *(*)(size_t, int))found[ALLOC_IMAGE];
  filter_path = found[FILTER_PATH];
  free_image = (__typeof__(free_image))found[FREE_IMAGE];
  if (alloc_image && replace(found[BLUR_VTABLE], found[FILTER_MASK], filter_mask_once)) done |= 2;
  get_frame = (__typeof__(get_frame))found[GET_FRAME];
  draw = (__typeof__(draw))found[DRAW];
  draw_image = (__typeof__(draw_image))found[DRAW_IMAGE];
  snapshot = (__typeof__(snapshot))found[SNAPSHOT];
  enqueue_layer = (__typeof__(enqueue_layer))found[ENQUEUE_LAYER];
  filter_bounds = (__typeof__(filter_bounds))found[FILTER_BOUNDS];
  clip_bounds = (__typeof__(clip_bounds))found[CLIP_BOUNDS];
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
  jlong values[5] = {(jlong)hits, (jlong)misses, (jlong)stored, (jlong)part_hits, (jlong)part_blurs};
  os_unfair_lock_unlock(&lock);
  jlongArray out = (*env)->NewLongArray(env, 5);
  if (out) (*env)->SetLongArrayRegion(env, out, 0, 5, values);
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

// Layers drawn in part, those that are so now, those made whole while frames went on cutting them, and frames drawn again
// for a layer; all but the second since the start.
JNIEXPORT jlongArray JNICALL Java_dev_apksim_HwuiPatch_nativeParts(JNIEnv *env, jclass cls) {
  jlong values[4] = {(jlong)part_layers, (jlong)cut_now, (jlong)part_limits, (jlong)part_agains};
  jlongArray out = (*env)->NewLongArray(env, 4);
  if (out) (*env)->SetLongArrayRegion(env, out, 0, 4, values);
  return out;
}

// Since when a layer drawn in part where it shows counts as left like that (rests_from), of those the longest (0 with
// none), and the milliseconds since.
JNIEXPORT jlongArray JNICALL Java_dev_apksim_HwuiPatch_nativePartRest(JNIEnv *env, jclass cls) {
  uint64_t since = cut_first;
  jlong values[2] = {(jlong)since, since ? (jlong)((uptime_ns() - since) / 1000000) : 0};
  jlongArray out = (*env)->NewLongArray(env, 2);
  if (out) (*env)->SetLongArrayRegion(env, out, 0, 2, values);
  return out;
}

// The next whole frame draws whole the layers that count as left like that for REST.
JNIEXPORT void JNICALL Java_dev_apksim_HwuiPatch_nativeSettle(JNIEnv *env, jclass cls) { settle = true; }

// From now on every layer is drawn whole, those drawn in part by now in the next whole frame.
JNIEXPORT void JNICALL Java_dev_apksim_HwuiPatch_nativeWholeLayers(JNIEnv *env, jclass cls) { parts_off = settle = true; }

JNIEXPORT jlong JNICALL Java_dev_apksim_HwuiPatch_nativePictureFrames(JNIEnv *env, jclass cls) { return (jlong)picture_frames; }
#endif
