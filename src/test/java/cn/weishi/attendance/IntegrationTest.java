package cn.weishi.attendance;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.controller.ApiController;
import cn.weishi.attendance.controller.ApiErrors;
import cn.weishi.attendance.model.Records;
import cn.weishi.attendance.repository.CloudStore;
import cn.weishi.attendance.repository.LocalStore;
import cn.weishi.attendance.service.Gallery;
import cn.weishi.attendance.service.SyncService;
import cn.weishi.attendance.utils.FaceEngine;
import cn.weishi.attendance.utils.FeatureCodec;

import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.opencv.core.*;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 用独立数据库验证 Spring 装配、HTTP 入口、模型加载和同步流程。 */
@SpringBootTest(properties={"app.face.recognition-only=false","app.third-party.enabled=false","app.feature-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","app.local-password=test-local-password","app.data-dir=./target/integration-data-${random.uuid}","app.camera.enabled=false","app.cloud.enabled=false"})
@AutoConfigureMockMvc
@TestPropertySource(properties = "app.face-lan-address=192.168.100.202")
class IntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired FaceEngine engine;
    @Autowired LocalStore local;
    @Autowired FeatureCodec codec;
    private RequestPostProcessor fromLan(String client) {
        return request -> {
            request.setLocalAddr("192.168.100.202");
            request.setRemoteAddr(client);
            return request;
        };
    }

    @Test void sameSubnetCanAccessAllPagesAndApis() throws Exception {
        RequestPostProcessor lan = fromLan("192.168.100.55");
        for (String path : new String[]{"/", "/index.html", "/app.css?v=1", "/app.js?v=1", "/api/status",
                "/api/employees/page?status=active&page=1&size=10",
                "/face.html", "/face.js?v=1", "/face.css", "/preview.js", "/api/face/live"}) {
            mvc.perform(get(path).with(lan)).andExpect(status().isOk());
        }
        // 测试实例关闭摄像头，流请求通过访问检查后应返回设备不可用。
        mvc.perform(get("/api/face/stream.mjpg?t=1").with(lan)).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/enroll/stream.mjpg?t=1").with(lan)).andExpect(status().isServiceUnavailable());
        // 测试库关闭云端连接，使用空表单验证访问权限，不写入员工信息。
        mvc.perform(post("/api/gallery/refresh").with(lan)).andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/enroll/camera").with(lan).contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
        for (String path : new String[]{"/api/employees/enable", "/api/employees/number"}) {
            mvc.perform(patch(path).with(lan).contentType("application/json").content("{}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(delete("/api/employees/E1").with(lan)).andExpect(status().isServiceUnavailable());
        // 原先仅限本机访问的管理接口，现应允许同网段客户端直接调用。
        for (String path : new String[]{"/api/employees", "/api/events", "/api/camera/status"}) {
            mvc.perform(get(path).with(lan)).andExpect(status().isOk());
        }
        mvc.perform(post("/api/camera/stop").with(lan)).andExpect(status().isOk());
        mvc.perform(multipart("/api/enroll/photo")
                        .file(new MockMultipartFile("file", "empty.jpg", "image/jpeg", new byte[0]))
                        .param("employeeId", "E-LAN-TEST").param("name", "LAN测试").with(lan))
                .andExpect(status().isBadRequest());
        // 不同网段及伪造转发头仍不能访问。
        mvc.perform(get("/").with(fromLan("192.168.101.55"))).andExpect(status().isForbidden());
        mvc.perform(get("/face.html").with(fromLan("192.168.101.55"))
                .header("X-Forwarded-For", "127.0.0.1")).andExpect(status().isForbidden());
    }
    /** 局域网来源的预检和实际管理接口调用均应成功并返回 CORS 响应头。 */
    @Test void corsPreflightAndManagementApisAreAllowedFromLan() throws Exception {
        mvc.perform(options("/api/status")
                        .with(fromLan("192.168.100.55"))
                        .header("Origin", "http://192.168.100.55:5173")
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "authorization,content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://192.168.100.55:5173"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        mvc.perform(get("/api/events").with(fromLan("192.168.100.55"))
                        .header("Origin", "http://192.168.100.55:5173"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://192.168.100.55:5173"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
    }

    @Test void pagesAndReadEndpointsWorkWithoutLogin() throws Exception {
        for (String path : new String[]{"/", "/face.html", "/preview.js", "/api/status", "/api/employees", "/api/events", "/api/camera/status"}) {
            mvc.perform(get(path)).andExpect(status().isOk())
                    .andExpect(header().doesNotExist("WWW-Authenticate"))
                    .andExpect(header().doesNotExist("Location"));
        }
        mvc.perform(get("/api/status")).andExpect(jsonPath("$.modelVersion").value(FeatureCodec.MODEL_VERSION));
        mvc.perform(get("/api/face/live")).andExpect(status().isOk())
                .andExpect(jsonPath("$.serverTime").isNumber())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.recognition.recognitionOnly").value(false))
                .andExpect(jsonPath("$.thirdPartyStatus").isString());
        mvc.perform(get("/login")).andExpect(status().isNotFound());
        mvc.perform(get("/api/csrf")).andExpect(status().isNotFound());
    }
    @Test void writeEndpointsWorkWithoutSessionOrToken() throws Exception {
        mvc.perform(post("/api/recognition/false")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(post("/api/recognition/true")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        // 这些调用应到达业务层并返回业务错误，而不是被鉴权过滤器拒绝。
        mvc.perform(delete("/api/employees/anonymous-test")).andExpect(status().isServiceUnavailable());
        mvc.perform(post("/api/enroll/camera").contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
    }
    @Test void cameraControlsNeedNeitherLoginNorCsrfAndStillRespectDeviceConfiguration() throws Exception {
        mvc.perform(get("/api/camera/status")).andExpect(status().isOk()).andExpect(jsonPath("$.running").value(false));
        mvc.perform(post("/api/camera/stop")).andExpect(status().isOk())
                .andExpect(jsonPath("$.running").value(false)).andExpect(jsonPath("$.stopping").value(false));
        mvc.perform(post("/api/camera/start")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("摄像头已禁用"));
        mvc.perform(get("/api/camera/stop")).andExpect(status().isMethodNotAllowed());
        for (String path : new String[]{"/api/camera/frame.jpg", "/api/camera/stream.mjpg"}) {
            mvc.perform(get(path)).andExpect(status().isServiceUnavailable())
                    .andExpect(header().doesNotExist("WWW-Authenticate"));
        }
    }
    @Test void modelRunsAndBlankImageDoesNotMatch(){Mat image=new Mat(480,640,CvType.CV_8UC3,new Scalar(100,100,100));try{FaceEngine.Result result=engine.analyze(image,new Records.Snapshot(),true);assertEquals(0,result.faceCount);assertFalse(result.accepted);}finally{image.release();}}
    @Test void optionalRealPhotoExtractsFeaturesAndRejectsAmbiguousEmployees(){
        String path=System.getProperty("face.testImage","");
        org.junit.jupiter.api.Assumptions.assumeTrue(!path.isEmpty(),"提供 -Dface.testImage=图片路径 可运行真实照片模型冒烟测试");
        Mat image=org.opencv.imgcodecs.Imgcodecs.imread(path);Mat changed=new Mat();
        try{
            assertFalse(image.empty());FaceEngine.Result enrollment=engine.analyze(image,new Records.Snapshot(),false);
            assertTrue(enrollment.accepted,enrollment.message);assertEquals(128,enrollment.feature.length);
            Records.Snapshot snapshot=new Records.Snapshot();snapshot.employees.add(new Records.Employee("PHOTO01","照片测试",true));
            Records.Template template=new Records.Template();template.employeeId="PHOTO01";template.vector=enrollment.feature;snapshot.templates.add(template);
            image.convertTo(changed,-1,1.03,2);FaceEngine.Result result=engine.analyze(changed,snapshot,true);
            assertTrue(result.accepted,result.message);assertEquals("PHOTO01",result.employeeId);assertTrue(result.similarity>0.9);
            snapshot.employees.add(new Records.Employee("PHOTO02","重叠模板",true));Records.Template duplicate=new Records.Template();duplicate.employeeId="PHOTO02";duplicate.vector=enrollment.feature;snapshot.templates.add(duplicate);
            assertFalse(engine.analyze(image,snapshot,true).accepted);
        }finally{image.release();changed.release();}
    }
    @Test void cloudSnapshotAndIdempotentUploadAndExpiry() throws Exception {
        String url="jdbc:h2:mem:cloud-integration;MODE=MySQL;DB_CLOSE_DELAY=-1";
        HikariConfig hc=new HikariConfig();hc.setJdbcUrl(url);hc.setUsername("sa");hc.setPassword("test");
        try(HikariDataSource source=new HikariDataSource(hc)){
            JdbcTemplate jdbc=new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE fa_employee(employee_id VARCHAR(64) PRIMARY KEY,employee_name VARCHAR(100),active BOOLEAN)");
            jdbc.execute("CREATE TABLE fa_face_template(template_id VARCHAR(36) PRIMARY KEY,employee_id VARCHAR(64),"
                    + "model_version VARCHAR(64),feature BLOB,created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),"
                    + "FOREIGN KEY(employee_id) REFERENCES fa_employee(employee_id))");
            jdbc.execute("CREATE TABLE fa_attendance_event(event_id VARCHAR(36) PRIMARY KEY,employee_id VARCHAR(64),employee_name VARCHAR(100),device_id VARCHAR(64),occurred_at VARCHAR(40),punch_type VARCHAR(20),similarity DOUBLE)");
            AppConfig config=new AppConfig(new MockEnvironment().withProperty("app.cloud.enabled","true").withProperty("app.cloud.url",url).withProperty("app.cloud.username","sa").withProperty("app.cloud.password","test").withProperty("app.face.cache-ttl-hours","24"));
            CloudStore cloud=new CloudStore(config);
            try{
                float[] feature=new float[128];feature[0]=1;cloud.enroll("CLOUD01","云端员工",codec.encrypt(feature));
                Gallery gallery=new Gallery(local,cloud,codec,config);gallery.refresh();assertTrue(gallery.usable());assertEquals(1,gallery.snapshot().templates.size());
                Records.Event event=new Records.Event();event.eventId="idempotent-test";event.employeeId="CLOUD01";event.employeeName="云端员工";event.deviceId="test";event.occurredAt=Instant.now().toString();event.punchType="PUNCH";event.similarity=0.8;
                cloud.upload(event);cloud.upload(event);assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM fa_attendance_event",Integer.class));
                jdbc.update("INSERT INTO fa_employee VALUES (?,?,?), (?,?,?)",
                        "CLOUD02", "启用员工", true, "CLOUD00", "已停用员工", false);
                gallery.refresh();
                MockMvc employees = MockMvcBuilders.standaloneSetup(
                        new ApiController(null, null, gallery, null, null, null, null))
                        .setControllerAdvice(new ApiErrors()).build();
                employees.perform(get("/api/employees")).andExpect(jsonPath("$.length()").value(3));
                employees.perform(get("/api/employees/page"))
                        .andExpect(jsonPath("$.page").value(1))
                        .andExpect(jsonPath("$.size").value(10))
                        .andExpect(jsonPath("$.total").value(2))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD01"))
                        .andExpect(jsonPath("$.items[0].templates").value(1));
                employees.perform(get("/api/employees/page").param("page", "2").param("size", "1"))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD02"))
                        .andExpect(jsonPath("$.totalPages").value(2));
                employees.perform(get("/api/employees/page").param("status", "all"))
                        .andExpect(jsonPath("$.total").value(3))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD00"));
                employees.perform(get("/api/employees/page").param("status", "unknown")).andExpect(status().isBadRequest());
                employees.perform(get("/api/employees/page").param("page", "bad")).andExpect(status().isBadRequest());
                employees.perform(get("/api/employees/page").param("size", "101")).andExpect(status().isBadRequest());

                Records.Template original = gallery.snapshot().templates.get(0);
                java.sql.Timestamp createdAt = jdbc.queryForObject(
                        "SELECT created_at FROM fa_face_template WHERE template_id=?", java.sql.Timestamp.class, original.templateId);
                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD01\",\"newEmployeeId\":\"CLOUD02\"}"))
                        .andExpect(status().isConflict());
                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"MISSING\",\"newEmployeeId\":\"CLOUD03\"}"))
                        .andExpect(status().isNotFound());
                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD01\",\"newEmployeeId\":\"bad / id\"}"))
                        .andExpect(status().isBadRequest());
                jdbc.execute("ALTER TABLE fa_face_template ADD CONSTRAINT reject_test_move CHECK (employee_id <> 'BLOCKED')");
                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD01\",\"newEmployeeId\":\"BLOCKED\"}"))
                        .andExpect(status().isServiceUnavailable());
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM fa_employee WHERE employee_id='BLOCKED'", Integer.class));
                assertEquals("CLOUD01", jdbc.queryForObject("SELECT employee_id FROM fa_face_template WHERE template_id=?",
                        String.class, original.templateId));

                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD01\",\"newEmployeeId\":\"CLOUD03\"}"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.employeeId").value("CLOUD03"));
                employees.perform(get("/api/employees/page").param("page", "2").param("size", "1"))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD03"))
                        .andExpect(jsonPath("$.items[0].name").value("云端员工"))
                        .andExpect(jsonPath("$.items[0].templates").value(1));
                Records.Template moved = local.loadSnapshot().templates.get(0);
                assertEquals("CLOUD03", moved.employeeId);
                assertEquals(original.templateId, moved.templateId);
                assertArrayEquals(original.encryptedFeature, moved.encryptedFeature);
                assertEquals(createdAt, jdbc.queryForObject(
                        "SELECT created_at FROM fa_face_template WHERE template_id=?", java.sql.Timestamp.class, original.templateId));
                assertEquals("CLOUD01", jdbc.queryForObject("SELECT employee_id FROM fa_attendance_event WHERE event_id=?",
                        String.class, event.eventId));
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM fa_employee WHERE employee_id='CLOUD01'", Integer.class));

                employees.perform(delete("/api/employees/CLOUD03")).andExpect(status().isOk());
                employees.perform(patch("/api/employees/number").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD03\",\"newEmployeeId\":\"CLOUD04\"}"))
                        .andExpect(status().isOk());
                employees.perform(get("/api/employees/page").param("page", "2").param("size", "1"))
                        .andExpect(jsonPath("$.page").value(1))
                        .andExpect(jsonPath("$.total").value(1))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD02"));
                employees.perform(get("/api/employees/page").param("status", "inactive").param("page", "2").param("size", "1"))
                        .andExpect(jsonPath("$.total").value(2))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD04"))
                        .andExpect(jsonPath("$.items[0].active").value(false))
                        .andExpect(jsonPath("$.items[0].templates").value(0));
                assertEquals(0, gallery.snapshot().templates.size());
                employees.perform(patch("/api/employees/enable").contentType("application/json")
                                .content("{\"employeeId\":\"UNKNOWN\"}"))
                        .andExpect(status().isNotFound());
                employees.perform(patch("/api/employees/enable").contentType("application/json").content("{}"))
                        .andExpect(status().isBadRequest());
                employees.perform(patch("/api/employees/enable").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD04\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.active").value(true))
                        .andExpect(jsonPath("$.requiresEnrollment").value(true));
                employees.perform(get("/api/employees/page").param("status", "active").param("page", "2").param("size", "1"))
                        .andExpect(jsonPath("$.items[0].employeeId").value("CLOUD04"))
                        .andExpect(jsonPath("$.items[0].name").value("云端员工"))
                        .andExpect(jsonPath("$.items[0].templates").value(0));
                gallery.enroll("CLOUD04", "云端员工", feature);
                String newTemplateId = gallery.snapshot().templates.get(0).templateId;
                // 管理员若在云端只切换启停状态，仍保留模板，再启用时应直接同步。
                jdbc.update("UPDATE fa_employee SET active=0 WHERE employee_id='CLOUD04'");
                gallery.refresh();
                employees.perform(patch("/api/employees/enable").contentType("application/json")
                                .content("{\"employeeId\":\"CLOUD04\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.requiresEnrollment").value(false));
                assertEquals(newTemplateId, local.loadSnapshot().templates.get(0).templateId);
                gallery.snapshot().fetchedAt=System.currentTimeMillis()-25*3600000L;assertFalse(gallery.usable());
            }finally{cloud.close();}
        }
    }
    @Test void thirdPartyBusinessFailureDoesNotPreventNextEmployee() throws Exception{
        String suffix=Long.toHexString(System.nanoTime());String bad="BAD"+suffix,good="GOOD"+suffix;
        AtomicInteger calls=new AtomicInteger();ObjectMapper mapper=new ObjectMapper();HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/attendance",exchange->{try{byte[] request=read(exchange.getRequestBody());String id=mapper.readTree(request).path("employeeId").asText();String eventId=mapper.readTree(request).path("eventId").asText();assertEquals(eventId,exchange.getRequestHeaders().getFirst("Idempotency-Key"));calls.incrementAndGet();byte[] reply=(id.equals(bad)?"{\"success\":false}":"{\"success\":true}").getBytes("UTF-8");exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,reply.length);exchange.getResponseBody().write(reply);}finally{exchange.close();}});server.start();
        try{
            Records.Event failed=local.record(bad,"失败测试",0.8);Records.Event accepted=local.record(good,"成功测试",0.8);
            AppConfig config=new AppConfig(new MockEnvironment().withProperty("app.face.recognition-only","false").withProperty("app.cloud.enabled","false").withProperty("app.third-party.enabled","true").withProperty("app.third-party.url","http://127.0.0.1:"+server.getAddress().getPort()+"/attendance"));
            CloudStore cloud=new CloudStore(config);SyncService service=new SyncService(local,cloud,config,mapper);service.remoteTick();
            Records.Event a=local.recent().stream().filter(e->e.eventId.equals(failed.eventId)).findFirst().get();Records.Event b=local.recent().stream().filter(e->e.eventId.equals(accepted.eventId)).findFirst().get();
            assertEquals("PENDING",a.remoteStatus);assertEquals(1,a.retryCount);assertEquals("SYNCED",b.remoteStatus);assertTrue(calls.get()>=2);
        }finally{server.stop(0);}
    }
    private static byte[] read(java.io.InputStream input)throws java.io.IOException{java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();byte[] buffer=new byte[4096];int n;while((n=input.read(buffer))!=-1)output.write(buffer,0,n);return output.toByteArray();}
}
