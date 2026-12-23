"""Capture only diagnostic forks, never used for published timing."""
import os, re, subprocess, sys
from pathlib import Path
from extended import ci, root, invoke, java, target

def record():
    cp=Path('build/runtime-classpath.txt').read_text().strip()
    if not invoke([java,*ci.JVM_ARGS,'-cp',cp,target,'seed'],'seed'): raise RuntimeError('seed')
    extra=''.join(f'<event name="jdk.{event}"><setting name="enabled">true</setting><setting name="threshold">100 us</setting><setting name="stackTrace">true</setting></event>' for event in ['ThreadPark','JavaMonitorEnter','Compilation','SocketRead'])
    settings=root/'extended.jfc'
    settings.write_text(Path('scripts/kronos-profile.jfc').read_text().replace('</configuration>',extra+'</configuration>'))
    report=root/'summary'
    report.mkdir()
    cmd=[java,'scripts/ProfileRankings.java',report/'rank.md']
    cases=[('join',1),('join',4),('scalar',1),('scalar',100),('entity',1)]
    cases += [('insert',100)] if os.environ['ORM_DB']=='postgres' else [('seek',1),('seek',4)]
    for op,size in cases:
        label=op+str(size)
        threads=size if op in ('join','seek') else 1
        method=target+'.read'
        params=['-p','op='+op]
        timings=['-wi','3','-w','2s','-i','6','-r','2s']
        if op in ('scalar','entity'):
            method='com.kotlinorm.benchmark.ReadBenchmark.query'
            params=['-p','projection='+op,'-p','tableRows=100000','-p','access=uniform','-p',f'resultRows={size}']
        if op in ('delete','update','insert'):
            method=target+'.write'
            timings=['-wi','100','-i','1200','-bs','1','-wbs','1']
            if op=='insert':
                method='com.kotlinorm.benchmark.InsertBenchmark.insertTransaction'
                params=['-p','transactionRows=100']
                timings=['-wi','30','-i','180','-bs','1','-wbs','1']
        rec=root/(label+'.jfr')
        flags=[*ci.JVM_ARGS,'-XX:FlightRecorderOptions=stackdepth=128',f'-XX:StartFlightRecording=settings={settings},filename={rec},dumponexit=true']
        args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(method)+'$','-jvmArgs',' '.join(flags),'-t',threads,'-foe','true','-f','1',*timings,'-p','orm=Kronos',*params]
        if not invoke(args,label): raise RuntimeError(label)
        cmd.extend([rec,label,method])
    if not invoke(cmd,'reduce'): raise RuntimeError('reduce')
    info=ci.verify(root/'runtime-bundle',os.environ['BUNDLE_SEAL'])
    info.update(bundleSha256=os.environ['BUNDLE_SEAL'],executionWorkflowRunId=os.environ['GITHUB_RUN_ID'],executionWorkflowRunAttempt='1',executionStage='extended-profile')
    ci.write_json(report/'build-manifest.json',info)
    subprocess.run([sys.executable,'scripts/secret_audit.py','audit',report],check=True)
    for section in re.split(r'(?m)^## ',(report/'rank.md').read_text())[1:]:
        # Bound each section so waits never crowd out allocation and CPU evidence.
        pieces=section.split('### ')
        summary=pieces[0]
        for piece in pieces[1:]:
            lines=[line for line in piece.splitlines() if line]
            summary+=lines[0]+chr(10)
            for line in lines[1:9]:
                summary+=line.replace('com.kotlinorm.','')[:145]+chr(10)
        print('::notice title=Profile::'+summary.replace('%','%25').replace(chr(10),'%0A'))

if __name__=='__main__':record()
