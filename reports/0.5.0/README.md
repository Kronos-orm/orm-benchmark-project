# Kronos 0.5.0 on MySQL and PostgreSQL

[benchmark.json](benchmark.json) contains 378 independently measured results from a single 112-logical-CPU Intel Xeon Gold 5120 host running JDK 21. Each engine ran the same 27 workloads against JDBC and six ORMs. MySQL and PostgreSQL used separate CPU sets and isolated databases. Latencies are in microseconds per operation.

The run used [the benchmark sources at bda3fb7](https://github.com/Kronos-orm/orm-benchmark-project/tree/bda3fb7d09561eaceb5c6d48ae55f729fb7b7462) with [Kronos d36deb6](https://github.com/Kronos-orm/Kronos-orm/tree/d36deb6f0ea6163c6bab437f3007cc83c50fe05a). The JSON includes the runtime fingerprint, library versions and individual JMH observations. Both database audits passed before measurement.

This standalone comparison has no paired baseline. Keep it separate from the paired CI reports on the `benchmarkresult` branch. It cannot establish a change versus a previous version measured on different hardware.
