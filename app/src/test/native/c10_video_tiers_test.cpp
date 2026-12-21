#include "c10_video_tiers.h"
#include <cassert>
#include <iostream>

int main() {
    using namespace leaplink::video;
    assert((autoTiers(true, false, 3840, 2160) == std::vector<int>{4, 3, 2, 1}));
    assert((autoTiers(true, false, 2560, 1440) == std::vector<int>{4, 3, 2, 1}));
    assert((autoTiers(true, false, 1920, 1080) == std::vector<int>{3, 2, 1}));
    assert((autoTiers(false, false, 2560, 1440) == std::vector<int>{3, 2, 1}));
    assert((autoTiers(true, false, 1280, 720) == std::vector<int>{2, 1}));
    assert((autoTiers(true, true, 2160, 3840) == std::vector<int>{8, 7, 6}));
    assert(cappedManualTier(5) == 4);
    assert(cappedManualTier(9) == 8);
    assert(cappedManualTier(3) == 3);
    std::cout << "C10 video tiers: PASS (2.5K ceiling, decoder ceiling, AVC, portrait, manual)\n";
}
