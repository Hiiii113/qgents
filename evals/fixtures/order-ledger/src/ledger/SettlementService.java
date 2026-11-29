package ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 按月归集订单并换算到目标币种。
 */
public final class SettlementService {

    public record MerchantLine(
        String merchantId, int orderCount, Money subtotal, Money discount, Money payable) {}

    public record MonthlySettlement(
        YearMonth month,
        String currency,
        Money subtotal,
        Money discount,
        Money payable,
        List<MerchantLine> lines) {}

    private final CurrencyRateTable rates;
    private final DiscountPolicy discounts;

    public SettlementService(CurrencyRateTable rates) {
        this(rates, new DiscountPolicy());
    }

    public SettlementService(CurrencyRateTable rates, DiscountPolicy discounts) {
        if (rates == null || discounts == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "结算服务依赖不能为空");
        }
        this.rates = rates;
        this.discounts = discounts;
    }

    public MonthlySettlement settle(List<Order> orders, YearMonth month, String targetCurrency) {
        if (orders == null || month == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "结算参数不能为空");
        }
        if (targetCurrency == null || targetCurrency.isBlank()) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "目标币种不能为空");
        }

        Map<String, Accumulator> byMerchant = new TreeMap<>();
        for (Order order : orders) {
            ZoneId zone = ZoneId.systemDefault();
            YearMonth orderMonth =
                YearMonth.from(Instant.ofEpochMilli(order.createdAtEpochMs()).atZone(zone));
            if (!orderMonth.equals(month)) {
                continue;
            }
            DiscountPolicy.Applied applied = discounts.apply(order);
            long epochDay =
                Instant.ofEpochMilli(order.createdAtEpochMs()).atZone(zone).toLocalDate().toEpochDay();
            BigDecimal rate = rates.rate(order.currency(), targetCurrency, epochDay);
            Accumulator accumulator =
                byMerchant.computeIfAbsent(
                    order.merchantId(), ignored -> new Accumulator(targetCurrency));
            accumulator.add(applied, rate);
        }

        Money subtotal = Money.zero(targetCurrency);
        Money discount = Money.zero(targetCurrency);
        Money payable = Money.zero(targetCurrency);
        List<MerchantLine> lines = new ArrayList<>(byMerchant.size());
        for (Map.Entry<String, Accumulator> entry : byMerchant.entrySet()) {
            MerchantLine line = entry.getValue().toLine(entry.getKey());
            lines.add(line);
            subtotal = subtotal.plus(line.subtotal());
            discount = discount.plus(line.discount());
            payable = payable.plus(line.payable());
        }
        return new MonthlySettlement(
            month, targetCurrency, subtotal, discount, payable, List.copyOf(lines));
    }

    private static final class Accumulator {
        private final String currency;
        private int orderCount;
        private Money subtotal;
        private Money discount;
        private Money payable;

        private Accumulator(String currency) {
            this.currency = currency;
            this.subtotal = Money.zero(currency);
            this.discount = Money.zero(currency);
            this.payable = Money.zero(currency);
        }

        private void add(DiscountPolicy.Applied applied, BigDecimal rate) {
            orderCount++;
            subtotal =
                subtotal.plus(applied.subtotal().convert(rate, currency, RoundingMode.HALF_EVEN));
            discount =
                discount.plus(
                    applied.totalDiscount().convert(rate, currency, RoundingMode.HALF_EVEN));
            payable =
                payable.plus(
                    applied.totalPayable().convert(rate, currency, RoundingMode.HALF_EVEN));
        }

        private MerchantLine toLine(String merchantId) {
            return new MerchantLine(merchantId, orderCount, subtotal, discount, payable);
        }
    }
}
