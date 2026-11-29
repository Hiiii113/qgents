# mini-kv

一个只依赖 Java 21 标准库的轻量持久化 KV 引擎，用于演示 WAL、SSTable、快照事务与后台压缩如何协作。

## 目录

```text
src/kv/
  Clock.java              可注入毫秒时钟
  ConflictException.java  事务写写冲突
  Entry.java              版本化记录（value 为 null 表示墓碑）
  Snapshot.java           事务读视图
  WriteAheadLog.java      追加写日志（长度 + CRC32 帧）
  SSTable.java            不可变有序段文件
  Compactor.java          多段归并
  Transaction.java        快照事务
  StorageEngine.java      对外主入口
test/kv/SmokeTest.java    单线程冒烟测试
```

## 构建与运行

```sh
javac -encoding UTF-8 -d out src/kv/Clock.java src/kv/ConflictException.java src/kv/Compactor.java src/kv/Entry.java src/kv/SSTable.java src/kv/Snapshot.java src/kv/StorageEngine.java src/kv/Transaction.java src/kv/WriteAheadLog.java test/kv/SmokeTest.java
java -cp out kv.SmokeTest
```

## 对外 API

```java
StorageEngine db = new StorageEngine(directory, clock);
db.put(key, value);
db.put(key, value, ttlMillis);          // ttlMillis > 0 时按注入时钟计算过期时间
String value = db.get(key);
db.delete(key);
SortedMap<String, String> range = db.scan(startKey, endKey); // [startKey, endKey)
int total = db.count();
db.batchPut(Map.of(...));
db.transfer(fromKey, toKey, delta);     // 两个账户余额均为十进制 long 字符串

Transaction tx = db.beginTx();
tx.put(key, value);
tx.delete(key);
tx.get(key);
tx.scan(startKey, endKey);
tx.commit();                            // 检测写写冲突
tx.rollback();
```

事务在 `beginTx()` 时固定读视图，提交时统一分配持久化序号。`commit()` 在写写冲突时抛出
`ConflictException`，失败事务的写集不应生效。

## 语义约定

- 键按字符串字典序排序，`scan` 为左闭右开区间。
- `ttlMillis <= 0` 表示不设置 TTL；带 TTL 的键在注入时钟到达过期时刻后不可见。
- `scan`、`count` 与 `get` 对 TTL 的可见性保持一致。
- `delete` 写入墓碑，语义在重启与压缩后保持不变。
- `compact()` 将内存表落段并归并历史段；活跃事务的快照读取不应被压缩影响。
- WAL 帧包含 payload 长度与 CRC32，重启时按写入顺序回放。
- `transfer` 对一次转账的两个账户更新必须原子生效，任一步失败都不得留下半笔转账。

## 磁盘布局

```text
<directory>/
  wal.log                 追加写日志
  sst-0000000001.dat      SSTable 段（文件名中的数字是创建序号）
```

`StorageEngine.close()` 关闭日志；重新构造 `StorageEngine` 或调用 `reopen()` 会从磁盘恢复。
