// Read a bounded rectangle from our local Xvfb without sending the raw
// framebuffer through a Python X11 socket. Only the desktop thread calls us.
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <xcb/shm.h>
#include <turbojpeg.h>

#define MAX_FRAME (1920u * 1200u * 4u)

struct capture {
    xcb_connection_t *connection;
    xcb_shm_seg_t segment;
    xcb_window_t root;
    unsigned char *frame;
    unsigned char *previous;
    int screen_width;
    int screen_height;
    tjhandle encoder;
    unsigned char *jpeg;
    int width;
    int height;
};

void capture_close(struct capture *cap) {
    if (!cap) return;
    if (cap->connection) xcb_disconnect(cap->connection);
    if (cap->frame != MAP_FAILED) munmap(cap->frame, MAX_FRAME);
    free(cap->previous);
    if (cap->encoder) tjDestroy(cap->encoder);
    if (cap->jpeg) tjFree(cap->jpeg);
    free(cap);
}

struct capture *capture_open(const char *display, uint32_t root) {
    struct capture *cap = calloc(1, sizeof(*cap));
    if (!cap) return NULL;
    cap->frame = MAP_FAILED;
    cap->root = root;
    cap->connection = xcb_connect(display, NULL);
    if (xcb_connection_has_error(cap->connection)) goto fail;
    const xcb_setup_t *setup = xcb_get_setup(cap->connection);
    xcb_screen_iterator_t screen = xcb_setup_roots_iterator(setup);
    if (!screen.rem || screen.data->root != root || screen.data->root_depth != 24 ||
        setup->image_byte_order != XCB_IMAGE_ORDER_LSB_FIRST) goto fail;
    const xcb_query_extension_reply_t *shm = xcb_get_extension_data(cap->connection, &xcb_shm_id);
    if (!shm || !shm->present) goto fail;
    int fd = memfd_create("cordi-capture", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (fd < 0) goto fail;
    if (ftruncate(fd, MAX_FRAME) != 0 ||
        fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) != 0) {
        close(fd);
        goto fail;
    }
    cap->frame = mmap(NULL, MAX_FRAME, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (cap->frame == MAP_FAILED) {
        close(fd);
        goto fail;
    }
    // XCB takes ownership of fd. There is no named shared memory to clean up.
    cap->segment = xcb_generate_id(cap->connection);
    xcb_void_cookie_t attach = xcb_shm_attach_fd_checked(cap->connection, cap->segment, fd, 0);
    xcb_generic_error_t *error = xcb_request_check(cap->connection, attach);
    if (error) {
        free(error);
        goto fail;
    }
    // Without space for one reference image the untrimmed capture path
    // still works. No chain of previous images is retained.
    cap->previous = malloc(MAX_FRAME);
    cap->encoder = tjInitCompress();
    cap->jpeg = tjAlloc(tjBufSize(1920, 1200, TJSAMP_444));
    if (!cap->encoder || !cap->jpeg || xcb_connection_has_error(cap->connection)) goto fail;
    return cap;
fail:
    capture_close(cap);
    return NULL;
}

// XDamage reports redraws, even when only a few pixels change. Track the
// last sampled BGRX pixels so an unchanged repaint needs no encoding at all.
static void trim_damage(struct capture *cap, int box[4]) {
    const int x = box[0], y = box[1], w = box[2], h = box[3];
    if (x > cap->screen_width - w || y > cap->screen_height - h) return;
    uint32_t *image = (uint32_t *)cap->frame;
    uint32_t *previous = (uint32_t *)cap->previous + y * cap->screen_width + x;
    int left = w, right = 0, top = h, bottom = 0;
    for (int row = 0; row < h; ++row) {
        uint32_t *now = image + row * w;
        uint32_t *old = previous + row * cap->screen_width;
        if (memcmp(now, old, 4u * w) == 0) continue;
        int a = 0, b = w;
        while (a < left && now[a] == old[a]) ++a;
        while (b > right && now[b-1] == old[b-1]) --b;
        left = a;
        right = b;
        if (row < top) top = row;
        bottom = row + 1;
        memcpy(old, now, 4u * w);
    }
    if (!right) {
        box[2] = box[3] = 0;
        return;
    }
    // Keep a narrow edge around antialiased text. GetImage has completed,
    // so we own the buffer until the next request on this connection.
    if (left) --left;
    if (right < w) ++right;
    if (top) --top;
    if (bottom < h) ++bottom;
    box[0] += left;
    box[1] += top;
    box[2] = right - left;
    box[3] = bottom - top;
    if (left || top || box[2] != w) {
        for (int row = 0; row < box[3]; ++row)
            memmove(image + row * box[2], image + (row + top) * w + left, 4u * box[2]);
    }
}

const unsigned char *capture_read(struct capture *cap, int box[4], int trim) {
    if (!box) return NULL;
    const int x = box[0], y = box[1], w = box[2], h = box[3];
    if (!cap || x < 0 || y < 0 || w < 1 || h < 1 || w > 1920 || h > 1200 ||
        x > 1920 - w || y > 1200 - h) return NULL;
    xcb_shm_get_image_cookie_t request = xcb_shm_get_image(cap->connection, cap->root,
        x, y, w, h, UINT32_MAX, XCB_IMAGE_FORMAT_Z_PIXMAP, cap->segment, 0);
    xcb_shm_get_image_reply_t *reply = xcb_shm_get_image_reply(cap->connection, request, NULL);
    if (!reply) return NULL;
    const int valid = reply->depth == 24 && reply->size == 4u * w * h;
    free(reply);
    if (!valid) return NULL;
    if (cap->previous) {
        if (trim) {
            trim_damage(cap, box);
        } else if (x == 0 && y == 0) {
            cap->screen_width = w;
            cap->screen_height = h;
            memcpy(cap->previous, cap->frame, 4u * w * h);
        }
    }
    cap->width = box[2];
    cap->height = box[3];
    return cap->frame;
}

// The first Xvfb frame can be a blank root. Match the compatibility
// reader's RGB extrema test without copying a whole screen into Python.
int capture_painted(const struct capture *cap) {
    if (!cap) return 0;
    const unsigned char *p = cap->frame;
    unsigned char lo[3] = {255, 255, 255}, hi[3] = {0, 0, 0};
    const int pixels = cap->width * cap->height;
    for (int i = 0; i < pixels; ++i, p += 4) {
        for (int c = 0; c < 3; ++c) {
            if (p[c] < lo[c]) lo[c] = p[c];
            if (p[c] > hi[c]) hi[c] = p[c];
            if (hi[c] - lo[c] >= 40) return 1;
        }
    }
    return 0;
}

const unsigned char *capture_jpeg(struct capture *cap, int quality, unsigned long *length) {
    if (!cap || !length || cap->width < 1 || cap->height < 1 || quality < 1 || quality > 100)
        return NULL;
    *length = tjBufSize(1920, 1200, TJSAMP_444);
    const int subsampling = quality == 86 ? TJSAMP_444 : TJSAMP_420;
    if (tjCompress2(cap->encoder, cap->frame, cap->width, 0, cap->height, TJPF_BGRX,
                    &cap->jpeg, length, subsampling, quality,
                    TJFLAG_ACCURATEDCT | TJFLAG_NOREALLOC) != 0) return NULL;
    return cap->jpeg;
}
