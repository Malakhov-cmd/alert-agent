package com.invest.monitor.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.invest.monitor.agent.MonitorAgent;
import com.invest.monitor.config.MonitorConfig;
import com.invest.monitor.domain.MonitorResult;
import com.invest.monitor.domain.Trigger;
import com.invest.monitor.state.TriggerStateService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@ConditionalOnProperty(name = "monitor.agent-provider", havingValue = "gemini-tavily")
@EnableConfigurationProperties(SourceConfig.class)
public class SourceMonitorAgent implements MonitorAgent {
    private final SourceChecks checks;
    private final TriggerStateService state;

    public SourceMonitorAgent(MonitorConfig config, ObjectMapper mapper, TriggerStateService state,
                              SourceConfig sources) {
        this.checks = new SourceChecks(config, mapper, sources);
        this.state = state;
    }

    @Override
    public List<MonitorResult> checkAll(List<Trigger> triggers) {
        List<Trigger> pending = triggers.stream().filter(trigger -> !state.alreadyCheckedConditionThisPeriod(trigger))
                .toList();
        List<MonitorResult> results = checks.check(pending);
        results.stream().filter(result -> !result.error())
                .forEach(result -> state.recordCheck(result, result.trigger().frequency()));
        return results;
    }
}
