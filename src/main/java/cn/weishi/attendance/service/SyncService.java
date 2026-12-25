package cn.weishi.attendance.service;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.model.AttendanceFeedback;
import cn.weishi.attendance.repository.CloudStore;
import cn.weishi.attendance.repository.LocalStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import javax.annotation.PreDestroy;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static cn.weishi.attendance.model.Records.*;

/**
 * 处理打卡同步和识别结果上报，负责第三方确认与失败重试。
 */
@Component
public class SyncService {
    private static final Logger log = LoggerFactory.getLogger(SyncService.class);
    /**
     * 本地事件存储，持久化考勤记录并维护待同步/待上报队列
     */
    private final LocalStore local;
    /**
     * 仅识别模式使用独立的内存队列，避免上报历史打卡或写入考勤表。
     */
    private final RecognitionQueue recognitions;
    // 实时页只跟踪当前这次入镜。历史补传和上一位员工的迟到响应不能覆盖新事件。
    private final AtomicReference<FaceFeedback> currentFeedback = new AtomicReference<>();

    /** 仅向实时页公开显示状态和提示，不下发第三方的 data 或完整报文。 */
    static final class FaceFeedback {
        private final String eventId;
        private final String employeeId;
        public final String state;
        public final String message;

        FaceFeedback(Event event, String state, String message) {
            this.eventId = event.eventId;
            this.employeeId = event.employeeId;
            this.state = state;
            this.message = message;
        }
    }

    void watchEvent(Event event) {
        currentFeedback.set(new FaceFeedback(event, "pending", "等待第三方确认"));
    }

    void clearFeedback() {
        currentFeedback.set(null);
    }

    FaceFeedback feedbackFor(String employeeId) {
        FaceFeedback current = currentFeedback.get();
        return current != null && current.employeeId.equals(employeeId) ? current : null;
    }

