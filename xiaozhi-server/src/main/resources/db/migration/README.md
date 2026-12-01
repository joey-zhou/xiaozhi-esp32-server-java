# Flyway 数据库迁移脚本

## 说明

- Flyway 会在应用启动时自动执行未执行的迁移脚本
- 脚本按版本号顺序执行（V1 → V2 → V3...）
- 已执行的脚本会记录在 `flyway_schema_history` 表中
- **禁止修改已执行的脚本**，否则校验失败

## 命名规则

```
V{版本号}__{描述}.sql
```

示例：
- `V1__init.sql` - 初始化数据库
- `V2__add_xxx.sql` - 添加某个字段

## 新增迁移

1. 版本号取当前最大值加一
2. 只写变更，不写完整建表
3. 写法：
   - 可重入：加减列或索引先查 `information_schema` 再 `PREPARE`，建表用 `CREATE TABLE IF NOT EXISTS`
   - 不写库名前缀，用当前库
   - 布尔语义的 enum 写 `enum('0','1')`
   - 授权按 `roleKey` JOIN，并用 `LEFT JOIN … IS NULL` 防重
4. 已执行的脚本发现问题，新增一个版本纠正

## 已有数据库

如果数据库已存在，Flyway 会：
1. 创建 `flyway_schema_history` 表
2. 标记 V0 为 baseline（因为配置了 `baseline-on-migrate: true`）
3. 只执行版本号 > 0 的新脚本

> **注意**：如果旧数据库存在 `flyway_schema_history` 表，需要先清空该表再启动应用。

## 查看迁移历史

```sql
SELECT * FROM flyway_schema_history ORDER BY installed_rank;
```
