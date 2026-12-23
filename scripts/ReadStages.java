import java.lang.instrument.*;
import java.security.ProtectionDomain;
import java.util.*;
import jdk.internal.org.objectweb.asm.*;
import com.kotlinorm.benchmark.ReadBenchmark;

/** Diagnostic fork only. One reader thread, no input values or SQL captured. */
public class ReadStages extends ClassVisitor {
    static final long[] t = new long[10];
    static Thread owner;
    String name;
    ReadStages(ClassWriter writer, String name) { super(Opcodes.ASM8, writer); this.name=name; }

    /** Timestamp phase boundaries and accumulate non-overlapping JDBC calls on the worker. */
    public static void mark(int i) {
        if(Thread.currentThread()!=owner) return;
        long now=System.nanoTime();
        if(i==7) t[8]+=now-t[6];
        else if(i!=5 || t[5]==0) t[i]=now;
    }

    /** Instrument only the lab JVM. Leave the verified bundle on disk untouched. */
    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer(){
            public byte[] transform(ClassLoader l,String n,Class<?> c,ProtectionDomain d,byte[] b){
                if(n==null || !(n.endsWith("/SelectClause") || n.endsWith("/KronosJdbcWrapper") ||
                    n.endsWith("/DruidPooledConnection") || n.endsWith("/DruidPooledPreparedStatement") || n.endsWith("/DruidPooledResultSet"))) return null;
                ClassReader cr=new ClassReader(b);
                ClassWriter cw=new ClassWriter(cr,ClassWriter.COMPUTE_MAXS);
                cr.accept(new ReadStages(cw,n),0);
                return cw.toByteArray();
            }
        });
    }

    /** The pool wrapper is the common execution boundary for both frameworks. */
    public MethodVisitor visitMethod(int access,String method,String desc,String sig,String[] exceptions) {
        var mv=super.visitMethod(access,method,desc,sig,exceptions);
        int id=name.endsWith("/DruidPooledConnection") && method.equals("commit") ? 1 :
            name.endsWith("/DruidPooledPreparedStatement") && method.equals("executeUpdate") ? 3 :
            name.endsWith("/SelectClause") && method.equals("build") ? 1 :
            name.endsWith("/KronosJdbcWrapper") && method.equals("query") ? 2 :
            name.endsWith("/DruidPooledPreparedStatement") && method.equals("executeQuery") ? 3 :
            name.endsWith("/DruidPooledResultSet") && method.equals("close") ? 5 :
            name.endsWith("/DruidPooledResultSet") && Set.of("getObject","getString","next").contains(method) ? 6 : 0;
        if(id==0) return mv;
        return new MethodVisitor(Opcodes.ASM8,mv) {
            void stamp(int k){super.visitIntInsn(Opcodes.BIPUSH,k);super.visitMethodInsn(Opcodes.INVOKESTATIC,"ReadStages","mark","(I)V",false);}
            public void visitCode(){super.visitCode();stamp(id);}
            public void visitInsn(int op){
                if((id==1||id==3||id==6)&&op>=Opcodes.IRETURN&&op<=Opcodes.RETURN) stamp(id+1);
                super.visitInsn(op);
            }
        };
    }

    /** Report median and mean per interval after warmup. Validate every result count. */
    public static void main(String[] args) throws Exception {
        if (args[0].equals("write")) { writes(); return; }
        ReadBenchmark b=new ReadBenchmark();
        b.orm=args[0]; b.projection="scalar"; b.resultRows=Integer.parseInt(args[1]);
        b.tableRows=Integer.parseInt(args[2]); b.access=args[3]; b.setup();
        owner=Thread.currentThread();
        long[][] samples=new long[8][40000];
        try {
            for(int i=-60000;i<40000;i++){
                Arrays.fill(t,0);mark(0);
                Object rows=b.query();mark(9);
                if(((List<?>)rows).size()!=b.resultRows) throw new AssertionError();
                if(i<0) continue;
                if(t[3]==0||t[4]==0||t[5]==0||t[8]==0) throw new AssertionError("missing probe "+Arrays.toString(t));
                samples[0][i]=t[3]-t[0]; samples[1][i]=t[4]-t[3]; samples[2][i]=t[8];
                samples[3][i]=t[5]-t[4]-t[8]; samples[4][i]=t[9]-t[5];
                samples[5][i]=t[1]==0?0:t[1]-t[0]; samples[6][i]=t[2]==0?0:t[2]-t[1]; samples[7][i]=t[9]-t[0];
            }
            for(long[] a:samples){Arrays.sort(a);System.out.println("STAGE "+a[20000]+" "+Arrays.stream(a).sum()/a.length);}
        } finally { b.close(); }
    }

    /** Isolated transaction probe. Keep setup, cleanup and value checks outside the four timestamps. */
    static void writes() throws Exception {
        var b=new com.kotlinorm.benchmark.InsertBenchmark();
        b.orm="Kronos"; b.transactionRows=1; b.setupTrial();
        owner=Thread.currentThread();
        long[][] samples=new long[3][500];
        try {
            for(int i=-150;i<500;i++){
                b.setupIteration();
                Arrays.fill(t,0);mark(0);
                b.insertTransaction();mark(9);
                long exec=t[4]-t[3], commit=t[2]-t[1], total=t[9]-t[0];
                b.verifyIteration();
                if(i<0) continue;
                if(exec<=0||commit<=0||exec+commit>total) throw new AssertionError("missing probe");
                samples[0][i]=exec; samples[1][i]=commit; samples[2][i]=total-exec-commit;
            }
            for(long[] a:samples){Arrays.sort(a);System.out.println("TX "+Arrays.stream(a).sum()/a.length+" "+a[250]+" "+a[474]);}
        } finally { b.close(); }
    }
}
