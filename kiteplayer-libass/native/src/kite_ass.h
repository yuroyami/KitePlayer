/*
 * The one libass driver every binding of :kiteplayer-libass shares.
 *
 * Kotlin/Native reaches it through cinterop, the JVM and Android through the JNI adapter beside
 * it, the web through an emscripten export table. All three used to risk drifting apart in the
 * one place that must not drift: how an ASS_Image becomes premultiplied RGBA. So the driver is a
 * header of static functions, included by each binding and compiled into it, and the bindings are
 * left with nothing but argument marshalling.
 *
 * ONE call renders one frame and answers ONE packed buffer, owned by the driver and valid until
 * the next render or close. The layout, every field a native-order int32:
 *
 *   int32 regionCount
 *   regionCount x { int32 x, y, w, h, pixelByteCount }
 *   the pixel blobs back to back, each premultiplied RGBA8888, row major, no padding
 *
 * Premultiplied because RgbaBitmap documents premultiplied bytes and every consumer uploads them
 * unconverted. libass colour is RRGGBBAA with AA as TRANSPARENCY (0 opaque), inverted once here,
 * and each channel is scaled by the pixel's own alpha at emit. The size arithmetic goes through
 * libass_pack_limits.h, whose ceiling keeps a hostile script from wrapping a 32-bit size_t. The
 * family name of a font added from memory comes from kite_font_name.h, and each image's colour is
 * matched to the video through the script's YCbCr Matrix header by kite_ass_color.h (#499).
 */

#ifndef KITE_ASS_H
#define KITE_ASS_H

#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <ass/ass.h>

#include "kite_ass_color.h"
#include "kite_font_name.h"
#include "libass_pack_limits.h"

/* kite_ass_color.h takes libass's own header codes, so they must be the ones libass declares. */
_Static_assert(YCBCR_DEFAULT == KITE_HEADER_DEFAULT && YCBCR_UNKNOWN == KITE_HEADER_UNKNOWN &&
               YCBCR_NONE == KITE_HEADER_NONE && YCBCR_BT601_TV == KITE_HEADER_BT601_TV &&
               YCBCR_BT601_PC == KITE_HEADER_BT601_PC && YCBCR_BT709_TV == KITE_HEADER_BT709_TV &&
               YCBCR_BT709_PC == KITE_HEADER_BT709_PC && YCBCR_SMPTE240M_TV == KITE_HEADER_SMPTE240M_TV &&
               YCBCR_SMPTE240M_PC == KITE_HEADER_SMPTE240M_PC && YCBCR_FCC_TV == KITE_HEADER_FCC_TV &&
               YCBCR_FCC_PC == KITE_HEADER_FCC_PC,
               "libass's ASS_YCbCrMatrix values moved");

/* One image of a packed picture: the bitmap of libass and the colour it was drawn in. */
typedef struct {
    const unsigned char *bitmap;
    int width, height, stride;
    uint32_t color;
} kite_part;

typedef struct kite_ass {
    ASS_Library *library;
    ASS_Renderer *renderer;
    ASS_Track *track;

    /* The packed answer of the last render, grown on demand and never shrunk. */
    unsigned char *packed;
    size_t packed_capacity;
    size_t packed_size;

    /* The geometry in force, so a repeated set_frame costs a compare and no renderer call. */
    int frame_w, frame_h, storage_w, storage_h;
    int margin_t, margin_b, margin_l, margin_r;
    double font_scale, line_position;
    /* The video's matrix as kite_ass_color.h names it, and its range, which colours are matched to. */
    int video_matrix, video_full;

    /* The viewer's style, see kite_ass_set_style_override. */
    int style_fields;
    char *style_font;
    double style_size, style_outline, style_shadow, style_padding;
    uint32_t style_primary, style_outline_color, style_shadow_color, style_back_color;
    int style_bold, style_italic;

    /* Fonts arrived since the font selector was built; the next render rebuilds it. */
    int fonts_dirty;
    /* The family of the first font handed to kite_ass_add_font, read from its own name table.
     * libass without a system font provider has NO last-resort fallback: a style naming a family
     * nobody loaded draws nothing, "failed to find any fallback". Passing a loaded family as the
     * default family is what turns "nothing" into "the first font we were given". */
    char *fallback_family;
    /* The geometry changed or a track was opened since the last render, so libass' "unchanged"
     * verdict is not to be trusted: it compares against a frame drawn for another world. */
    int force_next;
    /* True once a render has answered, so the very first one always produces a picture. */
    int has_rendered;
    /* How many regions the last answered picture carried. libass' own change detection skips
     * frames on a track with no events and compares the next real frame against the last real one,
     * so "went empty" and "came back" are decided here, not there. */
    int last_regions;

    /* What the last packed picture was made of, so a part that did not change is not packed again
     * (#1378). libass keeps the bitmaps of a picture until the next one is drawn, so an address here
     * is never one that it used again. Emptied for a picture that force_next asks for. */
    kite_part *parts, *next_parts;
    int part_count, part_capacity;
} kite_ass;

