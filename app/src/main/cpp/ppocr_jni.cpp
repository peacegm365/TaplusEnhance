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


};

// Android RGBA_8888 stores bytes in R, G, B, A order.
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
            const int background = 255 - p[3];
            const size_t dst = (static_cast<size_t>(y) * out.width + x) * 3;
            for (int c = 0; c < 3; ++c)
                out.rgb[dst + c] = static_cast<unsigned char>(std::min(255, p[c] + background));
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return out.width > 0 && out.height > 0;
}

// Bilinear resize into the detector's padded input, in BGR order as the model expects.
ncnn::Mat detectorInput(const Image &image, int targetSize, int &width, int &height, int &padX, int &padY) {
    const float scale = std::min(1.f, targetSize / static_cast<float>(std::max(image.width, image.height)));
    width = std::max(1, static_cast<int>(image.width * scale));
    height = std::max(1, static_cast<int>(image.height * scale));
    const int wpad = (kTargetStride - width % kTargetStride) % kTargetStride;
    const int hpad = (kTargetStride - height % kTargetStride) % kTargetStride;
    padX = wpad / 2;
    padY = hpad / 2;
    const ncnn::Mat resized = ncnn::Mat::from_pixels_resize(image.rgb.data(), ncnn::Mat::PIXEL_RGB2BGR,
                                                           image.width, image.height, width, height);
    ncnn::Mat in;
    ncnn::copy_make_border(resized, in, padY, hpad - padY, padX, wpad - padX, ncnn::BORDER_CONSTANT, 114.f);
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
std::vector<Box> detectBoxes(const ncnn::Mat &prob, const Image &image, int width, int height, int padX, int padY, int limit) {
    const int h = prob.h;
    const int w = prob.w;
    std::vector<unsigned char> mask(static_cast<size_t>(h) * w, 0);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            mask[static_cast<size_t>(y) * w + x] = prob[x + y * w] > kThreshold ? 1 : 0;
        }
    }
    const float toImageX = static_cast<float>(image.width) / width;
    const float toImageY = static_cast<float>(image.height) / height;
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
            if (boxWidth * toImageX < 3 || boxHeight * toImageY < 3) continue;
            if (boxWidth / boxHeight > 60 || boxHeight / boxWidth > 60) continue;
            const float score = sum / count;
            if (score < kBoxThresh) continue;
            // Grow the box the way the reference does, then map back to image pixels.
            const float grow = std::min(boxWidth, boxHeight) * (kEnlargeRatio - 1) * 0.5f;
            boxes.push_back({(minX - grow - padX) * toImageX, (minY - grow - padY) * toImageY,
                             (maxX + 1 + grow - padX) * toImageX, (maxY + 1 + grow - padY) * toImageY, score});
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
        if (id == character_dict_size) text.push_back(' ');
        else if (id >= 0 && id < character_dict_size) text.append(character_dict[id]);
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
    const auto *roi = image.rgb.data() + (static_cast<size_t>(top) * image.width + left) * 3;
    ncnn::Mat in = ncnn::Mat::from_pixels_resize(roi, ncnn::Mat::PIXEL_RGB2BGR,
                                                width, height, image.width * 3, recWidth, kRecHeight);
    const float mean[3] = {127.5f, 127.5f, 127.5f};
    const float norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
    in.substract_mean_normalize(mean, norm);

    ncnn::Extractor ex = net.create_extractor();
    if (ex.input("in0", in) != 0) return false;
    ncnn::Mat out;
    if (ex.extract("out0", out) != 0 || out.dims != 2 || out.w < character_dict_size + 1) return false;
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
    JNIEnv *env, jobject, jobject bitmap, jstring dir, jint targetSize, jintArray bounds) {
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
    ncnn::Mat input = detectorInput(image, size, width, height, padX, padY);

    ncnn::Mat probability;
    {
        ncnn::Extractor ex = value.det.create_extractor();
        if (ex.input("in0", input) != 0) return NULL;
        if (ex.extract("out0", probability) != 0) return NULL;
    }
    // out0 is already a probability map. The reference only scales it for 8-bit conversion.
    const std::vector<Box> boxes = readingOrder(detectBoxes(probability, image, width, height, padX, padY, 200));
    std::vector<jstring> lines;
    std::vector<jint> rectangles;
    for (const Box &box : boxes) {
        std::string text;
        if (!recognize(image, value.rec, box, text) || text.empty()) continue;
        lines.push_back(env->NewStringUTF(text.c_str()));
        if (bounds != nullptr) {
            rectangles.insert(rectangles.end(), {
                std::max(0, std::min(static_cast<jint>(std::floor(box.left)), image.width)),
                std::max(0, std::min(static_cast<jint>(std::floor(box.top)), image.height)),
                std::max(0, std::min(static_cast<jint>(std::ceil(box.right)), image.width)),
                std::max(0, std::min(static_cast<jint>(std::ceil(box.bottom)), image.height)),
            });
        }
    }
    if (!rectangles.empty()) {
        const auto count = static_cast<jsize>(rectangles.size());
        if (env->GetArrayLength(bounds) < count) return nullptr;
        env->SetIntArrayRegion(bounds, 0, count, rectangles.data());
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