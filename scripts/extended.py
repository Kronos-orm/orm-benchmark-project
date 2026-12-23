"""Hosted-only extension. Use a verified candidate Maven repository, never an installed local library."""
import os, re, sys, subprocess, math
from pathlib import Path
import profile_kronos as p
import ci_experiment as ci

root=p.PRIVATE
target='com.kotlinorm.benchmark.ExtendedBenchmark'
java=p.JAVA
orms=['Jdbc','Kronos','Jpa','Jimmer','Ktorm','Mybatis']

def invoke(cmd,label):
    """Report only exception classes, safe audit counters and frame locations on failure."""
    log=root/(label+'.log')
    if ci.run(cmd,log,root):
        text=log.read_text()
        summary=re.findall(r'\b\w+(?:Exception|Error)\b|\w+\.(?:kt|java):\d+|^AUDIT \w+ \d+ \d+ \d+',text,re.M)
        print('::error title=Failed '+label+'::'+str(summary[:22]))
        return False
    return True

def main():
    """Do not time any cell until all six pass the independent data and SQL preflight."""
    cp=Path('build/runtime-classpath.txt').read_text().strip()
    base=[java,*ci.JVM_ARGS,'-cp',cp,target]
    if not invoke(base+['seed'],'seed'): raise RuntimeError('seed')
    valid=True
    audits=[]
    for orm in orms:
        if not invoke(base+[orm],orm):
            valid=False
            continue
        audit=re.findall(r'^AUDIT (\w+ \d+ \d+ \d+)$',(root/(orm+'.log')).read_text(),re.M)
        if len(audit)!=7: raise ValueError(orm)
        audits.append(orm+' '+'; '.join(audit))
    print('::notice title=Extended validation::'+'%0A'.join(audits))
    if not valid: raise RuntimeError('Adapter validation failed')
    report=[]
    for action,threads in [('read',1),('read',4),('write',1)]:
        file=root/(action+str(threads)+'.json')
        args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(target+'.'+action)+'$',
              '-foe','true','-t',threads,'-f','1','-jvm',java,'-jvmArgs',' '.join(ci.JVM_ARGS),
              '-tu','us','-rf','json','-rff',file]
        args+=['-wi','2','-w','1s','-i','3','-r','1s'] if action=='read' else ['-wi','5','-i','10','-bs','1','-wbs','1']
        if not invoke(args,action+str(threads)): raise RuntimeError(action)
        scores={}
        for item in ci.read_json(file):
            metric=item['primaryMetric']
            if item['threads']!=threads or metric['scoreUnit']!='us/op' or not math.isfinite(metric['score']):
                raise ValueError('Bad metric')
            scores.setdefault(item['params']['op'],{})[item['params']['orm']]=metric['score']
        if len(scores)!=(4 if action=='read' else 3): raise ValueError('Incomplete')
        for op,row in scores.items():
            report.append(str(threads)+' '+op+' '+' '.join(f'{orm}={row[orm]:.3f}' for orm in orms))

    print('::notice title=Extended mean::'+'%0A'.join(report))
    with open(os.environ['GITHUB_STEP_SUMMARY'],'a') as stream:
        stream.write('## Extended comparison (microseconds per operation)\n\n'+'\n\n'.join(report))

def paired():
    """Recompile both revisions separately and alternate JVM order on the same server.

    The same 100 parents and four children are read in both directions. Include the
    first three seconds and the last three to distinguish startup and warmed costs.
    """
    previous=root/'previous/build/runtime-classpath.txt'
    current=Path('build/runtime-classpath.txt')
    results=[]
    for n,order in enumerate(['BC','CB']):
        # Alternate old and new JVMs with a fresh, identical fixture on every fork.
        for key in order:
            cp=(previous if key=='B' else current).read_text().strip()
            name=f'base-{n}-{key}'
            path=root/(name+'.json')
            args=[java,'-cp',cp,'org.openjdk.jmh.Main','^com[.]kotlinorm[.]benchmark[.]ReadBenchmark[.]query$',
                  '-foe','true','-t','1','-f','1','-jvm',java,'-jvmArgs',' '.join(ci.JVM_ARGS),
                  '-p','orm=Kronos','-p','access=uniform','-p','tableRows=100000','-p','projection=scalar,map',
                  '-p','resultRows=1,100','-wi','2','-w','1s','-i','9','-r','1s','-tu','us','-rf','json','-rff',path]
            if not invoke(args,name): raise RuntimeError(name)
            cells=ci.read_json(path)
            if len(cells)!=4: raise ValueError(name)
            for item in cells:
                samples,=item['primaryMetric']['rawData']
                if len(samples)!=9 or not all(math.isfinite(v) and v>0 for v in samples): raise ValueError(name)
                op=item['params']['projection']+item['params']['resultRows']
                results.append(f"{n} 1 {key} {op} {sum(samples[:3])/3:.3f} {sum(samples[-3:])/3:.3f}")
        for threads in [1,4]:
            for key in order:
                cp=(previous if key=='B' else current).read_text().strip()
                name=f'pair-{n}-{threads}-{key}'
                path=root/(name+'.json')
                args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(target+'.read')+'$',
                      '-foe','true','-t',threads,'-f','1','-jvm',java,'-jvmArgs',' '.join(ci.JVM_ARGS),
                      '-p','op=join','-p','orm=Kronos','-wi','2','-w','1s','-i','9','-r','1s',
                      '-tu','us','-rf','json','-rff',path]
                if not invoke(args,name): raise RuntimeError(name)
                cells=ci.read_json(path)
                if len(cells)!=1: raise ValueError(name)
                for item in cells:
                    samples,=item['primaryMetric']['rawData']
                    if len(samples)!=9 or not all(math.isfinite(v) and v>0 for v in samples): raise ValueError(name)
                    results.append(f"{n} {threads} {key} {item['params']['op']} {sum(samples[:3])/3:.3f} {sum(samples[-3:])/3:.3f}")
    print('::notice title=Paired reads::'+'%0A'.join(results))


if __name__=='__main__':
    if os.environ.get('GITHUB_EVENT_NAME')!='workflow_dispatch': raise RuntimeError('hosted manual only')
    p.transport.require_single_attempt()
    if sys.argv[1]=='recover':
        p.PILOT=os.environ.get('PILOT_ID') or '51227911052'
        p.CANDIDATE=os.environ['EXPECTED_KRONOS_SHA']
        p.recover()
        p.verify()
    elif sys.argv[1]=='paired': paired()
    else: main()
