// PP-OCRv5 text detection and recognition on ncnn, without OpenCV.
//
// The tensor layout, thresholds and CTC rules follow the reference implementation in
// ncnn-android-ppocrv5; only the image work is done here so the module needs no
// OpenCV. Boxes are axis-aligned: the host picks screen regions, which are never
// skewed, so an oriented crop buys nothing and costs a warp per line.

#include <android/bitmap.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "cpu.h"
#include "net.h"

#include "ppocrv5_dict.h"

namespace {

constexpr int kTargetSize = 640;
constexpr int kTargetStride = 32;
constexpr int kRecHeight = 48;
constexpr float kThreshold = 0.3f;
constexpr float kBoxThresh = 0.6f;
constexpr float kEnlargeRatio = 1.95f;

struct Image {
    int width = 0;
    int height = 0;
    std::vector<unsigned char> rgb;

    unsigned char at(int x, int y, int channel) const {
        const int cx = std::max(0, std::min(width - 1, x));
        const int cy = std::max(0, std::min(height - 1, y));
        return rgb[(static_cast<size_t>(cy) * width + cx) * 3 + channel];
    }
};

// Reads an ARGB or RGB bitmap into packed RGB and unpremultiplies alpha.
bool readBitmap(JNIEnv *env, jobject bitmap, Image &out) {
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return false;
    }
    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
    const unsigned char *src = static_cast<const unsigned char *>(pixels);
    out.width = static_cast<int>(info.width);
    out.height = static_cast<int>(info.height);
    out.rgb.assign(static_cast<size_t>(out.width) * out.height * 3, 0);
    for (int y = 0; y < out.height; ++y) {
        for (int x = 0; x < out.width; ++x) {
            const unsigned char *p = src + static_cast<size_t>(y) * info.stride + static_cast<size_t>(x) * 4;
            const float alpha = p[3] / 255.0f;
            const float scale = alpha > 0.004f ? 255.0f / alpha : 1.0f;
            out.rgb[(static_cast<size_t>(y) * out.width + x) * 3 + 0] =
                static_cast<unsigned char>(std::min(255.0f, p[2] * scale));
            out.rgb[(static_cast<size_t>(y) * out.width + x) * 3 + 1] =
                static_cast<unsigned char>(std::min(255.0f, p[1] * scale));
            out.rgb[(static_cast<size_t>(y) * out.width + x) * 3 + 2] =
                static_cast<unsigned char>(std::min(255.0f, p[0] * scale));
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return out.width > 0 && out.height > 0;
}

// Bilinear resize into the detector's padded input, in BGR order as the model expects.
ncnn::Mat detectorInput(const Image &image, int &width, int &height, int &padX, int &padY, float &scale) {
    int w = image.width;
    int h = image.height;
    scale = 1.f;
    if (std::max(w, h) > kTargetSize) {
        scale = kTargetSize / static_cast<float>(std::max(w, h));
        w = std::max(1, static_cast<int>(w * scale));
        h = std::max(1, static_cast<int>(h * scale));
    }
    width = w;
    height = h;
    padX = (w + kTargetStride - 1) / kTargetStride * kTargetStride - w;
    padY = (h + kTargetStride - 1) / kTargetStride * kTargetStride - h;
    const int outW = w + padX;
    const int outH = h + padY;

    std::vector<float> pixels(static_cast<size_t>(outW) * outH * 3, 114.f);
    const float scaleX = static_cast<float>(image.width) / w;
    const float scaleY = static_cast<float>(image.height) / h;
    for (int y = 0; y < h; ++y) {
        const float fy = (y + 0.5f) * scaleY - 0.5f;
        const int y0 = std::max(0, std::min(image.height - 1, static_cast<int>(std::floor(fy))));
        const int y1 = std::max(0, std::min(image.height - 1, y0 + 1));
        const float wy = fy - y0;
        for (int x = 0; x < w; ++x) {
            const float fx = (x + 0.5f) * scaleX - 0.5f;
            const int x0 = std::max(0, std::min(image.width - 1, static_cast<int>(std::floor(fx))));
            const int x1 = std::max(0, std::min(image.width - 1, x0 + 1));
            const float wx = fx - x0;
            for (int c = 0; c < 3; ++c) {
                const int channel = 2 - c; // BGR
                const float a = image.at(x0, y0, channel);
                const float b = image.at(x1, y0, channel);
                const float d = image.at(x0, y1, channel);
                const float e = image.at(x1, y1, channel);
                pixels[(static_cast<size_t>(y) * outW + (x + padX / 2)) * 3 + c] =
                    a + (b - a) * wx + ((d + (e - d) * wx) - (a + (b - a) * wx)) * wy;
            }
        }
    }

    ncnn::Mat in(outW, outH, 3);
    for (int c = 0; c < 3; ++c) {
        float *plane = in.channel(c);
        for (size_t i = 0; i < pixels.size() / 3; ++i) plane[i] = pixels[i * 3 + c];
    }
    const float mean[3] = {0.485f * 255.f, 0.456f * 255.f, 0.406f * 255.f};
    const float norm[3] = {1 / 0.229f / 255.f, 1 / 0.224f / 255.f, 1 / 0.225f / 255.f};
    in.substract_mean_normalize(mean, norm);
    return in;
}

struct Box {
    float left = 0;
    float top = 0;
    float right = 0;
    float bottom = 0;
    float score = 0.f;
};

// One flood fill per candidate region; the mean probability inside is the box score.
std::vector<Box> detectBoxes(const ncnn::Mat &prob, float scale, int limit) {
    const int h = prob.h;
    const int w = prob.w;
    std::vector<unsigned char> mask(static_cast<size_t>(h) * w, 0);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            mask[static_cast<size_t>(y) * w + x] = prob[x + y * w] > kThreshold ? 1 : 0;
        }
    }
    const float minSize = 3 * scale;
    std::vector<Box> boxes;
    std::vector<int> stack;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t at = static_cast<size_t>(y) * w + x;
            if (!mask[at]) continue;
            stack.clear();
            stack.push_back(static_cast<int>(at));
            mask[at] = 0;
            float minX = x, maxX = x, minY = y, maxY = y, sum = 0.f;
            int count = 0;
            while (!stack.empty()) {
                const int current = stack.back();
                stack.pop_back();
                const int cx = current % w;
                const int cy = current / w;
                minX = std::min(minX, static_cast<float>(cx));
                maxX = std::max(maxX, static_cast<float>(cx));
                minY = std::min(minY, static_cast<float>(cy));
                maxY = std::max(maxY, static_cast<float>(cy));
                sum += prob[current];
                ++count;
                for (int dy = -1; dy <= 1; ++dy) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int nx = cx + dx;
                        const int ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                        const size_t next = static_cast<size_t>(ny) * w + nx;
                        if (!mask[next]) continue;
                        mask[next] = 0;
                        stack.push_back(static_cast<int>(next));
                    }
                }
            }
            const float boxWidth = maxX - minX + 1;
            const float boxHeight = maxY - minY + 1;
            // Skip specks, slivers and anything too long to be one line.
            if (count < 12) continue;
            if (boxWidth < minSize || boxHeight < minSize) continue;
            if (boxWidth / boxHeight > 60 || boxHeight / boxWidth > 60) continue;
            const float score = sum / count;
            if (score < kBoxThresh) continue;
            // Grow the box the way the reference does, then map back to image pixels.
            const float grow = boxWidth * (kEnlargeRatio - 1) * 0.5f;
            boxes.push_back({(minX - grow) / scale, (minY - grow) / scale,
                             (maxX + 1 + grow) / scale, (maxY + 1 + grow) / scale, score});
        }
    }
    if (static_cast<int>(boxes.size()) > limit) boxes.resize(limit);
    return boxes;
}

