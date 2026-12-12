package io.github.qizhi.clusterrendertest;

import android.annotation.TargetApi;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Display;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Display inventory and the only rule that chooses a Presentation target. */
final class Displays {
    static final String CATEGORY = DisplayManager.DISPLAY_CATEGORY_PRESENTATION;

    /** One display as the public API reports it. Display.getType() is not public. Log values are single tokens. */
    static final class Info {
        final Display display;
        final String name;
        final int id, flags, width, height, dpi, rotation;
        final boolean valid, category;
        final float hz;
        final String state, mode;
        /** Null when the display is a usable target, otherwise why it was excluded. */
        final String excluded;

        private Info(Display display, boolean category, String excluded) {
            this.display = display;
            this.category = category;
            this.excluded = excluded;
            id = display.getDisplayId();
            name = display.getName();
            flags = display.getFlags();
            valid = display.isValid();
            Point size = new Point();
            display.getRealSize(size);
            width = size.x;
            height = size.y;
            DisplayMetrics metrics = new DisplayMetrics();
            display.getMetrics(metrics);
            dpi = metrics.densityDpi;
            hz = display.getRefreshRate();
            rotation = display.getRotation();
            state = Build.VERSION.SDK_INT >= 20 ? Api20.state(display) : "n/a";
            mode = Build.VERSION.SDK_INT >= 23 ? Api23.mode(display) : "n/a";
        }

        String line() {
            // A wireless display's user-chosen name may identify its owner. Keep it on the console only.
            return "id=" + id + " name=display_" + id + " flags=" + flags
                    + " valid=" + valid + " category=" + category + " size=" + width + "x" + height
                    + " dpi=" + dpi + " hz=" + hz + " rotation=" + rotation + " state=" + state
                    + " mode=" + mode + (excluded == null ? " usable=true" : " usable=false excluded=" + excluded);
        }
    }

    /** Every display, each marked as usable or with the reason it is never a target. */
    static List<Info> inventory(DisplayManager manager) {
        Set<Integer> category = new HashSet<>();
        for (Display display : manager.getDisplays(CATEGORY)) category.add(display.getDisplayId());
        List<Info> all = new ArrayList<>();
        for (Display display : manager.getDisplays(null)) {
            boolean member = category.contains(display.getDisplayId());
            all.add(new Info(display, member, exclusion(display, member)));
        }
        return all;
    }

    static List<Info> candidates(List<Info> all) {
        List<Info> usable = new ArrayList<>();
        for (Info info : all) {
            if (info.excluded == null) usable.add(info);
        }
        return usable;
    }

    /** Exclude the main display, dead, non-presentation and private displays. Nothing else is guessed. */
    private static String exclusion(Display display, boolean category) {
        if (display.getDisplayId() == Display.DEFAULT_DISPLAY) return "DEFAULT_DISPLAY";
        if (!display.isValid()) return "INVALID";
        if (!category) return "NOT_PRESENTATION_CATEGORY";
        if (Build.VERSION.SDK_INT >= 19 && Api19.privateDisplay(display)) return "FLAG_PRIVATE";
        return null;
    }

    @android.annotation.TargetApi(19)
    private static final class Api19 {
        static boolean privateDisplay(Display display) {
            return (display.getFlags() & Display.FLAG_PRIVATE) != 0;
        }
    }

    @android.annotation.TargetApi(20)
    private static final class Api20 {
        static String state(Display display) {
            switch (display.getState()) {
                case Display.STATE_OFF: return "off";
                case Display.STATE_ON: return "on";
                case Display.STATE_DOZE: return "doze";
                default: return "state" + display.getState();
            }
        }
    }

    @android.annotation.TargetApi(23)
    private static final class Api23 {
        static String mode(Display display) {
            Display.Mode mode = display.getMode();
            return mode.getPhysicalWidth() + "x" + mode.getPhysicalHeight() + "@" + (int) mode.getRefreshRate();
        }
    }
}
