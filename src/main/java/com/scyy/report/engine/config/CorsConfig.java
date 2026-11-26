package com.scyy.report.engine.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局 CORS 配置。
 *
 * <p><b>★ 安全审计修复 M-06</b>：原项目在 22 个 Controller 上分别打了
 * {@code @CrossOrigin(origins = "*")}。由于后端本身不鉴权（见 AuthController），
 * 「通配 CORS + 无鉴权」组合起来等价于：<b>任意网站的 JS 都能读取内网全部业务数据</b>
 * —— 攻击者只需诱导一个内网用户打开恶意页面。
 *
 * <p>现改为集中配置：
 * <ol>
 *   <li>允许来源白名单由 {@code app.cors.allowed-origins} 控制，逗号分隔；</li>
 *   <li>生产环境默认<b>空列表</b>（同源部署，前后端走同一网关，根本不需要 CORS）；</li>
 *   <li>本地开发需要时显式配置 {@code http://localhost:8082}。</li>
 * </ol>
 */
@Slf4j
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private final Environment environment;

    public CorsConfig(@Autowired Environment environment) {
        this.environment = environment;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String configured = environment.getProperty("app.cors.allowed-origins", "");
        List<String> origins = new ArrayList<>();
        if (configured != null) {
            for (String o : configured.split(",")) {
                String t = o.trim();
                if (!t.isEmpty()) origins.add(t);
            }
        }
        if (origins.isEmpty()) {
            log.info("未配置 app.cors.allowed-origins，不启用任何跨域来源（同源部署下的推荐配置）");
            return;
        }
        if (origins.contains("*")) {
            log.warn("app.cors.allowed-origins 含通配 *，强烈建议改为显式域名白名单");
        }
        log.info("CORS 允许来源: {}", origins);
        registry.addMapping("/**")
                .allowedOrigins(origins.toArray(new String[0]))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Content-Disposition", "X-Doc-Center-Status",
                        "X-Agent-Code", "X-Agent-Version", "X-File-Name", "X-Source-Doc")
                .allowCredentials(true)
                .maxAge(3600);
    }
}
