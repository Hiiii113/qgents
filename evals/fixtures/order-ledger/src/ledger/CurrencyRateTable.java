package ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 按生效日维护的历史汇率表。同币种换算固定为 1。
 */
public final class CurrencyRateTable {

    public record Rate(String from, String to, long effectiveEpochDay, BigDecimal factor) {
        public Rate {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(factor, "factor");
        }
    }

    private final List<Rate> rates;

    public CurrencyRateTable(List<Rate> rates) {
        if (rates == null) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "汇率表不能为空");
        }
        List<Rate> copy = new ArrayList<>(rates);
        copy.sort(
            Comparator.comparing(Rate::from)
                .thenComparing(Rate::to)
                .thenComparingLong(Rate::effectiveEpochDay));
        this.rates = List.copyOf(copy);
    }

    public static CurrencyRateTable standard() {
        return new CurrencyRateTable(
            List.of(
                new Rate("USD", "CNY", 0L, new BigDecimal("7.20")),
                new Rate("EUR", "USD", 0L, new BigDecimal("1.08")),
                new Rate("CNY", "USD", 0L, new BigDecimal("0.14"))));
    }

    public BigDecimal rate(String from, String to, long epochDay) {
        if (from == null || to == null) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "换算币种不能为空");
        }
        if (from.equals(to)) {
            return BigDecimal.ONE;
        }
        Rate selected = null;
        for (Rate candidate : rates) {
            if (!candidate.from().equals(from) || !candidate.to().equals(to)) {
                continue;
            }
            if (candidate.effectiveEpochDay() < epochDay) {
                selected = candidate;
            } else {
                break;
            }
        }
        if (selected == null) {
            throw new LedgerException(
                "ERR_LEDGER_CURRENCY", "缺少可用汇率: " + from + " -> " + to + " @" + epochDay);
        }
        return selected.factor();
    }

    public BigDecimal rateAt(String from, String to, LocalDate date) {
        if (date == null) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "汇率日期不能为空");
        }
        return rate(from, to, date.toEpochDay());
    }
}
