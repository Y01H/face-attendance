import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;

/** Local audit fixture seeder. Reads LOCAL_DB_PASSWORD from env; no secrets in source. */
public class Seed {
    public static void main(String[] args) throws Exception {
        String dir = Paths.get(args[0]).toAbsolutePath().normalize().toString().replace('\\', '/');
        String pwd = System.getenv("LOCAL_DB_PASSWORD");
        if (pwd == null || pwd.isEmpty()) throw new IllegalStateException("LOCAL_DB_PASSWORD missing");
        Class.forName("org.h2.Driver");
        try (Connection c = DriverManager.getConnection("jdbc:h2:file:" + dir + "/terminal;DB_CLOSE_ON_EXIT=FALSE", "terminal", pwd)) {
            try (Statement st = c.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS employee_cache(employee_id VARCHAR(64) PRIMARY KEY, employee_name VARCHAR(100), active BOOLEAN NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS template_cache(template_id VARCHAR(36) PRIMARY KEY, employee_id VARCHAR(64), model_version VARCHAR(64), feature BLOB NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS cache_meta(id INT PRIMARY KEY, fetched_at BIGINT NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS terminal_station(id INT PRIMARY KEY, station_uuid VARCHAR(16) NOT NULL)");
                st.execute("CREATE TABLE IF NOT EXISTS attendance_event(event_id VARCHAR(36) PRIMARY KEY,employee_id VARCHAR(64),employee_name VARCHAR(100),device_id VARCHAR(64),occurred_at VARCHAR(40),epoch_ms BIGINT,punch_type VARCHAR(20),similarity DOUBLE,cloud_status VARCHAR(20),remote_status VARCHAR(20),retry_count INT DEFAULT 0,last_error VARCHAR(500),next_attempt BIGINT DEFAULT 0)");
                st.execute("ALTER TABLE attendance_event ADD COLUMN IF NOT EXISTS station_uuid VARCHAR");
                st.executeUpdate("MERGE INTO employee_cache KEY(employee_id) VALUES('E10001','张三',TRUE)");
                st.executeUpdate("MERGE INTO employee_cache KEY(employee_id) VALUES('E10002','李四',TRUE)");
                st.executeUpdate("MERGE INTO employee_cache KEY(employee_id) VALUES('E10003','王五',FALSE)");
            }
            long now = System.currentTimeMillis();
            String[][] events = {
                    {"11111111-1111-4111-8111-111111111111", "E10001", "张三", "2026-01-05T01:00:00Z", "0.931", "SYNCED", "SYNCED", "0", null},
                    {"22222222-2222-4222-8222-222222222222", "E10002", "李四", "2026-01-05T01:05:00Z", "0.887", "PENDING", "FAILED", "3", "HTTP 500 第三方业务未确认"},
                    {"33333333-3333-4333-8333-333333333333", "E10003", "王五", "2026-01-05T01:10:00Z", "0.842", "PENDING", "PENDING", "0", null}
            };
            try (PreparedStatement ps = c.prepareStatement(
                    "MERGE INTO attendance_event(event_id,employee_id,employee_name,device_id,occurred_at,epoch_ms,punch_type,similarity,cloud_status,remote_status,retry_count,last_error,next_attempt) KEY(event_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                int i = 0;
                for (String[] e : events) {
                    ps.setString(1, e[0]);
                    ps.setString(2, e[1]);
                    ps.setString(3, e[2]);
                    ps.setString(4, "terminal-001");
                    ps.setString(5, e[3]);
                    ps.setLong(6, now - (++i) * 60000L);
                    ps.setString(7, "PUNCH");
                    ps.setDouble(8, Double.parseDouble(e[4]));
                    ps.setString(9, e[5]);
                    ps.setString(10, e[6]);
                    ps.setInt(11, Integer.parseInt(e[7]));
                    ps.setString(12, e[8]);
                    ps.setLong(13, 0);
                    ps.executeUpdate();
                }
            }
        }
        System.out.println("seeded:" + Files.exists(Paths.get(dir + "/terminal.mv.db")));
    }
}
