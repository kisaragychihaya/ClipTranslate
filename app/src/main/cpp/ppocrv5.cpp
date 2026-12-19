#include "ppocrv5.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>
#include <queue>
#include <utility>
#include <vector>

#include <cpu.h>
#include <mat.h>

#include "ppocrv5_dict.h"

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kDetProbThresh = 0.3f;
constexpr float kDetBoxThresh = 0.6f;
constexpr float kDetEnlargeRatio = 1.95f;
constexpr float kVerticalAspectThresh = 2.7f;
constexpr float kVerticalAngleThreshDeg = 60.0f;
constexpr int kMaxCandidates = 1000;
constexpr int kMinComponentPixels = 4;
constexpr int kTargetStride = 32;
constexpr int kRecHeight = 48;
constexpr int kRecMinWidth = 8;
constexpr int kRecMaxWidth = 2048;

struct Pt2f {
    float x = 0.f;
    float y = 0.f;
};

struct Pt2i {
    int x = 0;
    int y = 0;
};

struct DetCandidate {
    float raw_q[8] = {0.f};
    OcrTextLine line;
};

inline float cross2(const Pt2f & o, const Pt2f & a, const Pt2f & b) {
    return (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x);
}

inline int clamp_int(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float clamp_float(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

/** Andrew's monotone chain 2D convex hull (CCW, without duplicate endpoint). */
std::vector<Pt2f> convex_hull(std::vector<Pt2i> & boundary) {
    std::vector<Pt2f> hull;
    if (boundary.empty()) return hull;

    std::sort(boundary.begin(), boundary.end(), [](const Pt2i & a, const Pt2i & b) {
        return a.x < b.x || (a.x == b.x && a.y < b.y);
    });
    boundary.erase(std::unique(boundary.begin(), boundary.end(), [](const Pt2i & a, const Pt2i & b) {
        return a.x == b.x && a.y == b.y;
    }), boundary.end());

    const size_t n = boundary.size();
    if (n <= 2) {
        for (const auto & p : boundary) {
            hull.push_back({static_cast<float>(p.x), static_cast<float>(p.y)});
        }
        return hull;
    }

    std::vector<Pt2f> lower;
    lower.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        const Pt2f p{static_cast<float>(boundary[i].x), static_cast<float>(boundary[i].y)};
        while (lower.size() >= 2 && cross2(lower[lower.size() - 2], lower.back(), p) <= 0.f) {
            lower.pop_back();
        }
        lower.push_back(p);
    }

    std::vector<Pt2f> upper;
    upper.reserve(n);
    for (size_t i = n; i-- > 0;) {
        const Pt2f p{static_cast<float>(boundary[i].x), static_cast<float>(boundary[i].y)};
        while (upper.size() >= 2 && cross2(upper[upper.size() - 2], upper.back(), p) <= 0.f) {
            upper.pop_back();
        }
        upper.push_back(p);
    }

    lower.pop_back();
    upper.pop_back();
    hull.reserve(lower.size() + upper.size());
    hull.insert(hull.end(), lower.begin(), lower.end());
    hull.insert(hull.end(), upper.begin(), upper.end());
    return hull;
}

struct MinRect {
    Pt2f center;
    Pt2f axis_u;
    Pt2f axis_v;
    float len_u = 0.f;
    float len_v = 0.f;
};

/** Exact minimum-area enclosing rectangle from convex hull edges (O(H^2)). */
MinRect min_area_rect(const std::vector<Pt2f> & hull) {
    MinRect best;
    const size_t h = hull.size();
    if (h == 0) return best;

    if (h == 1) {
        best.center = hull[0];
        best.axis_u = {1.f, 0.f};
        best.axis_v = {0.f, 1.f};
        best.len_u = 1.f;
        best.len_v = 1.f;
        return best;
    }

    if (h == 2) {
        const float dx = hull[1].x - hull[0].x;
        const float dy = hull[1].y - hull[0].y;
        const float len = std::hypot(dx, dy);
        if (len < 1e-5f) {
            best.center = hull[0];
            best.axis_u = {1.f, 0.f};
            best.axis_v = {0.f, 1.f};
            best.len_u = 1.f;
            best.len_v = 1.f;
            return best;
        }
        best.axis_u = {dx / len, dy / len};
        best.axis_v = {-best.axis_u.y, best.axis_u.x};
        best.center = {(hull[0].x + hull[1].x) * 0.5f, (hull[0].y + hull[1].y) * 0.5f};
        best.len_u = std::max(1.f, len);
        best.len_v = 1.f;
        return best;
    }

    float best_area = std::numeric_limits<float>::infinity();
    for (size_t i = 0; i < h; ++i) {
        const Pt2f & a = hull[i];
        const Pt2f & b = hull[(i + 1) % h];
        const float dx = b.x - a.x;
        const float dy = b.y - a.y;
        const float edge_len = std::hypot(dx, dy);
        if (edge_len < 1e-5f) continue;

        const Pt2f u{dx / edge_len, dy / edge_len};
        const Pt2f v{-u.y, u.x};

        float min_u = std::numeric_limits<float>::infinity();
        float max_u = -std::numeric_limits<float>::infinity();
        float min_v = std::numeric_limits<float>::infinity();
        float max_v = -std::numeric_limits<float>::infinity();

        for (size_t k = 0; k < h; ++k) {
            const float pu = hull[k].x * u.x + hull[k].y * u.y;
            const float pv = hull[k].x * v.x + hull[k].y * v.y;
            if (pu < min_u) min_u = pu;
            if (pu > max_u) max_u = pu;
            if (pv < min_v) min_v = pv;
            if (pv > max_v) max_v = pv;
        }

        const float lu = std::max(1.f, max_u - min_u);
        const float lv = std::max(1.f, max_v - min_v);
        const float area = lu * lv;
        if (area < best_area) {
            best_area = area;
            const float cu = (min_u + max_u) * 0.5f;
            const float cv = (min_v + max_v) * 0.5f;
            best.center = {u.x * cu + v.x * cv, u.y * cu + v.y * cv};
            best.axis_u = u;
            best.axis_v = v;
            best.len_u = lu;
            best.len_v = lv;
        }
    }
    return best;
}

/**
 * Sample a rotated crop from RGB image using bilinear interpolation and BORDER_REPLICATE.
 * p0 -> (0, 0), p1 -> (dst_w, 0), p2 -> (0, dst_h).
 */
void affine_crop_rgb(
        const uint8_t * src,
        int src_w,
        int src_h,
        const Pt2f & p0,
        const Pt2f & p1,
        const Pt2f & p2,
        int dst_w,
        int dst_h,
        std::vector<uint8_t> & dst) {
    dst.resize(static_cast<size_t>(dst_w) * static_cast<size_t>(dst_h) * 3);

    const float inv_w = dst_w > 1 ? 1.f / static_cast<float>(dst_w - 1) : 0.f;
    const float inv_h = dst_h > 1 ? 1.f / static_cast<float>(dst_h - 1) : 0.f;

    const float du_x = (p1.x - p0.x) * inv_w;
    const float du_y = (p1.y - p0.y) * inv_w;
    const float dv_x = (p2.x - p0.x) * inv_h;
    const float dv_y = (p2.y - p0.y) * inv_h;

    const int max_x = src_w - 1;
    const int max_y = src_h - 1;

    for (int y = 0; y < dst_h; ++y) {
        const float row_x = p0.x + dv_x * static_cast<float>(y);
        const float row_y = p0.y + dv_y * static_cast<float>(y);
        uint8_t * out_row = dst.data() + static_cast<size_t>(y) * static_cast<size_t>(dst_w) * 3;

        for (int x = 0; x < dst_w; ++x) {
            const float sx = clamp_float(row_x + du_x * static_cast<float>(x), 0.f, static_cast<float>(max_x));
            const float sy = clamp_float(row_y + du_y * static_cast<float>(x), 0.f, static_cast<float>(max_y));

            const int x0 = static_cast<int>(sx);
            const int y0 = static_cast<int>(sy);
            const int x1 = std::min(x0 + 1, max_x);
            const int y1 = std::min(y0 + 1, max_y);

            const float fx = sx - static_cast<float>(x0);
            const float fy = sy - static_cast<float>(y0);
            const float w00 = (1.f - fx) * (1.f - fy);
            const float w10 = fx * (1.f - fy);
            const float w01 = (1.f - fx) * fy;
            const float w11 = fx * fy;

            const uint8_t * p00 = src + (static_cast<size_t>(y0) * static_cast<size_t>(src_w) + static_cast<size_t>(x0)) * 3;
            const uint8_t * p10 = src + (static_cast<size_t>(y0) * static_cast<size_t>(src_w) + static_cast<size_t>(x1)) * 3;
            const uint8_t * p01 = src + (static_cast<size_t>(y1) * static_cast<size_t>(src_w) + static_cast<size_t>(x0)) * 3;
            const uint8_t * p11 = src + (static_cast<size_t>(y1) * static_cast<size_t>(src_w) + static_cast<size_t>(x1)) * 3;

            uint8_t * out_px = out_row + static_cast<size_t>(x) * 3;
            for (int c = 0; c < 3; ++c) {
                const float val =
                        w00 * static_cast<float>(p00[c]) +
                        w10 * static_cast<float>(p10[c]) +
                        w01 * static_cast<float>(p01[c]) +
                        w11 * static_cast<float>(p11[c]);
                out_px[c] = static_cast<uint8_t>(clamp_int(static_cast<int>(val + 0.5f), 0, 255));
            }
        }
    }
}

bool load_dict_from_asset(
        AAssetManager * mgr,
        const char * asset_path,
        std::vector<std::string> & out) {
    out.clear();
    AAsset * asset = AAssetManager_open(mgr, asset_path, AASSET_MODE_BUFFER);
    if (asset == nullptr) {
        return false;
    }
    const off64_t len = AAsset_getLength64(asset);
    if (len <= 0) {
        AAsset_close(asset);
        return false;
    }
    std::string buf(static_cast<size_t>(len), '\0');
    size_t offset = 0;
    while (offset < static_cast<size_t>(len)) {
        const int n = AAsset_read(asset, buf.data() + offset, static_cast<size_t>(len) - offset);
        if (n <= 0) break;
        offset += static_cast<size_t>(n);
    }
    AAsset_close(asset);
    if (offset == 0) {
        return false;
    }
    buf.resize(offset);

    size_t start = 0;
    while (start < buf.size()) {
        size_t end = buf.find('\n', start);
        if (end == std::string::npos) {
            end = buf.size();
        }
        size_t line_end = end;
        if (line_end > start && buf[line_end - 1] == '\r') {
            --line_end;
        }
        out.emplace_back(buf.data() + start, line_end - start);
        if (end == buf.size()) {
            break;
        }
        start = end + 1;
    }
    return !out.empty();
}

}  // namespace

