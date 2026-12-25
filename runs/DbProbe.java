import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** Reads only metadata/counts from the configured local cloud DB. Never prints credentials or PII. */
public class DbProbe {
    public static void main(String[] args) throws Exception {
        String url = System.getenv("CLOUD_DB_URL");
        String user = System.getenv("CLOUD_DB_USER");
        String pwd = System.getenv("CLOUD_DB_PASSWORD");
        Class.forName("com.mysql.cj.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(url, user, pwd); Statement s = c.createStatement()) {
            System.out.println("login=OK");
            try (ResultSet rs = s.executeQuery("SELECT VERSION(), CURRENT_USER(), DATABASE()")) {
                rs.next();
                System.out.println("version=" + rs.getString(1));
                System.out.println("current_user=" + rs.getString(2));
                System.out.println("database=" + rs.getString(3));
            }
            System.out.println("-- tables --");
            try (ResultSet rs = s.executeQuery("SHOW TABLES")) {
                while (rs.next()) System.out.println("table=" + rs.getString(1));
            }
            for (String t : new String[]{"fa_employee", "fa_face_template", "fa_attendance_event"}) {
                try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + t)) {
                    rs.next();
                    System.out.println("count." + t + "=" + rs.getLong(1));
                } catch (Exception e) {
                    System.out.println("count." + t + "=ERROR " + e.getMessage());
                }
            }
        }
    }
}
