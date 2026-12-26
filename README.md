# ORM benchmark

JMH comparisons of Kronos, Hibernate, Jimmer, Ktorm, MyBatis-Plus and Exposed against typed JDBC on MySQL and PostgreSQL.

[Latest results](reports/query-050/benchmark.json)  |  [Kronos 0.5.0 measurements](reports/0.5.0/README.md)  |  [Paired reports](https://github.com/Kronos-orm/orm-benchmark-project/blob/result/readme.md)  |  [CI](https://github.com/Kronos-orm/orm-benchmark-project/actions)

## Dual-database comparison

Run `experiment.yml` in `dual` mode with the verified pilot’s `producer_run_id` and full `expected_kronos_sha`. Use a matching `kronos_ref`. Each engine runs on a separate disposable database. The current report uses schema v2 and contains 27 workloads × 7 implementations × 2 engines, or 378 scores. Archived v1 reports contain six implementations.

| Suite | Workloads per engine | Scope |
| --- | ---: | --- |
| Base | 8 | Entity, map and scalar reads of 1 or 100 rows, plus transactions with 1 or 100 individual inserts |
| Extended | 11 | Offset and keyset pagination, JOIN and relationship loading at 1 and 4 threads, plus batch insert, update and delete |
| Supplement | 8 | Primary-key hit and miss, IN with 10 or 100 keys, first filtered row, filtered page, count and grouped count |

### How the adapters build queries

Each ORM builds queries through its public APIs inside the measured operation. JDBC is the handwritten SQL baseline. The adapters share the Druid pool settings, database drivers and fixtures.

| Adapter | Query and mutation APIs |
| --- | --- |
| Kronos | Kotlin DSL with the Kronos compiler plugin |
| Hibernate | Jakarta Criteria queries, fetch joins, bulk updates and deletes, plus entity lookup and persistence |
| Jimmer | Kotlin SQL DSL and entity operations |
| Ktorm | Kotlin DSL with the official MySQL or PostgreSQL dialect |
| MyBatis-Plus | BaseMapper and Kotlin wrappers for CRUD, counts and relationship loading. MyBatis Dynamic SQL builds offset and keyset pages, grouped counts and joins. |
| Exposed | Exposed JDBC DSL |

The archived 0.5.0 measurements predate the DSL conversion. Compare adapters from the same run.

Offset and keyset pages return the same 100 parents. JOIN returns those parents and their 400 children in one query. Relationship loading uses two queries. Kronos, Hibernate and Jimmer use mapped associations. JDBC, MyBatis, Ktorm and Exposed assemble the rows explicitly. Concurrent reads share a pool with four connections. Extended writes target an independent range of 100 rows without children. Each transaction includes its commit. Only batch insert uses JDBC batching.

### Verify the adapters before timing

Use JDK 21 and set `KRONOS_CANDIDATE_REPO` to the approved isolated candidate repository. The first check verifies JMH adapter discovery and the SQL contract without opening a database.

```sh
./gradlew --no-daemon --write-locks classes writeRuntimeClasspath
cp=$(cat build/runtime-classpath.txt)
java -cp "$cp" com.kotlinorm.benchmark.ValidateBenchmark --sql-contract
```

Run the following separately with `ORM_DB=mysql` and `ORM_DB=postgres`, each with its own `BENCH_DB_PASSWORD` from the disposable environment. **These checks recreate fixture tables** in `orm_benchmark_040` on loopback port 13307 or 15432. The audit checks SQL executions, row values, batching, commits and connection release outside timing.

```sh
set -e
: "${ORM_DB:?choose mysql or postgres}"
verify() { java -Duser.timezone=UTC -cp "$cp" "com.kotlinorm.benchmark.$1" "$2"; }
verify ValidateBenchmark "build/validation/$ORM_DB"
verify ExtendedBenchmark seed
for orm in Jdbc Kronos Jpa Jimmer Ktorm Mybatis Exposed; do
    verify ExtendedBenchmark "$orm"
    verify SupplementBenchmark "$orm"
done
```

## Historical formal run

`config/formal.json` fixes runtime identity, workload schedule and measurement parameters. The formal workflow reuses its original sealed runtime; consumers do not compile JVM code. `libs.versions.toml` defines dependency versions and `config/mysql.json` pins the database image for new runtime production.

Dispatch `measure-sealed.yml` on `main` with the exact `expected_controller_sha` and SHA-256 of `config/formal.json` as `expected_protocol_sha`.

The matrix has 26 scenarios × 6 adapters × 5 independent blocks, split across 40 jobs with at most 8 concurrent jobs. Each case/block runs all adapters on one runner VM and database in randomized order. All iteration values are averaged within a fork before the five fork means enter inference.

CI validates SQL and results, retains raw JSON/CSV and commands, verifies real-credential audit receipts and the shared execution context, then automatically updates the report only after all 780 cells pass. Existing versioned evidence remains available.

## 测量与报告

协议记录在 `config/formal.json`。读取覆盖两种表规模、返回行数、投影和访问分布；写入计入逐行 INSERT 与 COMMIT，TRUNCATE、数据准备和校验在计时外。JDBC、驱动、连接池和数据库配置统一。

报告由同一份统计数据生成 Markdown、图表和可下载证据。首页保留三个预先指定的关键场景，完整中英文结果按需打开；五个 block 的均值和区间保留全部样本。
