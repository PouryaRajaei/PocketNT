package com.pocketnt.app;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.UUID;

/** Run in the separate probe APK. Exercise real Android IME calls and the host wire protocol. */
public final class InputProbe extends Instrumentation {
    private boolean quick;
    @Override public void onCreate(Bundle args) { quick = args != null && "yes".equals(args.getString("quick")); start(); }

    private static android.view.View find(android.app.Activity panel, int id) {
        java.util.ArrayList<android.view.View> matches = new java.util.ArrayList<>();
        panel.getWindow().getDecorView().findViewsWithText(matches, panel.getString(id), android.view.View.FIND_VIEWS_WITH_TEXT);
        for (android.view.View v : matches) if (v instanceof android.widget.Button
                && ((android.widget.Button)v).getText().toString().startsWith(panel.getString(id))) return v;
        return null;
    }
    private static void press(android.app.Activity panel, int id) {
        android.view.View v = find(panel, id);
        check(v != null && v.performClick(), panel.getString(id));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private Throwable error;

    @Override public void onStart() {
        Bundle result = new Bundle();
        if (quick) {
            try {
                android.content.Context ctx = getTargetContext();
                android.app.Activity panel = startActivitySync(new android.content.Intent(ctx, QuickSettingsActivity.class)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                try {
                    waitForIdleSync();
                    runOnMainSync(() -> {
                        try {
                            android.view.View content = panel.findViewById(android.R.id.content);
                            android.view.View left = find(panel, R.string.qs_airplane);
                            android.view.View right = find(panel, R.string.qs_display);
                            check(left.getTop() == right.getTop(), "tiles out of alignment");
                            Bitmap preview = Bitmap.createBitmap(content.getWidth(), content.getHeight(), Bitmap.Config.ARGB_8888);
                            android.graphics.Canvas canvas = new android.graphics.Canvas(preview);
                            content.draw(canvas);
                            float unit = preview.getWidth() / 360f;
                            new CursorArt().draw(canvas, 32512, 88 * unit, 52 * unit, CursorArt.size(unit, 1, 100));
                            try (java.io.OutputStream out = ctx.openFileOutput("quick.png", 0)) {
                                preview.compress(Bitmap.CompressFormat.PNG, 100, out);
                            }
                            for (int id : new int[]{R.string.qs_wifi, R.string.qs_bluetooth, R.string.qs_vpn}) {
                                press(panel, id);
                                if (id == R.string.qs_vpn && android.os.Build.VERSION.SDK_INT >= 30
                                        && ctx.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_IPSEC_TUNNELS))
                                    check(find(panel, R.string.qs_add_vpn) != null, "IKEv2 setup missing");
                                press(panel, R.string.qs_back);
                            }
                            check(WirelessNetworks.security("[RSN-EAP-CCMP][ESS]") == WirelessNetworks.Security.UNSUPPORTED, "enterprise");
                            check(WirelessNetworks.security("[RSN-SAE-CCMP][ESS]") == WirelessNetworks.Security.WPA3, "SAE");
                        } catch (Throwable t) { error = t; }
                    });
                    if (error != null) throw error;
                } finally { runOnMainSync(panel::finish); }
                result.putString("result", "PASS: Wi-Fi, Bluetooth, VPN, back navigation and security types");
                finish(-1, result);
            } catch (Throwable t) {
                result.putString("error", android.util.Log.getStackTraceString(t));
                finish(0, result);
            }
            return;
        }
        String name = "desk-test-" + UUID.randomUUID();
        try (LocalServerSocket server = new LocalServerSocket(name)) {
            java.util.concurrent.CountDownLatch events = new java.util.concurrent.CountDownLatch(2);
            java.util.List<String> languages = new java.util.concurrent.CopyOnWriteArrayList<>();
            Link link = new Link(name, 0, 800, 600, new Link.Listener() {
                public void onInputLanguage(int klid, int defaultKlid) {
                    languages.add(klid + ":" + defaultKlid);
                    events.countDown();
                }
            });
            try (LocalSocket socket = server.accept()) {
                socket.setSoTimeout(5000);
                socket.getOutputStream().write("K 1033 1033\nK 1065 1033\nK 0\n".getBytes("UTF-8"));
                check(events.await(4, java.util.concurrent.TimeUnit.SECONDS), "input language messages");
                check(languages.toString().equals("[1033:1033, 1065:1033]"), "input language state " + languages);
                BufferedReader lines = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
                runOnMainSync(() -> {
                    try { languageChecks(); exercise(link); } catch (Throwable t) { error = t; }
                });
                if (error != null) throw error;
                StringBuilder text = new StringBuilder();
                boolean click = false, moved = false, leftDrag = false, rightDrag = false, right = false, wheel = false;
                boolean heldBeforeMove = false, releasedOnLift = false;
                int buttons = -1, leftDowns = 0;
                for (String line; (line = lines.readLine()) != null && !line.equals("t END"); ) {
                    if (line.equals("t HOLD")) { heldBeforeMove = buttons == 1; continue; }
                    if (line.equals("t LIFT")) { releasedOnLift = buttons == 0 && leftDowns == 1; continue; }
                    if (line.equals("t DOUBLE")) { check(leftDowns == 3 && buttons == 0, "quick double tap"); continue; }
                    if (line.startsWith("m ")) {
                        int next = Integer.parseInt(line.split(" ")[3]);
                        if (next == 1 && buttons != 1) leftDowns++;
                        buttons = next;
                    }
                    if (line.matches("m [0-9]+ [0-9]+ 1 [1-9][0-9]* 0")) leftDrag = true;
                    if (line.matches("m [0-9]+ [0-9]+ 2 [1-9][0-9]* 0")) rightDrag = true;
                    if (line.matches("m [0-9]+ [0-9]+ 2")) right = true;
                    if (line.startsWith("w ")) wheel = true;
                    if (line.startsWith("t ")) text.append(line.substring(2));
                    if (line.equals("k 8 1")) text.deleteCharAt(text.length()-1);
                    if (line.matches("m [0-9]+ [0-9]+ 1")) click = true;
                    if (line.matches("m [0-9]+ [0-9]+ 0 [1-9][0-9]* 0")) moved = true;
                }
                check(text.toString().equals("سلام!bookoo"), "wire text " + text);
                check(heldBeforeMove && releasedOnLift, "second contact must press immediately and release on lift");
                check(click && moved, "click=" + click + ", move=" + moved);
                check(leftDrag && rightDrag && right && wheel && buttons == 0,
                        "left drag=" + leftDrag + ", right drag=" + rightDrag + ", right=" + right + ", wheel=" + wheel + ", held=" + buttons);
                importChecks();
                result.putString("result", "PASS: input language protocol and badge, snapshot round trip, corruption and cancellation, import, cancel, journal change, portrait IME overlay, composition, reconnect, repeats, click, movement, immediate hold, both drags, right-click, scroll and release");
                finish(-1, result);
            } finally { link.close(); }
        } catch (Throwable t) {
            result.putString("error", android.util.Log.getStackTraceString(t));
            finish(0, result);
        }
    }

    // Use this probe package's own DocumentsProvider, never the user's installation.
    private void snapshotChecks(java.io.File source, java.io.File stage) throws Exception {
        String name = "Users/user/Documents/گزارش.txt";
        java.io.File link = new java.io.File(source, "report-link");
        android.system.Os.symlink(name, link.getPath());
        byte[] attr = {2,0,0,0};
        android.system.Os.setxattr(new java.io.File(source, name).getPath(), "user.nt.attributes", attr, 0);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        SnapshotArchive.Progress go = (at, total, path) -> true;
        SnapshotArchive.write(source, out, "test", "en-US", go);
        byte[] data = out.toByteArray();
        SnapshotArchive.Info info = SnapshotArchive.read(new java.io.ByteArrayInputStream(data), stage, go);
        check(info.version().equals("test") && info.language().equals("en-US"), "snapshot metadata");
        check(java.util.Arrays.equals(java.nio.file.Files.readAllBytes(new java.io.File(stage, "report-link").toPath()),
                name.getBytes("UTF-8")), "restored link and Unicode file");
        check(java.util.Arrays.equals(attr, android.system.Os.getxattr(new java.io.File(stage, name).getPath(),
                "user.nt.attributes")), "restored attributes");
        for (int i = 0; i < 3; i++) {
            Kernel.deleteTree(stage);
            check(stage.mkdir(), "new snapshot stage");
            byte[] copy = data.clone();
            if (i == 1) copy[copy.length / 3] ^= 1;
            try {
                SnapshotArchive.read(new java.io.ByteArrayInputStream(copy, 0, i == 0 ? copy.length / 2 : copy.length),
                        stage, i == 2 ? (at, total, path) -> at == 0 : go);
                throw new AssertionError("accepted incomplete, damaged or cancelled snapshot " + i);
            } catch (java.io.IOException e) { check(i != 2, "cancellation"); }
            catch (InterruptedException e) { check(i == 2, "unexpected interruption"); }
        }
        Kernel.deleteTree(stage);
        check(stage.mkdir() && link.delete(), "clear snapshot fixture");
        android.system.Os.removexattr(new java.io.File(source, name).getPath(), "user.nt.attributes");
    }

    private void importChecks() throws Exception {
        android.content.Context ctx = getTargetContext();
        check(ctx.getPackageName().endsWith(".probe"), "test package");
        android.net.Uri tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                ctx.getPackageName() + ".documents", "/");
        check(!PocketImport.accepts(tree), "reject unrelated provider");
        check(!PocketImport.accepts(android.provider.DocumentsContract.buildTreeDocumentUri(
                PocketImport.AUTHORITY, "Users/user")), "reject profile-only import");
        check(PocketImport.accepts(android.provider.DocumentsContract.buildTreeDocumentUri(
                PocketImport.AUTHORITY, "/")), "accept full PocketNT drive");
        java.io.File source = new java.io.File(ctx.getFilesDir(), "rootfs");
        java.io.File stage = new java.io.File(ctx.getCacheDir(), "stage-" + UUID.randomUUID());
        check(source.mkdir() && stage.mkdir(), "new test directories");
        try {
            String config = "Windows/System32/config/";
            String[] paths = {"Windows/System32/ntdll.dll", "Windows/System32/KERNEL32.DLL",
                    config + "SYSTEM", config + "SOFTWARE", config + "SAM", config + "SECURITY",
                    config + "DEFAULT", "Users/user/NTUSER.DAT", config + "POCKETNT.JOURNAL",
                    "Users/user/AppData/Roaming/Preferences", "Program Files/Example/app.exe",
                    "ProgramData/Example/config", "Users/user/Documents/گزارش.txt"};
            for (String id : paths) {
                java.io.File item = new java.io.File(source, id);
                item.getParentFile().mkdirs();
                java.nio.file.Files.write(item.toPath(), id.getBytes("UTF-8"));
            }
            try {
                new PocketImport(ctx.getContentResolver(), tree, stage, (line, at, of) -> false).copy();
                throw new AssertionError("ignored cancellation");
            } catch (InterruptedException expected) { }
            check(stage.list().length == 0, "cancel before writing");
            int files = new PocketImport(ctx.getContentResolver(), tree, stage, (line, at, of) -> true).copy();
            check(files == paths.length, "file count");
            for (String id : paths) {
                byte[] copy = java.nio.file.Files.readAllBytes(new java.io.File(stage, id).toPath());
                check(java.util.Arrays.equals(copy, id.getBytes("UTF-8")), "copy of " + id);
            }
            Kernel.deleteTree(stage);
            check(stage.mkdir(), "reset staging");
            snapshotChecks(source, stage);
            java.io.File journal = new java.io.File(source, config + "POCKETNT.JOURNAL");
            boolean[] changed = {false};
            try {
                new PocketImport(ctx.getContentResolver(), tree, stage, (line, at, of) -> {
                    if (line == 2 && at > 0 && !changed[0]) {
                        changed[0] = true;
                        try { java.nio.file.Files.write(journal.toPath(), new byte[]{1,2,3}); }
                        catch (java.io.IOException e) { throw new AssertionError(e); }
                    }
                    return true;
                }).copy();
                throw new AssertionError("accepted changed journal");
            } catch (java.io.IOException expected) { check(changed[0], "journal modification"); }
        } finally {
            Kernel.deleteTree(source);
            Kernel.deleteTree(stage);
        }
    }

