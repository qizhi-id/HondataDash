package io.github.qizhi.clusterrendertest;

import android.app.Activity;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import java.io.File;
import java.util.List;

/**
 * Foreground service that runs one bounded render session at a time.
 * It never reacquires a display and never keeps a window that stopped drawing.
 */
public class ClusterRenderService extends Service implements DisplayManager.DisplayListener {
    static final String ACTION_START = "start", ACTION_STOP = "stop";
    static final int MIN_DURATION = 15, MAX_DURATION = 120, DEFAULT_DURATION = 60;
    // A window must attach and draw within this time, and keep drawing at least this often.
    static final long ATTACH_WAIT_MS = 5000, TICK_MS = 500, STALL_MS = 8000;
    private static final int NOTIFICATION = 109, SAMPLE_EVERY = 2;

    /** Latest sampler values. Written on the main thread, read by the console and tests. */
    static final class Live {
        static final Live NONE = new Live("", -1, 0, 0, -1, false, false);
        final String mode;
        final int displayId, visibility;
        final long frames, renderedMs;
        final boolean attached, token;

        private Live(String mode, int displayId, long frames, long renderedMs, int visibility,
                     boolean attached, boolean token) {
            this.mode = mode;
            this.displayId = displayId;
            this.frames = frames;
            this.renderedMs = renderedMs;
            this.visibility = visibility;
            this.attached = attached;
            this.token = token;
        }
    }
    static volatile Live live = Live.NONE;
    /** The console activity between its onStart and onStop. The fallback window needs it. */
    static volatile Activity owner;
    /** Presentations created in this process. Tests use it to prove that nothing was shown. */
    static volatile int constructed;
    private static volatile boolean sessionOpen;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            sample();
        }
    };
    private DisplayManager displays;
    private File report;
    private ClusterPresentation presentation;
    private String mode = "", refusal = "", refusalDetail = "";
    private int displayId = -1, width, height, dpi, duration = DEFAULT_DURATION, index, samples, stopping;
    private long beginAt, renderAt, lastDraws, lastAdvance, lastChangeLog = -1000;
    private boolean active, removed;

    static boolean sessionOpen() { return sessionOpen; }

    @Override
    public void onCreate() {
        super.onCreate();
        displays = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Timeline.log("service_create");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? "" : intent.getAction();
        if (ACTION_START.equals(action)) {
            if (active) {
                // A second Start never touches the running session or its notification.
                Timeline.log("start_ignored", "reason", "session_active");
            } else if (State.current.busy()) {
                Timeline.log("start_refused", "reason", "busy", "step", State.current.step);
                quit();
            } else {
                begin(intent);
            }
        } else if (active) {
            if (ACTION_STOP.equals(action)) end("USER_STOP", "stop request");
        } else {
            quit();
        }
        return START_NOT_STICKY;
    }

    /** Leave without a session. Newer platforms still expect a foreground notification first. */
    private void quit() {
        if (Build.VERSION.SDK_INT >= 26) startForeground(NOTIFICATION, notification("未开始测试"));
        stopForeground(true);
        stopSelf();
    }

    private void begin(Intent intent) {
        if (!intent.getBooleanExtra("ack", false)) {
            Timeline.log("start_refused", "reason", "no_parked_ack");
            quit();
            return;
        }
        duration = Math.max(MIN_DURATION, Math.min(MAX_DURATION, intent.getIntExtra("duration", DEFAULT_DURATION)));
        int requested = intent.getIntExtra("display", -1);
        beginAt = SystemClock.elapsedRealtime();
        active = true;
        sessionOpen = true;
        removed = false;
        samples = 0;
        stopping = 0;
        lastDraws = 0;
        renderAt = 0;
        lastAdvance = 0;
        try {
            startForeground(NOTIFICATION, notification("正在准备显示"));
            displays.registerDisplayListener(this, handler);
            report = MainActivity.openReport(this);
            State.attach(report);
            index = Timeline.sessions(report) + 1;
            Timeline.log("session_begin", "n", index, "duration", duration, "select", requested,
                    "sdk", Build.VERSION.SDK_INT, "activity_started", owner != null);
            List<Displays.Info> all = Displays.inventory(displays);
            MainActivity.writeInventory(report, index, all);
            for (Displays.Info info : all) Timeline.log("display", "n", index, "id", info.id, "name", info.name,
                    "flags", info.flags, "valid", info.valid, "category", info.category,
                    "size", info.width + "x" + info.height, "dpi", info.dpi, "hz", info.hz, "state", info.state,
                    "mode", info.mode, "usable", info.excluded == null, "excluded", info.excluded);
            Displays.Info chosen = choose(Displays.candidates(all), requested);
            if (chosen == null) {
                end(refusal, refusalDetail);
                return;
            }
            displayId = chosen.id;
            width = chosen.width;
            height = chosen.height;
            dpi = chosen.dpi;
            Timeline.log("owner_state", "activity_started", owner != null, "sdk", Build.VERSION.SDK_INT);
            if (!State.begin(report)) {
                end("START_FAILED", "console is busy");
                return;
            }
            show(chosen);
        } catch (Exception failure) {
            Timeline.log("start_error", "error", failure.getClass().getName(), "message", failure.getMessage());
            end("START_FAILED", "error " + failure.getClass().getName());
            return;
        }
        handler.postDelayed(tick, TICK_MS);
    }

    /** Exactly one usable display, or the one the user picked from the usable set. Nothing is guessed. */
    private Displays.Info choose(List<Displays.Info> usable, int requested) {
        if (requested >= 0) {
            for (Displays.Info info : usable) {
                if (info.id == requested) {
                    Timeline.log("select_display", "result", "explicit", "display", info.id, "candidates", usable.size());
                    return info;
                }
            }
            refusal = "SELECTED_DISPLAY_UNAVAILABLE";
            refusalDetail = "requested " + requested + " candidates " + usable.size();
        } else if (usable.size() == 1) {
            Timeline.log("select_display", "result", "auto", "display", usable.get(0).id, "candidates", 1);
            return usable.get(0);
        } else if (usable.isEmpty()) {
            refusal = "NO_PRESENTATION_DISPLAY";
            refusalDetail = "presentation displays 0";
        } else {
            refusal = "AMBIGUOUS_DISPLAY";
            refusalDetail = "presentation displays " + usable.size();
        }
        Timeline.log("select_display", "result", refusal, "candidates", usable.size(), "requested", requested);
        return null;
    }

    /** Try the service's own window first. Without a window token the platform rejects it. */
    private void show(Displays.Info chosen) {
        constructed++;
        ClusterPresentation independent = new ClusterPresentation(this, chosen.display, "SERVICE");
        mode = "SERVICE";
        presentation = independent;
        if (tryShow(independent)) return;
        Activity console = owner;
        if (console == null) {
            end("NO_OWNER_ACTIVITY", "service window rejected and console not started");
            return;
        }
        constructed++;
        mode = "ACTIVITY";
        presentation = new ClusterPresentation(console, chosen.display, "ACTIVITY");
        if (!tryShow(presentation)) end("SHOW_FAILED", "service and activity windows rejected");
    }

    private boolean tryShow(ClusterPresentation window) {
        try {
            window.show();
            window.view.caption = "id=" + displayId + "  " + width + "x" + height + "  " + dpi + "dpi";
            Timeline.log("presentation_show", "mode", mode, "display", displayId, "result", "ok");
            State.update(State.Step.STARTING, "正在显示到显示器 id=" + displayId, -1);
            return true;
        } catch (RuntimeException failure) {
            Timeline.log("presentation_show", "mode", mode, "display", displayId, "result", "rejected",
                    "exception", failure.getClass().getName(), "message", failure.getMessage());
            window.release();
            presentation = null;
            return false;
        }
    }

    private void sample() {
        if (!active) return;
        ClusterPresentation window = presentation;
        long now = SystemClock.elapsedRealtime();
        if (window != null) {
            ClusterPresentation.Snapshot snapshot = window.snapshot();
            samples++;
            live = new Live(mode, displayId, snapshot.draws, renderAt == 0 ? 0 : now - renderAt,
                    snapshot.visibility, snapshot.attached, snapshot.token);
            if (samples % SAMPLE_EVERY == 0) {
                Timeline.log("render_sample", "n", index, "step", State.current.step, "frames", snapshot.draws,
                        "attached", snapshot.attached, "token", snapshot.token, "visibility", snapshot.visibility,
                        "mode", mode, "activity_started", owner != null);
            }
            State.Step step = State.current.step;
            if (step == State.Step.STOPPING) {
                // The console asked to stop. Its intent follows at once; otherwise end here anyway.
                if (++stopping >= 4) end("USER_STOP", "stop intent not delivered");
            } else if (step != State.Step.STARTING && step != State.Step.RENDERING) {
                end("LIFECYCLE_FAILURE", "console state " + step);
            } else if (step == State.Step.STARTING) {
                if (snapshot.drawn()) {
                    renderAt = now;
                    lastAdvance = now;
                    lastDraws = snapshot.draws;
                    State.rendering("正在渲染测试图案 · 显示器 id=" + displayId + " · "
                            + ("SERVICE".equals(mode) ? "服务独立窗口" : "前台界面窗口"));
                    Timeline.log("session_rendering", "n", index, "mode", mode, "display", displayId,
                            "wait_ms", now - beginAt, "size", snapshot.width + "x" + snapshot.height,
                            "visibility", snapshot.visibility, "activity_started", owner != null);
                    startForeground(NOTIFICATION, notification("正在渲染测试图案，" + duration + " 秒后自动停止"));
                } else if (now - beginAt >= ATTACH_WAIT_MS) {
                    end("ATTACH_TIMEOUT", snapshot.describe());
                    return;
                }
            } else if (step == State.Step.RENDERING) {
                if (!snapshot.attached || !snapshot.token) {
                    end(removed ? "DISPLAY_REMOVED" : "DETACHED", snapshot.describe());
                    return;
                }
                if (snapshot.visibility != View.VISIBLE) {
                    end("WINDOW_HIDDEN", "visibility " + snapshot.visibility + " mode " + mode
                            + " activity_started " + (owner != null));
                    return;
                }
                if (snapshot.draws == lastDraws) {
                    if (now - lastAdvance >= STALL_MS) {
                        end("FRAME_STALL", snapshot.describe());
                        return;
                    }
                } else {
                    lastDraws = snapshot.draws;
                    lastAdvance = now;
                }
                if (now - beginAt >= duration * 1000L) {
                    end("TIMEOUT", "limit " + duration + " s");
                    return;
                }
            }
        }
        handler.postDelayed(tick, TICK_MS);
    }

    /** The only way a session ends. The window is always released before the outcome is reported. */
    private void end(String outcome, String detail) {
        if (!active) return;
        active = false;
        sessionOpen = false;
        handler.removeCallbacks(tick);
        long now = SystemClock.elapsedRealtime();
        ClusterPresentation window = presentation;
        presentation = null;
        long frames = window == null ? 0 : window.view.draws;
        long total = now - beginAt, rendered = renderAt == 0 ? 0 : now - renderAt;
        Timeline.log("session_end", "n", index, "outcome", outcome, "detail", detail, "frames", frames,
                "mode", mode, "display", displayId, "total_ms", total, "render_ms", rendered,
                "activity_started", owner != null);
        if (window != null) window.release();
        try {
            displays.unregisterDisplayListener(this);
        } catch (RuntimeException ignored) {
            // Already unregistered by the platform.
        }
        live = Live.NONE;
        try {
            MainActivity.writeSession(report, index, outcome, detail, frames, mode, displayId, total, rendered, duration);
        } catch (Exception failure) {
            Timeline.log("session_file_error", "error", failure.getClass().getName());
        }
        State.ended(outcome, MainActivity.outcomeText(outcome, duration),
                MainActivity.summaryText(outcome, detail, frames, mode, displayId, total, rendered, duration));
        stopForeground(true);
        stopSelf();
    }

    static void ownerStarted(Activity activity) {
        owner = activity;
        Timeline.log("activity_start", "sdk", Build.VERSION.SDK_INT);
    }

    static void ownerStopped(Activity activity) {
        if (owner == activity) owner = null;
        Timeline.log("activity_stop");
    }

    @Override
    public void onDisplayAdded(int id) {
        Timeline.log("display_added", "id", id);
    }

    @Override
    public void onDisplayRemoved(int id) {
        boolean selected = active && id == displayId;
        Timeline.log("display_removed", "id", id, "selected", selected);
        if (selected) {
            removed = true;
            end("DISPLAY_REMOVED", "display listener");
        }
    }

    @Override
    public void onDisplayChanged(int id) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastChangeLog < 1000) return;
        lastChangeLog = now;
        Timeline.log("display_changed", "id", id, "selected", active && id == displayId);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Timeline.log("service_task_removed");
        if (active) end("TASK_REMOVED", "console task removed");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (active) end("SERVICE_DESTROYED", "service destroyed");
        try {
            displays.unregisterDisplayListener(this);
        } catch (RuntimeException ignored) {
            // Already unregistered at the end of the session.
        }
        Timeline.log("service_destroy");
        super.onDestroy();
    }

    private Notification notification(String text) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? MainActivity.Modern26.notification(this) : new Notification.Builder(this);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), flags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ClusterRenderService.class).setAction(ACTION_STOP), flags);
        builder.setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle("Cluster Render Test")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止测试", stop);
        return builder.build();
    }
}
