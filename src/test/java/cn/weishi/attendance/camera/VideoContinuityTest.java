package cn.weishi.attendance.camera;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过本机 HTTP 连接验证持续预览和关闭视频源后的流结束行为。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.feature-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "app.local-password=test-video-password", "app.data-dir=./target/video-continuity-data",
        "app.camera.enabled=false", "app.cloud.enabled=false", "app.face-lan-address=192.168.100.202"
})
@AutoConfigureMockMvc
class VideoContinuityTest {
    @LocalServerPort int port;
    @Autowired PreviewFrames frames;
    @MockBean CameraService camera;
    @Autowired MockMvc mvc;

    @Test void lanFaceStreamDeliversFramesToAnotherComputer() throws Exception {
        byte[] jpeg = {(byte) 255, (byte) 216, (byte) 255, (byte) 217};
        when(camera.preview()).thenReturn(jpeg);
        frames.publish(System.currentTimeMillis(), jpeg);
        try {
            MvcResult stream = mvc.perform(get("/api/face/stream.mjpg?t=1").with(req -> {
                req.setLocalAddr("192.168.100.202");
                req.setRemoteAddr("192.168.100.55");
                return req;
            })).andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
            stream.getAsyncResult(5000);
            String output = stream.getResponse().getContentAsString();
            assertTrue(output.contains("X-Frame-Sequence: "));
            assertTrue(output.contains("--frame--"));
        } finally {
            frames.clear();
        }
    }

    @Test void oneHttpConnectionSurvivesFormer55And60SecondLimitsAndEndsOnSourceClose() throws Exception {
        byte[] jpeg = {(byte) 255, (byte) 216, (byte) 255, (byte) 217};
        when(camera.preview()).thenReturn(jpeg);
        frames.publish(System.currentTimeMillis(), jpeg);
        ScheduledExecutorService producer = Executors.newSingleThreadScheduledExecutor();
        HttpURLConnection connection = null;
        try {
            ScheduledFuture<?> publishing = producer.scheduleAtFixedRate(
                    () -> frames.publish(System.currentTimeMillis(), jpeg), 0, 40, TimeUnit.MILLISECONDS);
            producer.schedule(() -> {
                publishing.cancel(false);
                frames.clear();
            }, 62, TimeUnit.SECONDS);
            connection = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/camera/stream.mjpg").openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            assertEquals(200, connection.getResponseCode());
            assertTrue(connection.getContentType().startsWith("multipart/x-mixed-replace"));
            long started = System.nanoTime();
            int received = 0;
            boolean closed = false;
            try (BufferedReader input = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.ISO_8859_1))) {
                String line;
                while ((line = input.readLine()) != null) {
                    if (line.startsWith("X-Frame-Sequence: ")) received++;
                    if ("--frame--".equals(line)) { closed = true; break; }
                }
            }
            double seconds = (System.nanoTime() - started) / 1000000000.0;
            assertTrue(seconds > 60, "Stream ended too early after " + seconds + " seconds");
            assertTrue(received > 1000, "Expected continuous frames, received " + received);
            assertTrue(closed, "Closing the source must end the multipart stream cleanly");
            System.out.println("Continuous HTTP MJPEG: " + received + " frames over " + seconds + " seconds on one connection");
        } finally {
            producer.shutdownNow();
            frames.clear();
            if (connection != null) connection.disconnect();
        }
    }
}
