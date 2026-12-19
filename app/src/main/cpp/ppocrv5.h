#ifndef CLIPTRANSLATE_PPOCRV5_H
#define CLIPTRANSLATE_PPOCRV5_H

#include <cstdint>
#include <string>
#include <vector>

#include <android/asset_manager.h>
#include <net.h>

struct OcrTextLine {
    /** 4 corners in original image coords: TL(0,1), TR(2,3), BR(4,5), BL(6,7). */
    float q[8] = {0.f};
    /** Tilt angle in degrees (deviation from horizontal, or from vertical when orientation == 1). */
    float angle_deg = 0.f;
    /** 0 = horizontal, 1 = vertical. */
    int orientation = 0;
    /** Detection box mean confidence score in [0, 1]. */
    float score = 0.f;
    /** UTF-8 recognized text. */
    std::string text;
};

class PPOCRv5 {
public:
    PPOCRv5() = default;
    ~PPOCRv5() = default;

    bool load(
            AAssetManager * mgr,
            const char * det_param,
            const char * det_bin,
            const char * rec_param,
            const char * rec_bin,
            const char * keys_asset,
            bool det_fp16 = true,
            bool rec_fp16 = true);

    void clear();

    std::vector<OcrTextLine> detect_and_recognize(
            const uint8_t * rgb,
            int img_w,
            int img_h,
            int target_size = 960);

private:
    void recognize_one(const uint8_t * rgb, int img_w, int img_h, OcrTextLine & line, const float raw_q[8]);

    ncnn::Net det_net_;
    ncnn::Net rec_net_;
    int det_in_idx_ = -1;
    int det_out_idx_ = -1;
    int rec_in_idx_ = -1;
    int rec_out_idx_ = -1;
    /** Non-empty when using an external multilingual dict asset (line 0 is CTC blank). */
    std::vector<std::string> custom_dict_;
};

#endif  // CLIPTRANSLATE_PPOCRV5_H
