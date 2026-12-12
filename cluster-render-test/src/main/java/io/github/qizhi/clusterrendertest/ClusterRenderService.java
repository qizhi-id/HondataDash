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
    /** Main thread only. Release a fallback window before its hosting Activity is destroyed. */
    private static ClusterRenderService fallback;
    /** Presentations created in this process. Tests use it to prove that nothing was shown. */
    static volatile int constructed, detachedCount;
    private static volatile boolean sessionOpen;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                sample();
            } catch (RuntimeException failure) {
                end("LIFECYCLE_FAILURE", failure.getClass().getName());
            }
        }
    };
    private DisplayManager displays;
    private File report;
    private ClusterPresentation presentation;
    private String mode = "", refusal = "", refusalDetail = "";
    private int displayId = -1, width, height, dpi, duration = DEFAULT_DURATION, index, samples;
    private long request, beginAt, renderAt, lastDraws, lastAdvance, lastChangeLog = -1000;
    private boolean active, destroyed;
    private String endOutcome, endDetail;
    private int releaseAttempts, lastStartId;
    private final Runnable confirmRelease = this::finishRelease;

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
        lastStartId = id;
        String action = intent == null ? "" : intent.getAction();
        long token = intent == null ? 0 : intent.getLongExtra("request", 0);
        if (ACTION_START.equals(action)) {
            if (active || endOutcome != null) {
                // A second Start never touches the running session or its notification.
                Timeline.log("start_ignored", "reason", "session_active");
            } else if (!intent.getBooleanExtra("ack", false)) {
                Timeline.log("start_refused", "reason", "no_parked_ack");
                State.cancelStart(token);
                quit(id);
            } else if (sessionOpen || owner == null || owner.isFinishing() || !State.claimStart(token)) {
                Timeline.log("start_refused", "reason", "cancelled_or_stale");
                State.cancelStart(token);
                quit(id);
            } else {
                request = token;
                begin(intent);
            }
        } else if (active) {
            if (ACTION_STOP.equals(action) && token == request) end("USER_STOP", "stop request");
        } else if (endOutcome == null) {
            quit(id);
        }
        return START_NOT_STICKY;
    }

    /** Leave without a session. Newer platforms still expect a foreground notification first. */
    private void quit(int startId) {
        if (Build.VERSION.SDK_INT >= 26) startForeground(NOTIFICATION, notification("未开始测试"));
        stopForeground(true);
        stopSelf(startId);
    }

    private void begin(Intent intent) {
        duration = Math.max(MIN_DURATION, Math.min(MAX_DURATION, intent.getIntExtra("duration", DEFAULT_DURATION)));
        int requested = intent.getIntExtra("display", -1);
        int expected = intent.getIntExtra("expected", -1);
        beginAt = SystemClock.elapsedRealtime();
        active = true;
        sessionOpen = true;
        report = null;
        index = 0;
        mode = "";
        displayId = -1;
        samples = 0;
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
            for (Displays.Info info : all) Timeline.log("display", "n", index, "id", info.id, "name", "display_" + info.id,
                    "flags", info.flags, "valid", info.valid, "category", info.category,
                    "size", info.width + "x" + info.height, "dpi", info.dpi, "hz", info.hz, "state", info.state,
                    "mode", info.mode, "usable", info.excluded == null, "excluded", info.excluded);
            Displays.Info chosen = choose(Displays.candidates(all), requested, expected);
            if (chosen == null) {
                end(refusal, refusalDetail);
                return;
            }
            displayId = chosen.id;
            width = chosen.width;
            height = chosen.height;
            dpi = chosen.dpi;
            Timeline.log("owner_state", "activity_started", owner != null, "sdk", Build.VERSION.SDK_INT);
            show(chosen);
        } catch (Exception failure) {
            Timeline.log("start_error", "error", failure.getClass().getName());
            end("START_FAILED", "error " + failure.getClass().getName());
            return;
        }
        scheduleSample();
    }

    /** Exactly one usable display, or the one the user picked from the usable set. Nothing is guessed. */
    private Displays.Info choose(List<Displays.Info> usable, int requested, int expected) {
        if (requested >= 0) {
            for (Displays.Info info : usable) {
                if (info.id == requested && info.id == expected) {
                    Timeline.log("select_display", "result", "explicit", "display", info.id, "candidates", usable.size());
                    return info;
                }
            }
            refusal = "SELECTED_DISPLAY_UNAVAILABLE";
            refusalDetail = "requested " + requested + " candidates " + usable.size();
        } else if (usable.size() == 1 && usable.get(0).id == expected) {
            Timeline.log("select_display", "result", "auto", "display", usable.get(0).id, "candidates", 1);
            return usable.get(0);
        } else if (usable.size() == 1) {
            refusal = "SELECTED_DISPLAY_UNAVAILABLE";
            refusalDetail = "changed since confirmation, expected " + expected;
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
        if (tryShow(independent) || !active) return;
        Activity console = owner;
        if (console == null || console.isFinishing()) {
            end("NO_OWNER_ACTIVITY", "service window rejected and console not started");
            return;
        }
        constructed++;
        mode = "ACTIVITY";
        presentation = new ClusterPresentation(console, chosen.display, "ACTIVITY");
        if (tryShow(presentation)) fallback = this;
        else if (active) end("SHOW_FAILED", "service and activity windows rejected");
    }

    private boolean tryShow(ClusterPresentation window) {
        if (expired(SystemClock.elapsedRealtime())) return false;
        if (!window.getDisplay().isValid()) {
            end("SELECTED_DISPLAY_UNAVAILABLE", "display invalid before show");
            return false;
        }
        try {
            window.show();
        } catch (RuntimeException failure) {
            Timeline.log("presentation_show", "mode", mode, "display", displayId, "result", "rejected",
                    "exception", failure.getClass().getName());
            // Never open another window until cleanup of the rejected one is confirmed.
            if (window.release()) presentation = null;
            else end("SHOW_FAILED", "could not release rejected window immediately");
            return false;
        }
        window.view.caption = "id=" + displayId + "  " + width + "x" + height + "  " + dpi + "dpi";
        Timeline.log("presentation_show", "mode", mode, "display", displayId, "result", "ok");
        State.update(State.Step.STARTING, "正在等待显示器 id=" + displayId + " 绘制首帧", -1);
        return true;
    }

    private boolean expired(long now) {
        if (now - beginAt >= duration * 1000L) {
            end("TIMEOUT", "limit " + duration + " s");
            return true;
        }
        if (State.current.step == State.Step.STARTING && now - beginAt >= ATTACH_WAIT_MS) {
            end("ATTACH_TIMEOUT", "no visible frame confirmed before deadline");
            return true;
        }
        return false;
    }

    private void scheduleSample() {
        if (!active) return;
        long now = SystemClock.elapsedRealtime();
        if (expired(now)) return;
        long bound = State.current.step == State.Step.STARTING ? ATTACH_WAIT_MS : duration * 1000L;
        handler.postDelayed(tick, Math.min(TICK_MS, beginAt + bound - now));
    }

    private void sample() {
        if (!active) return;
        ClusterPresentation window = presentation;
        long now = SystemClock.elapsedRealtime();
        if (expired(now)) return;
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
                // The console changed the state even if the STOP intent failed to arrive.
                end("USER_STOP", "console stop request");
            } else if (step != State.Step.STARTING && step != State.Step.RENDERING) {
                end("LIFECYCLE_FAILURE", "console state " + step);
            } else if (snapshot.attached && snapshot.visibility != View.VISIBLE) {
                end("WINDOW_HIDDEN", "visibility " + snapshot.visibility + " mode " + mode
                        + " activity_started " + (owner != null));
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
                }
            } else if (step == State.Step.RENDERING) {
                if (!snapshot.attached || !snapshot.token || !snapshot.showing) {
                    end("DETACHED", snapshot.describe());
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
            }
        } else {
            end("LIFECYCLE_FAILURE", "missing presentation");
        }
        scheduleSample();
    }

    /** Stop sampling immediately. Keep the session reserved until cleanup is confirmed. */
    private void end(String outcome, String detail) {
        if (!active) return;
        active = false;
        if (fallback == this) fallback = null;
        handler.removeCallbacks(tick);
        endOutcome = outcome;
        endDetail = detail;
        releaseAttempts = 0;
        finishRelease();
    }

    private void finishRelease() {
        if (endOutcome == null) return;
        ClusterPresentation window = presentation;
        boolean clear = window == null || window.release();
        if (!clear && ++releaseAttempts <= 5) {
            // A platform may complete dismissal on the next trip through the main looper.
            State.update(State.Step.STOPPING, "正在确认测试窗口已移除", -1);
            handler.postDelayed(confirmRelease, 100);
            return;
        }
        String outcome = clear ? endOutcome : "RELEASE_FAILED";
        String detail = clear ? endDetail : "unconfirmed window removal after " + endOutcome;
        endOutcome = null;
        if (clear) {
            presentation = null;
            live = Live.NONE;
            sessionOpen = false;
        } else {
            // The window may still belong to this process. Do not permit another one.
            Timeline.log("presentation_release_error", "display", displayId, "error", "unconfirmed_detach");
        }
        long now = SystemClock.elapsedRealtime();
        long frames = window == null ? 0 : window.view.draws;
        long total = now - beginAt, rendered = renderAt == 0 ? 0 : now - renderAt;
        Timeline.log("session_end", "n", index, "outcome", outcome, "detail", detail, "frames", frames,
                "mode", mode, "display", displayId, "total_ms", total, "render_ms", rendered,
                "activity_started", owner != null);
        try {
            displays.unregisterDisplayListener(this);
        } catch (RuntimeException ignored) {
            // Already unregistered by the platform.
        }
        try {
            MainActivity.writeSession(report, index, outcome, detail, frames, mode, displayId, total, rendered, duration);
        } catch (Exception failure) {
            Timeline.log("session_file_error", "error", failure.getClass().getName());
        }
        State.ended(outcome, clear ? MainActivity.outcomeText(outcome, duration)
                : "无法确认测试窗口已移除，请结束本工具，勿继续测试",
                MainActivity.summaryText(outcome, detail, frames, mode, displayId, total, rendered, duration));
        if (!destroyed) {
            stopForeground(true);
            stopSelf(lastStartId);
        }
    }

    static void ownerStarted(Activity activity) {
        owner = activity;
        Timeline.log("activity_start", "sdk", Build.VERSION.SDK_INT);
    }

    static void ownerStopped(Activity activity) {
        if (owner == activity) {
            owner = null;
            State.cancelStart(State.requestId());
            if (fallback != null && (activity.isFinishing() || activity.isChangingConfigurations())) {
                fallback.end("WINDOW_HIDDEN", "hosting activity closing");
            }
        }
        Timeline.log("activity_stop");
    }

    @Override
    public void onDisplayAdded(int id) {
        if (!active) return;
        Timeline.log("display_added", "id", id);
    }

    @Override
    public void onDisplayRemoved(int id) {
        if (!active) return;
        boolean selected = id == displayId;
        Timeline.log("display_removed", "id", id, "selected", selected);
        if (selected) end("DISPLAY_REMOVED", "display listener");
    }

    @Override
    public void onDisplayChanged(int id) {
        if (!active) return;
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
        destroyed = true;
        handler.removeCallbacks(tick);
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
        PendingIntent stop = PendingIntent.getService(this, (int) request,
                new Intent(this, ClusterRenderService.class).setAction(ACTION_STOP).putExtra("request", request), flags);
        builder.setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle("Cluster Render Test")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止测试", stop);
        return builder.build();
    }
}
