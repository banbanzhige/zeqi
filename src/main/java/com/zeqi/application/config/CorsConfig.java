package com.zeqi.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

/**
 * CORS跨域配置
 */
@Configuration
public class CorsConfig {

    public static final List<String> UPDATE_DEV_ORIGINS = List.of(
            "http://localhost:6866", "http://127.0.0.1:6866", "http://[::1]:6866");

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 20)
    public CorsFilter corsFilter(ZeQiRuntimeProperties runtime) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        var update = new CorsConfiguration();
        if (runtime.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.DEV) {
            update.setAllowedOrigins(UPDATE_DEV_ORIGINS);
            update.setAllowedMethods(List.of("GET", "POST"));
            update.setAllowedHeaders(List.of("Content-Type", "X-ZeQi-Request"));
            update.setAllowCredentials(true);
        }
        source.registerCorsConfiguration("/api/system/update/**", update);

        CorsConfiguration local = new CorsConfiguration();
        local.setAllowedOriginPatterns(List.of(
                "http://localhost:[*]", "http://127.0.0.1:[*]", "http://[::1]:[*]",
                "https://localhost:[*]", "https://127.0.0.1:[*]", "https://[::1]:[*]"));
        local.setAllowedOrigins(List.of("tauri://localhost", "https://tauri.localhost"));
        local.addAllowedHeader("*");
        local.addAllowedMethod("*");
        local.setAllowCredentials(true);
        local.setMaxAge(3600L);
        source.registerCorsConfiguration("/**", local);

        return new CorsFilter(source);
    }
}
