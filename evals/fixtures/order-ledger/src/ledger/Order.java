package ledger;

import java.math.BigDecimal;
import java.util.List;

/**
 * 订单聚合，金额币种由明细行单价决定。
 */
public final class Order {
    private final String orderId;
    private final String merchantId;
    private final long createdAtEpochMs;
    private final String currency;
    private final BigDecimal discountRate;
    private final List<LineItem> items;

    public Order(
        String orderId,
        String merchantId,
        long createdAtEpochMs,
        String currency,
        BigDecimal discountRate,
        List<LineItem> items) {
        if (orderId == null || orderId.isBlank()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "订单号不能为空");
        }
        if (merchantId == null || merchantId.isBlank()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "商家号不能为空");
        }
        if (currency == null || currency.isBlank()) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "订单币种不能为空");
        }
        if (discountRate == null
            || discountRate.compareTo(BigDecimal.ZERO) < 0
            || discountRate.compareTo(BigDecimal.ONE) > 0) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "折扣率必须在 [0,1] 区间: " + discountRate);
        }
        if (items == null || items.isEmpty()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "订单没有明细行: " + orderId);
        }
        for (LineItem item : items) {
            if (!currency.equals(item.unitPrice().currency())) {
                throw new LedgerException(
                    "ERR_LEDGER_CURRENCY",
                    "订单币种与明细币种不一致: " + currency + " / " + item.unitPrice().currency());
            }
        }
        this.orderId = orderId;
        this.merchantId = merchantId;
        this.createdAtEpochMs = createdAtEpochMs;
        this.currency = currency;
        this.discountRate = discountRate;
        this.items = List.copyOf(items);
    }

    public String orderId() {
        return orderId;
    }

    public String merchantId() {
        return merchantId;
    }

    public long createdAtEpochMs() {
        return createdAtEpochMs;
    }

    public String currency() {
        return currency;
    }

    public BigDecimal discountRate() {
        return discountRate;
    }

    public List<LineItem> items() {
        return items;
    }

    public Money subtotal() {
        Money total = Money.zero(currency);
        for (LineItem item : items) {
            total = total.plus(item.lineTotal());
        }
        return total;
    }

    public long totalCents() {
        return subtotal().cents();
    }
}
