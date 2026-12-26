# Android Room 持久化数据库开发指南

> 最后更新：2026 年 5 月 | 基于 Jetpack Room 2.7.x + Java 17

## 1. Room 架构核心与编译期 SQL 校验

### 1.1 三大核心组件职责

Room 是 Jetpack 官方在 SQLite 之上构建的抽象持久层框架，在完全保留原生 SQL 表达力的同时消除手写 Cursor 游标解析样板，并在注解处理器编译阶段直接拦截表名拼写错误与字段类型失配：
- Database（数据库持有者）：继承自 RoomDatabase 的抽象单例类，负责管理底层 SQLite 连接池、注册全部实体表与类型转换器，并暴露各个 DAO 实例。
- Entity（数据表实体）：与物理表结构一一对应的 Java/Kotlin 数据模型，通过注解定义主键、列名、外键级联规则及复合索引。
- DAO（数据访问对象）：以接口或抽象类形式声明参数化查询、批量写入与事务边界，支持直接返回 LiveData 或响应式数据流，底层表变更时自动推送最新快照。

### 1.2 写入冲突策略与操作注解对比

在离线缓存回写与同步合并场景中，合理选择写入原语能避免触发意外的外键级联删除：

| 操作注解或策略 | 遇到主键冲突时的底层行为 | 是否触发 DELETE 级联副作用 | 典型适用场景 |
| :--- | :--- | :--- | :--- |
| @Upsert | 不存在则执行 INSERT，已存在则原地执行 UPDATE | 否（安全保留关联子表外键记录） | 网络回源刷新本地用户与订单缓存的首选方案 |
| OnConflictStrategy.REPLACE | 先执行旧行 DELETE 再执行新行 INSERT | 是（若子表配置 CASCADE 会连带清空子表） | 无外键子表依赖的纯键值快照覆盖表 |
| OnConflictStrategy.IGNORE | 静默跳过冲突行并返回 -1 行号，保留库内既有记录 | 否 | 离线日志去重补录、初始化种子字典写入 |
| OnConflictStrategy.ABORT | 默认策略，冲突时立即回滚当前语句并抛出 SQLiteConstraintException | 否 | 严禁重复提交的本地交易流水单号校验 |

## 2. 实体建模、索引与类型转换器

### 2.1 Entity 表结构与复合索引设计

对于高频出现在 WHERE 筛选、JOIN 关联外键与 ORDER BY 排序子句中的列，必须在 @Entity 的 indices 属性中显式声明单列或复合索引，防止本地表膨胀到上万行后退化为全表扫描。

### 2.2 TypeConverters 处理日期与枚举序列化

SQLite 原生仅支持 NULL、INTEGER、REAL、TEXT 和 BLOB 五种存储亲和类型。针对 Instant 时间戳或业务状态枚举，需编写无状态 @TypeConverter 静态转换方法并挂载到数据库类：

```java
package com.devknowledge.room.entity;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.ForeignKey;
import androidx.room.Index;
import androidx.room.PrimaryKey;
import androidx.room.TypeConverter;

import java.time.Instant;

@Entity(
    tableName = "orders",
    foreignKeys = @ForeignKey(
        entity = CustomerEntity.class,
        parentColumns = "customer_id",
        childColumns = "customer_id",
        onDelete = ForeignKey.CASCADE
    ),
    indices = {
        @Index(value = {"customer_id", "created_at_epoch_ms"}),
        @Index(value = {"order_no"}, unique = true)
    }
)
public class OrderEntity {

    @PrimaryKey
    @NonNull
    @ColumnInfo(name = "order_id")
    private final String orderId;

    @NonNull
    @ColumnInfo(name = "order_no")
    private final String orderNo;

    @NonNull
    @ColumnInfo(name = "customer_id")
    private final String customerId;

    @ColumnInfo(name = "amount_cents")
    private final long amountCents;

    @NonNull
    @ColumnInfo(name = "status")
    private final OrderStatus status;

    @NonNull
    @ColumnInfo(name = "created_at_epoch_ms")
    private final Instant createdAt;

    public OrderEntity(
            @NonNull String orderId,
            @NonNull String orderNo,
            @NonNull String customerId,
            long amountCents,
            @NonNull OrderStatus status,
            @NonNull Instant createdAt) {
        this.orderId = orderId;
        this.orderNo = orderNo;
        this.customerId = customerId;
        this.amountCents = amountCents;
        this.status = status;
        this.createdAt = createdAt;
    }

    @NonNull
    public String getOrderId() { return orderId; }

    @NonNull
    public String getOrderNo() { return orderNo; }

    @NonNull
    public String getCustomerId() { return customerId; }

    public long getAmountCents() { return amountCents; }

    @NonNull
    public OrderStatus getStatus() { return status; }

    @NonNull
    public Instant getCreatedAt() { return createdAt; }

    public enum OrderStatus {
        PENDING, PAID, SHIPPED, CANCELLED
    }

    public static final class Converters {
        @TypeConverter
        public static Long instantToEpochMilli(Instant instant) {
            return instant == null ? null : instant.toEpochMilli();
        }

        @TypeConverter
        public static Instant epochMilliToInstant(Long epochMilli) {
            return epochMilli == null ? null : Instant.ofEpochMilli(epochMilli);
        }

        @TypeConverter
        public static String statusToName(OrderStatus status) {
            return status == null ? OrderStatus.PENDING.name() : status.name();
        }

        @TypeConverter
        public static OrderStatus nameToStatus(String value) {
            return value == null ? OrderStatus.PENDING : OrderStatus.valueOf(value);
        }
    }
}
```

