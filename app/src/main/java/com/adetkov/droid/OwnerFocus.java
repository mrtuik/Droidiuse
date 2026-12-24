package com.adetkov.droid;

import android.annotation.SuppressLint;
import android.os.Build;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Android 13: keeps the phone's focus, and with it the keyboard, on the owner's screen while the agent uses its hidden
 * display ([VdHelper]). Android 14 and later do it themselves, with the display's STEAL_TOP_FOCUS_DISABLED flag.
 *
 * - The agent's taps and swipes are made here, as touches that leave the focus where it is. `input` (android-guard)
 *   leaves each as a file, "tap.N", in the display's folder; the file goes once it's done.
 * - An app opening on the hidden display takes the focus, so it's given back at once. (An untrusted display never takes
 *   it, but there every screen an ordinary app opens goes to the owner's.)
 * - Keys need the focus, so it stays while the agent types (`input` keeps a file, "keys", meanwhile) or Watch does.
 */
@SuppressLint("PrivateApi")  // as in VdHelper
final class OwnerFocus {
    static final boolean NEEDED = Build.VERSION.SDK_INT < 34;
    /** A touch's flags: MotionEvent.FLAG_NO_FOCUS_CHANGE, which Android hides. */
    static final int TOUCH_FLAGS = NEEDED ? 0x40 : 0;

    private static final long TYPING_MS = 150;   // after one of Watch's keys: the next may follow
    private static final long KEYS_MS = 10_000;  // a "keys" older than this was left by an `input` that was killed

    /** When Watch last pressed a key on the hidden display. */
    static volatile long lastKey;

    private final Display owner;
    private final int displayId;
    private final File dir, keys;
    private final Object tasks;
    private final Method focusedTask;

    private OwnerFocus(Display owner, int displayId, File dir) throws ReflectiveOperationException {
        this.owner = owner;
        this.displayId = displayId;
        this.dir = dir;
        keys = new File(dir, "keys");
        tasks = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
        focusedTask = tasks.getClass().getMethod(Build.VERSION.SDK_INT >= 31 ? "getFocusedRootTaskInfo" : "getFocusedStackInfo");
    }

    /** Looks after the focus for as long as this helper runs. */
    static void keep(Display owner, int displayId, File dir) throws ReflectiveOperationException {
        OwnerFocus focus = new OwnerFocus(owner, displayId, dir);
        Thread t = new Thread(focus::run, "owner-focus");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        String failed = null;
        while (true) {
            try {
                String[] taps = dir.list((d, name) -> name.startsWith("tap."));
                if (taps != null) for (String tap : taps) touch(new File(dir, tap));
                if (taken() && !typing() && owner.getState() == Display.STATE_ON) {
                    VdHelper.key(KeyEvent.KEYCODE_UNKNOWN, Display.DEFAULT_DISPLAY);  // does nothing, but the focus goes where a key does
                    SystemClock.sleep(50);  // until it has
                }
            } catch (Exception e) {
                String why = "focus: " + VdHelper.cause(e);
                if (!why.equals(failed)) System.out.println(why);
                failed = why;
            }
            SystemClock.sleep(20);
        }
    }

    private boolean taken() throws ReflectiveOperationException {
        Object task = focusedTask.invoke(tasks);
        return task != null && task.getClass().getField("displayId").getInt(task) == displayId;
    }

    private boolean typing() {
        return SystemClock.uptimeMillis() - lastKey < TYPING_MS || System.currentTimeMillis() - keys.lastModified() < KEYS_MS;
    }

    /** "X Y" is a tap, "X1 Y1 X2 Y2 [MS]" a swipe, as `input` takes them. */
    private void touch(File f) throws IOException {
        try {
            String[] a = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim().split(" ");
            float x = Float.parseFloat(a[0]), y = Float.parseFloat(a[1]);
            boolean swipe = a.length > 2;
            float x2 = swipe ? Float.parseFloat(a[2]) : x, y2 = swipe ? Float.parseFloat(a[3]) : y;
            long ms = !swipe ? 0 : a.length > 4 ? Long.parseLong(a[4]) : 300;
            long down = SystemClock.uptimeMillis();
            VdHelper.touch(MotionEvent.ACTION_DOWN, down, x, y, displayId);
            for (long t; (t = SystemClock.uptimeMillis() - down) < ms; SystemClock.sleep(8))
                VdHelper.touch(MotionEvent.ACTION_MOVE, down, x + (x2 - x) * t / ms, y + (y2 - y) * t / ms, displayId);
            if (swipe) VdHelper.touch(MotionEvent.ACTION_MOVE, down, x2, y2, displayId);
            VdHelper.touch(MotionEvent.ACTION_UP, down, x2, y2, displayId);
        } finally {
            f.delete();
        }
    }
}
