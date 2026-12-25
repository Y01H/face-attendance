package cn.weishi.attendance.service;

import cn.weishi.attendance.camera.CameraService;
import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.repository.LocalStore;
import cn.weishi.attendance.utils.ConfirmationGate;
import cn.weishi.attendance.utils.FaceEngine;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

import static cn.weishi.attendance.model.Records.*;

/**
 * 人脸识别考勤核心服务。
 * 以固定间隔调度摄像头抓拍与人脸比对，确认身份后按模式入队或记录打卡事件，
 * 并对外提供当前识别状态快照供前端轮询。
 */
@Component
public class RecognitionService {

    /** 同一台摄像头可用于登记预览或实时考勤。 */
    public enum CameraUse { ENROLLMENT, ATTENDANCE }

    /** 摄像头服务，负责抓拍视频帧 */
    private final CameraService camera;
    /** 人脸引擎，执行检测与 1:N 比对 */
    private final FaceEngine engine;
    /** 人脸特征库，缓存云端同步的员工人脸模板 */
    private final Gallery gallery;
    /** 本地持久化，用于写入打卡记录 */
    private final LocalStore local;
    /** 仅识别模式下将确认结果交给后台上报，识别线程不发 HTTP 请求。 */
    private final SyncService sync;
    /** 应用配置，提供阈值、模式等运行时参数 */
    private final AppConfig config;
    /** 确认门，要求连续多帧识别到同一人后才触发打卡，防止误识别 */
    private final ConfirmationGate gate = new ConfirmationGate();
    private int enrollmentUsers;
    private int attendanceViewers;

    /** 服务总开关，false 时停止识别与打卡 */
    private volatile boolean enabled = true;
    /** 最近一次识别结果，供前端展示 */
    private volatile FaceEngine.Result last = new FaceEngine.Result();
    /** 当前画面是否已通过连续帧确认，供实时页区分候选匹配和识别成功。 */
    private boolean confirmed;
    /** 当前状态提示消息 */
    private volatile String message = "等待摄像头";
    /** 上一次处理的帧时间戳，用于跳帧去重 */
    private volatile long lastFrame;
    /** 最近一次成功记录的打卡事件 */
    private volatile Event lastEvent;
    /** 上一次推理耗时（毫秒），用于性能监控 */
    private volatile double inferenceMs;

    /**
     * 通过构造器注入各依赖组件。
     */
    public RecognitionService(CameraService camera, FaceEngine engine, Gallery gallery,
                              LocalStore local, AppConfig config, SyncService sync) {
        this.camera = camera;
        this.engine = engine;
        this.gallery = gallery;
        this.local = local;
        this.config = config;
        this.sync = sync;
    }

    /** 在视频流建立或开始摄像头登记时登记用途。登记优先于实时考勤。 */
    public synchronized void beginCameraUse(CameraUse use) {
        changeCameraUsers(use, 1);
    }

    public synchronized void endCameraUse(CameraUse use) {
        changeCameraUsers(use, -1);
    }

    private void changeCameraUsers(CameraUse use, int delta) {
        boolean attendanceWasActive = attendanceActive();
        if (use == CameraUse.ENROLLMENT) enrollmentUsers += delta;
        else attendanceViewers += delta;
        if (attendanceWasActive != attendanceActive()) {
            // 切换用途后重新连续确认，登记预览期间累积的结果不带入考勤。
            gate.reset();
            confirmed = false;
            if (config.recognitionOnly()) sync.suspendRecognition(true);
            else if (config.flag("third-party.enabled", false)) sync.clearFeedback();
        }
    }

    private boolean attendanceActive() {
        return attendanceViewers > 0 && enrollmentUsers == 0;
    }