// Rows top to bottom, left to right inside a row; this is the order the sheet shows.
std::vector<Box> readingOrder(std::vector<Box> boxes) {
    std::sort(boxes.begin(), boxes.end(), [](const Box &a, const Box &b) { return a.top < b.top; });
    std::vector<Box> ordered;
    std::vector<Box> row;
    for (const Box &box : boxes) {
        const float height = box.bottom - box.top;
        if (!row.empty() && std::abs(box.top - row.front().top) > height * 0.6f) {
            std::sort(row.begin(), row.end(), [](const Box &a, const Box &b) { return a.left < b.left; });
            ordered.insert(ordered.end(), row.begin(), row.end());
            row.clear();
        }
        row.push_back(box);
    }
    std::sort(row.begin(), row.end(), [](const Box &a, const Box &b) { return a.left < b.left; });
    ordered.insert(ordered.end(), row.begin(), row.end());
    return ordered;
}

std::string decode(const ncnn::Mat &out) {
    std::string text;
    int last = 0;
    for (int i = 0; i < out.h; ++i) {
        const float *row = out.row(i);
        int index = 0;
        float best = -9999.f;
        for (int j = 0; j < out.w; ++j) {
            if (row[j] > best) {
                best = row[j];
                index = j;
            }
        }
        // CTC merges a repeat of the previous token and drops blank.
        if (index == last || index <= 0) {
            last = index;
            continue;
        }
        last = index;
        const int id = index - 1;
        if (id < 0 || id >= character_dict_size) continue;
        text.append(character_dict[id]);
    }
    return text;
}

