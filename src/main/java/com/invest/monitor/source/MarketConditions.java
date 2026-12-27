package com.invest.monitor.source;

import com.invest.monitor.domain.MonitorResult;
import com.invest.monitor.domain.Trigger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

final class MarketConditions {
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final String ISIN = "[A-Z]{2}[A-Z0-9]{10}";
    private static final String NUMBER = "(\\d+(?:[.,]\\d+)?)";
    private static final Pattern PRICE = Pattern.compile(
            "^(?:\\d{2}\\.\\d{2}\\.\\d{4}\\s*·\\s*)?(?:чистая )?цена(?: тела)?(?: облигации)? (" + ISIN
                    + ")(?: на (?:московской бирже|moex))?(?: упала| опустилась)? (ниже|выше|<|>) "
                    + NUMBER + "% (?:от )?номинала(.*)", FLAGS);
    private static final Pattern PRICE_TAIL = Pattern.compile(
            "^(?:по закрытию основной сессии(?: MOEX)?\\.?)?$", FLAGS);
    private static final Pattern DECLINE = Pattern.compile(
            "^, либо падение более чем на " + NUMBER + " п\\.п\\. за (\\d+) торговых сессий при отсутствии новостей в раскрытии",
            FLAGS);
    private static final Pattern Z_SPREAD = Pattern.compile("^Z-спред (" + ISIN
            + ") превышает Z-спред выпуска [^(]+\\((" + ISIN + ")\\) более чем на " + NUMBER
            + " базисных пунктов(?:\\s+—.*)?$", FLAGS);
    private static final Pattern MEDIAN = Pattern.compile("^Медиана дневного оборота (" + ISIN
            + ") на Московской бирже за последние (\\d+) торговых сессий ниже " + NUMBER
            + " млн ₽(?:\\s+—.*)?$", FLAGS);
    private static final Pattern OFFER = Pattern.compile("^До даты пут-оферты .+? \\((\\d{2}\\.\\d{2}\\.\\d{4})\\)"
            + " осталось (\\d+) календарных дней или менее(?:\\s+—.*)?$", FLAGS);
    private static final Pattern OTHER_MARKET = Pattern.compile(
            "^(?:(?:чистая )?цена\\b|[ZG]-спред\\b|среднедневной оборот\\b|средний дневной оборот\\b"
                    + "|медиан[а-я]+ дневно[а-я]+ оборот|глубина стакана|(?:кредитный )?спред (?:доходности|выпуска)"
                    + "|премия доходности|ключевая ставка)", FLAGS);

    private final Function<String, MoexIss.Market> markets;
    private final Function<String, List<MoexIss.Row>> histories;
    private final LocalDate today;

    MarketConditions(Function<String, MoexIss.Market> markets,
                     Function<String, List<MoexIss.Row>> histories, LocalDate today) {
        this.markets = markets;
        this.histories = histories;
        this.today = today;
    }

