package com.invest.monitor.source;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("monitor.sources")
public record SourceConfig(String model, int searchesPerRun, int geminiParallelism, int geminiBatchSize) {
    public SourceConfig {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("monitor.sources.model должна содержать ID модели Gemini");
        }
        if (searchesPerRun < 0 || searchesPerRun > 32) {
            throw new IllegalArgumentException("Лимит поиска должен быть от 0 до 32");
        }
        if (geminiParallelism < 1 || geminiBatchSize < 1) {
            throw new IllegalArgumentException("Параллелизм и размер пакета Gemini должны быть не меньше 1");
        }
    }
}
