#include "controls.hpp"
#include "taskbar.hpp"
#include <algorithm>
#include <vector>
#include <windowsx.h>

namespace controls {
using ui::px;
enum class Action { Layout, Keyboards, PowerOptions, SleepOptions, Sleep, Restart, ShutDown };
struct Row {
    Action action;
    std::wstring name;
    wchar_t icon;
    HKL layout = nullptr;
};
static HWND popup, owner;
static bool visible, power;
static int first, count, focus, hover, pressed, rowHeight, header, width;
static std::vector<Row> rows;

HKL active_layout() {
    HWND target = visible ? owner : GetForegroundWindow();
    return GetKeyboardLayout(target ? GetWindowThreadProcessId(target, nullptr) : 0);
}

static LANGID language(HKL layout) { return LOWORD(reinterpret_cast<ULONG_PTR>(layout)); }

std::wstring language_label(HKL layout) {
    LANGID lang = language(layout);
    if (PRIMARYLANGID(lang) == LANG_ENGLISH) return L"ENG";
    if (PRIMARYLANGID(lang) == 0x29) return L"فا";
    if (PRIMARYLANGID(lang) == LANG_ARABIC) return L"ع";
    wchar_t label[16]{};
    if (!GetLocaleInfoW(MAKELCID(lang, SORT_DEFAULT), LOCALE_SISO639LANGNAME, label, ARRAYSIZE(label))) return L"?";
    CharUpperBuffW(label, lstrlenW(label));
    return label;
}

static std::wstring layout_name(HKL layout) {
    wchar_t name[128]{};
    LANGID lang = language(layout);
    WORD id = HIWORD(reinterpret_cast<ULONG_PTR>(layout));
    if (lang == 0x429) return id == lang ? L"فارسی" : L"فارسی (استاندارد)";
    if (lang == 0x409 && id == 0xF001) return L"English (US International)";
    GetLocaleInfoW(MAKELCID(lang, SORT_DEFAULT), LOCALE_SLOCALIZEDDISPLAYNAME, name, ARRAYSIZE(name));
    std::wstring result = name[0] ? name : language_label(layout);
    if (id != lang) {
        wchar_t variant[16];
        wsprintfW(variant, L" (%04X)", id);
        result += variant;
    }
    return result;
}

static int total() { return static_cast<int>(rows.size()); }

static void draw() {
    if (!visible) return;
    RECT work = ui::work_area();
    int margin = px(8);
    width = std::min<int>(px(328), work.right - work.left - 2 * margin);
    int available = work.bottom - work.top - 2 * margin;
    if (width <= 0 || available < 3) return;
    header = std::min(px(50), available / 3);
    rowHeight = std::min(px(46), available - header);
    count = std::min(total(), (available - header) / rowHeight);
    first = std::clamp(first, 0, total() - count);
    if (focus >= 0) first = std::clamp(first, focus - count + 1, focus);
    int height = header + count * rowHeight;
    Canvas c(width, height);
    c.fill({0, 0, width, height}, ui::kPanel);
    c.fill({0, 0, width, header}, ui::kBar);
    std::wstring status;
    SYSTEM_POWER_STATUS state{};
    if (power && GetSystemPowerStatus(&state) && state.BatteryLifePercent <= 100) {
        status = std::to_wstring(state.BatteryLifePercent) + L"%";
        if (state.BatteryFlag & 8) c.symbol(0xE83E, {width-px(96),0,width-px(68),header}, ui::kAccent, 16);
    }
    c.text(power ? L"Power Options" : L"Keyboard layout",
           {px(18), 0, width-px(status.empty() ? 12 : 96), header}, ui::kText, ui::font(15, true));
    c.text(status.c_str(), {width-px(68),0,width-px(16),header}, ui::kText, ui::font(13), DT_RIGHT);
    HKL active = active_layout();
    for (int i = first; i < first + count; ++i) {
        const Row &row = rows[i];
        int t = header + (i-first)*rowHeight, b = t + rowHeight;
        bool selected = row.layout && row.layout == active;
        if (i == hover || i == focus || selected)
            c.round({px(6),t+px(2),width-px(6),b-px(2)}, px(5), i == hover || i == focus ? ui::kHover : ui::kActive);
        if (selected) {
            c.round({px(6),t+px(11),px(9),b-px(11)}, px(2), ui::kAccent);
            c.symbol(0xE73E, {width-px(38),t,width-px(10),b}, ui::kAccent, 13);
        }
        RECT icon{px(12), t, px(60), b};
        if (row.layout) c.text(language_label(row.layout).c_str(), icon, ui::kText, ui::font(12,true), DT_CENTER);
        else c.symbol(row.icon, icon, ui::kText, 16);
        c.text(row.name.c_str(), {px(64),t,width-px(38),b}, ui::kText, ui::font(13));
    }
    if (count < total()) {
        int track = height-header;
        c.round({width-px(5),header+track*first/total(),width-px(2),header+track*(first+count)/total()},px(1),ui::kFaint);
    }
    c.panel(px(9), ui::kBorder);
    c.show(popup, work.right-width-margin, work.bottom-height-margin);
}

void hide() {
    if (!visible) return;
    visible = false;
    KillTimer(popup, 1);
    ShowWindow(popup, SW_HIDE);
    taskbar::changed();
}

static void dismiss() {
    hide();
    if (IsWindow(owner) && !IsIconic(owner)) SetForegroundWindow(owner);
}

static void select(int index) {
    if (index < 0 || index >= total()) return;
    const Row row = rows[index];
    HWND target = owner;
    dismiss();
    switch (row.action) {
        case Action::Layout:
            if (IsWindow(target)) PostMessageW(target, WM_INPUTLANGCHANGEREQUEST, 0, reinterpret_cast<LPARAM>(row.layout));
            break;
        case Action::Keyboards: ui::to_android(L"desktopoptions", L"keyboards"); break;
        case Action::PowerOptions: ui::open(L"control.exe", L"powercfg.cpl"); break;
        case Action::SleepOptions: ui::to_android(L"desktopoptions", L"sleep-options"); break;
        case Action::Sleep: ui::to_android(L"desktopoptions", L"sleep"); break;
        case Action::Restart: case Action::ShutDown:
            if (HANDLE job = ui::end_session(row.action == Action::Restart)) CloseHandle(job);
            break;
    }
}

void toggle(bool wantPower, HWND target) {
    if (visible && power == wantPower) return dismiss();
    if (!visible) owner = target;
    power = wantPower;
    rows.clear();
    first = 0;
    pressed = hover = focus = -1;
    if (power) {
        rows = {{Action::PowerOptions, L"Power Options", 0xE713},
                {Action::SleepOptions, L"Sleep settings", 0xE823},
                {Action::Sleep, L"Sleep", 0xE708},
                {Action::Restart, ui::word(ui::Word::Restart), 0xE777},
                {Action::ShutDown, ui::word(ui::Word::ShutDown), 0xE7E8}};
    } else {
        HKL layouts[64];
        int n = GetKeyboardLayoutList(ARRAYSIZE(layouts), layouts);
        HKL active = GetKeyboardLayout(GetWindowThreadProcessId(owner, nullptr));
        for (int i = 0; i < n; ++i) {
            if (layouts[i] == active) focus = i;
            rows.push_back({Action::Layout, layout_name(layouts[i]), 0, layouts[i]});
        }
        rows.push_back({Action::Keyboards, L"Add or remove keyboards", 0xE765});
    }
    visible = true;
    draw();
    ShowWindow(popup, SW_SHOW);
    SetForegroundWindow(popup);
    SetTimer(popup, 1, 1000, nullptr);
}

static LRESULT CALLBACK proc(HWND w, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
        case WM_ACTIVATE: if (LOWORD(wp) == WA_INACTIVE) hide(); return 0;
        case WM_TIMER: draw(); return 0;
        case WM_CLOSE: dismiss(); return 0;
        case WM_KEYDOWN:
            if (wp == VK_ESCAPE) dismiss();
            else if (wp == VK_RETURN || wp == VK_SPACE) select(focus);
            else if (wp == VK_UP || wp == VK_DOWN || wp == VK_TAB) {
                bool up = wp == VK_UP || (wp == VK_TAB && GetKeyState(VK_SHIFT) < 0);
                focus = focus < 0 ? (up ? total()-1 : 0) : (focus + (up ? -1 : 1) + total()) % total();
                hover = -1;
                draw();
            }
            return 0;
        case WM_MOUSEWHEEL:
            focus = hover = pressed = -1;
            first += GET_WHEEL_DELTA_WPARAM(wp) > 0 ? -1 : 1;
            draw();
            return 0;
        case WM_MOUSEMOVE: case WM_LBUTTONDOWN: case WM_LBUTTONUP: {
            POINT p = Canvas::pointer(w, lp);
            if (!visible || !rowHeight) return 0;
            int hit = p.y < header || p.y >= header + count*rowHeight || p.x < 0 || p.x >= width
                ? -1 : first + (p.y-header)/rowHeight;
            if (hover != hit) { hover = hit; draw(); }
            if (msg == WM_LBUTTONDOWN) pressed = hit;
            if (msg == WM_LBUTTONUP) {
                if (pressed == hit) select(hit);
                pressed = -1;
            }
            return 0;
        }
    }
    return DefWindowProcW(w, msg, wp, lp);
}

void init() { popup = ui::popup(L"PntDesktopOptions", proc); }
}