    private void languageChecks() throws Exception {
        check(InputLanguage.languageOf("abcdefghijklmnopqrstuvwxyz").equals("en"), "English physical map");
        check(InputLanguage.languageOf("ضصثقفغعهخحجچشسیبلاتنمکگظطزرذدپو").equals("fa"), "Persian physical map");
        check(InputLanguage.languageOf("ضصثقفغعهخحجشسيبلاتنمكطزرذد").equals("ar"), "Arabic is distinct from Persian");
        check(InputLanguage.languageOf("").isEmpty(), "unknown map must not claim English");
        check(InputLanguage.languageOf("abcéç").isEmpty(), "ambiguous Latin map must not claim English");
        check(KeyboardLayouts.language(0x00050429).equals("fa"), "standard Persian layout");
        check(KeyboardLayouts.language(0x00020409).equals("en"), "international English layout");
        check(KeyboardLayouts.name(0x429).equals("فارسی"), "Persian keyboard name");
        android.content.Context ctx = getTargetContext();
        android.widget.FrameLayout root = new android.widget.FrameLayout(ctx);
        root.setBackgroundColor(0xff208080);
        InputLanguage badge = new InputLanguage(ctx, Session.get(ctx), () -> true, () -> false);
        badge.addTo(root);
        badge.setVisibility(android.view.View.VISIBLE);
        badge.showLanguage("fa", "فارسی");
        check(badge.getText().toString().equals("فا") && badge.getContentDescription().toString().contains("فارسی"), "Persian badge");
        float density = ctx.getResources().getDisplayMetrics().density;
        for (int[] size : new int[][]{{800, 1200}, {1600, 800}}) {
            root.measure(android.view.View.MeasureSpec.makeMeasureSpec(size[0], android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(size[1], android.view.View.MeasureSpec.EXACTLY));
            root.layout(0, 0, size[0], size[1]);
            for (int height : new int[]{0, 300, 0}) {
                badge.onApplyWindowInsets(new android.view.WindowInsets.Builder()
                        .setInsets(android.view.WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, height)).build());
                float bottom = badge.getY() + badge.getHeight();
                check(badge.getY() >= 0 && bottom <= size[1] - height - (height > 0 ? 40 : 48) * density,
                        "language badge covered by keyboard or taskbar");
                check(badge.getX() >= 0 && badge.getX() + badge.getWidth() <= size[0], "language badge outside viewport");
            }
        }
        badge.showLanguage("en", "English");
        check(badge.getText().toString().equals("EN") && badge.getTooltipText().toString().contains("English"), "English badge refresh");
        Bitmap preview = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888);
        for (String language : new String[]{"en", "fa"}) {
            badge.showLanguage(language, language.equals("fa") ? "فارسی" : "English");
            root.draw(new android.graphics.Canvas(preview));
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(ctx.getFilesDir(), "input-language-" + language + ".png"))) {
                preview.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
        }
        preview.recycle();
    }

    private void exercise(Link link) {
        android.content.res.Configuration config = new android.content.res.Configuration();
        config.orientation = android.content.res.Configuration.ORIENTATION_PORTRAIT;
        PanelView panel = new PanelView(getTargetContext().createConfigurationContext(config));
        panel.attach(link, 96);
        panel.layout(0, 0, 800, 1200);
        panel.show(Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888));
        Bitmap frame = Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888);
        frame.eraseColor(0xff208080);
        panel.show(frame);
        panel.setCaret(new Rect(30, 1150, 35, 1170), new Rect(0, 0, 800, 1200));
        Bitmap target = Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888);
        for (int height : new int[]{0, 480, 600, 0, 590, 0}) {
            panel.onApplyWindowInsets(new android.view.WindowInsets.Builder()
                    .setInsets(android.view.WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, height)).build());
            target.eraseColor(0);
            panel.draw(new android.graphics.Canvas(target));
            check(target.getPixel(40, 1195) == 0xff208080, "portrait bottom moved at " + height);
        }
        panel.setCaret(new Rect(), new Rect());
        panel.showKeyboard(true);
        InputConnection a = panel.onCreateInputConnection(new EditorInfo());
        a.beginBatchEdit();
        a.setComposingText("س", 1);
        a.setComposingText("سلا", 1);
        a.setComposingText("سلام", 1);
        check("سلام".contentEquals(a.getTextBeforeCursor(20, 0)), "IME context");
        a.commitText("سلام", 1);
        a.endBatchEdit();
        a.setComposingRegion(0, 4);
        a.commitText("سلام!", 1);
        panel.setCaret(new Rect(20, 30, 22, 50), new Rect(0, 0, 800, 600));
        a.setComposingText("bo", 1);
        InputConnection b = panel.onCreateInputConnection(new EditorInfo());
        check(!a.commitText("bo", 1), "stale IME");
        b.setComposingText("boo", 1);
        b.commitText("book", 1);
        b.finishComposingText();
        b.commitText("o", 1);
        b.commitText("o", 1);
        if (!panel.mouseMode()) panel.toggleMouse();
        long t = SystemClock.uptimeMillis();
        int i = 0;
        for (int action : new int[]{0, 1, 0, 2, 1}) {
            MotionEvent event = MotionEvent.obtain(t, t + i * 12, action, i < 3 ? 100 : 150, 500, 0);
            panel.dispatchTouchEvent(event);
            event.recycle();
            if (i == 2) link.text("HOLD");
            if (i == 4) link.text("LIFT");
            i++;
        }
        for (int action : new int[]{0, 1, 0, 1}) {
            long down = t + 400 + ((i - 5) / 2) * 90;
            MotionEvent event = MotionEvent.obtain(down, down + action * 30, action, 100, 500, 0);
            panel.dispatchTouchEvent(event);
            event.recycle();
            i++;
        }
        link.text("DOUBLE");
        twoFingers(panel, t + 800, 0, 0);
        twoFingers(panel, t + 900, 80, 0);
        twoFingers(panel, t + 1700, 0, 160);
        for (int action : new int[]{0, 2, 1}) {
            MotionEvent event = MotionEvent.obtain(t + 2300, t + 2300 + i++ * 12, action,
                    action == 0 ? 100 : 150, 500, 0);
            panel.dispatchTouchEvent(event);
            event.recycle();
        }
        link.text("END");
    }

    private static void twoFingers(PanelView panel, long t, int dx, int dy) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] xy = new MotionEvent.PointerCoords[2];
        for (int j = 0; j < 2; j++) {
            props[j] = new MotionEvent.PointerProperties();
            props[j].id = j;
            props[j].toolType = MotionEvent.TOOL_TYPE_FINGER;
            xy[j] = new MotionEvent.PointerCoords();
            xy[j].x = 160 + j * 110;
            xy[j].y = 350;
        }
        int i = 0;
        for (int action : new int[]{0, 261, 2, 262, 1}) {
            if (action == 2) for (MotionEvent.PointerCoords point : xy) {
                point.x += dx;
                point.y += dy;
            }
            MotionEvent event = MotionEvent.obtain(t, t + i++ * 12, action,
                    action == 0 || action == 1 ? 1 : 2, props, xy, 0, 0, 1, 1, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
            panel.dispatchTouchEvent(event);
            event.recycle();
        }
    }
}
