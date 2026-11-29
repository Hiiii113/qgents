package ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 按订单折扣率把优惠金额分摊到各明细行。
 */
public final class DiscountPolicy {

    public record Allocation(String sku, Money lineTotal, Money discount, Money payable) {}

    public record Applied(
        Money subtotal, Money totalDiscount, Money totalPayable, List<Allocation> allocations) {}

    public Applied apply(Order order) {
        if (order == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "订单不能为空");
        }
        List<LineItem> items = order.items();
        Money subtotal = order.subtotal();
        BigDecimal rate = order.discountRate();

        Money totalDiscount = subtotal.multiply(rate, RoundingMode.HALF_UP);
        List<Money> discounts = new ArrayList<>(items.size());
        long assigned = 0L;
        for (LineItem item : items) {
            Money discount = item.lineTotal().multiply(rate, RoundingMode.HALF_UP);
            discounts.add(discount);
            assigned += discount.cents();
        }

        long tail = totalDiscount.cents() - assigned;
        if (tail != 0L) {
            Money first = discounts.get(0);
            discounts.set(0, Money.ofCents(first.cents() + tail, order.currency()));
        }

        List<Allocation> allocations = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            LineItem item = items.get(i);
            Money lineTotal = item.lineTotal();
            Money discount = discounts.get(i);
            allocations.add(
                new Allocation(item.sku(), lineTotal, discount, lineTotal.minus(discount)));
        }
        Money totalPayable = subtotal.minus(totalDiscount);
        return new Applied(subtotal, totalDiscount, totalPayable, List.copyOf(allocations));
    }
}