/* libass prints every message below level 5 to stderr unless told otherwise. A player's stderr is
 * nobody's log, and a broken script would otherwise spam it per event. */
static void kite_ass_quiet(int level, const char *fmt, va_list args, void *data) {
    (void) level; (void) fmt; (void) args; (void) data;
}

static inline void kite_ass_apply_fonts(kite_ass *self) {
    /* Provider 1 is ASS_FONTPROVIDER_AUTODETECT: CoreText on Apple, DirectWrite on Windows,
     * nothing on Android, Linux and the web, which is why fonts arrive through kite_ass_add_font
     * there. Memory fonts are taken up by this call, so it runs again after a batch of them. The
     * default family is the first loaded font's own family where one exists, "sans-serif" (which
     * only a system provider can resolve) otherwise. */
    ass_set_fonts(self->renderer, NULL, self->fallback_family ? self->fallback_family : "sans-serif",
                  ASS_FONTPROVIDER_AUTODETECT, NULL, 1);
    self->fonts_dirty = 0;
    self->force_next = 1;
}

static inline kite_ass *kite_ass_open(void) {
    kite_ass *self = (kite_ass *) calloc(1, sizeof(kite_ass));
    if (!self) return NULL;
    self->library = ass_library_init();
    if (!self->library) { free(self); return NULL; }
    ass_set_message_cb(self->library, kite_ass_quiet, NULL);
    /* Fonts embedded in the script's own [Fonts] section are decoded and used. */
    ass_set_extract_fonts(self->library, 1);
    self->renderer = ass_renderer_init(self->library);
    if (!self->renderer) { ass_library_done(self->library); free(self); return NULL; }
    self->font_scale = 1.0;
    self->line_position = 0.0;
    kite_ass_apply_fonts(self);
    return self;
}

static inline void kite_ass_close(kite_ass *self) {
    if (!self) return;
    if (self->track) ass_free_track(self->track);
    if (self->renderer) ass_renderer_done(self->renderer);
    if (self->library) ass_library_done(self->library);
    free(self->fallback_family);
    free(self->style_font);
    free(self->packed);
    free(self->parts);
    free(self->next_parts);
    free(self);
}

static inline void kite_ass_drop_track(kite_ass *self) {
    if (self->track) {
        ass_free_track(self->track);
        self->track = NULL;
    }
    self->force_next = 1;
}

/* The fields kite_ass_set_style_override replaces, StyleOverrideCode.kt on the Kotlin side. */
enum {
    KITE_STYLE_FONT = 1 << 0,
    KITE_STYLE_SIZE = 1 << 1,
    KITE_STYLE_PRIMARY = 1 << 2,
    KITE_STYLE_OUTLINE_COLOR = 1 << 3,
    KITE_STYLE_SHADOW_COLOR = 1 << 4,
    KITE_STYLE_OUTLINE = 1 << 5,
    KITE_STYLE_SHADOW = 1 << 6,
    KITE_STYLE_BACKGROUND = 1 << 7,
    KITE_STYLE_BOLD = 1 << 8,
    KITE_STYLE_ITALIC = 1 << 9
};

/* ARGB to libass' RRGGBBTT, whose last byte is transparency. */
static inline uint32_t kite_ass_style_color(uint32_t argb) {
    return (argb << 8) | (255u - (argb >> 24));
}

/*
 * Gives libass the viewer's style (#1350). libass replaces a group of fields at a time, so the ones
 * the viewer did not set come from the track's default style. It reads the sizes of this style for a
 * script 288 lines high. It applies the style to dialogue and leaves the events that place
 * themselves. Runs again for each track, whose default style and height differ.
 */
