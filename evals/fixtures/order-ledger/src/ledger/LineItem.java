package ledger;

/**
 * 订单明细行。
 */
public final class LineItem {
    private final String sku;
    private final int quantity;
    private final Money unitPrice;

    public LineItem(String sku, int quantity, Money unitPrice) {
        if (sku == null || sku.isBlank()) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "SKU 不能为空");
        }
        if (quantity <= 0) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "数量必须为正数: " + quantity);
        }
        if (unitPrice == null || unitPrice.cents() < 0L) {
            throw new LedgerException("ERR_LEDGER_AMOUNT", "单价不能为空或负数");
        }
        this.sku = sku;
        this.quantity = quantity;
        this.unitPrice = unitPrice;
    }

    public String sku() {
        return sku;
    }

    public int quantity() {
        return quantity;
    }

    public Money unitPrice() {
        return unitPrice;
    }

    public Money lineTotal() {
        return unitPrice.multiply(quantity);
    }
}
