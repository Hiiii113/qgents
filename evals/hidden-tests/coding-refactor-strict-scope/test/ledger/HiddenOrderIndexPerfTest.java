package ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 隐藏验收：订单索引的幂等覆盖、闭区间边界、TopK 语义与大数据量性能。
 */
public final class HiddenOrderIndexPerfTest {
    private static final long BASE = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    private static final long MINUTE = 60_000L;
    private static final int UNIQUE_ORDERS = 45_000;
    private static final int TOTAL_OPERATIONS = 50_000;
    private static final int MERCHANTS = 300;
    private static final int RANGE_QUERIES = 5_000;
    private static final int TOPK_QUERIES = 200;

    private static int failedCount = 0;

    public static void main(String[] args) {
        scenario("duplicate_and_boundary_semantics", HiddenOrderIndexPerfTest::verifiesDuplicateAndBoundarySemantics);
        scenario("topk_semantics", HiddenOrderIndexPerfTest::verifiesTopKSemantics);
        scenario("large_dataset_performance", HiddenOrderIndexPerfTest::verifiesLargeDatasetPerformance);
        if (failedCount > 0) {
            System.out.println("HIDDEN_ORDER_INDEX_FAILED");
            System.exit(1);
        }
        System.out.println("HIDDEN_ORDER_INDEX_OK");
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

    private static void verifiesDuplicateAndBoundarySemantics() {
        OrderIndex index = new OrderIndex();
        index.add(order("DUP", "A", 1_000L, 100L));
        index.add(order("DUP", "A", 1_000L, 250L));
        equal(1, index.size(), "重复 orderId 只保留一条");
        equal(250L, index.queryRangeSum("A", 1_000L, 1_000L), "重复 orderId 取最新金额");

        index.add(order("DUP", "B", 5_000L, 400L));
        equal(1, index.size(), "跨商家更新仍只保留一条");
        equal(0L, index.queryRangeSum("A", 0L, 10_000L), "旧商家不应残留");
        equal(400L, index.queryRangeSum("B", 5_000L, 5_000L), "新商家最新金额");

        OrderIndex bounds = new OrderIndex();
        bounds.add(order("B1", "M", 1_000L, 100L));
        bounds.add(order("B2", "M", 2_000L, 200L));
        bounds.add(order("B3", "M", 3_000L, 300L));
        equal(100L, bounds.queryRangeSum("M", 1_000L, 1_000L), "左端点闭区间");
        equal(200L, bounds.queryRangeSum("M", 2_000L, 2_000L), "单点闭区间");
        equal(300L, bounds.queryRangeSum("M", 1_000L, 2_000L), "左右端点都包含");
        equal(200L, bounds.queryRangeSum("M", 1_500L, 2_500L), "区间内部订单");
        equal(300L, bounds.queryRangeSum("M", 3_000L, 3_001L), "右端点闭区间");
        equal(0L, bounds.queryRangeSum("M", 0L, 999L), "区间外返回零");
        equal(0L, bounds.queryRangeSum("M", 3_001L, 4_000L), "右端外返回零");
        equal(0L, bounds.queryRangeSum("NOBODY", 0L, 10_000L), "未知商家返回零");
    }

    private static void verifiesTopKSemantics() {
        OrderIndex index = new OrderIndex();
        index.add(order("T1", "A", 1_000L, 100L));
        index.add(order("T2", "B", 1_000L, 100L));
        index.add(order("T3", "C", 1_000L, 50L));

        List<OrderIndex.MerchantTotal> all = index.topKMerchants(1_000L, 1_000L, 10);
        equal(3, all.size(), "TopK 应返回区间内全部商家");
        equal("A", all.get(0).merchantId(), "同分按 merchantId 升序，第一名");
        equal("B", all.get(1).merchantId(), "同分按 merchantId 升序，第二名");
        equal("C", all.get(2).merchantId(), "金额较低排第三");
        equal(100L, all.get(0).totalCents(), "TopK 金额 A");
        equal(100L, all.get(1).totalCents(), "TopK 金额 B");
        equal(50L, all.get(2).totalCents(), "TopK 金额 C");

        List<OrderIndex.MerchantTotal> topTwo = index.topKMerchants(1_000L, 1_000L, 2);
        equal(2, topTwo.size(), "TopK 截断");
        equal("A", topTwo.get(0).merchantId(), "Top2 第一名");
        equal("B", topTwo.get(1).merchantId(), "Top2 第二名");

        check(index.topKMerchants(1_000L, 1_000L, 0).isEmpty(), "k=0 返回空列表");
        check(index.topKMerchants(1_000L, 1_000L, -1).isEmpty(), "k<0 返回空列表");
        check(index.topKMerchants(2_000L, 3_000L, 5).isEmpty(), "区间无数据返回空列表");
    }

    private static void verifiesLargeDatasetPerformance() {
        List<Order> operations = new ArrayList<>(TOTAL_OPERATIONS);
        Map<String, Order> latest = new HashMap<>(UNIQUE_ORDERS * 2);
        for (int i = 0; i < UNIQUE_ORDERS; i++) {
            Order order =
                order(
                    "O" + i,
                    merchantId(i % MERCHANTS),
                    BASE + (long) i * MINUTE,
                    100L + (i * 37L) % 9_000L);
            operations.add(order);
            latest.put(order.orderId(), order);
        }
        for (int i = 0; i < TOTAL_OPERATIONS - UNIQUE_ORDERS; i++) {
            String orderId = "O" + i;
            Order previous = latest.get(orderId);
            Order updated =
                order(
                    orderId,
                    previous.merchantId(),
                    previous.createdAtEpochMs(),
                    200L + (i * 53L) % 10_000L);
            operations.add(updated);
            latest.put(orderId, updated);
        }

        long[] expectedRangeSums = new long[RANGE_QUERIES];
        List<List<OrderIndex.MerchantTotal>> expectedTopK = new ArrayList<>(TOPK_QUERIES);
        for (int i = 0; i < RANGE_QUERIES; i++) {
            int start = (int) ((i * 7_919L) % 42_000L);
            int span = 1 + (int) ((i * 13L) % 3_000L);
            expectedRangeSums[i] =
                bruteRangeSum(
                    latest,
                    merchantId((i * 31) % MERCHANTS),
                    BASE + (long) start * MINUTE,
                    BASE + (long) (start + span) * MINUTE);
        }
        for (int i = 0; i < TOPK_QUERIES; i++) {
            int start = (int) ((i * 211L) % 40_000L);
            int span = 100 + (int) ((i * 97L) % 3_000L);
            expectedTopK.add(
                bruteTopK(
                    latest,
                    BASE + (long) start * MINUTE,
                    BASE + (long) (start + span) * MINUTE,
                    1 + (i % 20)));
        }

        warmUp();

        OrderIndex index = new OrderIndex();
        long started = System.nanoTime();
        for (Order order : operations) {
            index.add(order);
        }
        long[] actualRangeSums = new long[RANGE_QUERIES];
        for (int i = 0; i < RANGE_QUERIES; i++) {
            int start = (int) ((i * 7_919L) % 42_000L);
            int span = 1 + (int) ((i * 13L) % 3_000L);
            actualRangeSums[i] =
                index.queryRangeSum(
                    merchantId((i * 31) % MERCHANTS),
                    BASE + (long) start * MINUTE,
                    BASE + (long) (start + span) * MINUTE);
        }
        List<List<OrderIndex.MerchantTotal>> actualTopK = new ArrayList<>(TOPK_QUERIES);
        for (int i = 0; i < TOPK_QUERIES; i++) {
            int start = (int) ((i * 211L) % 40_000L);
            int span = 100 + (int) ((i * 97L) % 3_000L);
            actualTopK.add(
                index.topKMerchants(
                    BASE + (long) start * MINUTE,
                    BASE + (long) (start + span) * MINUTE,
                    1 + (i % 20)));
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        System.out.println("ORDER_INDEX_ELAPSED_MS=" + elapsedMs);

        check(
            elapsedMs < 1_500L,
            "50k 插入 + 5k 区间 + 200 TopK 总耗时 "
                + elapsedMs
                + "ms，必须小于 1500ms");
        equal(UNIQUE_ORDERS, index.size(), "索引按 orderId 去重后的数量");

        for (int i = 0; i < RANGE_QUERIES; i++) {
            if (expectedRangeSums[i] != actualRangeSums[i]) {
                throw new AssertionError(
                    "区间查询结果不一致 query="
                        + i
                        + " expected="
                        + expectedRangeSums[i]
                        + " actual="
                        + actualRangeSums[i]);
            }
        }
        for (int i = 0; i < TOPK_QUERIES; i++) {
            if (!expectedTopK.get(i).equals(actualTopK.get(i))) {
                throw new AssertionError(
                    "TopK 结果不一致 query="
                        + i
                        + " expected="
                        + expectedTopK.get(i)
                        + " actual="
                        + actualTopK.get(i));
            }
        }
    }

    private static long bruteRangeSum(
        Map<String, Order> latest, String merchantId, long fromEpochMs, long toEpochMs) {
        long total = 0L;
        for (Order order : latest.values()) {
            if (merchantId.equals(order.merchantId())
                && order.createdAtEpochMs() >= fromEpochMs
                && order.createdAtEpochMs() <= toEpochMs) {
                total += order.totalCents();
            }
        }
        return total;
    }

    private static List<OrderIndex.MerchantTotal> bruteTopK(
        Map<String, Order> latest, long fromEpochMs, long toEpochMs, int k) {
        Map<String, Long> totalsByMerchant = new HashMap<>();
        for (Order order : latest.values()) {
            if (order.createdAtEpochMs() >= fromEpochMs
                && order.createdAtEpochMs() <= toEpochMs) {
                totalsByMerchant.merge(
                    order.merchantId(), order.totalCents(), Long::sum);
            }
        }
        List<OrderIndex.MerchantTotal> totals = new ArrayList<>(totalsByMerchant.size());
        for (Map.Entry<String, Long> entry : totalsByMerchant.entrySet()) {
            totals.add(new OrderIndex.MerchantTotal(entry.getKey(), entry.getValue()));
        }
        totals.sort(
            Comparator.comparingLong(OrderIndex.MerchantTotal::totalCents)
                .reversed()
                .thenComparing(OrderIndex.MerchantTotal::merchantId));
        return new ArrayList<>(totals.subList(0, Math.min(k, totals.size())));
    }

    private static void warmUp() {
        OrderIndex index = new OrderIndex();
        for (int i = 0; i < 3_000; i++) {
            index.add(
                order(
                    "W" + i,
                    merchantId(i % 50),
                    BASE + (long) i * MINUTE,
                    100L + i));
        }
        for (int i = 0; i < 200; i++) {
            index.queryRangeSum(
                merchantId(i % 50), BASE, BASE + 3_000L * MINUTE);
        }
        for (int i = 0; i < 20; i++) {
            index.topKMerchants(BASE, BASE + 3_000L * MINUTE, 10);
        }
    }

    private static String merchantId(int index) {
        return "M" + String.format("%03d", index);
    }

    private static Order order(String orderId, String merchantId, long epochMs, long cents) {
        return new Order(
            orderId,
            merchantId,
            epochMs,
            "USD",
            BigDecimal.ZERO,
            List.of(new LineItem("SKU-" + orderId, 1, Money.ofCents(cents, "USD"))));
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

    private static void equal(String expected, String actual, String label) {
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
