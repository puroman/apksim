// libandroid_runtime.so in the x86_64 Android 16 jar is stripped. These are virtual
// addresses, before relocation, in the build identified by this GNU build ID only.
#include <link.h>
#include <sys/mman.h>
#include <unistd.h>

static const uint8_t BUILD_ID[16] = {0x67, 0xf0, 0xc2, 0xf0, 0x9e, 0x66, 0x1a, 0xa2, 0x7e, 0x6b, 0xe1, 0x62, 0x26, 0x62, 0x6d, 0x61};

static const uintptr_t offsets[COUNT] = {
    [PIPELINE_VTABLE] = 0x1b45558, [RENDER_LAYERS] = 0x9827b0, [CLEAR_QUEUE] = 0x9285e0,
    [BLUR_VTABLE] = 0x1b3fa10, [FILTER_MASK] = 0x8c1f00, [ALLOC_IMAGE] = 0x713f50,
    [GET_FRAME] = 0x982f20, [DRAW] = 0x982f40, [DEVICE_VTABLE] = 0x1b38ea0,
    [DRAW_IMAGE] = 0x7cf230, [SURFACE_VTABLE] = 0x1b34190, [SNAPSHOT] = 0x660080,
    [FILTER_BOUNDS] = 0x71a050, [ENQUEUE_LAYER] = 0x928630, [CLIP_BOUNDS] = 0x7d08d0, [BITMAP_VTABLE] = 0x1b418c0,
    [FILTER_PATH] = 0x83cec0, [FREE_IMAGE] = 0x713f70,
};

// Check every virtual method before touching any of the four read-only tables.
static const struct { int table, method, slot; } entries[] = {
    {PIPELINE_VTABLE, RENDER_LAYERS, 33}, {BLUR_VTABLE, FILTER_MASK, 8},
    {PIPELINE_VTABLE, GET_FRAME, 1}, {PIPELINE_VTABLE, DRAW, 2},
    {SURFACE_VTABLE, SNAPSHOT, 11}, {DEVICE_VTABLE, DRAW_IMAGE, 40},
};

static int find_linux(struct dl_phdr_info *info, size_t size, void *out) {
  const char *name = strrchr(info->dlpi_name, '/');
  if (strcmp(name ? name + 1 : info->dlpi_name, "libandroid_runtime.so")) return 0;
  uintptr_t base = info->dlpi_addr, start = 0, end = 0;
  bool known = false;
  for (int i = 0; i < info->dlpi_phnum; i++) {
    const ElfW(Phdr) *p = &info->dlpi_phdr[i];
    if (p->p_type == PT_GNU_RELRO) {
      start = base + p->p_vaddr;
      end = start + p->p_memsz;
    }
    if (p->p_type == PT_NOTE && p->p_filesz == sizeof(ElfW(Nhdr)) + 4 + sizeof BUILD_ID) {
      const ElfW(Nhdr) *note = (const void *)(base + p->p_vaddr);
      const char *owner = (const char *)(note + 1);
      if (note->n_type == NT_GNU_BUILD_ID && note->n_namesz == 4 && note->n_descsz == sizeof BUILD_ID &&
          !memcmp(owner, "GNU", 4) && !memcmp(owner + 4, BUILD_ID, sizeof BUILD_ID)) known = true;
    }
  }
  if (!known || !start) return 0;
  for (size_t i = 0; i < sizeof entries / sizeof *entries; i++) {
    uintptr_t at = base + offsets[entries[i].table] + (entries[i].slot + 2) * sizeof(uintptr_t);
    if (at < start || at + sizeof(uintptr_t) > end || *(uintptr_t *)at != base + offsets[entries[i].method]) return 0;
  }
  for (int i = 0; i < COUNT; i++) if (offsets[i]) ((uintptr_t *)out)[i] = base + offsets[i];
  return 1;
}

static bool replace(uintptr_t vtable, uintptr_t method, void *replacement) {
  long bytes = sysconf(_SC_PAGESIZE);
  if (bytes <= 0 || !vtable || !method) return false;
  for (size_t i = 0; i < sizeof entries / sizeof *entries; i++) {
    if (method - vtable != offsets[entries[i].method] - offsets[entries[i].table]) continue;
    uintptr_t *entry = (uintptr_t *)vtable + 2 + entries[i].slot;
    void *page = (void *)((uintptr_t)entry & ~((uintptr_t)bytes - 1));
    if (*entry != method || mprotect(page, bytes, PROT_READ | PROT_WRITE)) return false;
    __atomic_store_n(entry, (uintptr_t)replacement, __ATOMIC_RELEASE);
    if (mprotect(page, bytes, PROT_READ)) abort();
    return true;
  }
  return false;
}