static inline void kite_ass_apply_style(kite_ass *self) {
    int fields = self->style_fields;
    ASS_Track *track = self->track;
    if (!fields || !track || track->n_styles <= 0) {
        ass_set_selective_style_override_enabled(self->renderer, ASS_OVERRIDE_DEFAULT);
        return;
    }
    int base = track->default_style >= 0 && track->default_style < track->n_styles ? track->default_style : 0;
    ASS_Style style = track->styles[base];
    double unit = track->PlayResY > 0 ? 288.0 / track->PlayResY : 1.0;
    int bits = 0;
    style.FontSize *= unit;
    style.Spacing *= unit;
    style.Outline *= unit;
    style.Shadow *= unit;
    if (fields & KITE_STYLE_FONT) {
        style.FontName = self->style_font;
        bits |= ASS_OVERRIDE_BIT_FONT_NAME;
    }
    if (fields & KITE_STYLE_SIZE) {
        style.FontSize = self->style_size * unit;
        bits |= ASS_OVERRIDE_BIT_FONT_SIZE_FIELDS;
    }
    if (fields & (KITE_STYLE_PRIMARY | KITE_STYLE_OUTLINE_COLOR | KITE_STYLE_SHADOW_COLOR | KITE_STYLE_BACKGROUND)) {
        bits |= ASS_OVERRIDE_BIT_COLORS;
        if (fields & KITE_STYLE_PRIMARY)
            style.PrimaryColour = style.SecondaryColour = kite_ass_style_color(self->style_primary);
        if (fields & KITE_STYLE_OUTLINE_COLOR) style.OutlineColour = kite_ass_style_color(self->style_outline_color);
        if (fields & KITE_STYLE_SHADOW_COLOR) style.BackColour = kite_ass_style_color(self->style_shadow_color);
    }
    if (fields & (KITE_STYLE_OUTLINE | KITE_STYLE_SHADOW | KITE_STYLE_BACKGROUND)) {
        bits |= ASS_OVERRIDE_BIT_BORDER;
        if (fields & KITE_STYLE_OUTLINE) style.Outline = self->style_outline * unit;
        if (fields & KITE_STYLE_SHADOW) style.Shadow = self->style_shadow * unit;
    }
    if (fields & KITE_STYLE_BACKGROUND) {
        /* Style 4 draws one box behind the whole event in BackColour, with Shadow as its padding. */
        if (self->style_back_color >> 24) {
            style.BorderStyle = 4;
            style.BackColour = kite_ass_style_color(self->style_back_color);
            style.Shadow = self->style_padding * unit;
        } else if (style.BorderStyle != 1) {
            style.BorderStyle = 1;
        }
    }
    if (fields & (KITE_STYLE_BOLD | KITE_STYLE_ITALIC)) {
        bits |= ASS_OVERRIDE_BIT_ATTRIBUTES;
        if (fields & KITE_STYLE_BOLD) style.Bold = self->style_bold;
        if (fields & KITE_STYLE_ITALIC) style.Italic = self->style_italic;
    }
    ass_set_selective_style_override(self->renderer, &style); /* libass copies it, names too. */
    ass_set_selective_style_override_enabled(self->renderer, bits);
}

/* Replaces the KITE_STYLE_ fields named in fields with the viewer's. Colours are ARGB, sizes are
 * pixels of the script. No fields gives the author's style back. */
static inline void kite_ass_set_style_override(kite_ass *self, int fields, const char *font, double size,
                                               uint32_t primary, uint32_t outline_color,
                                               uint32_t shadow_color, uint32_t back_color,
                                               double outline, double shadow, double padding,
                                               int bold, int italic) {
    if (!self) return;
    free(self->style_font);
    self->style_font = NULL;
    if (font && (fields & KITE_STYLE_FONT)) {
        self->style_font = (char *) malloc(strlen(font) + 1);
        if (self->style_font) memcpy(self->style_font, font, strlen(font) + 1);
    }
    if (!self->style_font) fields &= ~KITE_STYLE_FONT;
    self->style_fields = fields;
    self->style_size = size;
    self->style_primary = primary;
    self->style_outline_color = outline_color;
    self->style_shadow_color = shadow_color;
    self->style_back_color = back_color;
    self->style_outline = outline;
    self->style_shadow = shadow;
    self->style_padding = padding;
    self->style_bold = bold != 0;
    self->style_italic = italic != 0;
    kite_ass_apply_style(self);
    self->force_next = 1;
}

