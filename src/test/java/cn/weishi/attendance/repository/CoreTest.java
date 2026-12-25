package cn.weishi.attendance.repository;

import cn.weishi.attendance.config.AppConfig;
import cn.weishi.attendance.model.Records;
import cn.weishi.attendance.utils.ConfirmationGate;
import cn.weishi.attendance.utils.FaceEngine;
import cn.weishi.attendance.utils.FeatureCodec;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

/** 使用独立数据目录验证持久化、连续帧确认和工位号恢复。 */
class CoreTest {
    @TempDir Path directory;
    private AppConfig config(){return new AppConfig(new MockEnvironment().withProperty("app.feature-key","AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").withProperty("app.local-password","local-password-for-test").withProperty("app.data-dir",directory.toString()).withProperty("app.face.dedup-seconds","60"));}
    @Test void encryptedFeaturesRoundTripAndRejectTampering(){
        FeatureCodec codec=new FeatureCodec(config());float[] feature=new float[128];feature[2]=1;
        byte[] encrypted=codec.encrypt(feature);assertArrayEquals(feature,codec.decrypt(encrypted));
        assertFalse(Arrays.equals(encrypted,codec.encrypt(feature)));encrypted[20]^=1;
        assertThrows(IllegalStateException.class,()->codec.decrypt(encrypted));
    }
    @Test void confirmationRequiresSameTrackAndConsecutiveIdentity(){
        ConfirmationGate gate=new ConfirmationGate();FaceEngine.Result result=new FaceEngine.Result();result.accepted=true;result.employeeId="E001";result.box=new int[]{10,10,100,100};
        assertFalse(gate.accept(result,1000,3));assertFalse(gate.accept(result,1300,3));assertTrue(gate.accept(result,1600,3));
        result.box=new int[]{300,10,100,100};assertFalse(gate.accept(result,1900,3));result.accepted=false;assertFalse(gate.accept(result,2200,3));
        result.accepted=true;assertFalse(gate.accept(result,2500,3));assertFalse(gate.accept(result,4500,3));
    }
    @Test void durableEventsDeduplicateAfterRestartAndFailureDoesNotBlockLaterEvents() throws Exception {
        Records.Event first;
        LocalStore local=new LocalStore(config());
        try{first=local.record("E001","员工一",0.8);assertNotNull(first);assertNull(local.record("E001","员工一",0.8));}
        finally{local.close();}
        local=new LocalStore(config());
        try{
            assertNull(local.record("E001","员工一",0.8));assertNotNull(local.record("E002","员工二",0.9));
            local.remoteFailed(first,"HTTP 400",true);assertEquals(1,local.remotePending().size());
            assertEquals("E002",local.remotePending().get(0).employeeId);assertEquals(1,local.retryFailed(first.eventId));assertEquals(2,local.remotePending().size());
        }finally{local.close();}
    }

    @Test void thirdPartySinceExcludesHistoryBeforeLimitingTheQueue() throws Exception {
        LocalStore local = new LocalStore(new AppConfig(new MockEnvironment()
                .withProperty("app.local-password", "local-password-for-test")
                .withProperty("app.data-dir", directory.toString())
                .withProperty("app.third-party.since", "2026-01-01T00:00:00Z")));
        try {
            for (int i = 0; i < 10; i++) local.record("OLD" + i, "以前的员工", 0.8);
            local.jdbc.update("UPDATE attendance_event SET epoch_ms=?", Instant.parse("2025-12-31T23:59:59Z").toEpochMilli());
            Records.Event current = local.record("NEW", "新打卡员工", 0.9);
            local.jdbc.update("UPDATE attendance_event SET epoch_ms=? WHERE event_id=?",
                    Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(), current.eventId);

            assertEquals(1, local.remotePending().size());
            assertEquals(current.eventId, local.remotePending().get(0).eventId);
            assertEquals(1, ((Number) local.counts().get("REMOTE_PENDING")).intValue());
            assertEquals(11, local.cloudPending().size());
        } finally {
            local.close();
        }
    }

    @Test void stationBindingSurvivesUpgradeAndRestart() throws Exception {
        LocalStore local = new LocalStore(config());
        String eventId;
        try {
            eventId = local.record("E001", "员工一", 0.8).eventId;
            local.jdbc.execute("ALTER TABLE attendance_event DROP COLUMN station_uuid");
        } finally {
            local.close();
        }
        local = new LocalStore(config());
        try {
            assertNull(local.remotePending().get(0).stationUuid);
            assertEquals("178BFBFF00A50F00", local.bindStationUuid(eventId, "178BFBFF00A50F00"));
            assertEquals("178BFBFF00A50F00", local.bindStationUuid(eventId, "another-station"));
        } finally {
            local.close();
        }
        local = new LocalStore(config());
        try {
            assertEquals("178BFBFF00A50F00", local.remotePending().get(0).stationUuid);
        } finally {
            local.close();
        }
    }

    @Test void generatedStationNumberSurvivesRestart() throws Exception {
        LocalStore local = new LocalStore(config());
        String generated;
        try {
            generated = local.fallbackStationUuid();
            assertTrue(generated.matches("[0-9A-F]{16}"));
            assertEquals(generated, local.fallbackStationUuid());
        } finally {
            local.close();
        }
        local = new LocalStore(config());
        try {
            assertEquals(generated, local.fallbackStationUuid());
        } finally {
            local.close();
        }
    }
}
