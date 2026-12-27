package com.invest.monitor.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.invest.monitor.domain.Trigger;
import com.invest.monitor.domain.TriggerFrequency;
import com.invest.monitor.domain.TriggerLevel;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.LocalDate;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class ReleaseSourcesTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReleaseSources sources = new ReleaseSources(null, null, mapper, "", 0, Instant.EPOCH);
    private final LocalDate today = LocalDate.of(2026, 12, 27);

    @Test
    void oneAgencyCannotClearAConditionCoveringMultipleAgencies() throws Exception {
        var replies = mapper.readTree("""
                [{"id":0,"status":"OK","source":0,"quote":"НРА подтвердило рейтинг",
                  "date":"2026-12-27","reason":"Рейтинг подтверждён"}]
                """);
        var evidence = new ReleaseSources.Document("6472", "https://www.ra-national.ru/press_release/fpk",
                "27.12.2026 НРА подтвердило рейтинг", "");
        var result = sources.result(trigger("Отзыв рейтинга АКРА или НРА"), 0, replies, List.of(evidence), today);
        assertThat(result.error()).isTrue();
    }

    @Test
    void unsupportedDateCannotProduceARatingAlert() throws Exception {
        var replies = mapper.readTree("""
                [{"id":0,"status":"FIRED","source":0,"quote":"Эксперт РА отозвал рейтинг",
                  "date":"2026-12-27","reason":"Рейтинг отозван"}]
                """);
        var evidence = new ReleaseSources.Document("712", "https://raexpert.ru/releases/2026/dec11f",
                "Эксперт РА отозвал рейтинг", "");
        var result = sources.result(trigger("Отзыв рейтинга Эксперт РА"), 0, replies, List.of(evidence), today);
        assertThat(result.error()).isTrue();
    }

    @Test
    void confirmedWithdrawalFromOneRequiredAgencyCanFire() throws Exception {
        var replies = mapper.readTree("""
                [{"id":0,"status":"FIRED","source":0,"quote":"Эксперт РА отозвал рейтинг",
                  "date":"2026-12-11","reason":"Рейтинг отозван"}]
                """);
        var evidence = new ReleaseSources.Document("712", "https://raexpert.ru/releases/2026/dec11f",
                "Эксперт РА отозвал рейтинг", "");
        var result = sources.result(trigger("Отзыв рейтинга АКРА или Эксперт РА"), 0,
                replies, List.of(evidence), today);
        assertThat(result.fired()).isTrue();
    }

    @Test
    void rateLimitedUsageStopsFurtherRequestsUntilRetryAfter() {
        var builder = RestClient.builder().baseUrl("https://tavily.test");
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://tavily.test/usage")).andRespond(
                withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "60"));
        var limited = new ReleaseSources(builder.build(), null, mapper, "", 6, Instant.EPOCH);
        var issuer = new MoexIss.Issuer("712", "РЖД");
        assertThatThrownBy(() -> limited.search(issuer, Set.of("РЖД"), true, List.of()))
                .isInstanceOf(RestClientResponseException.class);
        assertThatThrownBy(() -> limited.search(issuer, Set.of("РЖД"), false, List.of()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(limited.searches()).isZero();
        server.verify();
    }

    private static Trigger trigger(String condition) {
        return new Trigger("RU000A10EN11", "РЖД", condition, TriggerLevel.Critical.INSTANCE,
                TriggerFrequency.DAILY, true, null, null);
    }
}
