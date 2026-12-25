package cn.weishi.attendance.controller;

import cn.weishi.attendance.camera.CameraService;
import cn.weishi.attendance.camera.MjpegStream;
import cn.weishi.attendance.camera.PreviewFrames;
import cn.weishi.attendance.repository.LocalStore;
import cn.weishi.attendance.service.Gallery;
import cn.weishi.attendance.service.RecognitionService;
import cn.weishi.attendance.service.SyncService;
import cn.weishi.attendance.utils.FaceEngine;
import cn.weishi.attendance.utils.FeatureCodec;

import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.imgcodecs.Imgcodecs;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.util.*;

import static cn.weishi.attendance.model.Records.*;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ATTENDANCE;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ENROLLMENT;

/**
 * 人脸识别考勤系统 REST API 控制器。
 * <p>
 * 提供以下核心功能：
 * <ul>
 *   <li>摄像头实时预览与 MJPEG 视频流</li>
 *   <li>人脸采集注册（摄像头抓拍 / 照片上传）</li>
 *   <li>人脸模板比对与识别</li>
 *   <li>员工信息管理（查询、停用）</li>
 *   <li>考勤事件查询与重试</li>
 *   <li>系统状态查询与功能开关</li>
 * </ul>
 * <p>
 * 所有接口均挂载在 {@code /api} 路径下，可直接调用，无需登录或令牌。
 */
@RestController
@RequestMapping("/api")
public class ApiController {

    /** 摄像头服务，负责打开/关闭摄像头、抓拍帧及生成预览 JPEG */
    private final CameraService camera;

    /** 人脸引擎，封装 OpenCV/ONNX 人脸检测、特征提取与比对逻辑 */
    private final FaceEngine engine;

    /** 人脸模板库（Gallery），管理员工人脸特征向量及与云端的同步 */
    private final Gallery gallery;

    /** 识别服务，控制实时识别开关并协调摄像头帧与人脸引擎 */
    private final RecognitionService recognition;

    /** 本地事件存储，记录每次识别产生的考勤事件并支持失败重试 */
    private final LocalStore local;

    /** 云端同步服务，定期将本地数据推送到远程服务器 */
    private final SyncService sync;

    /** 预览帧缓冲区，供 MJPEG 流式接口消费最新摄像头画面 */
    private final PreviewFrames previewFrames;

    /**
     * 构造注入所有依赖服务。
     *
     * @param camera        摄像头服务实例
     * @param engine        人脸检测与识别引擎
     * @param gallery       人脸模板库
     * @param recognition   实时识别调度服务
     * @param local         本地事件存储
     * @param sync          云端同步服务
     * @param previewFrames 预览帧缓冲，用于 MJPEG 流推送
     */
    public ApiController(CameraService camera, FaceEngine engine, Gallery gallery, RecognitionService recognition, LocalStore local, SyncService sync, PreviewFrames previewFrames) {
        this.camera = camera;
        this.engine = engine;
        this.gallery = gallery;
        this.recognition = recognition;
        this.local = local;
        this.sync = sync;
        this.previewFrames = previewFrames;
    }

    // ==================== 系统状态 ====================

