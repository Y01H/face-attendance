package cn.weishi.attendance.service;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.model.Records;
import cn.weishi.attendance.repository.CloudStore;
import cn.weishi.attendance.repository.LocalStore;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.net.ConnectException;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/** 模拟第三方 HTTP 接口，验证字段、业务确认和失败重试。 */
class ThirdPartyFeedbackTest {
    private static final String STATION_URL = "http://192.168.100.205:5001/api/device/uuid";
    private static final String STATION_UUID = "178BFBFF00A50F00";
    private static final String FALLBACK_UUID = "C3BE4DA81AA21710";
    private static final String RECEIVER_URL = "http://192.168.100.202:8888/api/face/saveFace";
    private final LocalStore local = mock(LocalStore.class);
    private SyncService liveService;
    private final MockEnvironment env = new MockEnvironment()
            .withProperty("app.face.recognition-only", "false")
            .withProperty("app.third-party.enabled", "true")
            .withProperty("app.third-party.url", "https://third-party.example.com/api/attendance/feedback");

    private SyncService service() {
        liveService = new SyncService(local, mock(CloudStore.class), new AppConfig(env), new ObjectMapper());
        return liveService;
    }

    @AfterEach void stopSender() {
        if (liveService != null) liveService.close();
    }

    private MockRestServiceServer server(SyncService service) {
        return MockRestServiceServer.bindTo((RestTemplate) ReflectionTestUtils.getField(service, "http")).build();
    }

    private Records.Event event() {
        Records.Event event = new Records.Event();
        event.eventId = "event-001";
        event.employeeId = "E10001";
        event.employeeName = "张三";
        event.deviceId = "terminal-001";
        event.occurredAt = "2026-10-29T01:00:00Z";
        event.punchType = "PUNCH";
        event.similarity = 0.83;
        return event;
    }

