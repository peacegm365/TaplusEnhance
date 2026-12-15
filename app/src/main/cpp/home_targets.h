// Indices into taplus_delay_targets shared with home_dart.S. Install the
// callbacks and popups before either list can expose a delay row.
#pragma once
#define DELAY_NAV_SELECT  0
#define DELAY_FULL_SELECT 1
#define DELAY_NAV_POPUP   2
#define DELAY_FULL_POPUP  3
#define DELAY_NAV_LIST    4
#define DELAY_FULL_LIST   5
#define DELAY_SITE_COUNT  6
#define DELAY_MAP_FACTORY 6
#define DELAY_REFRESH     7
#define DELAY_MAP_POOL    8
#define DELAY_ACTION_POOL 9
#define DELAY_EMPTY_POOL 10
#define DELAY_ROW_CLASS 11
#define DELAY_OPTION_CLASS 12
#define DELAY_TARGET_COUNT 13

// Relative to the matching list or selection site in both layouts.
#define DELAY_LIST_BACK 0xc8
#define DELAY_REJECTED  0x1f0
#define DELAY_ACCEPTED  0x2c0

#ifndef __ASSEMBLER__
#include <array>
#include <cstdint>

using DelayTargets = std::array<uintptr_t, DELAY_TARGET_COUNT>;
#endif
