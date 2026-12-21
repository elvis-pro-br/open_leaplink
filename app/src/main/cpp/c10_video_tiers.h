#pragma once
#include <algorithm>
#include <vector>

namespace leaplink::video {
struct Dimensions { int width, height; };
inline constexpr Dimensions dimensions[] = {
    {0, 0}, {800, 480}, {1280, 720}, {1920, 1080}, {2560, 1440},
    {3840, 2160}, {720, 1280}, {1080, 1920}, {1440, 2560}, {2160, 3840},
};

// The selected size is the decoder-checked ceiling. Never advertise 4K,
// even when migrating from a previous install that requested it.
inline std::vector<int> autoTiers(bool hevc, bool portrait, int width, int height) {
    const int limitLong = std::min(hevc ? 2560 : 1920, std::max(width, height));
    const int limitShort = std::min(hevc ? 1440 : 1080, std::min(width, height));
    std::vector<int> result;
    const auto candidates = portrait ? std::vector<int>{8, 7, 6} : std::vector<int>{4, 3, 2, 1};
    for (int tier : candidates) {
        const auto d = dimensions[tier];
        if (std::max(d.width, d.height) <= limitLong &&
            std::min(d.width, d.height) <= limitShort) result.push_back(tier);
    }
    if (result.empty()) result.push_back(portrait ? 6 : 1);
    return result;
}

inline int cappedManualTier(int tier) {
    return tier == 5 ? 4 : (tier == 9 ? 8 : tier);
}
} // namespace leaplink::video
