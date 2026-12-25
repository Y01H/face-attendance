import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

public class Probe3 {
    public static void main(String[] a) throws Exception {
        File f = new File(a[0]);
        System.out.println("exists=" + f.exists() + " canWrite=" + f.canWrite() + " canRead=" + f.canRead() + " length=" + f.length() + " setWritable=" + f.setWritable(true));
        try (FileChannel ch = FileChannel.open(f.toPath(), StandardOpenOption.WRITE)) {
            System.out.println("channel-write=OK");
        } catch (Exception e) {
            System.out.println("channel-write=FAIL " + e);
        }
        File n = new File(f.getParentFile(), "probe-new.tmp");
        try (FileChannel ch = FileChannel.open(n.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            System.out.println("new-file=OK");
        } catch (Exception e) {
            System.out.println("new-file=FAIL " + e);
        }
    }
}
