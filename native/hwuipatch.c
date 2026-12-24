// Two places where HWUI's CPU pipeline does the work of an earlier frame again (HwuiPatch.java; docs/internals/rendering.md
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
#include <os/lock.h>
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
};
// Its LC_UUID, which the linker makes from the contents.
static const uint8_t LIBRARY[16] = {0x4C, 0x4C, 0x44, 0xAA, 0x55, 0x55, 0x31, 0x44, 0xA1, 0x43, 0x5C, 0x91, 0xFE, 0xA9, 0x0A, 0x43};
enum { PIPELINE_VTABLE, RENDER_LAYERS, CLEAR_QUEUE, BLUR_VTABLE, FILTER_MASK, ALLOC_IMAGE, COUNT };

// ---- The layer queue. CanvasContext queues each hardware layer whose content changed, and the pipeline draws the queued
// layers before the frame. The OpenGL and Vulkan pipelines then clear the queue; SkiaCpuPipeline.cpp does not
// (android-16.0.0_r1), so a layer that changed once was drawn again in every later frame. renderLayersImpl is what reads
// the queue, and SkiaPipeline::renderLayers clears it right after the same call.

static void (*render_layers)(void *pipeline, void *queue, bool opaque);
static void (*clear_queue)(void *queue);

static void render_then_clear(void *pipeline, void *queue, bool opaque) {
  render_layers(pipeline, queue, opaque);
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
  return done;
}

// Once: bit 0 when the layer queue is cleared, bit 1 when blurred masks are kept.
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
#endif
