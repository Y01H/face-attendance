import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

public class Probe {
    public static void main(String[] args) throws Exception {
        String dir = args[0].replace('\\', '/');
        String pwd = System.getenv("LOCAL_DB_PASSWORD");
        Class.forName("org.h2.Driver");
        try (Connection c = DriverManager.getConnection("jdbc:h2:file:" + dir + "/terminal;DB_CLOSE_ON_EXIT=FALSE", "terminal", pwd)) {
            System.out.println("readOnly=" + c.isReadOnly());
            try (Statement s = c.createStatement()) {
                try (ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM employee_cache")) {
                    rs.next();
                    System.out.println("employees=" + rs.getInt(1));
                }
                try {
                    s.executeUpdate("UPDATE employee_cache SET employee_name=employee_name WHERE employee_id='E10001'");
                    System.out.println("write=OK");
                } catch (Exception e) {
                    System.out.println("write=FAIL:" + e.getMessage());
                }
            }
        }
    }
}