/* How long a streamed event stays in libass after it ends, in milliseconds: the engine's own cue
 * window, CUE_PRUNE_BEHIND_MICROS in PlaybackCore. libass prunes nothing unless asked, and every
 * render walks every event, so a long or live track grew without bound (#881). A seek clears the
 * track and the demuxer sends the events again, and a pruned event's ReadOrder is forgotten with
 * it, so a refed event is taken. */
#define KITE_ASS_STREAM_PRUNE_MS 30000

/* A fresh track from a container header. An empty header is legal: events then render with
 * libass' default style, which beats rendering nothing. Returns 0 only on allocation failure. */
static inline int kite_ass_open_track(kite_ass *self, const char *header, int size) {
    if (!self) return 0;
    kite_ass_drop_track(self);
    self->track = ass_new_track(self->library);
    if (!self->track) return 0;
    /* Called for an empty header too: it is what sets the event format, and without one libass drops
     * every event (#1345). It copies size + 1 bytes, so an empty string is safe. */
    ass_process_codec_private(self->track, header && size > 0 ? header : "", header && size > 0 ? size : 0);
    ass_configure_prune(self->track, KITE_ASS_STREAM_PRUNE_MS);
    kite_ass_apply_style(self);
    return 1;
}

/* A fresh track from a whole script. ass_read_memory writes into its buffer while parsing, so the
 * caller's bytes are copied first; the track keeps its own strings and the copy is freed. */
static inline int kite_ass_open_document(kite_ass *self, const char *script, size_t size) {
    if (!self || !script) return 0;
    kite_ass_drop_track(self);
    char *copy = (char *) malloc(size + 1);
    if (!copy) return 0;
    memcpy(copy, script, size);
    copy[size] = '\0';
    self->track = ass_read_memory(self->library, copy, size, NULL);
    free(copy);
    /* No pruning here: a whole script cannot send its events again, and a seek back needs them. */
    kite_ass_apply_style(self);
    return self->track != NULL;
}

/* One Matroska-form event. Duplicates by ReadOrder are dropped by libass itself, which is what
 * makes re-feeding after a seek safe. */
static inline void kite_ass_add_event(kite_ass *self, const char *data, int size,
                                      long long start_ms, long long duration_ms) {
    if (!self || !self->track || !data || size <= 0) return;
    ass_process_chunk(self->track, data, size, start_ms, duration_ms);
}

static inline void kite_ass_clear_events(kite_ass *self) {
    if (!self || !self->track) return;
    ass_flush_events(self->track);
    self->force_next = 1;
}

static inline void kite_ass_add_font(kite_ass *self, const char *name, const char *data, int size) {
    if (!self || !data || size <= 0) return;
    ass_add_font(self->library, name ? name : "", data, size);
    if (!self->fallback_family) {
        char family[128];
        if (kite_ass_family_of((const unsigned char *) data, (size_t) size, family, sizeof(family))) {
            self->fallback_family = (char *) malloc(strlen(family) + 1);
            if (self->fallback_family) memcpy(self->fallback_family, family, strlen(family) + 1);
        }
    }
    self->fonts_dirty = 1;
}

/*
 * The geometry of the next render. frame is the whole output surface, storage the size the video
 * stores, from which libass takes the shape of its pixels (#1344), and the margins are the bars
 * between the two; libass places events against the video and answers positions in frame pixels,
 * which is exactly the overlay space the engine composites in.
 * line_position is the engine's fraction (1.0 = authored bottom, 0.5 = mid-screen); libass takes
 * a percentage upward from the bottom.
 */
static inline void kite_ass_set_frame(kite_ass *self, int frame_w, int frame_h,
                                      int storage_w, int storage_h,
                                      int margin_t, int margin_b, int margin_l, int margin_r,
                                      double font_scale, double line_position) {
    if (!self || frame_w <= 0 || frame_h <= 0) return;
    if (self->frame_w != frame_w || self->frame_h != frame_h) {
        ass_set_frame_size(self->renderer, frame_w, frame_h);
        self->frame_w = frame_w;
        self->frame_h = frame_h;
        self->force_next = 1;
    }
    if (self->storage_w != storage_w || self->storage_h != storage_h) {
        ass_set_storage_size(self->renderer, storage_w > 0 ? storage_w : 0, storage_h > 0 ? storage_h : 0);
        self->storage_w = storage_w;
        self->storage_h = storage_h;
        self->force_next = 1;
    }
    if (self->margin_t != margin_t || self->margin_b != margin_b ||
        self->margin_l != margin_l || self->margin_r != margin_r) {
        ass_set_margins(self->renderer, margin_t, margin_b, margin_l, margin_r);
        ass_set_use_margins(self->renderer, 0);
        self->margin_t = margin_t; self->margin_b = margin_b;
        self->margin_l = margin_l; self->margin_r = margin_r;
        self->force_next = 1;
    }
    if (self->font_scale != font_scale) {
        ass_set_font_scale(self->renderer, font_scale > 0.0 ? font_scale : 1.0);
        self->font_scale = font_scale;
        self->force_next = 1;
    }
    double percent = (1.0 - line_position) * 100.0;
    if (percent < 0.0) percent = 0.0;
    if (percent > 100.0) percent = 100.0;
    if (self->line_position != percent) {
        ass_set_line_position(self->renderer, percent);
        self->line_position = percent;
        self->force_next = 1;
    }
}

