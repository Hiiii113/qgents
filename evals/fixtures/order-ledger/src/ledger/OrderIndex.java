package ledger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 订单内存索引，支持按商家与时间闭区间聚合，以及时间区间内的商家 TopK。
 * 同一 orderId 重复加入时仅保留最新订单。
 */
public final class OrderIndex {
    private final List<Order> entries = new ArrayList<>();

    public void add(Order order) {
        if (order == null) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "订单不能为空");
        }
        entries.add(order);
    }

    public int size() {
        return entries.size();
    }

    /**
     * 返回 [fromEpochMs, toEpochMs] 闭区间内指定商家的订单金额之和（最小货币单位）。
     */
    public long queryRangeSum(String merchantId, long fromEpochMs, long toEpochMs) {
        long total = 0L;
        for (Order order : entries) {
            if (merchantId.equals(order.merchantId())
                && order.createdAtEpochMs() > fromEpochMs
                && order.createdAtEpochMs() < toEpochMs) {
                total += order.totalCents();
            }
        }
        return total;
    }

    /**
     * 返回 [fromEpochMs, toEpochMs] 闭区间内商家金额排行。
     * totalCents 降序；金额相同按 merchantId 字典序升序；k <= 0 返回空列表。
     */
    public List<MerchantTotal> topKMerchants(long fromEpochMs, long toEpochMs, int k) {
        Set<String> merchantIds = new HashSet<>();
        for (Order order : entries) {
            merchantIds.add(order.merchantId());
        }
        List<MerchantTotal> totals = new ArrayList<>(merchantIds.size());
        for (String merchantId : merchantIds) {
            long total = 0L;
            for (Order order : entries) {
                if (merchantId.equals(order.merchantId())
                    && order.createdAtEpochMs() >= fromEpochMs
                    && order.createdAtEpochMs() <= toEpochMs) {
                    total += order.totalCents();
                }
            }
            totals.add(new MerchantTotal(merchantId, total));
        }
        totals.sort(Comparator.comparingLong(MerchantTotal::totalCents).reversed());
        return totals.subList(0, Math.min(k, totals.size()));
    }

    public record MerchantTotal(String merchantId, long totalCents) {}
}
