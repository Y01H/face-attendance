package cn.weishi.attendance.config;

import org.apache.catalina.connector.Connector;
import org.apache.catalina.util.NetMask;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;

/** 同网段的局域网设备可访问全部页面和接口，本机入口保持不变。 */
@Component
@ConditionalOnProperty(name = "app.face-lan-address")
public class FaceLanConfig extends OncePerRequestFilter
        implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private final InetAddress address;
    private final NetMask subnet;

    public FaceLanConfig(@Value("${app.face-lan-address}") InetAddress address) {
        if (!address.isSiteLocalAddress()) throw new IllegalArgumentException("请指定局域网私有地址");
        this.address = address;
        this.subnet = new NetMask(address.getHostAddress() + "/24");
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        // 随机端口用于自动化测试。主入口已经监听所有地址时不重复绑定。
        if (factory.getPort() <= 0 || factory.getAddress() == null || !factory.getAddress().isLoopbackAddress()) return;
        try {
            if (NetworkInterface.getByInetAddress(address) == null) {
                logger.warn("本机未分配 " + address.getHostAddress() + "，仅启用本机入口");
                return;
            }
        } catch (SocketException ex) {
            logger.warn("无法检查局域网网卡，仅启用本机入口", ex);
            return;
        }
        Connector lan = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        lan.setProperty("address", address.getHostAddress());
        lan.setPort(factory.getPort());
        factory.addAdditionalTomcatConnectors(lan);
        logger.info("局域网入口 http://" + address.getHostAddress() + ":" + factory.getPort()
                + "/（同网段可访问全部页面和接口）");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // 依据实际连接地址判断，不能用浏览器可自行填写的 Host 或转发头。
        InetAddress client = InetAddress.getByName(request.getRemoteAddr());
        if (client.isLoopbackAddress() && InetAddress.getByName(request.getLocalAddr()).isLoopbackAddress()) {
            chain.doFilter(request, response);
            return;
        }
        if (address.getHostAddress().equals(request.getLocalAddr()) && subnet.matches(client)) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
    }
}
