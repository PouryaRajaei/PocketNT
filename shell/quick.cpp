#include "quick.hpp"
#include "ui.hpp"
#include <algorithm>
#include <string>
#include <vector>
#include <windowsx.h>

// The popup is composed by the Windows shell. The host supplies radio state, never a phone screenshot.
namespace quick {
static HWND window;
static int page, hover = -1, drag = -1, first, width, height, volume, brightness, flags;
static bool visible;
static std::wstring ssid, status;
static std::vector<std::wstring> entries;
static std::string last;
static const wchar_t* labels[] = {L"Wi-Fi", L"Bluetooth", L"VPN", L"Airplane mode", L"Accessibility", L"Display"};
static constexpr int columns = 3;
static int x(int v) { return MulDiv(v, width, 360); }
static int y(int v) { return MulDiv(v, height, 360); }
static RECT box(int l,int t,int r,int b) { return {x(l),y(t),x(r),y(b)}; }
static RECT area(int i) {
    if (i < 6) {
        int l = 22 + i % columns * 109, t = 21 + i / columns * 90;
        return box(l,t,l+98,t+77);
    }
    if (i == 6) return box(49,210,335,256);
    if (i == 7) return box(49,256,335,302);
    if (i == 8) return box(305,310,350,358);
    if (i == 9) return box(8,6,54,49);
    if (i == 10) return box(278,6,348,49);
    if (i == 11) return box(10,311,350,356);
    int top = 83 + (i-12)*44;
    return box(12,top,348,top+42);
}
static void request(int action,int value = 0) {
    std::wstring command = std::to_wstring(action) + L":" + std::to_wstring(value);
    ui::to_android(L"quicksettings", command.c_str());
}
static void draw() {
    if (!visible) return;
    RECT work = ui::work_area();
    width = std::min<int>(ui::px(360),work.right-work.left-16);
    height = std::min<int>(ui::px(360),work.bottom-work.top-16);
    if (width < 100 || height < 100) return;
    Canvas c(width,height);
    const COLORREF ink = RGB(245,245,245), blue = RGB(76,194,255), tile = RGB(49,49,49), over = RGB(66,66,66);
    c.fill({0,0,width,height},RGB(36,36,36));
    c.fill(box(0,309,360,360),RGB(28,28,28));
    auto text = [&](const std::wstring& s,RECT r,int size=12,UINT align=DT_CENTER) {
        c.text(s.c_str(),r,ink,ui::font(size),align);
    };
    if (!page) {
        constexpr wchar_t icons[] = {0xE701,0xE702,0xE83D,0xE709,0xE776,0xE7F4};
        for (int i=0;i<6;i++) {
            RECT r = area(i), button = r;
            button.bottom = r.top+y(49);
            bool on = flags & (1<<i);
            c.round(button,x(5),on ? (hover==i ? RGB(118,210,255) : blue) : hover==i ? over : tile);
            COLORREF fg = on ? RGB(8,28,38) : ink;
            button.right -= x(16);
            c.symbol(icons[i],button,fg,16);
            button.left += x(35);
            c.symbol(0xE76C,button,fg,10);
            r.top += y(50);
            text(i==0 && !ssid.empty() ? ssid : labels[i],r);
        }
        c.fill(box(0,201,360,202),RGB(57,57,57));
        for (int i=6;i<=7;i++) {
            RECT track = area(i);
            int mid=(track.top+track.bottom)/2, pos=track.left+MulDiv(track.right-track.left,i==6 ? brightness : volume,100);
            c.symbol(i==6 ? 0xE706 : 0xE767,{x(16),track.top,x(45),track.bottom},ink,16);
            c.round({track.left,mid-y(2),track.right,mid+y(2)},y(2),RGB(147,147,147));
            if (pos>track.left) c.round({track.left,mid-y(2),pos,mid+y(2)},y(2),blue);
            int radius=y(10);
            c.round({pos-radius,mid-radius,pos+radius,mid+radius},radius,over);
            radius=y(hover==i ? 7 : 6);
            c.round({pos-radius,mid-radius,pos+radius,mid+radius},radius,blue);
        }
        SYSTEM_POWER_STATUS power{};
        if (GetSystemPowerStatus(&power) && power.BatteryLifePercent<=100) {
            c.symbol(0xE83F,box(18,310,42,358),ink,16);
            text(std::to_wstring(power.BatteryLifePercent)+L"%",box(46,310,120,358),12,DT_LEFT);
        }
        if (hover==8) c.round(area(8),x(5),over);
        c.symbol(0xE713,area(8),ink,16);
    } else {
        c.symbol(0xE72B,area(9),ink,15);
        text(labels[page-1],box(56,6,264,49),15,DT_LEFT);
        c.symbol(0xE72C,area(10),ink,15);
        text(status,box(18,48,342,80),12,DT_LEFT);
        for (int i=0;i<5 && first+i<(int)entries.size();i++) {
            RECT r=area(i+12);
            c.round(r,x(5),hover==i+12 ? over : tile);
            r.left+=x(12); r.right-=x(26);
            text(entries[first+i],r,13,DT_LEFT);
            c.symbol(0xE76C,{r.right,r.top,r.right+x(24),r.bottom},ink,10);
        }
        if (hover==11) c.round(area(11),x(5),over);
        text(L"Manage on phone  ›",area(11));
    }
    c.panel(x(9),RGB(65,65,65));
    c.show(window,work.right-width-ui::px(10),work.bottom-height-ui::px(10));
}

// A tab-delimited UTF-8 snapshot. A late reply for another page must never change the current selection.
static void refresh() {
    HANDLE h=CreateFileW(L"\\\\.\\PntAndroid",GENERIC_READ|GENERIC_WRITE,FILE_SHARE_READ|FILE_SHARE_WRITE,nullptr,OPEN_EXISTING,0,nullptr);
    if (h==INVALID_HANDLE_VALUE) return;
    char data[4096]{};
    DWORD got=0;
    BOOL ok=DeviceIoControl(h,0x222004,nullptr,0,data,sizeof data,&got,nullptr);
    CloseHandle(h);
    if (!ok || !data[0] || last==data) return;
    wchar_t buffer[4096]{};
    if (!MultiByteToWideChar(CP_UTF8,0,data,-1,buffer,4096)) return;
    std::wstring line(buffer);
    std::vector<std::wstring> fields;
    for (size_t begin=0;;) {
        size_t end=line.find(L'\t',begin);
        fields.push_back(line.substr(begin,end-begin));
        if (end==std::wstring::npos) break;
        begin=end+1;
    }
    if (fields.size()<6 || _wtoi(fields[0].c_str())!=page) return;
    last=data;
    flags=_wtoi(fields[1].c_str());
    if (drag<0) {
        brightness=std::clamp(_wtoi(fields[2].c_str()),0,100);
        volume=std::clamp(_wtoi(fields[3].c_str()),0,100);
    }
    ssid=fields[4]; status=fields[5];
    entries.assign(fields.begin()+6,fields.end());
    first=std::min(first,std::max(0,(int)entries.size()-5));
    draw();
}
void hide() {
    if (!visible) return;
    visible=false;
    KillTimer(window,1);
    if (drag>=0) ReleaseCapture();
    drag=-1;
    ShowWindow(window,SW_HIDE);
    request(99);
}
static void open(int next) {
    page=next; first=0; hover=-1; last.clear(); entries.clear(); status=L"…";
    draw(); request(page);
}
void toggle() {
    if (visible) return hide();
    visible=true;
    open(0);
    ShowWindow(window,SW_SHOW);
    SetForegroundWindow(window);
    SetTimer(window,1,180,nullptr);
}
static void slide(POINT p) {
    RECT r=area(drag);
    int value=std::clamp(MulDiv(p.x-r.left,100,r.right-r.left),0,100);
    (drag==6 ? brightness : volume)=value;
    draw();
}
static LRESULT CALLBACK proc(HWND w,UINT msg,WPARAM wp,LPARAM lp) {
    switch (msg) {
        case WM_TIMER: if (visible) refresh(); return 0;
        case WM_ACTIVATE: if (LOWORD(wp)==WA_INACTIVE) hide(); return 0;
        case WM_CLOSE: hide(); return 0;
        case WM_KEYDOWN:
            if (wp==VK_ESCAPE || wp==VK_BACK) { if (page) open(0); else hide(); }
            return 0;
        case WM_MOUSEWHEEL:
            first=std::clamp(first+(GET_WHEEL_DELTA_WPARAM(wp)>0 ? -1 : 1),0,std::max(0,(int)entries.size()-5));
            draw(); return 0;
        case WM_MOUSEMOVE: case WM_LBUTTONDOWN: case WM_LBUTTONUP: {
            POINT p=Canvas::pointer(w,lp);
            int hit=-1;
            for (int i=page ? 9 : 0;i<(page ? 17 : 9);++i) {
                RECT r=area(i);
                if (PtInRect(&r,p)) hit=i;
            }
            if (hover!=hit) { hover=hit; draw(); }
            if (msg==WM_LBUTTONDOWN && (hit==6 || hit==7)) { drag=hit; SetCapture(w); }
            if (drag>=0) {
                slide(p);
                if (msg==WM_LBUTTONUP) {
                    int id=drag; drag=-1; ReleaseCapture();
                    request(id==6 ? 11 : 10,id==6 ? brightness : volume);
                    last.clear();
                }
            } else if (msg==WM_LBUTTONUP && hit>=0) {
                if (hit<6) open(hit+1);
                else if (hit==8) request(12,0);
                else if (hit==9) open(0);
                else if (hit==10) request(13,page);
                else if (hit==11) request(12,page);
                else if (first+hit-12<(int)entries.size()) request(14,first+hit-12);
            }
            return 0;
        }
    }
    return DefWindowProcW(w,msg,wp,lp);
}
void init() { window=ui::popup(L"PntQuickSettings",proc); }
}