## 3. DAO 接口、关联查询与事务保证

### 3.1 使用 @Relation 与 @Transaction 保证一对多读取一致性

当需要一次性查询客户资料及其名下全部订单列表时，Room 会在底层分两步执行主表查询与子表 IN 批量查询。此时必须在 DAO 查询方法上显式添加 @Transaction 注解，确保两次 SQL 读取运行在同一个数据库事务快照内，防止中途并发写入造成父子数据不一致：

```java
package com.devknowledge.room.dao;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Embedded;
import androidx.room.Query;
import androidx.room.Relation;
import androidx.room.Transaction;
import androidx.room.Upsert;

import com.devknowledge.room.entity.CustomerEntity;
import com.devknowledge.room.entity.OrderEntity;

import java.util.List;

@Dao
public interface OrderDao {

    class CustomerWithOrders {
        @Embedded
        public CustomerEntity customer;

        @Relation(
            parentColumn = "customer_id",
            entityColumn = "customer_id"
        )
        public List<OrderEntity> orders;
    }

    @Upsert
    void upsertOrders(List<OrderEntity> orders);

    @Query("SELECT * FROM orders WHERE customer_id = :customerId ORDER BY created_at_epoch_ms DESC")
    LiveData<List<OrderEntity>> observeOrdersByCustomer(String customerId);

    @Query("SELECT COALESCE(SUM(amount_cents), 0) FROM orders WHERE customer_id = :customerId AND status = :status")
    long sumOrderAmountByStatus(String customerId, OrderEntity.OrderStatus status);

    @Transaction
    @Query("SELECT * FROM customers WHERE customer_id = :customerId")
    LiveData<CustomerWithOrders> observeCustomerWithOrders(String customerId);

    @Query("DELETE FROM orders WHERE status = 'CANCELLED' AND created_at_epoch_ms < :expireBeforeMs")
    int purgeExpiredCancelledOrders(long expireBeforeMs);
}
```

## 4. 数据库单例构建与平滑版本迁移

### 4.1 双重检查锁单例、WAL 模式与显式 Migration

每个进程只应实例化一个 RoomDatabase 对象（底层开销等同于维护整套连接池与 InvalidationTracker 失效追踪线程）。开启 WRITE_AHEAD_LOGGING（WAL 预写日志）模式可允许读事务与写事务并发推进，大幅降低界面读取卡顿。当业务升级表结构时，必须编写显式 Migration 脚本并在编译配置中导出 Schema JSON 纳入版本库校验：

```java
package com.devknowledge.room.db;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.TypeConverters;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.devknowledge.room.dao.OrderDao;
import com.devknowledge.room.entity.CustomerEntity;
import com.devknowledge.room.entity.OrderEntity;

@Database(
    entities = {CustomerEntity.class, OrderEntity.class},
    version = 2,
    exportSchema = true
)
@TypeConverters({OrderEntity.Converters.class})
public abstract class CommerceDatabase extends RoomDatabase {

    private static volatile CommerceDatabase INSTANCE;

    public abstract OrderDao orderDao();

    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE orders ADD COLUMN order_no TEXT NOT NULL DEFAULT ''");
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_orders_order_no ON orders(order_no)");
        }
    };

    public static CommerceDatabase getInstance(@NonNull Context context) {
        if (INSTANCE == null) {
            synchronized (CommerceDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(
                                    context.getApplicationContext(),
                                    CommerceDatabase.class,
                                    "commerce_offline.db"
                            )
                            .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                            .addMigrations(MIGRATION_1_2)
                            .build();
                }
            }
        }
        return INSTANCE;
    }
}
```

## 5. 最佳实践与常见反模式

### 5.1 严禁在生产环境放开主线程阻塞查询与破坏性迁移

最常见的两类线上事故分别是：调用 allowMainThreadQueries 导致磁盘 IO 锁死主线程触发 ANR，以及调用无参 fallbackToDestructiveMigration 导致用户升级 App 后本地离线草稿被静默删库清空。

```java
package com.devknowledge.room.antipattern;

import android.content.Context;
import androidx.room.Room;
import com.devknowledge.room.db.CommerceDatabase;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RoomPracticeExamples {

    private final ExecutorService diskIoExecutor = Executors.newSingleThreadExecutor();

    // ❌ 反模式：生产构建开启主线程查询且开启破坏性删库重建，导致 UI 卡顿与升级丢数据
    public CommerceDatabase buildBrokenDatabase(Context activityContext) {
        return Room.databaseBuilder(activityContext, CommerceDatabase.class, "commerce_offline.db")
                .allowMainThreadQueries()
                .fallbackToDestructiveMigration()
                .build();
    }

    // ✅ 最佳实践：传入 ApplicationContext 结合显式 Migration，所有同步写操作投递到独立磁盘 IO 线程池
    public void saveOrdersSafely(Context context, Runnable dbWriteTask) {
        CommerceDatabase.getInstance(context.getApplicationContext());
        diskIoExecutor.execute(dbWriteTask);
    }
}
```

### 5.2 Room 性能与数据一致性核查清单

- 批量插入成百上千条离线缓存时，务必使用接收集合的单个 DAO 方法（Room 自动包裹在单次 SQLite 事务内完成），严禁在 Java 循环中逐条调用单行 insert（每次独立磁盘刷盘耗时相差 20 倍以上）。
- 外键关联的子表列必须手动建立 @Index，否则父表删除一行时 SQLite 会对整张子表执行全表扫描核查外键约束。
- Room Entity 专职负责持久化表结构映射，不应直接承载网络层 Gson/Moshi 注解，避免后端接口字段改名直接破坏本地数据库表结构。
