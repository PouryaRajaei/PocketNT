package com.pocketnt.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.BooleanSupplier;

/** A persistent language badge, independent of the on-screen keyboard and transient switch toasts. */
final class InputLanguage extends TextView implements Runnable {
    private final Session session;
    private final BooleanSupplier connected, ime;
    private static int lastDevice = -1;

    InputLanguage(Context context, Session session, BooleanSupplier connected, BooleanSupplier ime) {
        super(context);
        this.session = session;
        this.connected = connected;
        this.ime = ime;
        setTextSize(12);
        setTextColor(Color.WHITE);
        setGravity(Gravity.CENTER);
        setSingleLine();
        setIncludeFontPadding(false);
        setPadding(dp(9), dp(5), dp(9), dp(5));
        setMinWidth(dp(44));
        setFocusable(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6202020);
        bg.setStroke(dp(1), 0xFF707070);
        bg.setCornerRadius(dp(7));
        setBackground(bg);
        setVisibility(GONE);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    void addTo(FrameLayout frame) {
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT | Gravity.BOTTOM);
        at.setMargins(dp(8), dp(8), dp(8), dp(8));
        frame.addView(this, at);
        setTranslationY(-dp(48));  // leave the taskbar's clock and buttons reachable
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        Insets covered = Older.covered(insets);
        setTranslationX(-covered.right);
        setTranslationY(-covered.bottom - dp(Older.keyboard(insets) > 0 ? 40 : 48));
        return insets;
    }

    /** A layout is per device; keep following the keyboard that was actually used. */
    static void used(KeyEvent event) {
        if (PanelView.fromKeyboard(event)) lastDevice = event.getDeviceId();
    }

    private static boolean keyboard(InputDevice device) {
        return device != null && !device.isVirtual() && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    private static InputDevice keyboard() {
        InputDevice last = InputDevice.getDevice(lastDevice);
        if (keyboard(last)) return last;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (keyboard(device)) return device;
        }
        return null;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(this);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(this);
        super.onDetachedFromWindow();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        removeCallbacks(this);
        if (visibility == VISIBLE && isAttachedToWindow()) post(this);
    }

    @Override public void run() {
        InputDevice keyboard = keyboard();
        boolean show = connected.getAsBoolean() && keyboard != null;
        setVisibility(show ? VISIBLE : GONE);
        if (show) {
            int layout = session.inputLayout();
            String language;
            String name;
            if (layout != 0 && layout != session.defaultInputLayout()) {
                language = KeyboardLayouts.language(layout);
                name = KeyboardLayouts.name(layout);
            } else {
                language = ime.getAsBoolean() ? imeLanguage() : "";
                if (language.isEmpty()) language = physicalLanguage(keyboard.getKeyCharacterMap());
                name = language.isEmpty() ? getContext().getString(R.string.input_language_unknown)
                        : new Locale(language).getDisplayLanguage(getResources().getConfiguration().getLocales().get(0));
            }
            showLanguage(language, name);
        }
        if (isAttachedToWindow() && getWindowVisibility() == VISIBLE) postDelayed(this, 500);
    }

    void showLanguage(String language, String name) {
        String label = language.equals("fa") ? "فا" : language.isEmpty() ? "?" : language.toUpperCase(Locale.ROOT);
        if (!label.contentEquals(getText())) setText(label);
        String description = getContext().getString(R.string.input_language, name);
        if (!description.contentEquals(getContentDescription() == null ? "" : getContentDescription())) {
            setContentDescription(description);
            setTooltipText(description);
        }
    }

    private String imeLanguage() {
        InputMethodSubtype subtype = getContext().getSystemService(InputMethodManager.class).getCurrentInputMethodSubtype();
        if (subtype == null) return "";
        String tag = subtype.getLanguageTag();
        if (tag.isEmpty()) tag = subtype.getLocale().replace('_', '-');
        return Locale.forLanguageTag(tag).getLanguage();
    }

    static String physicalLanguage(KeyCharacterMap map) {
        StringBuilder letters = new StringBuilder();
        // Include digits and punctuation: layouts such as AZERTY put their accents there.
        for (int[] range : new int[][]{{KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_9},
                {KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_Z}, {KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_SLASH}}) {
            for (int key = range[0]; key <= range[1]; key++) {
                int ch = map.get(key, 0) & KeyCharacterMap.COMBINING_ACCENT_MASK;
                if (Character.isValidCodePoint(ch)) letters.appendCodePoint(ch);
            }
        }
        return languageOf(letters.toString());
    }

    /** Read the active character map, never the phone's UI language or the keyboard's factory label. */
    static String languageOf(String letters) {
        boolean ascii = false, latin = false;
        String script = "";
        for (int i = 0; i < letters.length(); ) {
            int ch = letters.codePointAt(i);
            i += Character.charCount(ch);
            if ("پچژگکی".indexOf(ch) >= 0) return "fa";
            if ("ґєії".indexOf(ch) >= 0) return "uk";
            switch (Character.UnicodeScript.of(ch)) {
                case ARABIC: script = "ar"; break;
                case HEBREW: script = "he"; break;
                case CYRILLIC: script = "ru"; break;
                case GREEK: script = "el"; break;
                case HANGUL: script = "ko"; break;
                case HIRAGANA: case KATAKANA: script = "ja"; break;
                case HAN: script = "zh"; break;
                case THAI: script = "th"; break;
                case LATIN: if (ch < 128) ascii = true; else latin = true; break;
                default: break;
            }
        }
        // A non-ASCII Latin map does not uniquely identify a language. Show '?' instead of guessing English.
        return !script.isEmpty() ? script : ascii && !latin ? "en" : "";
    }
}
