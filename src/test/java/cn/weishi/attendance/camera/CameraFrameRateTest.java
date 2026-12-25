package cn.weishi.attendance.camera;

import cn.weishi.attendance.config.AppConfig;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Scalar;
import org.opencv.videoio.VideoCapture;
import org.opencv.videoio.Videoio;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用合成图像验证驱动帧率配置和无新帧时的等待行为。 */
class CameraFrameRateTest {
    @BeforeAll static void loadOpenCv() { nu.pattern.OpenCV.loadLocally(); }

    @ParameterizedTest @ValueSource(ints = {0, 120})
    void zeroLeavesDriverFrameRateAloneAndPositiveRateIsNotClamped(int fps) throws Exception {
        AppConfig config = new AppConfig(new MockEnvironment()
                .withProperty("app.camera.fps", Integer.toString(fps))
                .withProperty("app.camera.preview-fps", Integer.toString(fps)));
        CameraService camera = spy(new CameraService(config, null, new PreviewFrames()));
        VideoCapture device = mock(VideoCapture.class);
        doReturn(device).when(camera).createCapture();
        when(device.open(anyInt(), anyInt())).thenReturn(true);
        CountDownLatch reading = new CountDownLatch(1);
        when(device.read(any(Mat.class))).thenAnswer(call -> {
            reading.countDown();
            new CountDownLatch(1).await();
            return false;
        });
        try {
            camera.start();
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            if (fps == 0) verify(device, never()).set(eq(Videoio.CAP_PROP_FPS), anyDouble());
            else verify(device).set(Videoio.CAP_PROP_FPS, 120);
            assertEquals(fps, camera.state().get("requestedFps"));
            assertEquals(fps, camera.state().get("previewFpsLimit"));
            awaitEncoderWaiting(camera);
        } finally {
            camera.stop();
        }
        assertEquals(false, camera.state().get("stopping"));
    }

    @Test void unlimitedPreviewEncodesOnlyNewFramesAndCanStopWhileWaiting() throws Exception {
        PreviewFrames frames = spy(new PreviewFrames());
        CameraService camera = spy(new CameraService(new AppConfig(new MockEnvironment()), null, frames));
        VideoCapture device = mock(VideoCapture.class);
        Semaphore requested = new Semaphore(0), published = new Semaphore(0);
        doReturn(device).when(camera).createCapture();
        when(device.open(anyInt(), anyInt())).thenReturn(true);
        when(device.read(any(Mat.class))).thenAnswer(call -> {
            requested.acquire();
            Mat image = call.getArgument(0);
            image.create(16, 16, CvType.CV_8UC3);
            image.setTo(new Scalar(80, 80, 80));
            return true;
        });
        doAnswer(call -> {
            call.callRealMethod();
            published.release();
            return null;
        }).when(frames).publish(anyLong(), any(byte[].class));
        try {
            camera.start();
            awaitEncoderWaiting(camera);
            requested.release();
            assertTrue(published.tryAcquire(2, TimeUnit.SECONDS));
            long previous = frames.current().sequence;
            awaitEncoderWaiting(camera);
            verify(frames, times(1)).publish(anyLong(), any(byte[].class));
            for (int i = 0; i < 120; i++) {
                requested.release();
                assertTrue(published.tryAcquire(2, TimeUnit.SECONDS), "Encoder did not consume a new frame");
                assertTrue(frames.current().sequence > previous);
                previous = frames.current().sequence;
            }
            awaitEncoderWaiting(camera);
            verify(frames, times(121)).publish(anyLong(), any(byte[].class));
            camera.stop();
            assertNull(frames.current());
            assertEquals(false, camera.state().get("running"));
            assertEquals(false, camera.state().get("stopping"));
        } finally {
            camera.stop();
        }
    }

    @Test void negativeRatesAreRejectedBeforeOpeningDevice() {
        for (String key : new String[]{"camera.fps", "camera.preview-fps"}) {
            CameraService camera = new CameraService(new AppConfig(new MockEnvironment()
                    .withProperty("app." + key, "-1")), null, new PreviewFrames());
            assertThrows(IllegalArgumentException.class, camera::start);
            assertEquals(false, camera.state().get("running"));
        }
    }

    private void awaitEncoderWaiting(CameraService camera) throws InterruptedException {
        Thread encoder = (Thread) ReflectionTestUtils.getField(camera, "encoderThread");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (encoder.getState() != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(Thread.State.WAITING, encoder.getState(), "Encoder should wait for a real new frame");
    }
}
