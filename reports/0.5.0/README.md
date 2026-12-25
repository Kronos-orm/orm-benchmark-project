# Kronos 0.5.0 on MySQL and PostgreSQL

[Download the JMH samples](benchmark.json) for run `local-20261225103528`. Each database ran 27 workloads with six ORMs and JDBC, for 378 measurements. Each cell uses the arithmetic mean of its samples in microseconds per operation. The counts below exclude JDBC.

| Database | Kronos | Jimmer | Exposed | Ktorm | MyBatis | Hibernate |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| MySQL 8.0.46 | 9 | 5 | 7 | 4 | 1 | 1 |
| PostgreSQL 17.12 | 8 | 10 | 3 | 2 | 4 | 0 |

## Measurement conditions

The [benchmark at bda3fb7](https://github.com/Kronos-orm/orm-benchmark-project/tree/bda3fb7d09561eaceb5c6d48ae55f729fb7b7462) used [Kronos d36deb6](https://github.com/Kronos-orm/Kronos-orm/tree/d36deb6f0ea6163c6bab437f3007cc83c50fe05a) and Temurin 21.0.13.1 on a 112-logical-CPU Intel Xeon Gold 5120 host. Both database audits passed before timing. The JSON records dependency versions, the runtime fingerprint and each measured iteration.

Both database containers used host networking and listened on loopback. Each database and its JMH forks ran on distinct physical cores within one NUMA node. MySQL used CPUs 0–5 and its JVM used 6–13. PostgreSQL used CPUs 28–33 and its JVM used 34–41. Each JVM had eight active processors and a 1 GiB heap with G1. The measurement processes inherited Linux `uclamp.min=1024`.

Each read used one fork, two one-second warmup iterations and three one-second measurement iterations. Writes used five warmup transactions followed by five measured transactions for individual inserts or ten for batch inserts and range mutations. The short read windows include JVM warmup effects. Small ranking differences can change across runs.

The [previous run](https://github.com/Kronos-orm/orm-benchmark-project/tree/5f8da8af85a5aa22dfe5dfa0f24b5965a078b717/reports/0.5.0) used forwarded ports and different CPU placement. This standalone comparison has no paired baseline. Paired regression reports remain on the `benchmarkresult` branch.
