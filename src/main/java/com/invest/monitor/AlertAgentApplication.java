package com.invest.monitor;

import com.invest.monitor.config.MonitorConfig;
import com.invest.monitor.source.SourceCheckCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Arrays;

/** Точка входа Investment Monitor Agent. */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(MonitorConfig.class)
public class AlertAgentApplication {

    public static void main(String[] args) {
        if (Arrays.stream(args).anyMatch(arg -> arg.startsWith("--check-isins="))) {
            SourceCheckCommand.run(args);
            return;
        }
        SpringApplication.run(AlertAgentApplication.class, args);
    }
}
