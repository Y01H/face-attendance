package cn.weishi.attendance.service;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.model.Records.Event;

/** 仅识别模式下，跟踪当前画面已确认的人。识别线程和发送线程共享状态，HTTP 在锁外执行。 */
final class RecognitionQueue {
    private final long since;
    private final String deviceId;
    private final String punchType;
    private Event current;
    private long lastConfirmedAt;
    private boolean scheduled;
    private boolean finished;
    private String status = "等待确认识别结果";

    RecognitionQueue(AppConfig config) {
        since = config.thirdPartySince();
        deviceId = config.text("device-id", "terminal-001");
        punchType = config.text("punch-type", "PUNCH");
    }

    /** 有人但身份暂未确认时暂停发送。检测到空画面后结束本次入镜。 */
    synchronized void suspend(boolean facePresent) {
        lastConfirmedAt = 0;
        if (!facePresent) reset();
    }

    private void reset() {
        current = null;
        scheduled = false;
        finished = false;
        status = "等待确认识别结果";
    }

    /** 只有确认帧能触发一次发送或到期重试。同一人持续在场时始终沿用原事件。 */
    synchronized Event confirm(String employeeId, String name, double similarity, long frameAt) {
        if (current != null && !current.employeeId.equals(employeeId)) reset();
        if (current == null) {
            if (frameAt < since) {
                status = "尚未到达配置的第三方上报起始时间";
                return null;
            }
            current = Event.recognized(employeeId, name, similarity, deviceId, punchType, frameAt);
        }
        lastConfirmedAt = frameAt;
        if (scheduled || finished || frameAt < current.nextAttempt) return null;
        scheduled = true;
        status = "识别已确认，正在上报";
        return current;
    }

    /** 工位查询或上一请求可能耗时，开始 POST 前再次核对事件和画面新鲜度。 */
    synchronized boolean beginPost(Event event, long now) {
        if (event != current || !scheduled) return false;
        if (lastConfirmedAt == 0 || now - lastConfirmedAt > 1500) {
            scheduled = false;
            status = "等待新的确认帧";
            return false;
        }
        return true;
    }

    synchronized boolean isCurrent(Event event) {
        return current == event;
    }

    synchronized void complete(Event event, String outcome) {
        if (event != current) return;
        scheduled = false;
        finished = true;
        status = outcome;
    }

    synchronized void fail(Event event, String reason, boolean permanent, int maxAttempts) {
        if (event != current) return;
        if (permanent || ++event.retryCount >= maxAttempts) {
            complete(event, reason + "，已停止重试");
        } else {
            event.nextAttempt = Event.retryAt(event.retryCount, System.currentTimeMillis());
            scheduled = false;
            status = reason + "，等待本人再次确认后重试";
        }
    }

    synchronized int size() {
        return current != null && !finished ? 1 : 0;
    }

    synchronized String status() {
        return status;
    }
}
