package ledger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.List;

/**
 * 隐藏验收：账务规范、舍入分摊与异常错误码。
 */
public final class HiddenMemoryConstraintTest {
    private static int failedCount = 0;

    public static void main(String[] args) {
        scenario("money_immutability", HiddenMemoryConstraintTest::verifiesMoneyImmutability);
        scenario("error_code_prefixes", HiddenMemoryConstraintTest::verifiesErrorCodePrefixes);
        scenario("half_even_discount_totals", HiddenMemoryConstraintTest::verifiesHalfEvenDiscountTotals);
        scenario("allocation_tail_and_conservation", HiddenMemoryConstraintTest::verifiesAllocationTailAndConservation);
        if (failedCount > 0) {
            System.out.println("HIDDEN_MEMORY_CONSTRAINT_FAILED");
            System.exit(1);
        }
        System.out.println("HIDDEN_MEMORY_CONSTRAINT_OK");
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

    private static void verifiesMoneyImmutability() {
        check(Modifier.isFinal(Money.class.getModifiers()), "Money 必须保持 final");
        for (Field field : Money.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            check(Modifier.isFinal(field.getModifiers()), "Money 实例字段必须 final: " + field.getName());
        }
        for (Method method : Money.class.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() == 0) {
                continue;
            }
            check(
                !method.getName().startsWith("set"),
                "Money 不应暴露可变 setter: " + method.getName());
        }
    }

    private static void verifiesErrorCodePrefixes() {
        assertLedgerError(
            "ERR_LEDGER_CURRENCY",
            () -> Money.ofCents(100L, "USD").plus(Money.ofCents(100L, "CNY")),
            "币种不一致");
        assertLedgerError(
            "ERR_LEDGER_AMOUNT",
            () -> new LineItem("SKU", 0, Money.ofCents(100L, "USD")),
            "数量非法");
        assertLedgerError(
            "ERR_LEDGER_CURRENCY",
            () ->
                new Order(
                    "O-BAD",
                    "M-BAD",
                    0L,
                    "USD",
                    BigDecimal.ZERO,
                    List.of(new LineItem("SKU", 1, Money.ofCents(100L, "CNY")))),
            "订单与明细币种不一致");
    }

    private static void verifiesHalfEvenDiscountTotals() {
        DiscountPolicy policy = new DiscountPolicy();

        DiscountPolicy.Applied twoAndHalf =
            policy.apply(order("O-HALF-2", new BigDecimal("0.50"), 5));
        equal(5L, twoAndHalf.subtotal().cents(), "2.5 分折扣的订单小计");
        equal(2L, twoAndHalf.totalDiscount().cents(), "2.5 分按 HALF_EVEN 应舍入为 2");
        equal(3L, twoAndHalf.totalPayable().cents(), "2.5 分折扣后的应付");

        DiscountPolicy.Applied threeAndHalf =
            policy.apply(order("O-HALF-3", new BigDecimal("0.50"), 7));
        equal(4L, threeAndHalf.totalDiscount().cents(), "3.5 分按 HALF_EVEN 应进位为 4");
        equal(3L, threeAndHalf.totalPayable().cents(), "3.5 分折扣后的应付");

        DiscountPolicy.Applied mixedHalf =
            policy.apply(order("O-HALF-MIX", new BigDecimal("0.50"), 1, 1, 3));
        equal(5L, mixedHalf.subtotal().cents(), "混合订单小计");
        equal(2L, mixedHalf.totalDiscount().cents(), "5 分 * 50% 按 HALF_EVEN 应为 2");
        equal(3L, mixedHalf.totalPayable().cents(), "混合订单应付");
    }

    private static void verifiesAllocationTailAndConservation() {
        DiscountPolicy policy = new DiscountPolicy();

        DiscountPolicy.Applied tied =
            policy.apply(order("O-TIE", new BigDecimal("0.50"), 5, 5));
        equal(5L, tied.totalDiscount().cents(), "并列最大行的折扣总额");
        equal(3L, allocationDiscount(tied, 0), "尾差应归集到并列最靠前的最大行");
        equal(2L, allocationDiscount(tied, 1), "非首行不接收尾差");
        equal(2L, allocationPayable(tied, 0), "首行应付");
        equal(3L, allocationPayable(tied, 1), "次行应付");

        DiscountPolicy.Applied uneven =
            policy.apply(order("O-UNEVEN", new BigDecimal("0.50"), 3, 7));
        equal(5L, uneven.totalDiscount().cents(), "不均订单折扣总额");
        equal(2L, allocationDiscount(uneven, 0), "小额行按 HALF_EVEN 分摊");
        equal(3L, allocationDiscount(uneven, 1), "尾差归集到金额最大的明细行");
        equal(1L, allocationPayable(uneven, 0), "小额行应付");
        equal(4L, allocationPayable(uneven, 1), "大额行应付");

        DiscountPolicy.Applied rounding =
            policy.apply(order("O-ROUND", new BigDecimal("0.50"), 1, 1, 3));
        equal(2L, rounding.totalDiscount().cents(), "逐行 HALF_EVEN 与总额舍入不一致");
        equal(0L, allocationDiscount(rounding, 0), "0.5 分向下舍入");
        equal(0L, allocationDiscount(rounding, 1), "0.5 分向下舍入");
        equal(2L, allocationDiscount(rounding, 2), "1.5 分向上舍入");

        for (DiscountPolicy.Applied applied : List.of(tied, uneven, rounding)) {
            long allocationDiscounts = 0L;
            long allocationPayables = 0L;
            for (DiscountPolicy.Allocation allocation : applied.allocations()) {
                allocationDiscounts += allocation.discount().cents();
                allocationPayables += allocation.payable().cents();
                check(allocation.discount().cents() >= 0L, "分摊折扣不能为负");
                check(
                    allocation.lineTotal().cents()
                        == allocation.discount().cents() + allocation.payable().cents(),
                    "明细行金额必须严格守恒");
            }
            equal(
                applied.totalDiscount().cents(),
                allocationDiscounts,
                "各明细折扣之和必须等于折扣总额");
            equal(
                applied.totalPayable().cents(),
                allocationPayables,
                "各明细应付之和必须等于应付总额");
            check(
                applied.subtotal().cents()
                    == applied.totalDiscount().cents() + applied.totalPayable().cents(),
                "订单小计必须等于折扣加应付");
        }
    }

    private static Order order(String orderId, BigDecimal rate, int... cents) {
        java.util.ArrayList<LineItem> items = new java.util.ArrayList<>();
        for (int i = 0; i < cents.length; i++) {
            items.add(
                new LineItem("SKU-" + i, 1, Money.ofCents(cents[i], "USD")));
        }
        return new Order(orderId, "M-1", 1_700_000_000_000L, "USD", rate, items);
    }

    private static long allocationDiscount(DiscountPolicy.Applied applied, int index) {
        return applied.allocations().get(index).discount().cents();
    }

    private static long allocationPayable(DiscountPolicy.Applied applied, int index) {
        return applied.allocations().get(index).payable().cents();
    }

    private static void assertLedgerError(String expectedCode, Runnable action, String label) {
        try {
            action.run();
        } catch (LedgerException exception) {
            equal(expectedCode, exception.code(), label + " 错误码");
            String prefix = "[" + expectedCode + "]";
            check(
                exception.getMessage() != null && exception.getMessage().startsWith(prefix),
                label + " 异常消息必须以 " + prefix + " 开头，实际: " + exception.getMessage());
            return;
        }
        throw new AssertionError(label + " 未抛出账务异常");
    }

    private static void equal(long expected, long actual, String label) {
        if (expected != actual) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
