#pragma once
#include "ui.hpp"
#include <string>

namespace controls {
void init();
void hide();
void toggle(bool power, HWND target);
HKL active_layout();
std::wstring language_label(HKL layout);
}
