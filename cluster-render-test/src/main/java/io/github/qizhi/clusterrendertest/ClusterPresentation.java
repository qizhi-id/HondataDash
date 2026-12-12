package io.github.qizhi.clusterrendertest;

import android.app.Presentation;
import android.content.Context;
import android.os.IBinder;
import android.view.Display;
import android.view.View;
import android.view.Window;

/** A public-API Presentation that reports what really happened to its window. */
final class ClusterPresentation extends Presentation implements TestPatternView.Events {
    /** Window facts at one moment, read on the main thread. */
    static final class Snapshot {
        final boolean attached, token, showing;
        final long draws;
        final int visibility;
        final int width, height;

        Snapshot(boolean attached, boolean token, boolean showing, long draws, int visibility, int width, int height) {
            this.attached = attached;
            this.token = token;
            this.showing = showing;
            this.draws = draws;
            this.visibility = visibility;
            this.width = width;
            this.height = height;
        }

        /** Attached, drawn at a real size and accepted by the window manager. Not: visible on glass. */
        boolean drawn() {
            return attached && token && showing && visibility == View.VISIBLE
                    && draws > 0 && width > 0 && height > 0;
        }

        String describe() {
            return "attached=" + attached + " token=" + token + " showing=" + showing
                    + " visibility=" + visibility + " draws=" + draws + " size=" + width + "x" + height;
        }
    }

    static final Snapshot NONE = new Snapshot(false, false, false, 0, -1, 0, 0);

    final String mode;
    final int displayId;
    final TestPatternView view;
    private boolean attempted, started, shown;

    ClusterPresentation(Context outer, Display display, String mode) {
        super(outer, display);
        this.mode = mode;
        displayId = display.getDisplayId();
        view = new TestPatternView(getContext(), this);
        setContentView(view);
    }

    @Override
    public void show() {
        attempted = true;
        super.show();
        shown = true;
    }

    @Override
    protected void onStart() {
        started = true;
        super.onStart();
        Timeline.log("presentation_onstart", "mode", mode, "display", displayId);
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        Timeline.log("presentation_onstop", "mode", mode, "display", displayId);
    }

    @Override
    public void onDisplayRemoved() {
        Timeline.log("presentation_display_removed", "mode", mode, "display", displayId);
        super.onDisplayRemoved();
    }

    @Override
    public void onDisplayChanged() {
        Timeline.log("presentation_display_changed", "mode", mode, "display", displayId);
        super.onDisplayChanged();
    }

    @Override
    public void event(String name, Object... pairs) {
        if ("presentation_detach".equals(name)) ClusterRenderService.detachedCount++;
        Object[] all = new Object[pairs.length + 4];
        all[0] = "mode";
        all[1] = mode;
        all[2] = "display";
        all[3] = displayId;
        System.arraycopy(pairs, 0, all, 4, pairs.length);
        Timeline.log(name, all);
    }

    Snapshot snapshot() {
        if (!attempted) return NONE;
        Window window = getWindow();
        View decor = window.getDecorView();
        IBinder token = decor.getWindowToken();
        return new Snapshot(view.attached, token != null, isShowing(), view.draws,
                decor.getWindowVisibility(), view.drawnWidth, view.drawnHeight);
    }

    /** A dismissal request is not evidence that the window has detached. */
    boolean release() {
        view.stopDrawing();
        if (!attempted) return true;
        try {
            if (shown || view.attached) {
                dismiss();
            } else if (started) {
                // show() failed after onStart() registered the framework's own listener.
                onStop();
            }
            Snapshot after = snapshot();
            // A rejected show() can leave a visible decor that never had a window token.
            return !started && !after.attached && !after.token && (!shown || !after.showing);
        } catch (RuntimeException failure) {
            Timeline.log("presentation_release_error", "mode", mode, "display", displayId,
                    "error", failure.getClass().getName());
            return false;
        }
    }
}
