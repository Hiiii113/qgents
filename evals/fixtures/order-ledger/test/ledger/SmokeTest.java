package ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;

/**
 * 仓库内可见的冒烟测试。
 */
public final class SmokeTest {
    public static void main(String[] args) {
        Money unitPrice = Money.parse("60.00", "USD");
        check(unitPrice.cents() == 6000L, "Money.parse");
        check(
            Money.parse("10.00", "USD")
                .plus(Money.parse("2.50", "USD"))
                .equals(Money.parse("12.50", "USD")),
            "Money.plus");

        LineItem item = new LineItem("SKU-1", 2, unitPrice);
        check(item.lineTotal().cents() == 12000L, "lineTotal");

        Order order =
            new Order(
                "O-1001",
                "M-1",
                Instant.parse("2026-01-15T12:00:00Z").toEpochMilli(),
                "USD",
                new BigDecimal("0.10"),
                List.of(item));
        check(order.subtotal().cents() == 12000L, "subtotal");

        DiscountPolicy.Applied applied = new DiscountPolicy().apply(order);
        check(applied.totalDiscount().cents() == 1200L, "discount");
        check(applied.totalPayable().cents() == 10800L, "payable");
        check(applied.allocations().size() == 1, "allocation count");

        CurrencyRateTable rates = CurrencyRateTable.standard();
        SettlementService settlementService = new SettlementService(rates);
        SettlementService.MonthlySettlement settlement =
            settlementService.settle(List.of(order), YearMonth.of(2026, 1), "CNY");
        check(settlement.payable().cents() == 77760L, "converted payable");
        check(settlement.lines().size() == 1, "merchant line count");

        ReportFormatter formatter = new ReportFormatter(settlementService, new LedgerCache());
        String report =
            formatter.formatMonthlySummary("M-1", List.of(order), YearMonth.of(2026, 1), "CNY");
        check(report.contains("month=2026-01"), "report month");
        check(report.contains("payable=777.60"), "report payable");

        OrderIndex index = new OrderIndex();
        index.add(order);
        check(index.size() == 1, "index size");
        check(index.queryRangeSum("M-1", 0L, Long.MAX_VALUE) == 12000L, "range sum");
        List<OrderIndex.MerchantTotal> top = index.topKMerchants(0L, Long.MAX_VALUE, 1);
        check(top.size() == 1, "top k size");
        check(top.get(0).merchantId().equals("M-1"), "top k merchant");
        check(top.get(0).totalCents() == 12000L, "top k total");

        System.out.println("SMOKE_OK");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("SMOKE FAILED: " + label);
        }
    }
}
