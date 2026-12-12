package io.github.qizhi.clusterprobe;

import java.io.File;

/** One immutable view for service, export worker and recreated activities. */
final class Session {
    enum Step {
        IDLE, INITIALIZING, COLLECTING, STOPPING, PACKING, VERIFYING, READY,
        PERMISSION, PICKER, EXPORTING, SYNCING, EXPORT_VERIFYING, SUCCESS, ERROR
    }
    static volatile Session current = new Session(Step.IDLE, null, false, "尚未采集", -1, "", "");
    final Step step;
    final File directory;
    final boolean validated;
    final String message, summary, destination;
    final int percent;
    private Session(Step step, File directory, boolean validated, String message,
                    int percent, String summary, String destination) {
        this.step = step;
        this.directory = directory;
        this.validated = validated;
        this.message = message;
        this.percent = percent;
        this.summary = summary;
        this.destination = destination;
    }
    boolean busy() {
        return step != Step.IDLE && step != Step.READY && step != Step.SUCCESS && step != Step.ERROR;
    }
    boolean canSave() { return validated && !busy(); }
    boolean active() { return step == Step.INITIALIZING || step == Step.COLLECTING; }

    static synchronized boolean beginCapture() {
        if (current.busy()) return false;
        current = new Session(Step.INITIALIZING, null, false, "正在启动诊断", -1, "", "");
        return true;
    }
    static synchronized void started(File directory) {
        current = new Session(current.step, directory, false, "正在准备静态采集", -1, "", "");
    }
    static synchronized boolean stop() {
        if (!current.active()) return false;
        update(Step.STOPPING, "正在停止采集，等待最后一组快照", -1);
        return true;
    }
    static synchronized void scan(String message) {
        if (current.step == Step.INITIALIZING) update(Step.INITIALIZING, message, -1);
    }
    static synchronized void collecting(String message) {
        if (current.active()) update(Step.COLLECTING, message, -1);
    }
    static synchronized void update(Step step, String message, int percent) {
        Session s = current;
        current = new Session(step == null ? s.step : step, s.directory, s.validated,
                message, Math.min(99, percent), s.summary, "");
    }
    static synchronized void preparing(File directory, boolean restoring) {
        current = new Session(restoring ? Step.VERIFYING : Step.PACKING, directory, false,
                restoring ? "正在复核最近报告" : "正在整理原始数据", -1, "", "");
    }
    static synchronized void ready(File dir, String summary) {
        current = new Session(Step.READY, dir, true, "整理完成，报告校验通过", 100, summary, "");
    }
    static synchronized void failed(String message, boolean keepValidated) {
        Session s = current;
        current = new Session(Step.ERROR, s.directory, keepValidated && s.validated,
                message, -1, s.summary, "");
    }
    static synchronized boolean reserve(Step step, String message) {
        if (!current.canSave()) return false;
        update(step, message, -1);
        return true;
    }
    static synchronized void success(String destination, long size, String hash) {
        Session s = current;
        current = new Session(Step.SUCCESS, s.directory, true,
                "保存校验通过。如用 U 盘，请先安全弹出再拔出", 100,
                s.summary, destination + "\n" + size + " 字节 · SHA256\n" + hash);
    }
}
