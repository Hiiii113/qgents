# order-ledger

Java 21 编写的订单账务与月报引擎，用于商家结算、折扣分摊、多币种换算和订单索引查询。项目不依赖第三方库，源码位于 `src/ledger/`。

## 模块

- `Money`、`LineItem`、`Order`：金额、明细行与订单聚合。
- `DiscountPolicy`：按订单折扣率把优惠分摊到明细行。
- `CurrencyRateTable`：按生效日维护的历史汇率。
- `SettlementService`：按月归集订单并换算到目标币种。
- `ReportFormatter`、`LedgerCache`：月报文本与进程内缓存。
- `OrderIndex`：按商家、时间区间的金额聚合和 TopK 查询。
- `LedgerException`：带错误码的账务异常。

## 构建与冒烟测试

```sh
javac -encoding UTF-8 -d out src/ledger/LedgerException.java src/ledger/Money.java src/ledger/LineItem.java src/ledger/Order.java src/ledger/CurrencyRateTable.java src/ledger/DiscountPolicy.java src/ledger/LedgerCache.java src/ledger/SettlementService.java src/ledger/ReportFormatter.java src/ledger/OrderIndex.java test/ledger/SmokeTest.java
java -cp out ledger.SmokeTest
```

编译输出写入 `out/`，已被 `.gitignore` 忽略。
