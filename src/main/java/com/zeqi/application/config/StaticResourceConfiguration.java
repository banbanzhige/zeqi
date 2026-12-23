package com.zeqi.application.config;

import com.zeqi.application.scoring.service.ScoringWriteLock;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 静态资源配置：同时兼容源码开发态文件系统 dist/ 与独立 Fat Jar 内嵌 classpath:/dist/。
 */
@Slf4j
@Configuration
public class StaticResourceConfiguration implements WebMvcConfigurer {
    private static final int FRONTEND_PORT = 6866;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        boolean hasFrontendService = detectFrontendService();

        Path distPath = Paths.get("src/main/resources/dist");
        Path staticPath = Paths.get("src/main/resources/static");

        boolean hasFsDist = Files.isDirectory(distPath);
        boolean hasFsStatic = Files.isDirectory(staticPath);
        boolean hasClasspathDist = new ClassPathResource("dist/index.html").exists();
        boolean hasClasspathStatic = new ClassPathResource("static/index.html").exists();

        if (!hasFsDist && !hasFsStatic && !hasClasspathDist && !hasClasspathStatic) {
            log.warn("未找到静态资源（文件系统或 classpath 均无 dist/static），管理页面将不可用");
            return;
        }

        List<String> locations = new ArrayList<>();
        if (hasFsDist) {
            locations.add("file:src/main/resources/dist/");
        }
        if (hasFsStatic) {
            locations.add("file:src/main/resources/static/");
        }
        locations.add("classpath:/dist/");
        locations.add("classpath:/static/");

        log.info("配置静态资源服务: {}", hasFrontendService
                ? "检测到前端开发服务 (端口 " + FRONTEND_PORT + ")"
                : (hasFsDist ? "文件系统 dist (" + distPath.toAbsolutePath() + ") + classpath:/dist/" : "JAR 内嵌 classpath:/dist/"));

        String[] locationArray = locations.toArray(String[]::new);

        // Next.js 构建产物走 no-cache（本地毫秒级 304 校验），避免开发重建或异常中断导致损坏分片被 immutable 长期锁死
        registry.addResourceHandler("/_next/static/**")
                .addResourceLocations(toSubLocations(locations, "_next/static/"))
                .setCacheControl(CacheControl.noCache());

        // 平台 Logo、品牌图标与插画资源启用浏览器缓存，避免扫描或切换平台时重复校验卡加载
        registry.addResourceHandler("/logos/**")
                .addResourceLocations(toSubLocations(locations, "logos/"))
                .setCacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic());

        registry.addResourceHandler("/icons/**")
                .addResourceLocations(toSubLocations(locations, "icons/"))
                .setCacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic());

        registry.addResourceHandler("/*.png", "/*.webp", "/*.svg", "/*.ico")
                .addResourceLocations(locationArray)
                .setCacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePublic());

        registry.addResourceHandler("/**")
                .addResourceLocations(locationArray)
                .setCachePeriod(0)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) {
                        try {
                            Resource requestedResource = location.createRelative(resourcePath);
                            if (requestedResource.exists() && requestedResource.isReadable()) {
                                return requestedResource;
                            }

                            // Next.js 静态导出：无后缀路径优先匹配同名 .html / .txt
                            if (!resourcePath.startsWith("api/") && !resourcePath.contains(".")) {
                                Resource htmlResource = location.createRelative(resourcePath + ".html");
                                if (htmlResource.exists() && htmlResource.isReadable()) {
                                    return htmlResource;
                                }
                                Resource txtResource = location.createRelative(resourcePath + ".txt");
                                if (txtResource.exists() && txtResource.isReadable()) {
                                    return txtResource;
                                }
                                Resource indexResource = location.createRelative("index.html");
                                if (indexResource.exists() && indexResource.isReadable()) {
                                    return indexResource;
                                }
                            }
                        } catch (IOException e) {
                            // 返回 null，交给后续 location 继续解析
                        }
                        return null;
                    }
                });
    }

    private boolean detectFrontendService() {
        String[] hosts = {"127.0.0.1", "[::1]", "localhost"};

        for (String host : hosts) {
            try {
                String bareHost = host;
                if (bareHost.startsWith("[") && bareHost.endsWith("]")) {
                    bareHost = bareHost.substring(1, bareHost.length() - 1);
                }
                URI uri = new URI("http", null, bareHost, FRONTEND_PORT, "/", null, null);
                URL url = uri.toURL();
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();

                connection.setRequestMethod("GET");
                connection.setConnectTimeout(1000);
                connection.setReadTimeout(1000);
                connection.setInstanceFollowRedirects(false);

                int responseCode = connection.getResponseCode();
                connection.disconnect();

                if (responseCode >= 200 && responseCode < 500) {
                    return true;
                }
            } catch (Exception e) {
                // 继续尝试下一个地址
            }
        }

        return false;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
                String method = request.getMethod();
                if (method != null
                        && !"GET".equalsIgnoreCase(method)
                        && !"HEAD".equalsIgnoreCase(method)
                        && !"OPTIONS".equalsIgnoreCase(method)) {
                    ScoringWriteLock.markDataMutated();
                }
            }
        }).addPathPatterns("/api/**");
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    private static String[] toSubLocations(List<String> baseLocations, String subPath) {
        return baseLocations.stream()
                .map(loc -> loc.endsWith("/") ? loc + subPath : loc + "/" + subPath)
                .toArray(String[]::new);
    }
}
