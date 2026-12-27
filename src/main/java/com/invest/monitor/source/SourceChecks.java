package com.invest.monitor.source;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.invest.monitor.config.MonitorConfig;
import com.invest.monitor.domain.MonitorResult;
import com.invest.monitor.domain.Trigger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.regex.Pattern;

final class SourceChecks {
    private static final Logger log = LoggerFactory.getLogger(SourceChecks.class);
    private static final Pattern RATING = Pattern.compile("рейтинг|rating watch|\\bОСК\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DISCLOSURE = Pattern.compile("сущфакт|отчётност|отчетност|выплат|размещени|реструктуризац|дивиденд|ковенант",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern ISSUE_LABEL = Pattern.compile("\\s+(?:БО[- ]?)?(?:\\d|[Бб][Пп]|[Бб][Оо])");
    private final MonitorConfig config;
    private final ObjectMapper mapper;
    private final SourceConfig sources;
    private final Map<Topic, List<ReleaseSources.Document>> documents = new LinkedHashMap<>();
    private LocalDate sourceDate;
    private int searchesToday;
    private Instant tavilyRetryAfter = Instant.EPOCH;

    SourceChecks(MonitorConfig config, ObjectMapper mapper, SourceConfig sources) {
        this.config = config;
        this.mapper = mapper;
        this.sources = sources;
    }

    synchronized List<MonitorResult> check(List<Trigger> triggers) {
        if (triggers.isEmpty()) {
            return List.of();
        }
        LocalDate today = LocalDate.now(ZoneId.of(config.timezone()));
        if (!today.equals(sourceDate)) {
            sourceDate = today;
            searchesToday = 0;
            documents.clear();
        }
        MoexIss iss = new MoexIss(client("https://iss.moex.com").build(), today);
        RestClient tavily = client(config.search().tavilyUrl())
                .defaultHeaders(headers -> headers.setBearerAuth(config.search().tavilyApiKey()))
                .build();
        RestClient gemini = client(config.google().baseUrl())
                .defaultHeader("x-goog-api-key", googleKey()).build();
        ReleaseSources release = new ReleaseSources(tavily, gemini, mapper, sources.model(),
                sources.searchesPerRun() - searchesToday, tavilyRetryAfter);
        Map<String, Optional<MoexIss.Issue>> issues = new LinkedHashMap<>();
        Map<String, MoexIss.Market> markets = new LinkedHashMap<>();
        Map<String, List<MoexIss.Row>> histories = new LinkedHashMap<>();
        Function<String, MoexIss.Issue> issueFor = isin -> issues.computeIfAbsent(isin,
                id -> resolve(iss, id)).orElseThrow(() -> new IllegalStateException("Не найден выпуск в ИСС: " + isin));
        MarketConditions numeric = new MarketConditions(
                isin -> markets.computeIfAbsent(isin, id -> iss.market(issueFor.apply(id))),
                isin -> histories.computeIfAbsent(isin, id -> iss.history(issueFor.apply(id))), today);

        Map<Trigger, MonitorResult> results = new LinkedHashMap<>();
        Map<MoexIss.Issuer, List<Trigger>> byIssuer = new LinkedHashMap<>();
        Map<MoexIss.Issuer, Set<String>> aliases = new LinkedHashMap<>();
        for (Trigger trigger : triggers) {
            try {
                MoexIss.Issuer issuer = issueFor.apply(trigger.isin()).issuer();
                aliases.computeIfAbsent(issuer, unused -> new LinkedHashSet<>())
                        .add(ISSUE_LABEL.split(trigger.name(), 2)[0].strip());
                Optional<MonitorResult> result = numeric.check(trigger);
                if (result.isPresent()) {
                    results.put(trigger, result.get());
                } else {
                    byIssuer.computeIfAbsent(issuer, unused -> new ArrayList<>()).add(trigger);
                }
            } catch (RestClientException | IllegalStateException e) {
                results.put(trigger, MonitorResult.error(trigger, safeMessage(e)));
            }
        }

        Map<Trigger, Set<Topic>> topicsByTrigger = new LinkedHashMap<>();
        byIssuer.forEach((issuer, conditions) -> {
            log.info("ИСС эмитент {} ({}), выпуски {}", issuer.name(), issuer.id(),
                    issues.values().stream().flatMap(Optional::stream).filter(item -> item.issuer().equals(issuer))
                            .map(MoexIss.Issue::isin).toList());
            conditions.forEach(trigger -> topicsByTrigger.put(trigger, topics(trigger, issuer, aliases)));
        });
        Map<Topic, List<Trigger>> requested = new LinkedHashMap<>();
        topicsByTrigger.forEach((trigger, topics) -> topics.forEach(topic ->
                requested.computeIfAbsent(topic, unused -> new ArrayList<>()).add(trigger)));

        // Ratings are requested before broader news when the credit budget is tight.
        for (boolean rating : List.of(true, false)) {
            requested.forEach((topic, conditions) -> {
                if (rating != topic.rating() || documents.containsKey(topic)) {
                    return;
                }
                try {
                    documents.put(topic, release.search(topic.issuer(), aliases.get(topic.issuer()), rating, conditions));
                } catch (RestClientException | IllegalStateException e) {
                    log.warn("Поиск {} [{}]: {}", topic.issuer().name(),
                            rating ? "рейтинг" : "раскрытие", safeMessage(e));
                }
            });
        }
        searchesToday += release.searches();
        tavilyRetryAfter = release.retryAfter();

        Map<Set<Topic>, List<Trigger>> batches = new LinkedHashMap<>();
        topicsByTrigger.forEach((trigger, topics) ->
                batches.computeIfAbsent(topics, unused -> new ArrayList<>()).add(trigger));
        int batchSize = sources.geminiBatchSize();
        try (var executor = Executors.newFixedThreadPool(sources.geminiParallelism())) {
            List<CompletableFuture<List<MonitorResult>>> assessments = new ArrayList<>();
            batches.forEach((topics, batch) -> {
                List<ReleaseSources.Document> evidence = topics.stream().flatMap(topic ->
                                documents.getOrDefault(topic, List.of()).stream()).distinct().toList();
                if (evidence.isEmpty()) {
                    batch.forEach(trigger -> results.put(trigger, MonitorResult.error(trigger,
                            "Поиск не вернул подходящих релизов или свободная квота недоступна")));
                    return;
                }
                for (int i = 0; i < batch.size(); i += batchSize) {
                    List<Trigger> part = batch.subList(i, i + Math.min(batchSize, batch.size() - i));
                    assessments.add(CompletableFuture.supplyAsync(() -> assess(release, part, evidence, today), executor));
                }
            });
            assessments.forEach(assessment -> assessment.join()
                    .forEach(item -> results.put(item.trigger(), item)));
        }

        log.info("Источники: эмитентов {}, выпусков ИСС {}, поисков Tavily basic за прогон {}, за день {}/{}",
                aliases.size(), issues.size(), release.searches(), searchesToday, sources.searchesPerRun());
        return triggers.stream().map(results::get).toList();
    }

    private List<MonitorResult> assess(ReleaseSources release, List<Trigger> triggers,
                                       List<ReleaseSources.Document> evidence, LocalDate today) {
        try {
            return release.assess(triggers, evidence, today);
        } catch (RestClientException | JsonProcessingException e) {
            return triggers.stream().map(trigger -> MonitorResult.error(trigger, safeMessage(e))).toList();
        }
    }

    private Set<Topic> topics(Trigger trigger, MoexIss.Issuer issuer, Map<MoexIss.Issuer, Set<String>> aliases) {
        String condition = trigger.condition().split("(?i)\\s+Действие:", 2)[0];
        List<MoexIss.Issuer> referenced = aliases.entrySet().stream()
                .filter(entry -> entry.getValue().stream().anyMatch(alias -> mentions(condition, alias)))
                .map(Map.Entry::getKey).toList();
        List<MoexIss.Issuer> subjects = referenced.isEmpty() ? List.of(issuer) : referenced;
        boolean rating = RATING.matcher(condition).find();
        Set<Topic> topics = new LinkedHashSet<>();
        for (MoexIss.Issuer subject : subjects) {
            if (rating) {
                topics.add(new Topic(subject, true));
            }
            if (!rating || DISCLOSURE.matcher(condition).find()) {
                topics.add(new Topic(subject, false));
            }
        }
        return topics;
    }

    private boolean mentions(String condition, String alias) {
        return alias.length() >= 3 && Pattern.compile("(?<![\\p{L}\\p{N}])"
                + Pattern.quote(alias) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(condition).find();
    }

    private Optional<MoexIss.Issue> resolve(MoexIss iss, String isin) {
        try {
            return Optional.of(iss.issue(isin));
        } catch (RestClientException | IllegalStateException e) {
            log.warn("Справочник ИСС {}: {}", isin, safeMessage(e));
            return Optional.empty();
        }
    }

    private String googleKey() {
        List<String> additional = config.google().apiKeys();
        if (additional != null) {
            return additional.stream().filter(key -> !key.isBlank()).findFirst().orElse(config.google().apiKey());
        }
        return config.google().apiKey();
    }

    private static RestClient.Builder client(String url) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(8));
        factory.setReadTimeout(Duration.ofSeconds(45));
        return RestClient.builder().baseUrl(url).requestFactory(factory);
    }

    private static String safeMessage(Exception error) {
        if (error instanceof RestClientResponseException response) {
            return "HTTP " + response.getStatusCode().value();
        }
        if (error instanceof ResourceAccessException access) {
            return "Сетевая ошибка: " + access.getMostSpecificCause().getClass().getSimpleName();
        }
        if (error instanceof IllegalStateException) {
            return error.getMessage();
        }
        return error.getClass().getSimpleName();
    }

    private record Topic(MoexIss.Issuer issuer, boolean rating) {}
}
