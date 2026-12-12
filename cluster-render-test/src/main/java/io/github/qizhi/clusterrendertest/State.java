package io.github.qizhi.clusterrendertest;

import java.io.File;

/** One immutable view for the service, export worker and recreated console activities. */
final class State {
    enum Step {
        IDLE, STARTING, RENDERING, STOPPING, PACKING, VERIFYING, READY,
        PERMISSION, PICKER, EXPORTING, SYNCING, EXPORT_VERIFYING, SUCCESS, ERROR
    }
    static volatile State current = new State(Step.IDLE, null, false, "尚未测试", -1, "", "", "");
    final Step step;
    final File directory;
    final boolean validated;
    final String message, summary, destination;
    /** Progress in percent, or -1 while indeterminate. */
    final int percent;
    /** Outcome of the most recent render session. Empty until the first session ends. */
    final String outcome;
    private State(Step step, File directory, boolean validated, String message,
                  int percent, String outcome, String summary, String destination) {
        this.step = step;
        this.directory = directory;
        this.validated = validated;
        this.message = message;
        this.percent = percent;
        this.outcome = outcome;
        this.summary = summary;
        this.destination = destination;
    }
    boolean busy() {
        return step != Step.IDLE && step != Step.READY && step != Step.SUCCESS && step != Step.ERROR;
    }
    boolean canSave() { return validated && !busy(); }
    boolean active() {
        return step == Step.STARTING || step == Step.RENDERING || step == Step.STOPPING;
    }

    /** A session joins the report that the service has already opened. */
    static synchronized boolean begin(File directory) {
        if (current.busy()) return false;
        current = new State(Step.STARTING, directory, false, "正在准备显示", -1, "", "", "");
        return true;
    }
    /** The report is open from here on, also when the session is refused before any window exists. */
    static synchronized void attach(File directory) {
        if (current.busy() || directory.equals(current.directory)) return;
        current = new State(Step.IDLE, directory, false, current.message, -1, current.outcome, current.summary, "");
    }
    static synchronized void rendering(String message) {
        if (current.step != Step.STARTING) return;
        current = new State(Step.RENDERING, current.directory, false, message, -1, "", "", "");
    }
    static synchronized boolean stop() {
        if (!current.active() || current.step == Step.STOPPING) return false;
        update(Step.STOPPING, "正在停止", -1);
        return true;
    }
    /** The session is over. The raw report stays open for more sessions until it is packed. */
    static synchronized void ended(String outcome, String message, String summary) {
        State s = current;
        current = new State(Step.IDLE, s.directory, false, message, -1, outcome, summary, "");
    }
    static synchronized void update(Step step, String message, int percent) {
        State s = current;
        current = new State(step == null ? s.step : step, s.directory, s.validated,
                message, Math.min(99, percent), s.outcome, s.summary, "");
    }
    static synchronized void preparing(File directory, boolean restoring) {
        current = new State(restoring ? Step.VERIFYING : Step.PACKING, directory, false,
                restoring ? "正在复核最近报告" : "正在整理原始数据", -1, current.outcome, "", "");
    }
    static synchronized void ready(File dir, String summary) {
        current = new State(Step.READY, dir, true, "整理完成，报告校验通过", 100, current.outcome, summary, "");
    }
    static synchronized void failed(String message, boolean keepValidated) {
        State s = current;
        current = new State(Step.ERROR, s.directory, keepValidated && s.validated,
                message, -1, s.outcome, s.summary, "");
    }
    static synchronized boolean reserve(Step step, String message) {
        if (!current.canSave()) return false;
        update(step, message, -1);
        return true;
    }
    static synchronized void success(String destination, long size, String hash) {
        State s = current;
        current = new State(Step.SUCCESS, s.directory, true,
                "保存校验通过。如用 U 盘，请先安全弹出再拔出", 100,
                s.outcome, s.summary, destination + "\n" + size + " 字节 · SHA256\n" + hash);
    }
}
