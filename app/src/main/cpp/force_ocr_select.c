#include <math.h>
#include <stddef.h>
#include <stdlib.h>

// Rank tight detector boxes before paying for PP-OCR recognition, with smaller
// boxes winning ties. Bounds are [left, top, right, bottom] in bitmap pixels.
int taplus_rank_text_boxes(const int *rects, int count, float x, float y,
                           float reach, int *indices, int capacity) {
    enum { MAX_BOXES = 200 };
    if (!rects || !indices || count <= 0 || capacity <= 0 || count > MAX_BOXES ||
        !isfinite(x) || !isfinite(y) || !isfinite(reach) || reach < 0.0f) return 0;

    float scores[MAX_BOXES];
    long long areas[MAX_BOXES];
    int used = 0;
    const int limit = count < capacity ? count : capacity;
    for (int i = 0; i < count; ++i) {
        const int *r = rects + i * 4;
        if (r[0] >= r[2] || r[1] >= r[3]) continue;
        const float dx = fmaxf(fmaxf(r[0] - x, 0.0f), x - r[2]);
        const float dy = fmaxf(fmaxf(r[1] - y, 0.0f), y - r[3]);
        const float score = dx * dx + dy * dy;
        if (score > reach * reach) continue;
        const long long area = (long long)(r[2] - r[0]) * (r[3] - r[1]);
        int at = used;
        while (at > 0 && (score < scores[at - 1] ||
               (score == scores[at - 1] && area < areas[at - 1]))) {
            if (at < limit) {
                scores[at] = scores[at - 1];
                areas[at] = areas[at - 1];
                indices[at] = indices[at - 1];
            }
            --at;
        }
        if (at < limit) {
            scores[at] = score;
            areas[at] = area;
            indices[at] = i;
            if (used < limit) ++used;
        }
    }
    return used;
}

static int luminance(const unsigned char *p) {
    return (77 * p[0] + 150 * p[1] + 29 * p[2]) >> 8;
}

// Trim the OCR box, allowing strokes cut by a DB component to continue up to
// the first blank row/column. Never search across a gap for more text.
static int ink_span(const int *support, int size, int *start, int *end) {
    const int original = *end - *start;
    while (*start < *end && support[*start] < 2) ++*start;
    while (*end > *start && support[*end - 1] < 2) --*end;
    if (*end - *start < 3 || (*end - *start) * 2 < original) return 0;
    while (*start > 0 && support[*start - 1] >= 2) --*start;
    while (*end < size && support[*end] >= 2) ++*end;
    if (*start > 0) --*start;
    if (*end < size) ++*end;
    return 1;
}

// Inspect only the selected line in the locked RGBA_8888 screenshot. Estimate
// background luminance on its perimeter, falling back to OCR on noisy images.
int taplus_tighten_text_rect(const unsigned char *pixels, int width, int height, int stride,
                             int left, int top, int right, int bottom, int *result) {
    if (!pixels || !result || left < 0 || top < 0 || right > width || bottom > height ||
        left >= right || top >= bottom || stride < width * 4) return 0;
    const int shortSide = right - left < bottom - top ? right - left : bottom - top;
    if (shortSide < 4) return 0;
    const int pad = shortSide / 3 < 12 ? shortSide / 3 : 12;
    const int x0 = left > pad ? left - pad : 0;
    const int y0 = top > pad ? top - pad : 0;
    const int x1 = right + pad < width ? right + pad : width;
    const int y1 = bottom + pad < height ? bottom + pad : height;
    const int w = x1 - x0, h = y1 - y0;
    int histogram[256] = {0};
    const unsigned char *base = pixels + (size_t)y0 * stride + (size_t)x0 * 4;
    for (int x = 0; x < w; ++x) {
        ++histogram[luminance(base + x * 4)];
        ++histogram[luminance(base + (size_t)(h - 1) * stride + x * 4)];
    }
    for (int y = 1; y < h - 1; ++y) {
        const unsigned char *row = base + (size_t)y * stride;
        ++histogram[luminance(row)];
        ++histogram[luminance(row + (w - 1) * 4)];
    }
    const int half = w + h - 2;
    int background = 0, samples = 0;
    while (background < 255 && (samples += histogram[background]) < half) ++background;
    int consistent = 0;
    for (int i = 0; i < 256; ++i) if (abs(i - background) <= 20) consistent += histogram[i];
    if (consistent < half) return 0;

    int *rows = calloc((size_t)h + w, sizeof(int));
    if (!rows) return 0;
    int *cols = rows + h;
    for (int y = 0; y < h; ++y) {
        const unsigned char *row = base + (size_t)y * stride;
        for (int x = 0; x < w; ++x) {
            if (abs(luminance(row + x * 4) - background) < 40) continue;
            if (x + x0 >= left && x + x0 < right) ++rows[y];
            if (y + y0 >= top && y + y0 < bottom) ++cols[x];
        }
    }
    int l = left - x0, t = top - y0, r = right - x0, b = bottom - y0;
    const int ok = ink_span(cols, w, &l, &r) && ink_span(rows, h, &t, &b);
    free(rows);
    if (!ok) return 0;
    result[0] = x0 + l;
    result[1] = y0 + t;
    result[2] = x0 + r;
    result[3] = y0 + b;
    return 1;
}