    @Test void postsEmployeeAndAttendanceResultWithoutRequiringAuthentication() throws Exception {
        SyncService service = service();
        MockRestServiceServer server = server(service);
        server.expect(requestTo(env.getProperty("app.third-party.url"))).andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", "event-001"))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"schemaVersion\":\"1.0\",\"eventId\":\"event-001\",\"employeeId\":\"E10001\",\"employeeName\":\"张三\",\"deviceId\":\"terminal-001\",\"occurredAt\":\"2026-10-29T01:00:00Z\",\"punchType\":\"PUNCH\",\"attendanceResult\":\"SUCCESS\",\"recognitionMethod\":\"FACE\",\"similarity\":0.83}", true))
                .andRespond(withSuccess("{\"success\":true,\"eventId\":\"event-001\"}", MediaType.APPLICATION_JSON));
        service.send(event());
        server.verify();
    }

    @ExtendWith(OutputCaptureExtension.class)
    @Test void lanReceiverGetsEmployeeNumberResultAndStationWithoutLogin(CapturedOutput output) {
        env.withProperty("app.third-party.url", RECEIVER_URL)
                .withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.compact-payload", "true")
                .withProperty("app.third-party.success-code", "200")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        Records.Event event = event();
        service.watchEvent(event);
        when(local.remotePending()).thenReturn(Collections.singletonList(event));
        when(local.bindStationUuid(event.eventId, STATION_UUID)).thenReturn(STATION_UUID);
        server.expect(requestTo(STATION_URL)).andExpect(method(HttpMethod.GET))
                .andExpect(headerDoesNotExist("Authorization"))
                .andRespond(withSuccess("{\"code\":200,\"message\":\"success\",\"uuid\":\"178BFBFF00A50F00\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(RECEIVER_URL)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", event.eventId))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(headerDoesNotExist("Cookie"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"employeeId\":\"E10001\",\"attendanceResult\":\"SUCCESS\",\"tenantName\":\"宁波惟实智能有限公司\",\"stationUuId\":\"178BFBFF00A50F00\"}", true))
                .andRespond(withSuccess("{\"code\":200,\r\n\"message\":\"已接收\",\"data\":{\"id\":42}}", MediaType.APPLICATION_JSON));
        service.remoteTick();
        assertTrue(output.getAll().contains("第三方考勤响应 eventId=event-001 HTTP 200 响应体="
                + "{\"code\":200,\\r\\n\"message\":\"已接收\",\"data\":{\"id\":42}}"));
        verify(local).remoteSent(event.eventId);
        assertEquals("已接收", service.feedbackFor(event.employeeId).message);
        verify(local, never()).fallbackStationUuid();
        server.verify();
    }

    private void awaitStatus(SyncService service, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!service.thirdPartyStatus().contains(expected) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(service.thirdPartyStatus().contains(expected), service.thirdPartyStatus());
    }

    @Test void facePageShowsTheBusinessMessageForBothHttp200AndHttp500() throws Exception {
        env.withProperty("app.face.recognition-only", "true");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        String message = "nested exception is org.apache.ibatis.binding.BindingException: Parameter 'tenantId' not found. Available parameters are [staffNo, id, param1, param2]";
        String body = "{\"code\":500,\"message\":\"" + message + "\",\"data\":null}";
        String url = env.getProperty("app.third-party.url");
        server.expect(requestTo(url)).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        server.expect(requestTo(url)).andRespond(withServerError().body(body).contentType(MediaType.APPLICATION_JSON));
        server.expect(requestTo(url)).andRespond(withSuccess(
                "{\"code\":200,\"message\":\"操作成功\",\"data\":null}", MediaType.APPLICATION_JSON));
        for (int attempt = 0; attempt < 2; attempt++) {
            service.enqueueRecognition("E1", "测试", 0.9, System.currentTimeMillis());
            awaitStatus(service, "等待本人再次确认");
            assertEquals("error", service.feedbackFor("E1").state);
            assertEquals(message, service.feedbackFor("E1").message);
            assertNull(service.feedbackFor("E2"));
            service.suspendRecognition(false);
            assertNull(service.feedbackFor("E1"));
        }
        service.enqueueRecognition("E1", "测试", 0.9, System.currentTimeMillis());
        awaitStatus(service, "第三方已确认接收");
        assertEquals("success", service.feedbackFor("E1").state);
        assertEquals("操作成功", service.feedbackFor("E1").message);
        server.verify();
    }

    @Test void recognitionOnlySendsCompactResultWithStationAndDeduplicatesContinuousPresence() throws Exception {
        env.withProperty("app.face.recognition-only", "true")
                .withProperty("app.third-party.url", RECEIVER_URL)
                .withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.compact-payload", "true")
                .withProperty("app.third-party.success-code", "200")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        server.expect(requestTo(STATION_URL)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":200,\"uuid\":\"178BFBFF00A50F00\"}", MediaType.APPLICATION_JSON));
        for (String employee : new String[]{"E1", "E2", "E1"}) {
            server.expect(requestTo(RECEIVER_URL)).andExpect(method(HttpMethod.POST))
                    .andExpect(headerDoesNotExist("Authorization"))
                    .andExpect(content().json("{\"employeeId\":\"" + employee
                            + "\",\"attendanceResult\":\"SUCCESS\",\"tenantName\":\"宁波惟实智能有限公司\",\"stationUuId\":\"178BFBFF00A50F00\"}", true))
                    .andRespond(withSuccess("{\"code\":200}", MediaType.APPLICATION_JSON));
        }
        long now = System.currentTimeMillis();
        service.refreshLiveStation();
        service.enqueueRecognition("E1", "员工一", 0.9, now);
        service.enqueueRecognition("E1", "员工一", 0.9, now + 350);
        awaitStatus(service, "第三方已确认接收");
        service.enqueueRecognition("E2", "员工二", 0.8, now + 1000);
        awaitStatus(service, "第三方已确认接收");
        service.enqueueRecognition("E1", "员工一", 0.9, now + 2000);
        awaitStatus(service, "第三方已确认接收");
        verifyNoInteractions(local);
        server.verify();
    }

    @Test void onlyANewConfirmedFrameCanRetryWithOriginalKeyAndFallbackStation() throws Exception {
        env.withProperty("app.face.recognition-only", "true")
                .withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        when(local.fallbackStationUuid()).thenReturn(FALLBACK_UUID);
        long now = System.currentTimeMillis();
        AtomicReference<String> firstKey = new AtomicReference<>();
        server.expect(requestTo(STATION_URL)).andRespond(request -> { throw new ConnectException("Connection refused"); });
        for (boolean success : new boolean[]{false, true}) {
            server.expect(requestTo(env.getProperty("app.third-party.url")))
                    .andExpect(request -> {
                        String key = request.getHeaders().getFirst("Idempotency-Key");
                        assertNotNull(key);
                        if (success) assertEquals(firstKey.get(), key); else firstKey.set(key);
                    })
                    .andExpect(jsonPath("$.occurredAt").value(java.time.Instant.ofEpochMilli(now).toString()))
                    .andExpect(jsonPath("$.stationUuId").value(FALLBACK_UUID))
                    .andRespond(withSuccess("{\"success\":" + success + "}", MediaType.APPLICATION_JSON));
        }
        service.enqueueRecognition("E1", "测试", 0.9, now);
        awaitStatus(service, "等待本人再次确认");
        service.enqueueRecognition("E1", "测试", 0.9, now + 350);
        service.remoteTick();
        assertTrue(service.thirdPartyStatus().contains("等待本人再次确认"));
        service.enqueueRecognition("E1", "测试", 0.9, now + 10000);
        awaitStatus(service, "第三方已确认接收");
        verify(local).fallbackStationUuid();
        verifyNoMoreInteractions(local);
        server.verify();
    }

    @Test void disabledThirdPartyDoesNotQueueOrSendRecognitions() {
        env.withProperty("app.face.recognition-only", "true").withProperty("app.third-party.enabled", "false");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        service.enqueueRecognition("E1", "测试", 0.9, 1000);
        service.remoteTick();
        assertEquals("第三方接口未启用", service.thirdPartyStatus());
        assertEquals(0, service.state().get("recognitionPending"));
        verify(local).counts();
        verifyNoMoreInteractions(local);
        server.verify();
    }

    @Test void rejectedRecognitionIsNotRetriedOrPersisted() throws Exception {
        env.withProperty("app.face.recognition-only", "true");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        server.expect(requestTo(env.getProperty("app.third-party.url"))).andRespond(withBadRequest());
        service.enqueueRecognition("E1", "测试", 0.9, System.currentTimeMillis());
        awaitStatus(service, "停止重试");
        service.remoteTick();
        service.remoteTick();
        assertTrue(service.thirdPartyStatus().contains("HTTP 400"));
        assertTrue(service.thirdPartyStatus().contains("停止重试"));
        assertEquals(0, service.state().get("recognitionPending"));
        verify(local).counts();
        verifyNoMoreInteractions(local);
        server.verify();
    }

    @Test void continuousPresenceReportsOnceAndEmptyFrameAllowsImmediateReturn() {
        env.withProperty("app.third-party.since", "1970-01-01T00:00:01Z")
                .withProperty("app.face.dedup-seconds", "60");
        RecognitionQueue queue = new RecognitionQueue(new AppConfig(env));
        assertNull(queue.confirm("E1", "员工", 0.9, 999));
        Records.Event first = queue.confirm("E1", "员工", 0.9, 1000);
        assertTrue(queue.beginPost(first, 1000));
        queue.complete(first, "已确认");
        queue.suspend(true);
        assertNull(queue.confirm("E1", "员工", 0.9, 1200));
        queue.suspend(false);
        Records.Event returned = queue.confirm("E1", "员工", 0.9, 1300);
        assertNotEquals(first.eventId, returned.eventId);
        assertTrue(queue.beginPost(returned, 1300));
        queue.complete(returned, "已确认");
        for (int t = 1350; t < 62000; t += 350) assertNull(queue.confirm("E1", "员工", 0.9, t));
        queue.suspend(false);
        Records.Event second = queue.confirm("E1", "员工", 0.9, 63000);
        assertNotEquals(first.eventId, second.eventId);
        assertTrue(queue.beginPost(second, 63010));
        queue.fail(second, "超时", false, 12);
        queue.suspend(false);
        assertFalse(queue.beginPost(second, 63420));
        assertEquals(0, queue.size());
        assertFalse(queue.isCurrent(second));
    }

    @Test void personLeavingDuringStationLookupCancelsThePostAndTheNextEmployeeStillSends() throws Exception {
        env.withProperty("app.face.recognition-only", "true")
                .withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        CountDownLatch fetching = new CountDownLatch(1), release = new CountDownLatch(1);
        server.expect(requestTo(STATION_URL)).andRespond(request -> {
            fetching.countDown();
            try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
            return withSuccess("{\"uuid\":\"station\",\"code\":200}", MediaType.APPLICATION_JSON).createResponse(request);
        });
        server.expect(requestTo(env.getProperty("app.third-party.url")))
                .andExpect(jsonPath("$.employeeId").value("E2"))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));
        try {
            service.enqueueRecognition("E1", "员工一", 0.9, System.currentTimeMillis());
            assertTrue(fetching.await(2, TimeUnit.SECONDS));
            service.suspendRecognition(false);
            service.remoteTick();
            service.enqueueRecognition("E2", "员工二", 0.9, System.currentTimeMillis());
            release.countDown();
            awaitStatus(service, "第三方已确认接收");
            server.verify();
        } finally {
            release.countDown();
        }
    }

    @Test void nextEmployeeCanSendWhilePreviousResponseIsOutstanding() throws Exception {
        env.withProperty("app.face.recognition-only", "true");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        CountDownLatch firstPosted = new CountDownLatch(1), release = new CountDownLatch(1);
        server.expect(requestTo(env.getProperty("app.third-party.url")))
                .andExpect(jsonPath("$.employeeId").value("E1")).andRespond(request -> {
                    firstPosted.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException ex) { throw new AssertionError(ex); }
                    return withServerError().createResponse(request);
                });
        server.expect(requestTo(env.getProperty("app.third-party.url")))
                .andExpect(jsonPath("$.employeeId").value("E2"))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));
        try {
            service.enqueueRecognition("E1", "员工一", 0.9, System.currentTimeMillis());
            assertTrue(firstPosted.await(2, TimeUnit.SECONDS));
            service.suspendRecognition(false);
            service.enqueueRecognition("E2", "员工二", 0.9, System.currentTimeMillis());
            awaitStatus(service, "第三方已确认接收");
            release.countDown();
            // 等待两个请求都已返回，旧人的 500 响应不能覆盖新人的成功状态或重新入队。
            java.util.concurrent.ThreadPoolExecutor sender = (java.util.concurrent.ThreadPoolExecutor)
                    ReflectionTestUtils.getField(service, "liveSender");
            sender.shutdown();
            assertTrue(sender.awaitTermination(2, TimeUnit.SECONDS));
            assertEquals("第三方已确认接收", service.thirdPartyStatus());
            assertNull(service.feedbackFor("E1"));
            assertEquals("匹配成功", service.feedbackFor("E2").message);
            server.verify();
        } finally {
            release.countDown();
        }
    }

    @Test void stationConnectionFailureStillAttemptsDeliveryWithTheLocalUuid() {
        env.withProperty("app.third-party.url", RECEIVER_URL)
                .withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        Records.Event event = event();
        when(local.remotePending()).thenReturn(Collections.singletonList(event));
        when(local.fallbackStationUuid()).thenReturn(FALLBACK_UUID);
        when(local.bindStationUuid(event.eventId, FALLBACK_UUID)).thenReturn(FALLBACK_UUID);
        server.expect(requestTo(STATION_URL)).andRespond(request -> { throw new ConnectException("Connection refused"); });
        server.expect(requestTo(RECEIVER_URL)).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.stationUuId").value(FALLBACK_UUID))
                .andRespond(request -> { throw new ConnectException("Connection refused"); });

        service.remoteTick();
        assertTrue(service.state().get("thirdParty").toString().startsWith("考勤接收端无法连接"));
        verify(local).remoteFailed(event, "考勤接收端无法连接或响应超时", false);
        verify(local, never()).remoteSent(anyString());
        server.verify();
    }

    @Test void retryKeepsTheFallbackUuidAndNewEventsCanUseTheRecoveredStation() {
        env.withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.station-uuid-url", STATION_URL);
        SyncService service = service();
        MockRestServiceServer server = server(service);
        Records.Event event = event();
        Records.Event laterEvent = event();
        laterEvent.eventId = "event-002";
        when(local.remotePending()).thenReturn(Collections.singletonList(event),
                Collections.singletonList(event), Collections.singletonList(laterEvent));
        when(local.fallbackStationUuid()).thenReturn(FALLBACK_UUID);
        when(local.bindStationUuid(event.eventId, FALLBACK_UUID)).thenReturn(FALLBACK_UUID);
        when(local.bindStationUuid(laterEvent.eventId, STATION_UUID)).thenReturn(STATION_UUID);
        server.expect(requestTo(STATION_URL)).andRespond(withSuccess("{\"code\":200}", MediaType.APPLICATION_JSON));
        for (boolean success : new boolean[]{false, true}) {
            server.expect(requestTo(env.getProperty("app.third-party.url"))).andExpect(method(HttpMethod.POST))
                    .andExpect(header("Idempotency-Key", event.eventId))
                    .andExpect(jsonPath("$.stationUuId").value(FALLBACK_UUID))
                    .andRespond(withSuccess("{\"success\":" + success + "}", MediaType.APPLICATION_JSON));
        }
        server.expect(requestTo(STATION_URL)).andRespond(withSuccess(
                "{\"code\":200,\"uuid\":\"178BFBFF00A50F00\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(env.getProperty("app.third-party.url"))).andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", laterEvent.eventId))
                .andExpect(jsonPath("$.stationUuId").value(STATION_UUID))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));

        service.remoteTick();
        verify(local).remoteFailed(eq(event), anyString(), eq(false));
        verify(local, never()).remoteSent(anyString());
        service.remoteTick();
        verify(local).remoteSent(event.eventId);
        service.remoteTick();
        verify(local).remoteSent(laterEvent.eventId);
        verify(local).fallbackStationUuid();
        verify(local).bindStationUuid(event.eventId, FALLBACK_UUID);
        server.verify();
    }

    @Test void cleartextRemoteConnectionsRequireAnExplicitPrivateAddress() {
        env.withProperty("app.third-party.url", RECEIVER_URL);
        assertThrows(IllegalArgumentException.class, () -> service().send(event()));
        env.withProperty("app.third-party.allow-lan-http", "true")
                .withProperty("app.third-party.url", "http://192.168.100.202.example.com:8888/api/face/saveFace");
        assertThrows(IllegalArgumentException.class, () -> service().send(event()));
    }

    @Test void businessFailureRetainsEventAndRetryReusesOriginalPayload() {
        env.withProperty("app.third-party.success-code", "200");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        Records.Event event = event();
        when(local.remotePending()).thenReturn(Collections.singletonList(event));
        for (boolean success : new boolean[]{false, true}) {
            server.expect(requestTo(env.getProperty("app.third-party.url")))
                    .andExpect(header("Idempotency-Key", event.eventId))
                    .andExpect(jsonPath("$.employeeName").value("张三"))
                    .andExpect(jsonPath("$.occurredAt").value(event.occurredAt))
                    .andExpect(jsonPath("$.attendanceResult").value("SUCCESS"))
                    .andRespond(withSuccess("{\"code\":200,\"success\":" + success + "}", MediaType.APPLICATION_JSON));
        }
        service.remoteTick();
        verify(local).remoteFailed(eq(event), anyString(), eq(false));
        verify(local, never()).remoteSent(anyString());
        service.remoteTick();
        verify(local).remoteSent(event.eventId);
        server.verify();
    }

    @Test void emptyAcknowledgementCannotMarkEventAsDelivered() {
        SyncService service = service();
        MockRestServiceServer server = server(service);
        Records.Event event = event();
        when(local.remotePending()).thenReturn(Collections.singletonList(event));
        server.expect(requestTo(env.getProperty("app.third-party.url"))).andRespond(withSuccess("", MediaType.APPLICATION_JSON));
        service.remoteTick();
        verify(local).remoteFailed(eq(event), anyString(), eq(false));
        verify(local, never()).remoteSent(anyString());
        server.verify();
    }

    @Test void legacyFieldMappingAndOptionalBearerTokenRemainSupported() throws Exception {
        env.withProperty("app.third-party.employee-id-field", "staffId").withProperty("app.third-party.token", "test-token")
                .withProperty("app.third-party.success-field", "/data/code").withProperty("app.third-party.success-value", "0");
        SyncService service = service();
        MockRestServiceServer server = server(service);
        server.expect(requestTo(env.getProperty("app.third-party.url")))
                .andExpect(header("Authorization", "Bearer test-token"))
                .andExpect(jsonPath("$.staffId").value("E10001"))
                .andExpect(jsonPath("$.employeeId").doesNotExist())
                .andExpect(jsonPath("$.employeeName").value("张三"))
                .andRespond(withSuccess("{\"data\":{\"code\":0}}", MediaType.APPLICATION_JSON));
        service.send(event());
        server.verify();
    }

    @Test void mappingCannotOverwriteAttendanceFields() {
        env.withProperty("app.third-party.employee-id-field", "attendanceResult");
        assertThrows(IllegalArgumentException.class, () -> service().send(event()));
    }
}
