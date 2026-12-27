package com.invest.monitor.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.invest.monitor.domain.Trigger;
import com.invest.monitor.domain.TriggerFrequency;
import com.invest.monitor.domain.TriggerLevel;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MarketConditionsTest {
    private static final String ISIN = "RU000A10DA74";
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 27);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void explicitlyRequestedCloseUsesLegalCloseRatherThanLastTrade() throws Exception {
        var closed = new MoexIss.Row(mapper.readTree("[\"TRADEDATE\",\"LEGALCLOSEPRICE\"]"),
                mapper.readTree("[\"2026-12-25\",79.33]"));
        var checks = new MarketConditions(isin -> market("81.70"), isin -> List.of(closed), TODAY);
        var result = checks.check(trigger("20.10.2026 · Цена " + ISIN
                + " ниже 80% номинала по закрытию основной сессии MOEX. Действие: проверить позицию."))
                .orElseThrow();
        assertThat(result.fired()).isTrue();
        assertThat(result.details()).contains("LEGALCLOSEPRICE 2026-12-25", "79.33");
    }

    @Test
    void alternativeBranchIsUnverifiedWhenMarketHistoryIsMissing() {
        var checks = new MarketConditions(isin -> market("95"), isin -> List.of(), TODAY);
        var result = checks.check(trigger("Цена " + ISIN + " на Московской бирже ниже 92% от номинала,"
                + " либо падение более чем на 5 п.п. за 5 торговых сессий при отсутствии новостей в раскрытии"))
                .orElseThrow();
        assertThat(result.error()).isTrue();
    }

    @Test
    void spreadRequiresBothIssuesToUseSameCurve() {
        var checks = new MarketConditions(isin -> new MoexIss.Market(null, null, null, null,
                BigDecimal.valueOf(500), isin, "2026-12-27 16:00"), isin -> List.of(), TODAY);
        var result = checks.check(trigger("Z-спред " + ISIN
                + " превышает Z-спред выпуска 002Р-05 (RU000A10EST2) более чем на 300 базисных пунктов"))
                .orElseThrow();
        assertThat(result.error()).isTrue();
    }

    private static MoexIss.Market market(String last) {
        return new MoexIss.Market(new BigDecimal(last), "2026-12-27 16:00", null, null, null, null, null);
    }

    private static Trigger trigger(String condition) {
        return new Trigger(ISIN, "Эталон-Финанс", condition, TriggerLevel.Critical.INSTANCE,
                TriggerFrequency.DAILY, true, null, null);
    }
}