    Optional<MonitorResult> check(Trigger trigger) {
        String condition = trigger.condition().replace("**", "").strip();
        String rule = condition.split("(?i)\\s+Действие:", 2)[0].strip();
        var price = PRICE.matcher(rule);
        if (price.matches()) {
            return Optional.of(price(trigger, price.group(1), price.group(2), number(price.group(3)), price.group(4)));
        }
        var spread = Z_SPREAD.matcher(rule);
        if (spread.matches()) {
            return Optional.of(spread(trigger, spread.group(1), spread.group(2), number(spread.group(3))));
        }
        var median = MEDIAN.matcher(rule);
        if (median.matches()) {
            return Optional.of(median(trigger, median.group(1), Integer.parseInt(median.group(2)), number(median.group(3))));
        }
        var offer = OFFER.matcher(rule);
        if (offer.matches()) {
            LocalDate date = LocalDate.parse(offer.group(1), DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT));
            long days = ChronoUnit.DAYS.between(today, date);
            return Optional.of(result(trigger, days >= 0 && days <= Integer.parseInt(offer.group(2)),
                    "До указанной в триггере даты " + date + ": " + days + " календарных дней"));
        }
        if (OTHER_MARKET.matcher(rule.replaceFirst("^\\d{2}\\.\\d{2}\\.\\d{4}\\s*·\\s*", "")).find()) {
            return Optional.of(MonitorResult.error(trigger, "Нет надёжного расчёта для этого числового условия"));
        }
        return Optional.empty();
    }

    private MonitorResult price(Trigger trigger, String isin, String comparison, BigDecimal threshold, String tail) {
        String suffix = tail.strip();
        var decline = DECLINE.matcher(tail);
        boolean hasDecline = decline.find();
        if (!hasDecline && !PRICE_TAIL.matcher(suffix).matches()) {
            return MonitorResult.error(trigger, "Ценовое условие содержит дополнительную непроверенную оговорку");
        }
        MoexIss.Market market = markets.apply(isin);
        boolean closing = suffix.toLowerCase(Locale.ROOT).startsWith("по закрытию");
        BigDecimal value = market.last();
        String field = "LAST " + market.lastTime();
        if (closing || value == null) {
            var close = histories.apply(isin).reversed().stream()
                    .filter(row -> row.number("LEGALCLOSEPRICE") != null).findFirst();
            value = close.map(row -> row.number("LEGALCLOSEPRICE")).orElse(null);
            field = close.map(row -> "LEGALCLOSEPRICE " + row.text("TRADEDATE")).orElse("LEGALCLOSEPRICE");
        }
        if (value == null) {
            return MonitorResult.error(trigger, "ИСС не вернул требуемую цену " + isin);
        }
        boolean fired = switch (comparison.toLowerCase(Locale.ROOT)) {
            case "выше", ">" -> value.compareTo(threshold) > 0;
            default -> value.compareTo(threshold) < 0;
        };
        String details = "ИСС " + isin + " " + field + ": " + value + "% номинала, порог " + threshold + "%";
        if (!fired && hasDecline) {
            int sessions = Integer.parseInt(decline.group(2));
            List<MoexIss.Row> rows = histories.apply(isin);
            if (rows.size() <= sessions) {
                return MonitorResult.error(trigger, details + ". Недостаточно закрытий для проверки падения");
            }
            BigDecimal before = rows.get(rows.size() - 1 - sessions).number("LEGALCLOSEPRICE");
            BigDecimal after = rows.getLast().number("LEGALCLOSEPRICE");
            if (before == null || after == null || before.subtract(after).compareTo(number(decline.group(1))) > 0) {
                return MonitorResult.error(trigger, details + ". Вторая ветка требует проверки новостей или цены закрытия");
            }
            details += ". Падение цены закрытия за " + sessions + " сессий: " + before.subtract(after) + " п.п.";
        }
        return result(trigger, fired, details);
    }

    private MonitorResult spread(Trigger trigger, String isin, String reference, BigDecimal threshold) {
        MoexIss.Market first = markets.apply(isin);
        MoexIss.Market second = markets.apply(reference);
        if (first.zSpread() == null || second.zSpread() == null || first.curveTime() == null
                || !first.curveTime().equals(second.curveTime()) || first.tradeTime() == null || second.tradeTime() == null
                || !first.tradeTime().split(" ")[0].equals(second.tradeTime().split(" ")[0])) {
            return MonitorResult.error(trigger, "В ИСС нет сопоставимых Z-спредов за одну дату и по одной кривой");
        }
        BigDecimal difference = first.zSpread().subtract(second.zSpread());
        return result(trigger, difference.compareTo(threshold) > 0, "ИСС ZSPREADBP " + isin + " "
                + first.zSpread() + " − " + reference + " " + second.zSpread() + " = " + difference
                + " б.п., порог " + threshold + " б.п., кривая " + first.curveTime());
    }

    private MonitorResult median(Trigger trigger, String isin, int sessions, BigDecimal threshold) {
        List<MoexIss.Row> rows = histories.apply(isin);
        if (sessions < 1 || rows.size() < sessions) {
            return MonitorResult.error(trigger, "ИСС не вернул оборот за " + sessions + " торговых сессий");
        }
        List<BigDecimal> values = rows.subList(rows.size() - sessions, rows.size()).stream()
                .map(row -> row.number("VALUE")).filter(java.util.Objects::nonNull).sorted().toList();
        if (values.size() < sessions) {
            return MonitorResult.error(trigger, "В ИСС есть пропуски в оборотах за " + sessions + " сессий");
        }
        BigDecimal middle = values.get(sessions / 2);
        BigDecimal value = sessions % 2 == 0
                ? middle.add(values.get(sessions / 2 - 1)).divide(BigDecimal.valueOf(2)) : middle;
        BigDecimal limit = threshold.movePointRight(6);
        return result(trigger, value.compareTo(limit) < 0, "ИСС VALUE " + isin + ": медиана " + value
                + " ₽ за " + sessions + " сессий, порог " + limit + " ₽, последняя сессия "
                + rows.getLast().text("TRADEDATE"));
    }

    private static BigDecimal number(String text) {
        return new BigDecimal(text.replace(',', '.'));
    }

    private static MonitorResult result(Trigger trigger, boolean fired, String details) {
        return fired ? MonitorResult.fired(trigger, "Порог сработал", details, "high")
                : MonitorResult.ok(trigger, details, "high");
    }
}
