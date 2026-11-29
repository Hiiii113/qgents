package ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * 以最小货币单位（分）表示的金额值对象。
 */
public final class Money implements Comparable<Money> {
    private final long cents;
    private final String currency;

    private Money(long cents, String currency) {
        if (currency == null || currency.isBlank()) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "币种不能为空");
        }
        this.cents = cents;
        this.currency = currency;
    }

    public static Money ofCents(long cents, String currency) {
        return new Money(cents, currency);
    }

    public static Money zero(String currency) {
        return new Money(0L, currency);
    }

    public static Money parse(String amount, String currency) {
        if (amount == null || amount.isBlank()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "金额不能为空");
        }
        try {
            BigDecimal value =
                new BigDecimal(amount).movePointRight(2).setScale(0, RoundingMode.UNNECESSARY);
            return new Money(value.longValueExact(), currency);
        } catch (ArithmeticException | IllegalArgumentException exception) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "金额格式不合法: " + amount, exception);
        }
    }

    public long cents() {
        return cents;
    }

    public String currency() {
        return currency;
    }

    public Money plus(Money other) {
        Objects.requireNonNull(other, "other");
        requireSameCurrency(other);
        return new Money(Math.addExact(cents, other.cents), currency);
    }

    public Money minus(Money other) {
        Objects.requireNonNull(other, "other");
        requireSameCurrency(other);
        return new Money(Math.subtractExact(cents, other.cents), currency);
    }

    public Money multiply(int multiplier) {
        return new Money(Math.multiplyExact(cents, multiplier), currency);
    }

    public Money multiply(BigDecimal factor, RoundingMode roundingMode) {
        if (factor == null || roundingMode == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "金额运算参数不能为空");
        }
        BigDecimal scaled = new BigDecimal(cents).multiply(factor).setScale(0, roundingMode);
        return new Money(scaled.longValueExact(), currency);
    }

    public Money convert(BigDecimal rate, String targetCurrency, RoundingMode roundingMode) {
        if (targetCurrency == null || targetCurrency.isBlank() || rate == null || roundingMode == null) {
            throw new LedgerException("ERR_LEDGER_CURRENCY", "汇率换算参数不能为空");
        }
        if (targetCurrency.equals(currency)) {
            return this;
        }
        BigDecimal scaled = new BigDecimal(cents).multiply(rate).setScale(0, roundingMode);
        return new Money(scaled.longValueExact(), targetCurrency);
    }

    public String amount() {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    private void requireSameCurrency(Money other) {
        if (!currency.equals(other.currency)) {
            throw new LedgerException(
                "ERR_LEDGER_CURRENCY", "币种不一致: " + currency + " / " + other.currency);
        }
    }

    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return Long.compare(cents, other.cents);
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }
        if (!(object instanceof Money other)) {
            return false;
        }
        return cents == other.cents && currency.equals(other.currency);
    }

    @Override
    public int hashCode() {
        return Objects.hash(cents, currency);
    }

    @Override
    public String toString() {
        return currency + " " + amount();
    }
}
