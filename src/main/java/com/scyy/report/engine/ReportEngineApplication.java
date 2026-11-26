package com.scyy.report.engine;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 报告处理引擎 - 主入口
 *
 * @author SCYY
 */
@SpringBootApplication(exclude = {DataSourceAutoConfiguration.class})
@EnableAsync
@EnableFeignClients(basePackages = "com.scyy.report.engine.feign")
public class ReportEngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReportEngineApplication.class, args);
    }
}
