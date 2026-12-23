# ORM benchmark

JMH comparisons of Kronos, Hibernate, Jimmer, Ktorm, MyBatis-Plus and typed JDBC on MySQL.

[Performance report](https://github.com/Kronos-orm/orm-benchmark-project/blob/result/readme.md) · [CI](https://github.com/Kronos-orm/orm-benchmark-project/actions)

## Kronos 0.5.0 comparison

Run `experiment.yml` on this branch with mode `pilot`. Set both `kronos_ref` and
`expected_kronos_sha` to the same full Kronos commit. The producer checks the
Kotlin and Kronos versions against `libs.versions.toml` and seals all six adapters.
After validation, the job summary shows eight MySQL workloads in microseconds
per operation. This single-fork pilot is exploratory. The historical report and
its sealed inputs remain tied to their original revisions.

## Historical formal run

`config/formal.json` fixes runtime identity, workload schedule and measurement parameters. The formal workflow reuses its original sealed runtime; consumers do not compile JVM code. `libs.versions.toml` defines dependency versions and `config/mysql.json` pins the database image for new runtime production.

Dispatch `measure-sealed.yml` on `main` with the exact `expected_controller_sha` and SHA-256 of `config/formal.json` as `expected_protocol_sha`.

The matrix has 26 scenarios × 6 adapters × 5 independent blocks, split across 40 jobs with at most 8 concurrent jobs. Each case/block runs all adapters on one runner VM and database in randomized order. All iteration values are averaged within a fork before the five fork means enter inference.

CI validates SQL and results, retains raw JSON/CSV and commands, verifies real-credential audit receipts and the shared execution context, then automatically updates the report only after all 780 cells pass. Existing versioned evidence remains available.

## 测量与报告

协议记录在 `config/formal.json`。读取覆盖两种表规模、返回行数、投影和访问分布；写入计入逐行 INSERT 与 COMMIT，TRUNCATE、数据准备和校验在计时外。JDBC、驱动、连接池和数据库配置统一。

报告由同一份统计数据生成 Markdown、图表和可下载证据。首页保留三个预先指定的关键场景，完整中英文结果按需打开；五个 block 的均值和区间保留全部样本。

## Extended comparison

Use the isolated `extended` workflow mode on this branch with the pinned 263db681a candidate. It recovers the authenticated seventh pilot Maven repository, builds all adapters, then seeds two separate tables in disposable MySQL. The original benchmark and formal schedule stay separate.

The 66 cells cover six adapters, four read shapes at one and four threads, and three single-thread transactional mutations. Offset and keyset pages return the same 100 parents. JOIN and relationship loading return those parents and their 400 children. Kronos, Hibernate and Jimmer use mapped associations. JDBC, MyBatis and Ktorm assemble two set queries explicitly. Writes use an independent 100-row range without children. Only the batch case uses JDBC batching. The original 100-insert case still executes 100 individual statements.

The audit proxy records executions, batch additions and commits before timing. The timed path uses the original pool settings with capacity raised to four. Read means use a single fork with two one-second warmups and three measured seconds. Each write fork uses five warmup and ten measured transactions with setup and readback outside timing. Treat results as exploratory.