bool PPOCRv5::load(
        AAssetManager * mgr,
        const char * det_param,
        const char * det_bin,
        const char * rec_param,
        const char * rec_bin,
        const char * keys_asset,
        bool det_fp16,
        bool rec_fp16) {
    if (mgr == nullptr || det_param == nullptr || det_bin == nullptr ||
        rec_param == nullptr || rec_bin == nullptr) {
        return false;
    }

    clear();

    det_net_.opt.num_threads = std::max(1, ncnn::get_big_cpu_count());
    det_net_.opt.use_fp16_packed = det_fp16;
    det_net_.opt.use_fp16_storage = det_fp16;
    det_net_.opt.use_fp16_arithmetic = det_fp16;

    if (det_net_.load_param(mgr, det_param) != 0) {
        clear();
        return false;
    }
    if (det_net_.load_model(mgr, det_bin) != 0) {
        clear();
        return false;
    }

    // Recognition runs 1 thread per line because detect_and_recognize parallelizes across lines.
    rec_net_.opt.num_threads = 1;
    rec_net_.opt.use_fp16_packed = rec_fp16;
    rec_net_.opt.use_fp16_storage = rec_fp16;
    rec_net_.opt.use_fp16_arithmetic = rec_fp16;

    if (rec_net_.load_param(mgr, rec_param) != 0) {
        clear();
        return false;
    }
    if (rec_net_.load_model(mgr, rec_bin) != 0) {
        clear();
        return false;
    }

    // Auto-resolve input/output blob indices so both `in0`/`out0` (default CJK/EN)
    // and `input`/`output` (multilingual packs) work uniformly.
    const auto & det_ins = det_net_.input_indexes();
    const auto & det_outs = det_net_.output_indexes();
    const auto & rec_ins = rec_net_.input_indexes();
    const auto & rec_outs = rec_net_.output_indexes();
    if (det_ins.empty() || det_outs.empty() || rec_ins.empty() || rec_outs.empty()) {
        clear();
        return false;
    }
    det_in_idx_ = det_ins[0];
    det_out_idx_ = det_outs[0];
    rec_in_idx_ = rec_ins[0];
    rec_out_idx_ = rec_outs[0];

    if (keys_asset != nullptr && keys_asset[0] != '\0') {
        if (!load_dict_from_asset(mgr, keys_asset, custom_dict_)) {
            clear();
            return false;
        }
    }

    return true;
}

