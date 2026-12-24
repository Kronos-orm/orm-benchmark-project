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
    """Run the paired comparison with the same JMH launcher and protected log handling."""
    from paired_matrix import run
    run(invoke)


if __name__=='__main__':
    if os.environ.get('GITHUB_EVENT_NAME')!='workflow_dispatch': raise RuntimeError('hosted manual only')
    p.transport.require_single_attempt()
    if sys.argv[1]=='recover':
        p.PILOT=os.environ.get('PILOT_ID') or '51227911052'
        p.CANDIDATE=os.environ['EXPECTED_KRONOS_SHA']
        p.BENCHMARK=os.environ.get('PILOT_CONTROLLER', p.BENCHMARK)
        p.recover()
        p.verify()
    elif sys.argv[1]=='paired': paired()
    elif sys.argv[1]=='screen':
        from paired_matrix import screen
        screen(invoke)
    else: main()