    /**
     * 定时调度入口，默认每 350 ms 执行一次（可通过 app.face.interval-ms 配置）。
     * <p>
     * 处理流程：
     * <ol>
     *   <li>若服务已暂停，重置确认门并返回暂停提示；</li>
     *   <li>若人脸库不可用（未同步/过期），提示连接云端；</li>
     *   <li>抓拍一帧，跳过与上一次相同的帧；</li>
     *   <li>调用人脸引擎进行比对，记录耗时；</li>
     *   <li>连续多帧确认同一员工，过滤误判；</li>
     *   <li>实时考勤预览生效时，按模式上报识别结果或写入本地记录。</li>
     * </ol>
     */
    @Scheduled(fixedDelayString = "${app.face.interval-ms:350}")
    public synchronized void tick() {
        // 服务暂停：清空临时状态，返回对应模式的暂停提示
        if (!enabled) {
            clearRecognition();
            message = config.recognitionOnly() ? "人脸识别已暂停" : "自动打卡已暂停";
            return;
        }

        // 人脸库尚未同步或已过期，无法进行有效比对
        if (!gallery.usable()) {
            clearRecognition();
            message = "人脸缓存尚未同步或已过期，请连接云端";
            return;
        }

        try (CameraService.Frame frame = camera.snapshot()) {
            // 跳帧保护：若摄像头返回了相同时间戳的帧则直接跳过，避免重复推理
            if (frame.at == lastFrame) return;
            lastFrame = frame.at;

            // 执行人脸检测 + 1:N 比对
            long started = System.nanoTime();
            FaceEngine.Result result = engine.analyze(frame.image, gallery.snapshot(), true);
            inferenceMs = (System.nanoTime() - started) / 1000000.0;
            last = result;
            message = result.message;

            // 两种模式共用连续帧确认。单帧匹配尚未达到确认条件时不发送。
            boolean recognitionOnly = config.recognitionOnly();
            if (recognitionOnly) lastEvent = null;
            confirmed = gate.accept(result, frame.at, config.integer("face.confirm-frames", 3));
            if (!confirmed || !attendanceActive()) {
                if (recognitionOnly) sync.suspendRecognition(result.faceCount > 0);
                else if (result.faceCount == 0 && config.flag("third-party.enabled", false)) sync.clearFeedback();
                if (!confirmed && recognitionOnly && result.accepted) message = "已匹配，正在连续确认身份";
                return;
            }

            if (recognitionOnly) {
                sync.enqueueRecognition(result.employeeId, result.employeeName, result.similarity, frame.at);
                return;
            }

            Event event = local.record(result.employeeId, result.employeeName, result.similarity);
            if (event != null) {
                lastEvent = event;
                if (config.flag("third-party.enabled", false) && frame.at >= config.thirdPartySince())
                    sync.watchEvent(event);
                message = "已记录打卡，等待同步";
            } else {
                message = "已识别，去重时间内不重复打卡";
            }
        } catch (Exception ex) {
            // 摄像头读取、本地写入等异常兜底，确保定时任务不中断
            clearRecognition();
            message = "识别暂不可用，请检查摄像头与本地存储";
        }
    }

    /**
     * 开启/关闭识别与打卡服务。切换时重置确认门，避免残留状态影响下次启动。
     *
     * @param value true 启用，false 暂停
     */
    public synchronized void toggle(boolean value) {
        enabled = value;
        clearRecognition();
    }

    /** 关闭视频、暂停识别或失去可靠画面时，撤销当前身份及其尚未发出的上报。 */
    public synchronized void clearRecognition() {
        gate.reset();
        confirmed = false;
        last = new FaceEngine.Result();
        if (config.recognitionOnly()) sync.suspendRecognition(false);
        else if (config.flag("third-party.enabled", false)) sync.clearFeedback();
    }

    /** 与当前识别结果一起读取应答，避免两次读取之间换人。登记页不使用第三方提示。 */
    public synchronized Map<String, Object> liveState() {
        Map<String, Object> result = state();
        if (attendanceActive() && confirmed) {
            SyncService.FaceFeedback feedback = sync.feedbackFor(last.employeeId);
            if (feedback != null) result.put("thirdPartyResult", feedback);
        }
        return result;
    }

    /**
     * 返回当前服务状态快照，供前端轮询展示（识别结果、消息、耗时、是否纯识别模式等）。
     */
    public synchronized Map<String, Object> state() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", enabled);               // 服务是否启用
        result.put("message", message);               // 当前状态提示
        result.put("recognition", last);              // 最近一次识别结果
        result.put("confirmed", confirmed);
        result.put("attendanceActive", attendanceActive()); // 实时考勤视频流正在使用摄像头
        result.put("enrollmentActive", enrollmentUsers > 0); // 登记预览或抓拍登记正在使用摄像头
        result.put("lastEvent", lastEvent);           // 最近一次打卡事件
        result.put("inferenceMs", inferenceMs);       // 上次推理耗时 (ms)
        result.put("frameAt", lastFrame);             // 上次处理的帧时间戳
        result.put("recognitionOnly", config.recognitionOnly()); // 是否纯识别模式
        return result;
    }
}