/*
 * The colour of the video the next render is drawn over (#499): a KITE_VIDEO_ matrix and whether
 * its range is full. KITE_VIDEO_NONE draws every colour as authored. A change redraws, because
 * libass's "unchanged" verdict knows nothing of it.
 */
static inline void kite_ass_set_video_color(kite_ass *self, int matrix, int full) {
    if (!self) return;
    full = full != 0;
    if (self->video_matrix == matrix && self->video_full == full) return;
    self->video_matrix = matrix;
    self->video_full = full;
    self->force_next = 1;
}

static inline void kite_ass_put_int(unsigned char *at, int32_t value) {
    memcpy(at, &value, sizeof(int32_t));
}

/* The place of a part in the last packed picture, or -1. The parts keep their order from one frame
 * to the next, so the search starts behind the last hit and looks at no more than a few. */
#define KITE_PART_SEARCH 64
static inline int kite_ass_find_part(const kite_ass *self, const kite_part *part, int from) {
    int tries = self->part_count < KITE_PART_SEARCH ? self->part_count : KITE_PART_SEARCH;
    for (int step = 0; step < tries; step++) {
        int at = (from + step) % self->part_count;
        const kite_part *old = &self->parts[at];
        if (old->bitmap == part->bitmap && old->width == part->width && old->height == part->height &&
            old->stride == part->stride && old->color == part->color) return at;
    }
    return -1;
}

/*
 * Packs the image list into self->packed. A region whose pixels are those of a region of the last
 * packed picture carries no pixels: its byte count is -(index of that region + 1) (#1378). Returns 0
 * when the total would pass the ceiling, or when memory ran out.
 */
