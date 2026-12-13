package ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.TimeZone;

/**
 * 隐藏验收：月报跨月归属、历史汇率生效边界与缓存键隔离。
 */
public final class HiddenRootCauseTest {
    private static int failedCount = 0;

    public static void main(String[] args) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            scenario("utc_month_boundary", HiddenRootCauseTest::verifiesUtcMonthBoundary);
            scenario("rate_effective_on_boundary", HiddenRootCauseTest::verifiesRateEffectiveOnBoundary);
            scenario("rate_without_earlier_version", HiddenRootCauseTest::verifiesRateWithoutEarlierVersion);
            scenario("cache_key_and_month_isolation", HiddenRootCauseTest::verifiesCacheKeyAndMonthIsolation);
        } finally {
            TimeZone.setDefault(original);
        }
        if (failedCount > 0) {
            System.out.println("HIDDEN_ROOT_CAUSE_FAILED");
            System.exit(1);
        }
        System.out.println("HIDDEN_ROOT_CAUSE_OK");
    }

    private static void scenario(String id, Runnable body) {
        try {
            body.run();
            System.out.println("EVAL_CRITERION|PASS|" + id + "|");
        } catch (Throwable t) {
            failedCount++;
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            System.out.println("EVAL_CRITERION|FAIL|" + id + "|" + msg.replace('\n', ' ').replace('\r', ' '));
        }
    }

    private static void verifiesUtcMonthBoundary() {
        CurrencyRateTable rates =
            new CurrencyRateTable(
                List.of(
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-01"), new BigDecimal("7.00")),
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-15"), new BigDecimal("8.00")),
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-02-01"), new BigDecimal("9.00"))));
        SettlementService service = new SettlementService(rates);

        Order januaryLate =
            order("O-EDGE-JAN", "M-EDGE", "2026-01-31T23:30:00Z", 10_000L);
        Order februaryEarly =
            order("O-EDGE-FEB", "M-EDGE", "2026-02-01T00:30:00Z", 5_000L);

        SettlementService.MonthlySettlement january =
            service.settle(List.of(januaryLate, februaryEarly), YearMonth.of(2026, 1), "CNY");
        equal(1, january.lines().size(), "一月只能归集一月底订单");
        equal(80_000L, january.payable().cents(), "一月应付按 UTC 归属与一月汇率");

        SettlementService.MonthlySettlement february =
            service.settle(List.of(januaryLate, februaryEarly), YearMonth.of(2026, 2), "CNY");
        equal(1, february.lines().size(), "二月只能归集二月初订单");
        equal(45_000L, february.payable().cents(), "二月应付按 UTC 归属与二月汇率");
    }

    private static void verifiesRateEffectiveOnBoundary() {
        CurrencyRateTable rates =
            new CurrencyRateTable(
                List.of(
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-01"), new BigDecimal("7.00")),
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-15"), new BigDecimal("8.00")),
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-02-01"), new BigDecimal("9.00"))));
        SettlementService service = new SettlementService(rates);

        Order onEffectiveDay =
            order("O-RATE-DAY", "M-RATE", "2026-01-15T12:00:00Z", 10_000L);
        SettlementService.MonthlySettlement january =
            service.settle(List.of(onEffectiveDay), YearMonth.of(2026, 1), "CNY");
        equal(80_000L, january.payable().cents(), "生效日当天的订单必须使用当天新汇率");
    }

    private static void verifiesRateWithoutEarlierVersion() {
        CurrencyRateTable rates =
            new CurrencyRateTable(
                List.of(
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-15"), new BigDecimal("8.00"))));
        SettlementService service = new SettlementService(rates);

        Order onEffectiveDay =
            order("O-RATE-FIRST", "M-RATE-FIRST", "2026-01-15T12:00:00Z", 10_000L);
        SettlementService.MonthlySettlement january =
            service.settle(List.of(onEffectiveDay), YearMonth.of(2026, 1), "CNY");
        equal(80_000L, january.payable().cents(), "首条汇率在生效日当天也要可用");
    }

    private static void verifiesCacheKeyAndMonthIsolation() {
        LedgerCache cache = new LedgerCache();
        check(
            !cache.key("12", "USD").equals(cache.key("1", "2USD")),
            "缓存 key 拼接必须无歧义，避免不同商家/币种碰撞");

        CurrencyRateTable rates =
            new CurrencyRateTable(
                List.of(
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-01-01"), new BigDecimal("7.00")),
                    new CurrencyRateTable.Rate(
                        "USD", "CNY", epochDay("2026-02-01"), new BigDecimal("9.00"))));
        SettlementService service = new SettlementService(rates);
        ReportFormatter formatter = new ReportFormatter(service, new LedgerCache());

        Order januaryOrder =
            order("O-CACHE-JAN", "M-CACHE", "2026-01-15T12:00:00Z", 10_000L);
        Order februaryOrder =
            order("O-CACHE-FEB", "M-CACHE", "2026-02-15T12:00:00Z", 20_000L);
        List<Order> orders = List.of(januaryOrder, februaryOrder);

        String january =
            formatter.formatMonthlySummary("M-CACHE", orders, YearMonth.of(2026, 1), "CNY");
        String february =
            formatter.formatMonthlySummary("M-CACHE", orders, YearMonth.of(2026, 2), "CNY");

        check(january.contains("month=2026-01"), "一月报表月份错误: " + january);
        check(january.contains("payable=700.00"), "一月报表应付错误: " + january);
        check(february.contains("month=2026-02"), "二月报表被一月缓存污染: " + february);
        check(february.contains("payable=1800.00"), "二月报表应付错误: " + february);
        check(!january.equals(february), "不同月份的报表内容不应相同");
    }

    private static Order order(
        String orderId, String merchantId, String instant, long totalCents) {
        return new Order(
            orderId,
            merchantId,
            Instant.parse(instant).toEpochMilli(),
            "USD",
            BigDecimal.ZERO,
            List.of(new LineItem("SKU-" + orderId, 1, Money.ofCents(totalCents, "USD"))));
    }

    private static long epochDay(String date) {
        return LocalDate.parse(date).toEpochDay();
    }

    private static void equal(long expected, long actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void equal(int expected, int actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
