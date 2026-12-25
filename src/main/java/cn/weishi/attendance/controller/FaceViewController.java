package cn.weishi.attendance.controller;

import cn.weishi.attendance.camera.CameraService;
import cn.weishi.attendance.service.RecognitionService;
import cn.weishi.attendance.service.SyncService;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 实时页面的只读状态接口，供打卡模式和仅识别模式共用。 */
@RestController
public class FaceViewController {

    /** 摄像头服务，负责视频流的采集与状态管理 */
    private final CameraService camera;

    /** 人脸识别服务，负责特征比对与识别结果维护 */
    private final RecognitionService recognition;

    private final SyncService sync;

    /**
     * 通过构造器注入依赖，便于单元测试和 Spring 容器管理。
     *
     * @param camera      摄像头服务实例
     * @param recognition 人脸识别服务实例
     * @param sync        考勤上报状态
     */
    public FaceViewController(CameraService camera, RecognitionService recognition, SyncService sync) {
        this.camera = camera;
        this.recognition = recognition;
        this.sync = sync;
    }

    /** 返回摄像头、识别和上报状态。考勤由后台识别任务生成。 */
    @GetMapping("/api/face/live")
    public ResponseEntity<Map<String, Object>> live() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("camera", camera.state());
        Map<String, Object> recognitionState = recognition.liveState();
        response.put("recognition", recognitionState);
        String status;
        if (Boolean.TRUE.equals(recognitionState.get("enrollmentActive"))) {
            status = "登记页正在使用摄像头，已暂停实时上报";
        } else if (Boolean.TRUE.equals(recognitionState.get("attendanceActive"))) {
            status = Boolean.TRUE.equals(recognitionState.get("confirmed"))
                    ? sync.thirdPartyStatus() : "等待确认识别结果";
        } else {
            status = "等待实时识别视频连接";
        }
        response.put("thirdPartyStatus", status);
        // 摄像头和识别帧时间均来自本机，远程浏览器的系统时钟可能有偏差。
        response.put("serverTime", System.currentTimeMillis());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    }
}