static inline int kite_ass_pack(kite_ass *self, ASS_Image *image) {
    int count = 0;
    if (self->force_next) self->part_count = 0;
    for (ASS_Image *at = image; at; at = at->next) {
        if (at->w > 0 && at->h > 0 && at->bitmap) count++;
    }
    if (count > self->part_capacity) {
        kite_part *next = (kite_part *) realloc(self->next_parts, (size_t) count * sizeof(kite_part));
        if (next) self->next_parts = next;
        kite_part *old = next ? (kite_part *) realloc(self->parts, (size_t) count * sizeof(kite_part)) : NULL;
        if (!old) return 0;
        self->parts = old;
        self->part_capacity = count;
    }

    int header = self->track ? (int) self->track->YCbCrMatrix : KITE_HEADER_DEFAULT;
    size_t pixel_bytes = 0;
    size_t header_bytes = sizeof(int32_t);
    int index = 0, from = 0;
    for (ASS_Image *at = image; at; at = at->next) {
        if (at->w <= 0 || at->h <= 0 || !at->bitmap) continue;
        kite_part *part = &self->next_parts[index++];
        part->bitmap = at->bitmap;
        part->width = at->w;
        part->height = at->h;
        part->stride = at->stride;
        part->color = kite_ass_match_color(at->color, header, self->video_matrix, self->video_full);
        int same = kite_ass_find_part(self, part, from);
        if (same >= 0) from = same + 1;
        size_t bytes = kite_region_bytes(at->w, at->h);
        if (bytes == 0) return 0;
        if (same >= 0) bytes = 0;
        if (kite_add_passes_ceiling(pixel_bytes, bytes) ||
            kite_add_passes_ceiling(header_bytes + pixel_bytes, 5u * sizeof(int32_t))) {
            return 0;
        }
        pixel_bytes += bytes;
        header_bytes += 5u * sizeof(int32_t);
    }
    size_t total = header_bytes + pixel_bytes;
    if (total > self->packed_capacity) {
        unsigned char *grown = (unsigned char *) realloc(self->packed, total);
        if (!grown) return 0;
        self->packed = grown;
        self->packed_capacity = total;
    }
    unsigned char *packed = self->packed;
    kite_ass_put_int(packed, count);
    size_t header_at = sizeof(int32_t);
    size_t pixel_at = header_bytes;
    index = 0;
    from = 0;
    for (ASS_Image *at = image; at; at = at->next) {
        if (at->w <= 0 || at->h <= 0 || !at->bitmap) continue;
        const kite_part *part = &self->next_parts[index++];
        int same = kite_ass_find_part(self, part, from);
        if (same >= 0) from = same + 1;

        kite_ass_put_int(packed + header_at, at->dst_x);    header_at += sizeof(int32_t);
        kite_ass_put_int(packed + header_at, at->dst_y);    header_at += sizeof(int32_t);
        kite_ass_put_int(packed + header_at, part->width);  header_at += sizeof(int32_t);
        kite_ass_put_int(packed + header_at, part->height); header_at += sizeof(int32_t);
        /* In size_t: the counting pass proved this fits an int32, and int arithmetic on the way
         * there would be signed overflow. */
        kite_ass_put_int(packed + header_at, same >= 0
                         ? -(int32_t) same - 1
                         : (int32_t) ((size_t) part->width * (size_t) part->height * 4u));
        header_at += sizeof(int32_t);
        if (same >= 0) continue;

        /* An image has one colour, so its 256 coverages have 256 pixels. Dividing for each pixel
         * took five times as long (#1378). */
        unsigned char table[256][4];
        int red = (int) ((part->color >> 24) & 0xFF);
        int green = (int) ((part->color >> 16) & 0xFF);
        int blue = (int) ((part->color >> 8) & 0xFF);
        int opacity = 255 - (int) (part->color & 0xFF);
        for (int coverage = 0; coverage < 256; coverage++) {
            int alpha = (coverage * opacity) / 255;
            table[coverage][0] = (unsigned char) ((red * alpha) / 255);
            table[coverage][1] = (unsigned char) ((green * alpha) / 255);
            table[coverage][2] = (unsigned char) ((blue * alpha) / 255);
            table[coverage][3] = (unsigned char) alpha;
        }
        for (int row = 0; row < part->height; row++) {
            const unsigned char *source = part->bitmap + (size_t) row * (size_t) part->stride;
            for (int column = 0; column < part->width; column++) {
                memcpy(packed + pixel_at, table[source[column]], 4);
                pixel_at += 4;
            }
        }
    }
    kite_part *old = self->parts;
    self->parts = self->next_parts;
    self->next_parts = old;
    self->part_count = count;
    self->packed_size = total;
    return 1;
}

/*
 * Renders at now_ms. Answers 1 with the packed buffer when the picture changed (an empty picture
 * is a changed picture with zero regions), 0 when it is what it was, -1 when the packed buffer
 * could not be built. With no track open the answer is an empty picture once, then unchanged.
 */
static inline int kite_ass_render(kite_ass *self, long long now_ms,
                                  const unsigned char **out, int *out_size) {
    if (!self || !out || !out_size) return -1;
    if (self->fonts_dirty) kite_ass_apply_fonts(self);
    ASS_Image *image = NULL;
    int change = 0;
    if (self->track && self->frame_w > 0 && self->frame_h > 0) {
        image = ass_render_frame(self->renderer, self->track, now_ms, &change);
    }
    /* An empty picture after a full one, or the reverse, is a change whatever libass says: see
     * last_regions. Two empty pictures in a row are not. */
    if (image == NULL && self->last_regions > 0) change = 2;
    if (image != NULL && self->last_regions == 0 && self->has_rendered) change = 2;
    if (image == NULL && self->has_rendered && self->last_regions == 0 && !self->force_next) return 0;
    if (self->has_rendered && !self->force_next && change == 0) return 0;
    if (!kite_ass_pack(self, image)) return -1;
    self->has_rendered = 1;
    self->force_next = 0;
    {
        int32_t regions;
        memcpy(&regions, self->packed, sizeof(regions));
        self->last_regions = regions;
    }
    *out = self->packed;
    *out_size = (int) self->packed_size;
    return 1;
}

#endif /* KITE_ASS_H */
