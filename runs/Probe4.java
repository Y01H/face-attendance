import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class Probe4 {
    public static void main(String[] a) throws Exception {
        String p = a[0];
        System.out.println("path=" + p);
        System.out.println("Files.isWritable=" + Files.isWritable(Paths.get(p)));
        System.out.println("H2 FileUtils.exists=" + org.h2.store.fs.FileUtils.exists(p));
        System.out.println("H2 FileUtils.canWrite=" + org.h2.store.fs.FileUtils.canWrite(p));
        org.h2.store.fs.FilePath fp = org.h2.store.fs.FilePath.get(p);
        System.out.println("impl=" + fp.getClass().getName() + " name=" + fp + " fileAttr=" + Files.getAttribute(Paths.get(p), "dos:readonly"));
    }
}
