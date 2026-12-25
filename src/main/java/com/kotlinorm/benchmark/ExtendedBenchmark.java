package com.kotlinorm.benchmark;

import com.alibaba.druid.pool.DruidDataSource;
import com.kotlinorm.ExtendedExecutor;
import org.openjdk.jmh.annotations.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Separate suite: 100 parents with four children each. No changes to the original JMH cells. */
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ExtendedBenchmark {
    @State(Scope.Benchmark)
    public static class Shared {
        @Param({"Jdbc","Kronos","Jpa","Jimmer","Ktorm","Mybatis","Exposed"}) public String orm;
        DruidDataSource pool;
        @Setup public void open() throws Exception {
            pool=DataSourceHelper.openPool();
            pool.setMaxActive(4);
        }
        @TearDown public void close(){ pool.close(); }
    }

    /** Use a separate executor for each reader; only the four-connection pool is shared. */
    @State(Scope.Thread)
    public static class Reader {
        @Param({"page","seek","join","load"}) public String op;
        ExtendedExecutor executor;
        @Setup public void open(Shared shared) throws Exception {
            executor=create(shared.orm);
            executor.init(shared.pool);
            ExtendedFixture.checkRead(op,readRows(executor,op));
        }
        @TearDown public void close(){ executor.close(); }
    }

    /** One thread and exactly one transaction per iteration, verified outside the sample. */
    @State(Scope.Thread)
    public static class Writer {
        @Param({"batch","update","delete"}) public String op;
        ExtendedExecutor executor;
        @Setup public void open(Shared shared) throws Exception {
            executor=create(shared.orm);
            executor.init(shared.pool);
        }
        @Setup(Level.Iteration) public void reset(Shared shared) throws Exception {
            ExtendedFixture.reset(shared.pool,op);
            if(op.equals("batch")) executor.prepare(ExtendedFixture.writes());
        }
        @TearDown(Level.Iteration) public void verify(Shared shared) throws Exception {
            ExtendedFixture.verify(shared.pool,op);
        }
        @TearDown public void close(){ executor.close(); }
    }

    @Benchmark @BenchmarkMode(Mode.AverageTime)
    public Object read(Reader worker){ return readRows(worker.executor,worker.op); }

    @Benchmark @BenchmarkMode(Mode.SingleShotTime) @Threads(1)
    public void write(Writer worker){ mutate(worker.executor,worker.op); }

    static Class<? extends ExtendedExecutor> adapterClass(String orm) throws ClassNotFoundException {
        return Class.forName("com.kotlinorm.ext." + orm + "Extended", false, ExtendedBenchmark.class.getClassLoader())
                .asSubclass(ExtendedExecutor.class);
    }

    static ExtendedExecutor create(String orm) throws Exception {
        return adapterClass(orm).getConstructor().newInstance();
    }

    static Object readRows(ExtendedExecutor executor,String op){
        return switch(op){
            case "page" -> executor.page(9000,100);
            case "seek" -> executor.seek(9000,100);
            case "join" -> executor.join(9001,9101);
            case "load" -> executor.load(9001,9101);
            default -> throw new IllegalArgumentException(op);
        };
    }

    static void mutate(ExtendedExecutor executor,String op){
        int changed=switch(op){
            case "batch" -> {executor.batch(); yield 100;}
            case "update" -> executor.update(10001,10101,"changed");
            case "delete" -> executor.delete(10001,10101);
            default -> throw new IllegalArgumentException(op);
        };
        if(changed!=100) throw new IllegalStateException("Unexpected affected count");
    }

    /** Run with a recording proxy only during validation. Expose counts, never SQL or bindings. */
    public static void main(String[] args) throws Exception {
        try(var pool=DataSourceHelper.openPool()){
            if(args[0].equals("seed")){ExtendedFixture.seed(pool);return;}
            SqlAudit audit=new SqlAudit(pool);
            try(var executor=create(args[0])){
                executor.init(audit);
                for(String op:List.of("page","seek","join","load","batch","update","delete")){
                    boolean read=Set.of("page","seek","join","load").contains(op);
                    if(!read) ExtendedFixture.reset(pool,op);
                    if(op.equals("batch")) executor.prepare(ExtendedFixture.writes());
                    audit.reset();
                    if(read) ExtendedFixture.checkRead(op,readRows(executor,op));
                    else {
                        mutate(executor,op);
                        ExtendedFixture.verify(pool,op);
                    }
                    var events=audit.snapshot();
                    long sql=events.stream().filter(e->e.get("kind").toString().startsWith("execute")).count();
                    long batches=events.stream().filter(e->"addBatch".equals(e.get("kind"))).count();
                    long commits=events.stream().filter(e->"connection.commit".equals(e.get("kind"))).count();
                    System.out.printf("AUDIT %s %d %d %d%n",op,sql,batches,commits);
                    // Page, seek and JOIN each use one round trip. Only the two-stage load may issue two queries.
                    if(audit.liveConnections()!=0 || sql!=(op.equals("load") ? 2 : 1) ||
                        commits!=(read ? 0 : 1) || batches!=(op.equals("batch") ? 100 : 0) ||
                        events.stream().anyMatch(e -> "connection.rollback".equals(e.get("kind"))))
                        throw new IllegalStateException("Invalid execution "+op);
                }
            }
        }
    }
}
