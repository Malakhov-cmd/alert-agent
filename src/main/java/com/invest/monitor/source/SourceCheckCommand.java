package com.invest.monitor.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.invest.monitor.config.MonitorConfig;
import com.invest.monitor.domain.MonitorResult;
import com.invest.monitor.domain.Trigger;
import com.invest.monitor.parser.TriggerParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class SourceCheckCommand {
    private static final Logger log = LoggerFactory.getLogger(SourceCheckCommand.class);

    private SourceCheckCommand() {}

    public static void run(String[] args) {
        try (var context = new SpringApplicationBuilder(Properties.class).web(WebApplicationType.NONE).run(args)) {
            var environment = context.getEnvironment();
            MonitorConfig config = context.getBean(MonitorConfig.class);
            Set<String> isins = Arrays.stream(environment.getRequiredProperty("check-isins").split(","))
                    .map(String::strip).filter(isin -> isin.matches("[A-Z]{2}[A-Z0-9]{10}"))
                    .collect(Collectors.toSet());
            List<Trigger> triggers = new TriggerParser(config).parseActive().stream()
                    .filter(trigger -> isins.contains(trigger.isin())).toList();
            if (triggers.isEmpty()) {
                throw new IllegalArgumentException("В Obsidian нет активных триггеров по указанным ISIN");
            }
            Set<String> found = triggers.stream().map(Trigger::isin).collect(Collectors.toSet());
            if (!found.containsAll(isins)) {
                throw new IllegalArgumentException("В Obsidian нет активных триггеров для: "
                        + isins.stream().filter(isin -> !found.contains(isin)).toList());
            }
            SourceChecks checks = new SourceChecks(config, new ObjectMapper(),
                    context.getBean(SourceConfig.class));
            List<MonitorResult> results = checks.check(triggers);
            results.forEach(item -> log.info("{} {} {} — {}", item.trigger().isin(), status(item),
                    item.trigger().condition().split("(?i)\\s+Действие:", 2)[0], item.details()));
            log.info("Итоги проверки: {}", results.stream().map(SourceCheckCommand::status)
                    .collect(Collectors.groupingBy(Function.identity(), Collectors.counting())));
            if (results.stream().allMatch(MonitorResult::error)) {
                throw new IllegalStateException("Ни одно условие не удалось проверить. См. журнал источников.");
            }
        }
    }

    private static String status(MonitorResult result) {
        return result.error() ? "НЕ ПРОВЕРЕНО" : result.fired() ? "СРАБОТАЛ" : "НОРМА";
    }

    @EnableConfigurationProperties({MonitorConfig.class, SourceConfig.class})
    static class Properties {}
}
