package com.kotlinorm.benchmark;

import com.kolinorm.ktormBenchmark.KtromExecutor;
import com.kotlinorm.BenchmarkExecutor;
import com.kotlinorm.ExtendedExecutor;
import com.kotlinorm.exposedBenchmark.ExposedExecutor;
import com.kotlinorm.ext.ExposedExtended;
import com.kotlinorm.ext.JdbcExtended;
import com.kotlinorm.ext.JimmerExtended;
import com.kotlinorm.ext.JpaExtended;
import com.kotlinorm.ext.KtormExtended;
import com.kotlinorm.ext.MybatisExtended;
import com.kotlinorm.jimmerBenchmark.JimmerBenchmark;
import com.kotlinorm.jpaBenchmark.JpaExecutor;
import com.kotlinorm.kronosBenchmark.KronosExecutor;
import com.kotlinorm.mybatisBenchmark.MybatisExecutor;
import java.util.function.Supplier;

/** Keys match the JMH orm parameter. Factories create fresh executors during setup, never during timing. */
enum BenchmarkAdapter {
    Jdbc(JdbcExecutor::new, JdbcExtended::new),
    Kronos(KronosExecutor::new, KronosExecutor::forWorker),
    Jpa(JpaExecutor::new, JpaExtended::new),
    Jimmer(JimmerBenchmark::new, JimmerExtended::new),
    Ktorm(KtromExecutor::new, KtormExtended::new),
    Mybatis(MybatisExecutor::new, MybatisExtended::new),
    Exposed(ExposedExecutor::new, ExposedExtended::new);

    final Supplier<BenchmarkExecutor> basic;
    final Supplier<ExtendedExecutor> extended;

    BenchmarkAdapter(Supplier<BenchmarkExecutor> basic, Supplier<ExtendedExecutor> extended) {
        this.basic = basic;
        this.extended = extended;
    }
}