bool recognize(const Image &image, ncnn::Net &net, const Box &box, std::string &text) {
    const int left = std::max(0, static_cast<int>(std::floor(box.left)));
    const int top = std::max(0, static_cast<int>(std::floor(box.top)));
    const int right = std::min(image.width, static_cast<int>(std::ceil(box.right)));
    const int bottom = std::min(image.height, static_cast<int>(std::ceil(box.bottom)));
    const int width = right - left;
    const int height = bottom - top;
    if (width < 4 || height < 4) return false;

    const int recWidth = std::max(1, std::min(2048, width * kRecHeight / height));
    const float scaleX = static_cast<float>(width) / recWidth;
    const float scaleY = static_cast<float>(height) / kRecHeight;

    std::vector<float> pixels(static_cast<size_t>(recWidth) * kRecHeight * 3);
    for (int y = 0; y < kRecHeight; ++y) {
        const float fy = (y + 0.5f) * scaleY - 0.5f;
        const int y0 = std::max(0, std::min(height - 1, static_cast<int>(std::floor(fy))));
        const int y1 = std::max(0, std::min(height - 1, y0 + 1));
        const float wy = fy - y0;
        for (int x = 0; x < recWidth; ++x) {
            const float fx = (x + 0.5f) * scaleX - 0.5f;
            const int x0 = std::max(0, std::min(width - 1, static_cast<int>(std::floor(fx))));
            const int x1 = std::max(0, std::min(width - 1, x0 + 1));
            const float wx = fx - x0;
            for (int c = 0; c < 3; ++c) {
                const int channel = 2 - c; // BGR
                const float a = image.at(left + x0, top + y0, channel);
                const float b = image.at(left + x1, top + y0, channel);
                const float d = image.at(left + x0, top + y1, channel);
                const float e = image.at(left + x1, top + y1, channel);
                pixels[(static_cast<size_t>(y) * recWidth + x) * 3 + c] =
                    a + (b - a) * wx + ((d + (e - d) * wx) - (a + (b - a) * wx)) * wy;
            }
        }
    }

    ncnn::Mat in(kRecHeight, recWidth, 3);
    for (int c = 0; c < 3; ++c) {
        float *plane = in.channel(c);
        for (size_t i = 0; i < pixels.size() / 3; ++i) plane[i] = pixels[i * 3 + c];
    }
    const float mean[3] = {127.5f, 127.5f, 127.5f};
    const float norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
    in.substract_mean_normalize(mean, norm);

    ncnn::Extractor ex = net.create_extractor();
    if (ex.input("in0", in) != 0) return false;
    ncnn::Mat out;
    if (ex.extract("out0", out) != 0) return false;
    text = decode(out);
    return true;
}

