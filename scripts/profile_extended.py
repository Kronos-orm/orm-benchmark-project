"""Capture only diagnostic forks, never used for published timing."""
import os, re, subprocess, sys
from pathlib import Path
from extended import ci, root, invoke, java, target

def record():
    cp=Path('build/runtime-classpath.txt').read_text().strip()
    if not invoke([java,*ci.JVM_ARGS,'-cp',cp,target,'seed'],'seed'): raise RuntimeError('seed')
    extra=''.join(f'<event name="jdk.{event}"><setting name="enabled">true</setting><setting name="threshold">100 us</setting><setting name="stackTrace">true</setting></event>' for event in ['ThreadPark','JavaMonitorEnter','Compilation'])
    settings=root/'extended.jfc'
    settings.write_text(Path('scripts/kronos-profile.jfc').read_text().replace('</configuration>',extra+'</configuration>'))
    report=root/'summary'
    report.mkdir()
    cmd=[java,'scripts/ProfileRankings.java',report/'rank.md']
    for op,threads in [('seek',1),('seek',4),('join',1),('join',4),('load',4),('scalar',1)]:
        label=op+str(threads)
        method=target+'.read'
        params=['-p','op='+op]
        if op=='scalar':
            method='com.kotlinorm.benchmark.ReadBenchmark.query'
            params=['-p','projection=scalar','-p','access=uniform','-p','tableRows=100000','-p','resultRows=1']
        rec=root/(label+'.jfr')
        flags=[*ci.JVM_ARGS,'-XX:FlightRecorderOptions=stackdepth=128',f'-XX:StartFlightRecording=settings={settings},filename={rec},dumponexit=true']
        args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(method)+'$','-jvmArgs',' '.join(flags),'-t',threads,'-foe','true','-f','1','-wi','3','-w','2s','-i','6','-r','2s','-p','orm=Kronos',*params]
        if not invoke(args,label): raise RuntimeError(label)
        cmd.extend([rec,label,method])
    if not invoke(cmd,'reduce'): raise RuntimeError('reduce')
    info=ci.verify(root/'runtime-bundle',os.environ['BUNDLE_SEAL'])
    info.update(bundleSha256=os.environ['BUNDLE_SEAL'],executionWorkflowRunId=os.environ['GITHUB_RUN_ID'],executionWorkflowRunAttempt='1',executionStage='extended-profile')
    ci.write_json(report/'build-manifest.json',info)
    subprocess.run([sys.executable,'scripts/secret_audit.py','audit',report],check=True)
    for section in re.split(r'(?m)^## ',(report/'rank.md').read_text())[1:]:
        print('::notice title=Profile::'+section.replace('%','%25').replace(chr(10),'%0A'))

if __name__=='__main__':record()