void PPOCRv5::clear() {
    det_net_.clear();
    rec_net_.clear();
    det_in_idx_ = -1;
    det_out_idx_ = -1;
    rec_in_idx_ = -1;
    rec_out_idx_ = -1;
    custom_dict_.clear();
}

std::vector<OcrTextLine> PPOCRv5::detect_and_recognize(
        const uint8_t * rgb,
        int img_w,
        int img_h,
        int target_size) {
    std::vector<OcrTextLine> results;
    if (rgb == nullptr || img_w <= 0 || img_h <= 0) {
        return results;
    }
    if (target_size < kTargetStride) {
        target_size = 960;
    }

    // --- 1. Preprocess & Detection -----------------------------------------
    int w = img_w;
    int h = img_h;
    float scale = 1.f;
    const int max_dim = std::max(w, h);
    if (max_dim > target_size) {
        scale = static_cast<float>(target_size) / static_cast<float>(max_dim);
        w = std::max(1, static_cast<int>(static_cast<float>(img_w) * scale));
        h = std::max(1, static_cast<int>(static_cast<float>(img_h) * scale));
    }

    ncnn::Mat in = ncnn::Mat::from_pixels_resize(rgb, ncnn::Mat::PIXEL_RGB2BGR, img_w, img_h, w, h);

    const int wpad = (w + kTargetStride - 1) / kTargetStride * kTargetStride - w;
    const int hpad = (h + kTargetStride - 1) / kTargetStride * kTargetStride - h;
    const int pad_top = hpad / 2;
    const int pad_bottom = hpad - pad_top;
    const int pad_left = wpad / 2;
    const int pad_right = wpad - pad_left;

    ncnn::Mat in_pad;
    ncnn::copy_make_border(in, in_pad, pad_top, pad_bottom, pad_left, pad_right, ncnn::BORDER_CONSTANT, 114.f);

    const float det_mean[3] = {0.485f * 255.f, 0.456f * 255.f, 0.406f * 255.f};
    const float det_norm[3] = {1.f / 0.229f / 255.f, 1.f / 0.224f / 255.f, 1.f / 0.225f / 255.f};
    in_pad.substract_mean_normalize(det_mean, det_norm);

    ncnn::Mat out;
    {
        ncnn::Extractor ex = det_net_.create_extractor();
        if (ex.input(det_in_idx_, in_pad) != 0 || ex.extract(det_out_idx_, out) != 0) {
            return results;
        }
    }

    const int out_w = out.w;
    const int out_h = out.h;
    if (out_w <= 0 || out_h <= 0) {
        return results;
    }

    const float map_to_pad_x = static_cast<float>(in_pad.w) / static_cast<float>(out_w);
    const float map_to_pad_y = static_cast<float>(in_pad.h) / static_cast<float>(out_h);
    const float inv_scale_x = static_cast<float>(img_w) / static_cast<float>(w);
    const float inv_scale_y = static_cast<float>(img_h) / static_cast<float>(h);

    const float * prob_map = out.channel(0);
    const float min_side_thresh = 3.0f * scale;

    // --- 2. Connected Components + Min-Area Rect (zero OpenCV) -------------
    std::vector<uint8_t> visited(static_cast<size_t>(out_w) * static_cast<size_t>(out_h), 0);
    std::queue<Pt2i> bfs;
    std::vector<Pt2i> boundary;
    std::vector<DetCandidate> candidates;

    static const int dx8[8] = {-1, 0, 1, -1, 1, -1, 0, 1};
    static const int dy8[8] = {-1, -1, -1, 0, 0, 1, 1, 1};

    for (int y = 0; y < out_h && static_cast<int>(candidates.size()) < kMaxCandidates; ++y) {
        for (int x = 0; x < out_w && static_cast<int>(candidates.size()) < kMaxCandidates; ++x) {
            const size_t start_idx = static_cast<size_t>(y) * static_cast<size_t>(out_w) + static_cast<size_t>(x);
            if (visited[start_idx] != 0 || prob_map[start_idx] <= kDetProbThresh) {
                continue;
            }

            visited[start_idx] = 1;
            bfs.push({x, y});
            boundary.clear();

            int pixel_count = 0;
            double sum_prob = 0.0;

            while (!bfs.empty()) {
                const Pt2i cur = bfs.front();
                bfs.pop();
                const size_t idx = static_cast<size_t>(cur.y) * static_cast<size_t>(out_w) + static_cast<size_t>(cur.x);
                ++pixel_count;
                sum_prob += static_cast<double>(prob_map[idx]);

                bool is_boundary = false;
                for (int dir = 0; dir < 8; ++dir) {
                    const int nx = cur.x + dx8[dir];
                    const int ny = cur.y + dy8[dir];
                    if (nx < 0 || nx >= out_w || ny < 0 || ny >= out_h) {
                        is_boundary = true;
                        continue;
                    }
                    const size_t nidx = static_cast<size_t>(ny) * static_cast<size_t>(out_w) + static_cast<size_t>(nx);
                    if (prob_map[nidx] <= kDetProbThresh) {
                        if (dir == 1 || dir == 3 || dir == 4 || dir == 6) {
                            is_boundary = true;
                        }
                        continue;
                    }
                    if (visited[nidx] == 0) {
                        visited[nidx] = 1;
                        bfs.push({nx, ny});
                    }
                }
                if (is_boundary) {
                    boundary.push_back(cur);
                }
            }

            if (pixel_count < kMinComponentPixels) {
                continue;
            }
            const float mean_score = static_cast<float>(sum_prob / static_cast<double>(pixel_count));
            if (mean_score < kDetBoxThresh || boundary.empty()) {
                continue;
            }

            const std::vector<Pt2f> hull = convex_hull(boundary);
            if (hull.empty()) {
                continue;
            }

            const MinRect rect = min_area_rect(hull);
            if (std::max(rect.len_u, rect.len_v) < min_side_thresh) {
                continue;
            }

            Pt2f long_axis = rect.axis_u;
            float long_len = rect.len_u;
            float short_len = rect.len_v;
            if (rect.len_v > rect.len_u) {
                long_axis = rect.axis_v;
                long_len = rect.len_v;
                short_len = rect.len_u;
            }

            // Normalize long axis into [-90 deg, +90 deg).
            if (long_axis.x < 0.f || (long_axis.x == 0.f && long_axis.y < 0.f)) {
                long_axis.x = -long_axis.x;
                long_axis.y = -long_axis.y;
            }
            const float long_angle_deg = std::atan2(long_axis.y, long_axis.x) * (180.f / kPi);

            int orientation = 0;
            if (std::fabs(long_angle_deg) > kVerticalAngleThreshDeg && long_len > short_len * kVerticalAspectThresh) {
                orientation = 1;
            }

            Pt2f short_axis;
            float angle_deg = 0.f;
            if (orientation == 1) {
                // Vertical: long_axis points downward (y >= 0), short_axis points rightward (x >= 0).
                if (long_axis.y < 0.f) {
                    long_axis.x = -long_axis.x;
                    long_axis.y = -long_axis.y;
                }
                short_axis = {long_axis.y, -long_axis.x};
                angle_deg = std::atan2(long_axis.y, long_axis.x) * (180.f / kPi) - 90.f;
            } else {
                // Horizontal: long_axis points rightward (x >= 0), short_axis points downward (y >= 0).
                if (long_axis.x < 0.f) {
                    long_axis.x = -long_axis.x;
                    long_axis.y = -long_axis.y;
                }
                short_axis = {-long_axis.y, long_axis.x};
                if (short_axis.y < 0.f) {
                    short_axis.x = -short_axis.x;
                    short_axis.y = -short_axis.y;
                }
                angle_deg = std::atan2(long_axis.y, long_axis.x) * (180.f / kPi);
            }

            // Approximate DBNet unclip expansion matching nihui/ncnn-android-ppocrv5.
            const float expanded_l = long_len + short_len * (kDetEnlargeRatio - 1.f);
            const float expanded_s = short_len * kDetEnlargeRatio;
            const float half_l = expanded_l * 0.5f;
            const float half_s = expanded_s * 0.5f;

            Pt2f corners_map[4];
            if (orientation == 1) {
                // TL, TR, BR, BL where long_axis is down and short_axis is right.
                corners_map[0] = {rect.center.x - long_axis.x * half_l - short_axis.x * half_s,
                                  rect.center.y - long_axis.y * half_l - short_axis.y * half_s};
                corners_map[1] = {rect.center.x - long_axis.x * half_l + short_axis.x * half_s,
                                  rect.center.y - long_axis.y * half_l + short_axis.y * half_s};
                corners_map[2] = {rect.center.x + long_axis.x * half_l + short_axis.x * half_s,
                                  rect.center.y + long_axis.y * half_l + short_axis.y * half_s};
                corners_map[3] = {rect.center.x + long_axis.x * half_l - short_axis.x * half_s,
                                  rect.center.y + long_axis.y * half_l - short_axis.y * half_s};
            } else {
                // TL, TR, BR, BL where long_axis is right and short_axis is down.
                corners_map[0] = {rect.center.x - long_axis.x * half_l - short_axis.x * half_s,
                                  rect.center.y - long_axis.y * half_l - short_axis.y * half_s};
                corners_map[1] = {rect.center.x + long_axis.x * half_l - short_axis.x * half_s,
                                  rect.center.y + long_axis.y * half_l - short_axis.y * half_s};
                corners_map[2] = {rect.center.x + long_axis.x * half_l + short_axis.x * half_s,
                                  rect.center.y + long_axis.y * half_l + short_axis.y * half_s};
                corners_map[3] = {rect.center.x - long_axis.x * half_l + short_axis.x * half_s,
                                  rect.center.y - long_axis.y * half_l + short_axis.y * half_s};
            }

            DetCandidate cand;
            cand.line.orientation = orientation;
            cand.line.angle_deg = angle_deg;
            cand.line.score = mean_score;
            for (int i = 0; i < 4; ++i) {
                const float orig_x = (corners_map[i].x * map_to_pad_x - static_cast<float>(pad_left)) * inv_scale_x;
                const float orig_y = (corners_map[i].y * map_to_pad_y - static_cast<float>(pad_top)) * inv_scale_y;
                cand.raw_q[i * 2] = orig_x;
                cand.raw_q[i * 2 + 1] = orig_y;
                cand.line.q[i * 2] = clamp_float(orig_x, 0.f, static_cast<float>(img_w));
                cand.line.q[i * 2 + 1] = clamp_float(orig_y, 0.f, static_cast<float>(img_h));
            }
            candidates.push_back(std::move(cand));
        }
    }

    // --- 3. Parallel Recognition -------------------------------------------
    const int n_threads = std::max(1, ncnn::get_big_cpu_count());
    #pragma omp parallel for num_threads(n_threads) schedule(dynamic)
    for (int i = 0; i < static_cast<int>(candidates.size()); ++i) {
        recognize_one(rgb, img_w, img_h, candidates[i].line, candidates[i].raw_q);
    }

    results.reserve(candidates.size());
    for (auto & cand : candidates) {
        if (!cand.line.text.empty()) {
            results.push_back(std::move(cand.line));
        }
    }
    return results;
}