    private void publishFeedback(Event event, String state, String message) {
        FaceFeedback current = currentFeedback.get();
        if (current == null || !current.eventId.equals(event.eventId)) return;
        currentFeedback.compareAndSet(current, new FaceFeedback(event, state, message));
    }
    // 允许下一人发送时上一人的响应仍在路上。工作线程忙时只保留最新在场者的任务。
    private final ThreadPoolExecutor liveSender = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), task -> {
        Thread thread = new Thread(task, "live-recognition-http");
        thread.setDaemon(true);
        return thread;
    }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private volatile Station liveStation;

    private static final class Station {
        final String uuid;
        final boolean fallback;

        Station(String uuid, boolean fallback) {
            this.uuid = uuid;
            this.fallback = fallback;
        }
    }

    /**
     * 云端存储客户端，负责将考勤事件上传至远程云端服务
     */
    private final CloudStore cloud;
    /**
     * 应用配置访问器，读取同步开关、第三方接口地址、字段映射等参数
     */
    private final AppConfig config;
    /**
     * Jackson 对象映射器，用于构建和解析第三方接口的 JSON 请求/响应
     */
    private final ObjectMapper mapper;
    /**
     * 带超时的 HTTP 客户端，用于查询工位和发送考勤。
     */
    private final RestTemplate http;
    /**
     * 云端同步的当前状态描述，供前端轮询展示；volatile 保证定时线程与 Web 线程间的可见性
     */
    private volatile String cloudState = "等待同步";
    /**
     * 第三方接口上报的当前状态描述，供前端轮询展示；volatile 保证定时线程与 Web 线程间的可见性
     */
    private volatile String remoteState = "等待启动上报任务";

    /**
     * 构造函数，由 Spring 容器自动注入所需依赖并初始化 HTTP 客户端。
     *
     * @param local  本地事件存储实例
     * @param cloud  云端存储客户端实例
     * @param config 应用配置访问器实例
     * @param mapper Jackson ObjectMapper 实例
     */
    public SyncService(LocalStore local, CloudStore cloud, AppConfig config, ObjectMapper mapper) {
        this.local = local;
        this.cloud = cloud;
        this.config = config;
        this.mapper = mapper;
        recognitions = new RecognitionQueue(config);
        // 配置 HTTP 连接超时 4 秒、读取超时 6 秒，防止第三方接口响应缓慢导致同步线程长时间阻塞
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(4000);
        factory.setReadTimeout(6000);
        http = new RestTemplate(factory);
        log.info("考勤上报配置：仅识别={}，启用第三方={}", config.recognitionOnly(), config.flag("third-party.enabled", false));
    }

    /**
     * 云端同步定时任务：每 5 秒轮询一次本地待同步队列，将未上传的考勤事件推送至云端存储。
     * 首次执行延迟 2 秒，确保应用启动完成后再开始同步。
     */
    @Scheduled(fixedDelay = 5000, initialDelay = 2000)
    public void cloudTick() {
        // 仅识别模式下不产生云端同步需求，直接跳过本轮任务
        if (config.recognitionOnly()) {
            cloudState = "仅识别模式，不同步打卡记录";
            return;
        }
        // 云端地址或凭据尚未配置，无法执行上传
        if (!cloud.configured()) {
            cloudState = "云端连接尚未配置";
            return;
        }
        try {
            // 从本地存储读取所有尚未同步至云端的事件，逐条补传
            for (Event e : local.cloudPending()) {
                try {
                    cloud.upload(e);
                    // 上传成功，标记该事件已同步，避免下次重复发送
                    local.cloudSent(e.eventId);
                    cloudState = "云端事件同步正常";
                } catch (Exception ex) {
                    // 单条上传失败不影响其余事件，记录状态后继续处理下一条
                    cloudState = "云端事件补传失败，记录已保留";
                }
            }
        } catch (Exception ex) {
            // 读取本地待同步队列本身异常（如文件损坏、权限问题），本轮终止
            cloudState = "本地待同步事件读取失败";
        }
    }

    /**
     * 暂时无法确认身份时暂停发送，空画面或视频关闭时清除本次入镜。
     */
    void suspendRecognition(boolean facePresent) {
        recognitions.suspend(facePresent);
        if (!facePresent) clearFeedback();
    }

    /**
     * 连续确认后直接唤醒发送线程。只有新的确认帧可以触发到期重试。
     */
    void enqueueRecognition(String employeeId, String name, double similarity, long frameAt) {
        if (!config.recognitionOnly() || !config.flag("third-party.enabled", false)) return;
        Event event = recognitions.confirm(employeeId, name, similarity, frameAt);
        if (event != null) {
            watchEvent(event);
            liveSender.execute(() -> sendLiveRecognition(event));
        }
    }

    /**
     * 工位编号在后台预取并定时刷新。首次预取尚未结束时，发送线程等待同一次查询。
     */
    @Scheduled(initialDelay = 0, fixedDelay = 30000)
    public void refreshLiveStation() {
        if (config.recognitionOnly() && config.flag("third-party.enabled", false)) {
            loadLiveStation(true);
        }
    }

    private synchronized Station loadLiveStation(boolean refresh) {
        if (!refresh && liveStation != null) return liveStation;
        String url = config.text("third-party.station-uuid-url", "").trim();
        liveStation = url.isEmpty() ? new Station(null, false) : resolveStation(url);
        return liveStation;
    }

    private Station resolveStation(String url) {
        try {
            return new Station(fetchStationUuid(url), false);
        } catch (Exception ex) {
            log.debug("工位编号查询失败，使用本机固定编号", ex);
            return new Station(local.fallbackStationUuid(), true);
        }
    }

    private void sendLiveRecognition(Event event) {
        if (!recognitions.isCurrent(event)) return;
        try {
            Station station = liveStation;
            if (station == null) station = loadLiveStation(false);
            if (event.stationUuid == null) event.stationUuid = station.uuid;
            if (!recognitions.beginPost(event, System.currentTimeMillis())) return;
            send(event);
            String outcome = station.fallback && station.uuid.equals(event.stationUuid)
                    ? "第三方已确认接收（使用本机工位编号）" : "第三方已确认接收";
            recognitions.complete(event, outcome);
            log.info("第三方已确认接收事件 {}", event.eventId);
        } catch (Exception ex) {
            publishFeedback(event, "error", feedbackError(ex));
            String reason = failureReason(ex);
            recognitions.fail(event, reason, permanentFailure(ex), config.integer("third-party.max-retries", 12));
            log.warn("实时识别事件 {} 上报失败，{}", event.eventId, reason);
        }
    }

    @PreDestroy
    public void close() {
        recognitions.suspend(false);
        liveSender.shutdownNow();
    }

    /**
     * 打卡模式定期补传持久化记录。实时识别由识别线程直接触发。
     */
    @Scheduled(fixedDelay = 5000, initialDelay = 2500)
    public void remoteTick() {
        if (config.recognitionOnly() || !config.flag("third-party.enabled", false)) return;
        try {
            List<Event> pending = local.remotePending();
            if (pending.isEmpty()) {
                remoteState = "第三方上报已启用，等待新打卡或重试时间";
                return;
            }
            String stationUrl = config.text("third-party.station-uuid-url", "").trim();
            String stationUuid = null;
            boolean usingFallback = false;
            // 每批只查一次，只给尚未绑定工位编号的事件分配该值。
            if (!stationUrl.isEmpty() && pending.stream().anyMatch(e -> e.stationUuid == null)) {
                Station station = resolveStation(stationUrl);
                stationUuid = station.uuid;
                usingFallback = station.fallback;
            }
            for (Event e : pending) {
                // 工位号与首次发送的打卡记录绑定。
                if (stationUuid != null && e.stationUuid == null)
                    e.stationUuid = local.bindStationUuid(e.eventId, stationUuid);
                try {
                    send(e);
                    local.remoteSent(e.eventId);
                    remoteState = usingFallback && stationUuid.equals(e.stationUuid)
                            ? "第三方已确认接收（使用本机工位编号）"
                            : "第三方已确认接收";
                    log.info("第三方已确认接收事件 {}", e.eventId);
                } catch (Exception ex) {
                    publishFeedback(e, "error", feedbackError(ex));
                    String reason = failureReason(ex);
                    boolean permanent = permanentFailure(ex);
                    local.remoteFailed(e, reason, permanent);
                    boolean exhausted = e.retryCount + 1 >= config.integer("third-party.max-retries", 12);
                    remoteState = reason + (permanent || exhausted ? "，记录已保留，需核查" : "，稍后重试");
                    log.warn("打卡事件 {} 上报失败，{}", e.eventId, remoteState);
                }
            }
        } catch (Exception ex) {
            remoteState = "上报队列处理失败，下一轮重新读取";
            log.warn("上报队列处理失败", ex);
        }
    }

    private boolean permanentFailure(Exception ex) {
        if (!(ex instanceof HttpStatusCodeException)) return false;
        int code = ((HttpStatusCodeException) ex).getRawStatusCode();
        return code >= 400 && code < 500 && code != 408 && code != 429;
    }

    private String failureReason(Exception ex) {
        if (ex instanceof HttpStatusCodeException) return "HTTP " + ((HttpStatusCodeException) ex).getRawStatusCode();
        if (ex instanceof ResourceAccessException) return "考勤接收端无法连接或响应超时";
        return "接口未确认成功或网络异常，请核查接口配置";
    }

    /** 业务失败仍走原有重试逻辑，页面单独展示接收端的提示。 */
    private static class BusinessFailure extends IllegalStateException {
        BusinessFailure(JsonNode root) {
            super(businessMessage(root, "匹配失败"));
        }
    }

    private static String businessMessage(JsonNode body, String fallback) {
        String message = body.path("message").asText("").trim();
        return message.isEmpty() ? fallback : message;
    }

    private String feedbackError(Exception ex) {
        if (ex instanceof BusinessFailure) return ex.getMessage();
        // RestTemplate 遇到 HTTP 500 会直接抛异常，也要读取其中的业务应答。
        if (ex instanceof HttpStatusCodeException) {
            try {
                JsonNode body = mapper.readTree(((HttpStatusCodeException) ex).getResponseBodyAsByteArray());
                if (body != null && "500".equals(body.path("code").asText())) return businessMessage(body, "匹配失败");
            } catch (java.io.IOException ignored) {
                // 非 JSON 错误页只展示 HTTP 状态码。
            }
        }
        return failureReason(ex);
    }

    /**
     * 将单条考勤事件以 JSON 形式 POST 至第三方接口，并校验业务层是否确认接收成功。
     * 字段名由配置项动态指定，以适配不同第三方系统的数据契约。
     *
     * @param e 待上报的考勤事件
     * @throws Exception 网络异常、HTTP 错误、业务校验未通过或配置缺失时抛出
     */
    void send(Event e) throws Exception {
        URI url = endpointUrl(config.required("third-party.url"));

        AttendanceFeedback feedback = new AttendanceFeedback(e);
        ObjectNode body;
        if (config.flag("third-party.compact-payload", false)) {
            body = mapper.createObjectNode();
            body.put("employeeId", feedback.employeeId);
            body.put("attendanceResult", feedback.attendanceResult);
            body.put("tenantName", "宁波霍科电器有限公司");
            if (feedback.stationUuid != null) body.put("stationUuId", feedback.stationUuid);
        } else {
            body = mapper.valueToTree(feedback);
            renameField(body, "eventId", "event-id-field");
            renameField(body, "deviceId", "device-id-field");
            renameField(body, "occurredAt", "time-field");
            renameField(body, "punchType", "type-field");
        }
        renameField(body, "employeeId", "employee-id-field");

        // 设置请求头：Content-Type、幂等键（防止重复上报）、可选的 Bearer 鉴权令牌
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", e.eventId);
        String token = config.text("third-party.token", "");
        if (!token.isEmpty()) headers.setBearerAuth(token);

        // 发送 POST 请求并获取响应
        log.info("发送识别事件 {} 到 {}{}", e.eventId, url.getAuthority(), url.getPath());
        ResponseEntity<String> response = http.postForEntity(url, new HttpEntity<>(body.toString(), headers), String.class);
        // 在业务校验前记录原始应答，换行仅在日志中转义，方便按事件 ID 排查。
        String responseBody = response.getBody();
        log.info("第三方考勤响应 eventId={} HTTP {} 响应体={}", e.eventId, response.getStatusCodeValue(),
                responseBody == null || responseBody.isEmpty() ? "（空）" : responseBody.replace("\r", "\\r").replace("\n", "\\n"));

        // 解析响应体，校验业务层成功标识；支持 JSON Pointer（以 "/" 开头）和普通字段名两种定位方式
        String field = config.text("third-party.success-field", "success");
        if (field.isEmpty()) throw new IllegalArgumentException("必须配置业务成功字段");
        JsonNode root = responseBody == null ? null : mapper.readTree(responseBody);
        if (root == null || !root.isObject()) throw new IllegalStateException("第三方未返回有效的 JSON 确认");
        if ("500".equals(root.path("code").asText())) throw new BusinessFailure(root);
        JsonNode success = field.startsWith("/") ? root.at(field) : root.path(field);

        boolean acknowledged = config.text("third-party.success-value", "true").equals(success.asText());
        if (success.isMissingNode() || success.isNull()) {
            String successCode = config.text("third-party.success-code", "");
            acknowledged = (successCode.isEmpty() ? "200" : successCode).equals(root.path("code").asText());
        }
        if (!response.getStatusCode().is2xxSuccessful() || !acknowledged)
            throw new IllegalStateException("第三方业务未确认成功");
        // 业务确认通过后，实时页优先显示接收端返回的员工识别提示。
        publishFeedback(e, "success", businessMessage(root, "匹配成功"));
    }

    /**
     * 需要 HTTP 请求及业务码同时成功，且响应中包含可用的工位编号。
     */
    private String fetchStationUuid(String stationUrl) throws Exception {
        ResponseEntity<String> response = http.getForEntity(endpointUrl(stationUrl), String.class);
        JsonNode result = response.hasBody() ? mapper.readTree(response.getBody()) : null;
        if (!response.getStatusCode().is2xxSuccessful() || result == null || !"200".equals(result.path("code").asText()))
            throw new IllegalStateException("工位编号接口未返回成功");

        JsonNode uuid = result.path("uuid");
        if (!uuid.isTextual() || uuid.textValue().trim().isEmpty())
            throw new IllegalStateException("工位编号接口未返回 uuid");
        return uuid.textValue().trim();
    }

    /**
     * 两个第三方地址共用的 HTTPS 和内网 HTTP 检查规则。
     */
    private URI endpointUrl(String address) {
        URI url = URI.create(address.trim());
        String host = url.getHost();
        if (host == null || url.getUserInfo() != null || url.getFragment() != null)
            throw new IllegalArgumentException("第三方上报地址无效");
        if ("https".equalsIgnoreCase(url.getScheme())) return url;
        if ("http".equalsIgnoreCase(url.getScheme())) {
            if ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) return url;
            // 只接受明确配置的私网 IPv4，不把相同前缀的域名视为内网地址。
            if (config.flag("third-party.allow-lan-http", false) &&
                    host.matches("(?:10\\.[0-9]{1,3}|172\\.(?:1[6-9]|2[0-9]|3[01])|192\\.168)(?:\\.[0-9]{1,3}){2}"))
                return url;
        }
        throw new IllegalArgumentException("远程第三方接口必须使用 HTTPS，私网 HTTP 需显式启用");
    }

    /**
     * 按配置调整协议字段名，避免覆盖请求中的其他字段。
     */
    private void renameField(ObjectNode body, String original, String key) {
        String target = config.text("third-party." + key, original);
        if (target.equals(original)) return;
        if (target.trim().isEmpty() || body.has(target))
            throw new IllegalArgumentException("第三方字段名为空或与协议字段冲突：" + key);
        body.set(target, body.remove(original));
    }

    /**
     * 返回实时页面需要的简要状态，直接读取内存中的最新结果。
     */
    public String thirdPartyStatus() {
        if (!config.flag("third-party.enabled", false)) return "第三方接口未启用";
        return config.recognitionOnly() ? recognitions.status() : remoteState;
    }

    /**
     * 汇总当前同步服务的运行状态，供 Web 层或健康检查接口调用。
     *
     * @return 包含云端同步状态、第三方开关与状态、本地队列计数的有序映射
     */
    public Map<String, Object> state() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cloud", cloudState);
        result.put("thirdPartyEnabled", config.flag("third-party.enabled", false));
        result.put("thirdParty", thirdPartyStatus());
        result.put("recognitionPending", recognitions.size());
        result.put("counts", local.counts());
        return result;
    }
}
