"""Hosted-only extension. Use a verified candidate Maven repository, never an installed local library."""
import os, re, sys, subprocess, math
from pathlib import Path
import profile_kronos as p
import ci_experiment as ci
from benchmark_report import READ_WARMUPS, ADAPTERS, EXTENDED, WORKLOADS

root=p.PRIVATE
target=EXTENDED
java=p.JAVA
orms=ADAPTERS
OPERATIONS = {action: tuple(case.params['op'] for case in WORKLOADS.values()
                            if case.method == f'{target}.{action}' and case.threads == 1)
              for action in ('read', 'write')}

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
    """Do not time any cell until all adapters pass the independent data and SQL preflight."""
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
        if tuple(line.split()[0] for line in audit) != OPERATIONS['read'] + OPERATIONS['write']:
            raise ValueError('Incomplete adapter audit for ' + orm)
        audits.append(orm+' '+'; '.join(audit))
    print('::notice title=Extended validation::'+'%0A'.join(audits))
    if not valid: raise RuntimeError('Adapter validation failed')
    report=[]
    for action,threads in [('read',1),('read',4),('write',1)]:
        file=root/(action+str(threads)+'.json')
        args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(target+'.'+action)+'$',
              '-foe','true','-t',threads,'-f','1','-jvm',java,'-jvmArgs',' '.join(ci.JVM_ARGS),
              '-tu','us','-rf','json','-rff',file]
        args+=['-wi',str(READ_WARMUPS),'-w','1s','-i','3','-r','1s'] if action=='read' else ['-wi','5','-i','10','-bs','1','-wbs','1']
        if not invoke(args,action+str(threads)): raise RuntimeError(action)
        scores={}
        for item in ci.read_json(file):
            metric=item['primaryMetric']
            if item['threads']!=threads or metric['scoreUnit']!='us/op' or not math.isfinite(metric['score']):
                raise ValueError('Bad metric')
            row = scores.setdefault(item['params']['op'], {})
            orm = item['params']['orm']
            if orm in row:
                raise ValueError('Duplicate adapter measurement')
            row[orm] = metric['score']
        if set(scores) != set(OPERATIONS[action]) or any(set(row) != set(orms) for row in scores.values()):
            raise ValueError('Incomplete extended matrix')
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
