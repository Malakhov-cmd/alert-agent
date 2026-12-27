package com.invest.monitor.source;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.StreamSupport;

final class MoexIss {
    private final RestClient client;
    private final LocalDate today;

    MoexIss(RestClient client, LocalDate today) {
        this.client = client;
        this.today = today;
    }

    Issue issue(String isin) {
        JsonNode data = client.get().uri(uri -> uri.path("/iss/securities.json")
                        .queryParam("q", isin).queryParam("iss.meta", "off").build())
                .retrieve().body(JsonNode.class);
        return rows(data, "securities").stream()
                .filter(row -> isin.equals(row.text("isin")))
                .filter(row -> row.text("emitent_id") != null && row.text("emitent_title") != null
                        && row.text("secid") != null && row.text("primary_boardid") != null)
                .findFirst()
                .map(row -> new Issue(isin, row.text("secid"), row.text("primary_boardid"),
                        new Issuer(row.text("emitent_id"), row.text("emitent_title"))))
                .orElseThrow(() -> new IllegalStateException("В ИСС нет эмитента или основного режима для " + isin));
    }

    Market market(Issue issue) {
        JsonNode data = client.get().uri(uri -> uri
                        .path("/iss/engines/stock/markets/bonds/boards/{board}/securities/{security}.json")
                        .queryParam("iss.meta", "off")
                        .queryParam("iss.only", "securities,marketdata,marketdata_yields")
                        .queryParam("securities.columns", "SECID,PREVDATE,PREVLEGALCLOSEPRICE")
                        .queryParam("marketdata.columns", "SECID,LAST,SYSTIME")
                        .queryParam("marketdata_yields.columns", "SECID,ZSPREADBP,ZCYCMOMENT,TRADEMOMENT")
                        .build(issue.board(), issue.security()))
                .retrieve().body(JsonNode.class);
        Row last = row(data, "marketdata", issue);
        Row close = row(data, "securities", issue);
        Row spread = row(data, "marketdata_yields", issue);
        return new Market(last.number("LAST"), last.text("SYSTIME"),
                close.number("PREVLEGALCLOSEPRICE"), close.text("PREVDATE"),
                spread.number("ZSPREADBP"), spread.text("ZCYCMOMENT"), spread.text("TRADEMOMENT"));
    }

    List<Row> history(Issue issue) {
        JsonNode data = client.get().uri(uri -> uri
                        .path("/iss/history/engines/stock/markets/bonds/boards/{board}/securities/{security}.json")
                        .queryParam("from", today.minusDays(90)).queryParam("till", today)
                        .queryParam("iss.meta", "off")
                        .queryParam("history.columns", "TRADEDATE,LEGALCLOSEPRICE,VALUE,SECID")
                        .build(issue.board(), issue.security()))
                .retrieve().body(JsonNode.class);
        return rows(data, "history").stream()
                .filter(row -> issue.security().equals(row.text("SECID")) && row.text("TRADEDATE") != null)
                .sorted(java.util.Comparator.comparing(row -> row.text("TRADEDATE")))
                .toList();
    }

    private static Row row(JsonNode data, String block, Issue issue) {
        return rows(data, block).stream().filter(row -> issue.security().equals(row.text("SECID")))
                .findFirst().orElseGet(() -> new Row(null, null));
    }

    private static List<Row> rows(JsonNode data, String block) {
        if (data == null) {
            return List.of();
        }
        JsonNode table = data.path(block);
        return StreamSupport.stream(table.path("data").spliterator(), false)
                .map(values -> new Row(table.path("columns"), values)).toList();
    }

    record Row(JsonNode columns, JsonNode values) {
        private JsonNode field(String column) {
            if (columns != null) {
                for (int i = 0; i < columns.size(); i++) {
                    if (column.equals(columns.path(i).asText())) {
                        return values.path(i);
                    }
                }
            }
            return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        }

        String text(String column) {
            return field(column).asText(null);
        }

        BigDecimal number(String column) {
            JsonNode field = field(column);
            return field.isNumber() ? field.decimalValue() : null;
        }
    }

    record Issuer(String id, String name) {}
    record Issue(String isin, String security, String board, Issuer issuer) {}
    record Market(BigDecimal last, String lastTime, BigDecimal close, String closeDate,
                  BigDecimal zSpread, String curveTime, String tradeTime) {}
}