    /**
     * 查询系统各模块的当前运行状态。
     * <p>
     * 返回内容包括：摄像头连接状态、人脸模板库状态、识别引擎开关、云端同步状态、特征模型版本号。
     *
     * @return 各模块状态的聚合 Map
     */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("camera", camera.state());
        result.put("gallery", gallery.state());
        result.put("recognition", recognition.state());
        result.put("sync", sync.state());
        result.put("modelVersion", FeatureCodec.MODEL_VERSION);
        return result;
    }

    // ==================== 摄像头预览 / 视频流 ====================

    /** 查询摄像头启停、采集帧率及最新帧的时间。 */
    @GetMapping("/camera/status")
    public Map<String, Object> cameraStatus() {
        return camera.state();
    }

    /** 开启采集与预览编码；设备连接异步完成，使用状态接口检查首帧。 */
    @PostMapping("/camera/start")
    public Map<String, Object> startCamera() {
        synchronized (camera) {
            camera.start();
            return camera.state();
        }
    }

    /** 关闭全局视频源并释放设备，所有观看者的视频流都会结束。 */
    @PostMapping("/camera/stop")
    public Map<String, Object> stopCamera() {
        synchronized (camera) {
            try {
                camera.stop();
            } finally {
                recognition.clearRecognition();
            }
            return camera.state();
        }
    }

    /**
     * 获取摄像头当前帧的 JPEG 静态图片（单帧快照）。
     * <p>
     * 设置 {@code Cache-Control: no-store} 防止浏览器缓存，确保每次请求获取最新画面。
     *
     * @return HTTP 200 响应，Content-Type 为 image/jpeg，Body 为 JPEG 字节数组
     */
    @GetMapping("/camera/frame.jpg")
    public ResponseEntity<byte[]> preview() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG).body(camera.preview());
    }

    /**
     * 以 MJPEG（multipart/x-mixed-replace）格式推送实时视频流。
     * <p>
     * 使用 {@link StreamingResponseBody} 持续推送最新 JPEG 帧，
     * 直到视频源关闭、画面失效或客户端断开，不按固定时长重建连接。
     * {@code X-Accel-Buffering: no} 用于禁用 Nginx 反向代理缓冲，降低延迟。
     *
     * @return HTTP 200 响应，Content-Type 为 multipart/x-mixed-replace
     */
    @GetMapping("/camera/stream.mjpg")
    public ResponseEntity<StreamingResponseBody> stream() {
        return streamFor(null);
    }

    /** 管理页的登记预览。连接存续期间暂停实时考勤。 */
    @GetMapping("/enroll/stream.mjpg")
    public ResponseEntity<StreamingResponseBody> enrollmentStream() {
        return streamFor(ENROLLMENT);
    }

    /** 实时识别页的预览。只有这类连接可启用实时考勤。 */
    @GetMapping("/face/stream.mjpg")
    public ResponseEntity<StreamingResponseBody> faceStream() {
        return streamFor(ATTENDANCE);
    }

    private ResponseEntity<StreamingResponseBody> streamFor(RecognitionService.CameraUse use) {
        long generation = previewFrames.generation();
        // 先触发一次预览，确保摄像头已打开且第一帧可用
        camera.preview();
        StreamingResponseBody body = output -> {
            if (use != null) recognition.beginCameraUse(use);
            try {
                MjpegStream.write(previewFrames, output, 0, generation);
            } finally {
                if (use != null) recognition.endCameraUse(use);
            }
        };
        return ResponseEntity.ok().header("Content-Type", MjpegStream.CONTENT_TYPE).header("X-Accel-Buffering", "no").cacheControl(CacheControl.noStore())
                .body(body);
    }

    // ==================== 员工管理 ====================

    /**
     * 查询当前人脸模板库中所有员工的列表信息。
     * <p>
     * 对每位员工统计其关联的人脸模板数量，便于前端展示。
     *
     * @return 员工列表，每项包含 employeeId、name、active（是否启用）、templates（模板数）
     */
    @GetMapping("/employees")
    public List<Map<String, Object>> employees() {
        Snapshot snapshot = gallery.snapshot();
        return employeeRows(snapshot, snapshot.employees);
    }

    /** 按员工编号排序，先按启停状态过滤，再截取请求页。 */
    @GetMapping("/employees/page")
    public Map<String, Object> employeePage(@RequestParam(defaultValue = "active") String status,
                                            @RequestParam(defaultValue = "1") String page,
                                            @RequestParam(defaultValue = "10") String size) {
        Boolean active;
        switch (status) {
            case "active": active = true; break;
            case "inactive": active = false; break;
            case "all": active = null; break;
            default: throw new IllegalArgumentException("员工状态仅支持 active、inactive 或 all");
        }
        int requestedPage = positiveInt(page, "页码", Integer.MAX_VALUE);
        int pageSize = positiveInt(size, "每页条数", 100);
        Snapshot snapshot = gallery.snapshot();
        List<Employee> matches = new ArrayList<>();
        for (Employee employee : snapshot.employees) {
            if (active == null || employee.active == active) matches.add(employee);
        }
        matches.sort(Comparator.comparing(employee -> employee.employeeId));

        int total = matches.size();
        int totalPages = total == 0 ? 0 : (total - 1) / pageSize + 1;
        // 停用最后一页的唯一一条记录后，返回仍有结果的最后一页。
        int currentPage = Math.min(requestedPage, Math.max(1, totalPages));
        int from = (currentPage - 1) * pageSize;
        int to = from + Math.min(pageSize, total - from);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", employeeRows(snapshot, matches.subList(from, to)));
        result.put("page", currentPage);
        result.put("size", pageSize);
        result.put("total", total);
        result.put("totalPages", totalPages);
        return result;
    }

    private int positiveInt(String value, String label, int max) {
        int number;
        try {
            number = Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + "必须为整数");
        }
        if (number < 1 || number > max) throw new IllegalArgumentException(label + "须在 1 至 " + max + " 之间");
        return number;
    }

    /** 根据同一快照生成员工摘要，只返回模板数量。 */
    private List<Map<String, Object>> employeeRows(Snapshot snapshot, List<Employee> employees) {
        Map<String, Long> templateCounts = new HashMap<>();
        for (Template template : snapshot.templates) {
            templateCounts.merge(template.employeeId, 1L, Long::sum);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Employee e : employees) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("employeeId", e.employeeId);
            row.put("name", e.name);
            row.put("active", e.active);
            row.put("templates", templateCounts.getOrDefault(e.employeeId, 0L));
            result.add(row);
        }
        return result;
    }

    /**
     * 手动触发人脸模板库与云端的同步刷新。
     * <p>
     * 调用后 Gallery 会重新拉取云端最新的员工及人脸特征数据。
     *
     * @return 刷新后的 Gallery 状态信息
     */
    @PostMapping("/gallery/refresh")
    public Map<String, Object> refresh() {
        gallery.refresh();
        return gallery.state();
    }

    /**
     * 启用或停用实时人脸识别功能。
     * <p>
     * 停用后摄像头不再进行人脸比对，但预览画面仍然可用。
     *
     * @param enabled {@code true} 开启识别，{@code false} 关闭识别
     * @return 操作后的识别服务状态
     */
    @PostMapping("/recognition/{enabled}")
    public Map<String, Object> toggle(@PathVariable boolean enabled) {
        recognition.toggle(enabled);
        return recognition.state();
    }

    // ==================== 考勤事件 ====================

    /**
     * 查询最近产生的考勤识别事件列表。
     *
     * @return 近期事件列表（按时间倒序）
     */
    @GetMapping("/events")
    public List<Event> events() {
        return local.recent();
    }

    /**
     * 对指定事件发起云端同步重试。
     * <p>
     * 适用于事件已成功记录但因网络原因未能上传云端的情况。
     *
     * @param id 事件唯一标识（UUID）
     * @return 包含 {@code updated} 字段（固定为 1）的 Map
     */
    @PostMapping("/events/{id}/retry")
    public Map<String, Integer> retry(@PathVariable String id) {
        return Collections.singletonMap("updated", local.retryFailed(id));
    }

    /**
     * 停用指定员工并删除其所有人脸模板。
     * <p>
     * 操作为逻辑删除：员工标记为 inactive，对应模板从 Gallery 中移除。
     *
     * @param id 员工 ID
     * @return 操作结果提示信息
     */
    @DeleteMapping("/employees/{id}")
    public Map<String, String> disable(@PathVariable String id) {
        gallery.disable(id);
        return Collections.singletonMap("message", "员工已停用，人脸模板已删除");
    }

    /** 恢复员工使用，并在缺少模板时提示重新登记。 */
    @PatchMapping("/employees/enable")
    public ResponseEntity<Map<String, Object>> enableEmployee(@RequestBody(required = false) EmployeeEnable request) {
        String employeeId = request == null ? null : request.employeeId;
        validateStoredEmployeeId(employeeId);
        try {
            boolean refreshed = gallery.enable(employeeId);
            boolean needsEnrollment = refreshed && gallery.snapshot().templates.stream()
                    .noneMatch(template -> employeeId.equals(template.employeeId));
            String message = "员工已启用";
            if (!refreshed) message += "，完整缓存同步待重试";
            else if (needsEnrollment) message += "，请重新登记人脸后使用识别";
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("employeeId", employeeId);
            result.put("active", true);
            result.put("cacheRefreshed", refreshed);
            result.put("requiresEnrollment", refreshed ? needsEnrollment : null);
            result.put("message", message);
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Collections.singletonMap("message", ex.getMessage()));
        }
    }

    /** 修改单个员工编号，并保留姓名、启停状态和已有模板。 */
    @PatchMapping("/employees/number")
    public ResponseEntity<Map<String, String>> renameEmployee(@RequestBody(required = false) EmployeeNumberEdit request) {
        String employeeId = request == null ? null : request.employeeId;
        validateStoredEmployeeId(employeeId);
        String newEmployeeId = request.newEmployeeId == null ? null : request.newEmployeeId.trim();
        validateEmployeeId(newEmployeeId);
        try {
            boolean refreshed = gallery.renameEmployee(employeeId, newEmployeeId);
            String message = employeeId.equals(newEmployeeId) ? "员工编号相同"
                    : "员工编号已改为 " + newEmployeeId + (refreshed ? "" : "，完整缓存同步待重试");
            Map<String, String> result = new LinkedHashMap<>();
            result.put("employeeId", newEmployeeId);
            result.put("message", message);
            return ResponseEntity.ok(result);
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Collections.singletonMap("message", ex.getMessage()));
        } catch (DuplicateKeyException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Collections.singletonMap("message", "新员工编号已被使用"));
        }
    }

    // ==================== 人脸注册（采集） ====================

    /**
     * 通过摄像头抓拍进行人脸注册。
     * <p>
     * 流程：校验请求参数 → 从摄像头获取一帧图像 → 调用人脸引擎检测 &amp; 提取特征 → 写入模板库并同步云端。
     *
     * @param request 包含 employeeId 和 name 的注册请求体
     * @return 成功提示信息
     * @throws IllegalArgumentException 参数校验失败或人脸检测不通过时抛出
     */
    @PostMapping("/enroll/camera")
    public Map<String, String> enrollCamera(@RequestBody Enrollment request) {
        validate(request);
        // 从摄像头抓拍一帧，使用 try-with-resources 确保底层资源（Mat/Frame）及时释放
        recognition.beginCameraUse(ENROLLMENT);
        try (CameraService.Frame frame = camera.snapshot()) {
            enroll(request, frame.image);
        } finally {
            recognition.endCameraUse(ENROLLMENT);
        }
        return Collections.singletonMap("message", "人脸模板已保存到云端");
    }

    /**
     * 通过上传照片进行人脸注册。
     * <p>
     * 接收 multipart 表单中的图片文件，解码后执行人脸检测与特征提取，
     * 成功则将模板写入 Gallery 并同步至云端。
     *
     * @param employeeId 员工唯一标识
     * @param name       员工姓名
     * @param file       上传的人脸图片（JPEG/PNG，≤ 8MB，每边 ≤ 4096px）
     * @return 成功提示信息
     * @throws Exception 图片解码或人脸检测失败时抛出
     */
    @PostMapping(value = "/enroll/photo", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> enrollPhoto(@RequestParam String employeeId, @RequestParam String name, @RequestParam MultipartFile file) throws Exception {
        Enrollment request = new Enrollment();
        request.employeeId = employeeId;
        request.name = name;
        validate(request);
        // 将上传的图片字节流解码为 OpenCV Mat（BGR 三通道）
        Mat image = decode(file);
        try {
            enroll(request, image);
        } finally {
            // 确保 Mat 占用的本地内存被释放，防止内存泄漏
            image.release();
        }
        return Collections.singletonMap("message", "人脸模板已保存到云端");
    }

    // ==================== 人脸比对 / 识别 ====================

    /**
     * 对上传的单张图片执行人脸检测与模板比对。
     * <p>
     * 与实时识别不同，本接口为一次性请求，不依赖摄像头。
     * 返回检测结果及最匹配的相似度分数。
     *
     * @param file 待检测的人脸图片
     * @return 人脸引擎的分析结果（包含检测框、特征、是否通过阈值等）
     * @throws IllegalStateException    人脸模板库未同步时抛出
     * @throws Exception                图片解码失败时抛出
     */
    @PostMapping(value = "/face/check", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FaceEngine.Result check(@RequestParam MultipartFile file) throws Exception {
        // 比对前确保模板库已加载，否则无法进行有效识别
        if (!gallery.usable()) throw new IllegalStateException("请先同步云端人脸模板");
        Mat image = decode(file);
        try {
            // 第三个参数 true 表示执行与 Gallery 中已注册模板的比对
            return engine.analyze(image, gallery.snapshot(), true);
        } finally {
            image.release();
        }
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 执行人脸注册核心流程：检测 → 提取特征 → 写入模板库。
     * <p>
     * 此方法为内部注册逻辑的复用入口，被 {@link #enrollCamera} 和 {@link #enrollPhoto} 共同调用。
     *
     * @param request 包含员工 ID 和姓名的注册请求
     * @param image   已解码的人脸图像（OpenCV Mat，BGR 格式）
     * @throws IllegalArgumentException 当人脸检测未通过（无脸 / 多脸 / 质量不达标）时抛出
     */
    private void enroll(Enrollment request, Mat image) {
        // 仅做人脸检测与特征提取，不做 Gallery 比对（第三个参数 false）
        FaceEngine.Result result = engine.analyze(image, gallery.snapshot(), false);
        if (!result.accepted) throw new IllegalArgumentException(result.message);
        // 将提取到的特征向量保存至模板库，并触发云端同步
        gallery.enroll(request.employeeId, request.name, result.feature);
    }

    /**
     * 校验人脸注册请求参数的合法性。
     * <p>
     * 规则：
     * <ul>
     *   <li>employeeId：非空，1～64 位，仅允许字母、数字、点(.)、横线(-)、下划线(_)</li>
     *   <li>name：非空，去除首尾空格后长度 ≤ 100 字符</li>
     * </ul>
     *
     * @param request 待校验的注册请求对象（name 字段会被 trim 后回写）
     * @throws IllegalArgumentException 任一校验不通过时抛出，消息为中文友好提示
     */
    private void validate(Enrollment request) {
        validateEmployeeId(request.employeeId);
        if (request.name == null || request.name.trim().isEmpty() || request.name.length() > 100)
            throw new IllegalArgumentException("姓名不能为空，最长 100 字符");
        request.name = request.name.trim();
    }

    private void validateEmployeeId(String employeeId) {
        if (employeeId == null || !employeeId.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new IllegalArgumentException("员工编号仅支持 1～64 位字母、数字、点、横线、下划线");
    }

    private void validateStoredEmployeeId(String employeeId) {
        if (employeeId == null || employeeId.trim().isEmpty() || employeeId.length() > 64)
            throw new IllegalArgumentException("请提供有效的员工编号");
    }

    /**
     * 将 {@link MultipartFile} 安全地解码为 OpenCV {@link Mat} 图像。
     * <p>
     * 分两步执行：
     * <ol>
     *   <li><b>预检</b>：使用 {@code javax.imageio} 读取图片头信息，校验格式（JPEG/PNG）和尺寸（每边 ≤ 4096px）</li>
     *   <li><b>解码</b>：使用 OpenCV {@code Imgcodecs.imdecode} 将字节数组转为 BGR 三通道 Mat</li>
     * </ol>
     * 调用方负责在不再使用时调用 {@code image.release()} 释放本地内存。
     *
     * @param file 上传的图片文件
     * @return 解码后的 BGR 图像（非空）
     * @throws IllegalArgumentException 文件大小不合法、格式不支持、尺寸超限或解码失败
     * @throws Exception                读取字节流时的 IO 异常
     */
    static Mat decode(MultipartFile file) throws Exception {
        // 1. 校验文件大小：不能为空，上限 8MB
        if (file.isEmpty() || file.getSize() > 8 * 1024 * 1024)
            throw new IllegalArgumentException("图片大小应为 1 字节～8MB");

        byte[] bytes = file.getBytes();

        // 2. 预检：通过 ImageIO 探测图片格式与尺寸（仅读头部，不占大量内存）
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IllegalArgumentException("仅支持可解码的 JPEG/PNG 图片");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                // 限制单边最大 4096 像素，防止超大图导致 OOM
                if (w < 1 || h < 1 || w > 4096 || h > 4096)
                    throw new IllegalArgumentException("图片每边最多 4096 像素");
            } finally {
                reader.dispose();
            }
        }

        // 3. 正式解码：使用 OpenCV 将压缩字节还原为 BGR 三通道 Mat
        MatOfByte encoded = new MatOfByte(bytes);
        Mat image;
        try {
            image = Imgcodecs.imdecode(encoded, Imgcodecs.IMREAD_COLOR);
        } finally {
            // MatOfByte 为临时缓冲区，解码完成后立即释放
            encoded.release();
        }

        // 4. 解码结果校验：空 Mat 表示图片损坏或格式虽合法但内容无法解析
        if (image.empty()) {
            image.release();
            throw new IllegalArgumentException("图片解码失败");
        }
        return image;
    }

    // ==================== 内部 DTO ====================

    /**
     * 人脸注册请求的 DTO（Data Transfer Object）。
     * <p>
     * 用于 {@code POST /api/enroll/camera} 接口的 JSON 请求体反序列化。
     */
    public static class Enrollment {
        /** 员工唯一标识，支持字母、数字、点、横线、下划线，长度 1～64 */
        public String employeeId;
        /** 员工姓名，去除首尾空格后不超过 100 字符 */
        public String name;
    }

    /** 员工编号修改请求。 */
    public static class EmployeeNumberEdit {
        public String employeeId;
        public String newEmployeeId;
    }

    /** 重新启用员工的请求体。 */
    public static class EmployeeEnable {
        public String employeeId;
    }
}
