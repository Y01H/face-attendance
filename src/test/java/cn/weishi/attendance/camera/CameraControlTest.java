package cn.weishi.attendance.camera;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.controller.ApiController;
import cn.weishi.attendance.controller.ApiErrors;
import cn.weishi.attendance.service.RecognitionService;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.opencv.core.Mat;
import org.opencv.videoio.VideoCapture;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ATTENDANCE;
import static cn.weishi.attendance.service.RecognitionService.CameraUse.ENROLLMENT;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 用模拟驱动验证摄像头启停、资源释放和控制接口。 */
class CameraControlTest {
    @BeforeAll static void loadOpenCv() {
        nu.pattern.OpenCV.loadLocally();
    }

    @Test void repeatedStartStopReleasesDeviceAndAllowsRestart() throws Exception {
        PreviewFrames frames = new PreviewFrames();
        CameraService camera = spy(new CameraService(new AppConfig(new MockEnvironment()), null, frames));
        VideoCapture device = mock(VideoCapture.class);
        doReturn(device).when(camera).createCapture();
        when(device.open(anyInt(), anyInt())).thenReturn(true);
        CountDownLatch firstRead = new CountDownLatch(1);
        when(device.read(any(Mat.class))).thenAnswer(call -> {
            firstRead.countDown();
            new CountDownLatch(1).await(); // stop 必须中断采集并执行 finally。
            return false;
        });
        try {
            camera.start();
            assertTrue(firstRead.await(2, TimeUnit.SECONDS));
            camera.start();
            verify(device, times(1)).open(anyInt(), anyInt());
            assertEquals(true, camera.state().get("running"));
            frames.publish(System.currentTimeMillis(), new byte[]{1});
            camera.stop();
            assertStopped(camera, frames);
            verify(device, times(1)).release();
            camera.stop();
            verify(device, times(1)).release();

            // 用新的 latch 确认第二次启动确实重新进入了设备读取。
            CountDownLatch restarted = new CountDownLatch(1);
            doAnswer(call -> {
                restarted.countDown();
                new CountDownLatch(1).await();
                return false;
            }).when(device).read(any(Mat.class));
            camera.start();
            assertTrue(restarted.await(2, TimeUnit.SECONDS));
            camera.stop();
            verify(device, times(2)).release();
            assertStopped(camera, frames);
        } finally {
            camera.stop();
        }
    }

    @Test void stuckDriverBlocksRestartUntilOriginalDeviceIsReleased() throws Exception {
        CameraService camera = spy(new CameraService(new AppConfig(new MockEnvironment()), null, new PreviewFrames()));
        VideoCapture device = mock(VideoCapture.class);
        doReturn(device).when(camera).createCapture();
        when(device.open(anyInt(), anyInt())).thenReturn(true);
        CountDownLatch reading = new CountDownLatch(1), unblock = new CountDownLatch(1), released = new CountDownLatch(1);
        when(device.read(any(Mat.class))).thenAnswer(call -> {
            reading.countDown();
            boolean finished = false;
            while (!finished) {
                try { unblock.await(); finished = true; }
                catch (InterruptedException ignored) { /* 模拟忽略中断的原生驱动 */ }
            }
            return false;
        });
        doAnswer(call -> { released.countDown(); return null; }).when(device).release();
        try {
            camera.start();
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, camera::stop);
            assertEquals(false, camera.state().get("running"));
            assertEquals(true, camera.state().get("stopping"));
            assertThrows(IllegalStateException.class, camera::start);
            verify(device, never()).release();
        } finally {
            unblock.countDown();
            assertTrue(released.await(2, TimeUnit.SECONDS));
            camera.stop();
        }
        assertEquals(false, camera.state().get("stopping"));
    }

    @Test void manualStartupAndDisabledCameraRespectConfiguration() {
        CameraService manual = new CameraService(new AppConfig(new MockEnvironment()
                .withProperty("app.camera.auto-start", "false")), null, new PreviewFrames());
        manual.autoStart();
        assertEquals(false, manual.state().get("running"));
        assertEquals("已关闭", manual.state().get("state"));
        CameraService disabled = new CameraService(new AppConfig(new MockEnvironment()
                .withProperty("app.camera.enabled", "false")), null, new PreviewFrames());
        disabled.autoStart();
        assertThrows(IllegalStateException.class, disabled::start);
        assertEquals(false, disabled.state().get("running"));
    }

    @Test void controlEndpointsReturnCameraStateAndReportUnavailableDevice() throws Exception {
        CameraService camera = mock(CameraService.class);
        when(camera.state()).thenReturn(Collections.singletonMap("running", false));
        RecognitionService recognition = mock(RecognitionService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ApiController(camera, null, null, recognition, null, null, new PreviewFrames()))
                .setControllerAdvice(new ApiErrors()).build();
        mvc.perform(get("/api/camera/status")).andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false));
        mvc.perform(post("/api/camera/start")).andExpect(status().isOk());
        verify(camera).start();
        mvc.perform(post("/api/camera/stop")).andExpect(status().isOk());
        verify(camera).stop();
        verify(recognition).clearRecognition();
        doThrow(new IllegalStateException("摄像头正在关闭")).when(camera).start();
        mvc.perform(post("/api/camera/start")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("摄像头正在关闭"));
    }

    @Test void browserGetExplainsThatCameraControlsRequirePostWithoutChangingCamera() throws Exception {
        CameraService camera = mock(CameraService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ApiController(camera, null, null, null, null, null, new PreviewFrames()))
                .setControllerAdvice(new ApiErrors()).build();
        for (String action : new String[]{"start", "stop"}) {
            mvc.perform(get("/api/camera/" + action)).andExpect(status().isMethodNotAllowed())
                    .andExpect(header().string("Allow", "POST"))
                    .andExpect(jsonPath("$.message").value("请求方法不支持，请使用 POST"));
        }
        verifyNoInteractions(camera);
    }

    @Test void onlyDedicatedStreamsSetCameraUseAndReleaseItAtEof() throws Exception {
        CameraService camera = mock(CameraService.class);
        when(camera.preview()).thenReturn(new byte[]{1});
        RecognitionService recognition = mock(RecognitionService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new ApiController(camera, null, null, recognition, null, null, new PreviewFrames())).build();
        for (String route : new String[]{"/api/camera/stream.mjpg", "/api/enroll/stream.mjpg", "/api/face/stream.mjpg"}) {
            MvcResult stream = mvc.perform(get(route)).andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(stream)).andExpect(status().isOk()).andExpect(content().string("--frame--\r\n"));
        }
        InOrder uses = inOrder(recognition);
        uses.verify(recognition).beginCameraUse(ENROLLMENT);
        uses.verify(recognition).endCameraUse(ENROLLMENT);
        uses.verify(recognition).beginCameraUse(ATTENDANCE);
        uses.verify(recognition).endCameraUse(ATTENDANCE);
        verifyNoMoreInteractions(recognition);
    }

    private void assertStopped(CameraService camera, PreviewFrames frames) {
        assertEquals(false, camera.state().get("running"));
        assertEquals(false, camera.state().get("stopping"));
        assertEquals(0L, camera.state().get("lastFrame"));
        assertNull(frames.current());
        assertThrows(IllegalStateException.class, camera::preview);
        assertThrows(IllegalStateException.class, camera::snapshot);
    }
}