struct Engine {
    ncnn::Net det;
    ncnn::Net rec;
    int targetSize = 0;
    bool ready = false;
};

Engine &engine() {
    static Engine value;
    return value;
}
std::mutex &engineMutex() {
    static std::mutex value;
    return value;
}

// Loads from the model directory in place (ncnn::Net is not movable). The caller holds
// engineMutex() for the whole recognize pass, so no other thread can clear/reload the
// nets while an extractor is running.
bool ensureLoaded(const char *dir, int targetSize) {
    Engine &value = engine();
    if (value.ready && value.targetSize == targetSize) return true;
    const std::string base = dir ? dir : "";
    value.det.clear();
    value.rec.clear();
    value.ready = false;
    if (value.det.load_param((base + "/det.param").c_str()) != 0) return false;
    if (value.det.load_model((base + "/det.bin").c_str()) != 0) return false;
    if (value.rec.load_param((base + "/rec.param").c_str()) != 0) return false;
    if (value.rec.load_model((base + "/rec.bin").c_str()) != 0) return false;
    value.targetSize = targetSize;
    value.ready = true;
    return true;
}

} // namespace

extern "C" {

// Returns the recognized lines, most recent first failure logged by the caller.
jobjectArray Java_com_taplus_enhance_ocr_PPOcrEngine_nativeRecognize(
    JNIEnv *env, jobject, jobject bitmap, jstring dir, jint targetSize, jstring separator) {
    if (bitmap == NULL || dir == NULL) return NULL;
    const int size = targetSize > 0 ? std::min(2048, targetSize) : kTargetSize;
    Image image;
    if (!readBitmap(env, bitmap, image)) return NULL;
    // Serialize the whole pass: det/rec nets are shared singletons and must not be
    // cleared or extracted concurrently by overlapping picks.
    std::lock_guard<std::mutex> lock(engineMutex());
    const char *rawDir = env->GetStringUTFChars(dir, NULL);
    const bool loaded = ensureLoaded(rawDir, size);
    env->ReleaseStringUTFChars(dir, rawDir);
    if (!loaded) return NULL;

    Engine &value = engine();
    int width = 0, height = 0, padX = 0, padY = 0;
    float scale = 1.f;
    ncnn::Mat input = detectorInput(image, width, height, padX, padY, scale);

    ncnn::Mat probability;
    {
        ncnn::Extractor ex = value.det.create_extractor();
        if (ex.input("in0", input) != 0) return NULL;
        if (ex.extract("out0", probability) != 0) return NULL;
    }
    // The detector emits 0..255 gray; undo the scaling the reference applies.
    ncnn::Mat prob = probability;
    const float denorm[1] = {255.f};
    prob.substract_mean_normalize(NULL, denorm);

    const std::vector<Box> boxes = readingOrder(detectBoxes(prob, scale, 200));
    const char *rawSeparator = env->GetStringUTFChars(separator, NULL);
    const std::string separatorText = rawSeparator ? rawSeparator : "\n";
    env->ReleaseStringUTFChars(separator, rawSeparator);

    std::vector<jstring> lines;
    std::string joined;
    for (const Box &box : boxes) {
        std::string text;
        if (!recognize(image, value.rec, box, text)) continue;
        if (text.empty()) continue;
        lines.push_back(env->NewStringUTF(text.c_str()));
        if (!joined.empty()) joined += separatorText;
        joined += text;
    }
    if (lines.empty()) {
        jclass stringClass = env->FindClass("java/lang/String");
        if (stringClass == NULL) return NULL;
        jobjectArray empty = env->NewObjectArray(0, stringClass, NULL);
        return empty;
    }

    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == NULL) return NULL;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(lines.size()), stringClass, NULL);
    if (result == NULL) return NULL;
    for (size_t i = 0; i < lines.size(); ++i) {
        env->SetObjectArrayElement(result, static_cast<jsize>(i), lines[i]);
    }
    return result;
}

} // extern "C"