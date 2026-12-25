package cn.weishi.attendance;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 应用入口。放在根包以扫描所有模块，数据库连接由存储层分别管理。 */
@EnableScheduling
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
public class Application {
    /** 启动 Web 服务及识别、同步等定时任务。 */
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
