package cn.weishi.attendance.camera;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.controller.FaceViewController;
import cn.weishi.attendance.model.Records;
import cn.weishi.attendance.repository.CloudStore;
import cn.weishi.attendance.repository.LocalStore;
import cn.weishi.attendance.service.Gallery;
import cn.weishi.attendance.service.RecognitionService;
import cn.weishi.attendance.service.SyncService;
import cn.weishi.attendance.utils.FaceEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opencv.core.Mat;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ATTENDANCE;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ENROLLMENT;

/** 用模拟视频帧、独立 H2 和回环 HTTP 接收端验证完整的识别上报流程。 */
class RecognitionReportingTest {
    @TempDir Path directory;
    private final CameraService camera = mock(CameraService.class);
    private final FaceEngine engine = mock(FaceEngine.class);
    private final Gallery gallery = mock(Gallery.class);
    private final CloudStore cloud = mock(CloudStore.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private RecognitionService recognizer(LocalStore local, AppConfig config, SyncService sync) {
        AtomicLong time = new AtomicLong(System.currentTimeMillis());
        Mat image = mock(Mat.class);
        when(camera.snapshot()).thenAnswer(call -> new CameraService.Frame(image, time.addAndGet(350), 1));
        Records.Snapshot snapshot = new Records.Snapshot();
        when(gallery.usable()).thenReturn(true);
        when(gallery.snapshot()).thenReturn(snapshot);
        FaceEngine.Result result = recognizedEmployee();
        // 两帧后插入一次识别失败，必须从下一帧重新累计三次确认。
        when(engine.analyze(image, snapshot, true)).thenReturn(result, result, new FaceEngine.Result(), result);
        return new RecognitionService(camera, engine, gallery, local, config, sync);
    }

    private FaceEngine.Result recognizedEmployee() {
        FaceEngine.Result result = new FaceEngine.Result();
        result.faceCount = 1;
        result.accepted = true;
        result.employeeId = "E10001";
        result.employeeName = "测试员工";
        result.similarity = 0.88;
        result.box = new int[]{10, 10, 100, 100};
        result.message = "识别通过";
        return result;
    }

    @Test void sameEmployeePostsOncePerVisitWithoutWritingOrReplayingAttendance() throws Exception {
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = Collections.synchronizedList(new ArrayList<>());
        List<String> keys = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch posted = new CountDownLatch(1), acknowledge = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        receiver.createContext("/api/face/saveFace", exchange -> {
            try {
                requests.add(exchange.getRequestMethod() + " " + mapper.readTree(exchange.getRequestBody()));
                keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                if (requests.size() == 1) posted.countDown();
                else returned.countDown();
                try { assertTrue(acknowledge.await(4, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
                String response = requests.size() == 1
                        ? "{\"code\":200,\"message\":\"已成功识别员工：测试员工\",\"data\":null}"
                        : "{\"code\":200,\"message\":\"  \",\"data\":null}";
                byte[] reply = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            } finally {
                exchange.close();
            }
        });
        AppConfig config = new AppConfig(new MockEnvironment()
                .withProperty("app.data-dir", directory.toString())
                .withProperty("app.local-password", "local-password-for-test")
                .withProperty("app.face.recognition-only", "true")
                .withProperty("app.face.dedup-seconds", "60")
                .withProperty("app.third-party.enabled", "true")
                .withProperty("app.third-party.compact-payload", "true")
                .withProperty("app.third-party.success-code", "200")
                .withProperty("app.third-party.url", "http://127.0.0.1:" + receiver.getAddress().getPort() + "/api/face/saveFace"));
        LocalStore local = new LocalStore(config);
        SyncService sync = new SyncService(local, cloud, config, mapper);
        receiver.start();
        try {
            // 预先放入一条旧记录，确保切到仅识别模式时不读取或补发它。
            String oldId = local.record("OLD", "旧记录", 0.9).eventId;
            RecognitionService recognition = recognizer(local, config, sync);
            FaceViewController face = new FaceViewController(camera, recognition, sync);
            recognition.beginCameraUse(ENROLLMENT);
            for (int i = 0; i < 6; i++) recognition.tick();
            assertEquals(true, recognition.state().get("confirmed"), "登记预览也可显示识别成功");
            sync.remoteTick();
            assertTrue(requests.isEmpty());
            assertEquals(0, sync.state().get("recognitionPending"));

            recognition.beginCameraUse(ATTENDANCE);
            recognition.tick();
            assertEquals(false, recognition.state().get("attendanceActive"), "登记优先于同时打开的实时页");
            assertEquals(0, sync.state().get("recognitionPending"));
            recognition.endCameraUse(ENROLLMENT);
            recognition.tick();
            recognition.tick();
            assertEquals(false, recognition.state().get("confirmed"), "实时页重新连续确认身份");
            assertTrue(requests.isEmpty());
            recognition.tick();
            assertTrue(posted.await(2, TimeUnit.SECONDS), "确认后应直接发送，无需执行 remoteTick");
            assertEquals(1, sync.state().get("recognitionPending"));
            assertEquals("pending", mapper.valueToTree(face.live().getBody()).at("/recognition/thirdPartyResult/state").asText());
            assertNull(recognition.state().get("lastEvent"));
            sync.remoteTick();
            recognition.tick();
            assertEquals(true, recognition.state().get("confirmed"));
            acknowledge.countDown();
            awaitDelivery(sync);
            assertEquals(mapper.readTree("{\"state\":\"success\",\"message\":\"已成功识别员工：测试员工\"}"),
                    mapper.valueToTree(face.live().getBody()).at("/recognition/thirdPartyResult"));

            FaceEngine.Result unclear = new FaceEngine.Result();
            unclear.faceCount = 1;
            FaceEngine.Result matched = recognizedEmployee();
            when(engine.analyze(any(), any(), eq(true))).thenReturn(unclear, matched, matched, matched);
            for (int i = 0; i < 4; i++) recognition.tick();
            assertEquals("第三方已确认接收", sync.thirdPartyStatus(), "单帧匹配丢失不算重新入镜");

            when(engine.analyze(any(), any(), eq(true))).thenReturn(new FaceEngine.Result(), matched);
            recognition.tick();
            sync.remoteTick();
            sync.cloudTick();
            String post = "POST {\"employeeId\":\"E10001\",\"attendanceResult\":\"SUCCESS\",\"tenantName\":\"宁波惟实智能有限公司\"}";
            assertEquals(Collections.singletonList(post), requests);
            assertEquals(false, recognition.state().get("confirmed"));
            assertEquals("等待确认识别结果", sync.thirdPartyStatus());
            assertTrue(mapper.valueToTree(face.live().getBody()).at("/recognition/thirdPartyResult").isMissingNode());
            for (int i = 0; i < 2; i++) recognition.tick();
            assertEquals(false, recognition.state().get("confirmed"));
            assertEquals(Collections.singletonList(post), requests);
            recognition.tick();
            assertTrue(returned.await(2, TimeUnit.SECONDS), "重新入镜应在旧去重窗口内完成独立上报");
            awaitDelivery(sync);
            assertEquals("匹配成功", mapper.valueToTree(face.live().getBody())
                    .at("/recognition/thirdPartyResult/message").asText());
            assertEquals(java.util.Arrays.asList(post, post), requests);
            assertNotNull(keys.get(0));
            assertNotNull(keys.get(1));
            assertNotEquals(keys.get(0), keys.get(1));
            assertEquals(0, sync.state().get("recognitionPending"));
            recognition.endCameraUse(ATTENDANCE);
            when(engine.analyze(any(), any(), eq(true))).thenReturn(new FaceEngine.Result(), matched);
            for (int i = 0; i < 4; i++) recognition.tick();
            assertEquals(false, recognition.state().get("attendanceActive"));
            assertEquals(true, recognition.state().get("confirmed"));
            assertEquals(0, sync.state().get("recognitionPending"));
            assertEquals(2, requests.size());
            assertEquals(1, local.recent().size());
            assertEquals(oldId, local.remotePending().get(0).eventId);
            verifyNoInteractions(cloud);
        } finally {
            acknowledge.countDown();
            sync.close();
            receiver.stop(0);
            local.close();
        }
    }

    private void awaitDelivery(SyncService sync) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!sync.thirdPartyStatus().contains("已确认接收") && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals("第三方已确认接收", sync.thirdPartyStatus());
    }

    @Test void attendanceModeStillUsesLocalRecordingOnly() {
        AppConfig config = new AppConfig(new MockEnvironment().withProperty("app.face.recognition-only", "false"));
        LocalStore local = mock(LocalStore.class);
        SyncService sync = mock(SyncService.class);
        RecognitionService recognition = recognizer(local, config, sync);
        for (int i = 0; i < 6; i++) recognition.tick();
        verifyNoInteractions(local);
        recognition.beginCameraUse(ATTENDANCE);
        for (int i = 0; i < 3; i++) recognition.tick();
        verify(local).record("E10001", "测试员工", 0.88);
        verifyNoInteractions(sync);
    }
}
