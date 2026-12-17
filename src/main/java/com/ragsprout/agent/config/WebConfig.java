package com.ragsprout.agent.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    /** 后端路径（接口/监控/文档）不存在时必须返回 404，不能回退到前端 index.html */
    static boolean isBackendPath(String resourcePath) {
        if (resourcePath == null) {
            return false;
        }
        String path = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
        return path.equals("api") || path.startsWith("api/")
                || path.equals("actuator") || path.startsWith("actuator/")
                || path.equals("v3") || path.startsWith("v3/")
                || path.equals("swagger-ui") || path.startsWith("swagger-ui/")
                || path.equals("swagger-ui.html");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/")
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws IOException {
                        if (isBackendPath(resourcePath)) {
                            return null; // 交由 MVC 抛 NoResourceFoundException（404）
                        }
                        Resource requested = location.createRelative(resourcePath);
                        if (requested.exists() && requested.isReadable()) {
                            return requested;
                        }
                        return new ClassPathResource("/static/index.html");
                    }
                });
    }
}
