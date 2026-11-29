package ledger;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/**
 * 面向运营的月报文本格式化。
 */
public final class ReportFormatter {
    private final SettlementService settlementService;
    private final LedgerCache cache;

    public ReportFormatter(SettlementService settlementService, LedgerCache cache) {
        if (settlementService == null || cache == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "报表依赖不能为空");
        }
        this.settlementService = settlementService;
        this.cache = cache;
    }

    public String formatMonthlySummary(
        String merchantId, List<Order> orders, YearMonth month, String currency) {
        if (merchantId == null || merchantId.isBlank()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "商家号不能为空");
        }
        return cache.getOrCompute(
            () -> render(merchantId, orders, month, currency), merchantId, currency);
    }

    private String render(
        String merchantId, List<Order> orders, YearMonth month, String currency) {
        List<Order> merchantOrders = new ArrayList<>();
        for (Order order : orders) {
            if (merchantId.equals(order.merchantId())) {
                merchantOrders.add(order);
            }
        }
        SettlementService.MonthlySettlement settlement =
            settlementService.settle(merchantOrders, month, currency);
        int orderCount =
            settlement.lines().stream()
                .mapToInt(SettlementService.MerchantLine::orderCount)
                .sum();
        return "month="
            + month
            + "\nmerchant="
            + merchantId
            + "\ncurrency="
            + currency
            + "\norders="
            + orderCount
            + "\nsubtotal="
            + settlement.subtotal().amount()
            + "\ndiscount="
            + settlement.discount().amount()
            + "\npayable="
            + settlement.payable().amount();
    }
}
