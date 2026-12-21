package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AuthLockService;
import jakarta.servlet.ServletContext;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import org.springframework.web.context.ServletContextAware;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 仅在 {@code SERVER} 模式且 {@code ZEQI_REMOTE_BROWSER_ENABLED=true} 时，
 * 在嵌入式 Tomcat 完成 {@code WsSci} 初始化之后向 {@link ServerContainer} 注册 {@code WS /api/remote-browser/ws} 端点。
 * <p>
 * 之所以使用 {@link SmartInitializingSingleton} 而非 {@code ServletContextInitializer}：
 * Spring Boot 的 {@code TomcatStarter} 先于 {@code TomcatWebSocketServletWebServerCustomizer} 注册的 {@code WsSci} 执行；
 * 在 {@code afterSingletonsInstantiated()} 阶段，{@code WsSci} 已在 {@code ServletContext} 上就绪唯一 {@code WsServerContainer}
 * 且 {@code WsFilter} 已挂载在 {@code AccessAuthFilter} 之后，既能保证未登录握手先被 {@code AccessAuthFilter} 返回 401，
 * 又能确保已认证握手进入正确的 {@code WsServerContainer} 完成 101 升级；桌面端与本地开发态零注册、零开销。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RemoteBrowserWebSocketRegistrar implements ServletContextAware, SmartInitializingSingleton {

    private final ZeQiRuntimeProperties runtimeProperties;
    private final AuthLockService authLockService;
    private final RemoteBrowserProcessManager processManager;

    private volatile ServletContext servletContext;
    private final AtomicBoolean registered = new AtomicBoolean(false);

    @Override
    public void setServletContext(ServletContext servletContext) {
        this.servletContext = servletContext;
    }

    @Override
    public void afterSingletonsInstantiated() {
        registerIfActive(this.servletContext);
    }

    void registerIfActive(ServletContext ctx) {
        if (!runtimeProperties.isRemoteBrowserActive() || ctx == null) {
            return;
        }
        if (!registered.compareAndSet(false, true)) {
            return;
        }
        Object attr = ctx.getAttribute(ServerContainer.class.getName());
        if (!(attr instanceof ServerContainer serverContainer)) {
            registered.set(false);
            log.warn("未检测到 ServletContainer WebSocket 支持，跳过注册 {}", RemoteBrowserWebSocketEndpoint.WS_PATH);
            return;
        }
        try {
            ServerEndpointConfig config = ServerEndpointConfig.Builder
                    .create(RemoteBrowserWebSocketEndpoint.class, RemoteBrowserWebSocketEndpoint.WS_PATH)
                    .subprotocols(List.of("binary"))
                    .configurator(new RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator(
                            runtimeProperties, authLockService, processManager
                    ))
                    .build();
            serverContainer.addEndpoint(config);
            log.info("已注册单端口认证远程浏览器 WebSocket 隧道: {}", RemoteBrowserWebSocketEndpoint.WS_PATH);
        } catch (DeploymentException e) {
            registered.set(false);
            log.error("注册远程浏览器 WebSocket 端点失败: {}", e.getMessage(), e);
        }
    }
}