void PPOCRv5::recognize_one(
        const uint8_t * rgb,
        int img_w,
        int img_h,
        OcrTextLine & line,
        const float raw_q[8]) {
    const Pt2f tl{raw_q[0], raw_q[1]};
    const Pt2f tr{raw_q[2], raw_q[3]};
    const Pt2f br{raw_q[4], raw_q[5]};
    const Pt2f bl{raw_q[6], raw_q[7]};

    Pt2f p0, p1, p2;
    float long_len = 0.f;
    float short_len = 0.f;

    if (line.orientation == 1) {
        // Rotate vertical text 90 deg CCW so top-to-bottom reads left-to-right.
        p0 = tr;
        p1 = br;
        p2 = tl;
        long_len = std::hypot(br.x - tr.x, br.y - tr.y);
        short_len = std::hypot(tl.x - tr.x, tl.y - tr.y);
    } else {
        p0 = tl;
        p1 = tr;
        p2 = bl;
        long_len = std::hypot(tr.x - tl.x, tr.y - tl.y);
        short_len = std::hypot(bl.x - tl.x, bl.y - tl.y);
    }

    if (short_len < 1.f || long_len < 1.f) {
        return;
    }

    const int target_w = clamp_int(
            static_cast<int>(std::lround(long_len * static_cast<float>(kRecHeight) / short_len)),
            kRecMinWidth,
            kRecMaxWidth);

    std::vector<uint8_t> crop;
    affine_crop_rgb(rgb, img_w, img_h, p0, p1, p2, target_w, kRecHeight, crop);

    ncnn::Mat in = ncnn::Mat::from_pixels(crop.data(), ncnn::Mat::PIXEL_RGB2BGR, target_w, kRecHeight);
    const float rec_mean[3] = {127.5f, 127.5f, 127.5f};
    const float rec_norm[3] = {1.f / 127.5f, 1.f / 127.5f, 1.f / 127.5f};
    in.substract_mean_normalize(rec_mean, rec_norm);

    ncnn::Mat out;
    {
        ncnn::Extractor ex = rec_net_.create_extractor();
        if (ex.input(rec_in_idx_, in) != 0 || ex.extract(rec_out_idx_, out) != 0) {
            return;
        }
    }

    // Greedy CTC decoding (matches Tencent/ncnn ppocrv5 reference).
    std::string text;
    text.reserve(static_cast<size_t>(std::max(0, out.h)) * 2);
    int last_token = 0;

    for (int i = 0; i < out.h; ++i) {
        const float * p = out.row(i);
        int best_idx = 0;
        float best_score = -std::numeric_limits<float>::infinity();
        for (int j = 0; j < out.w; ++j) {
            const float score = p[j];
            if (score > best_score) {
                best_score = score;
                best_idx = j;
            }
        }

        if (best_idx == last_token) {
            continue;
        }
        last_token = best_idx;

        if (best_idx <= 0) {
            continue;
        }

        if (!custom_dict_.empty()) {
            // External multilingual dicts store CTC blank on line 0 (empty string).
            if (best_idx < static_cast<int>(custom_dict_.size())) {
                text += custom_dict_[best_idx];
            }
        } else {
            const int dict_id = best_idx - 1;
            if (dict_id >= character_dict_size) {
                if (!text.empty() && text.back() != ' ') {
                    text.push_back(' ');
                }
                continue;
            }
            text += character_dict[dict_id];
        }
    }

    line.text = std::move(text);
}
