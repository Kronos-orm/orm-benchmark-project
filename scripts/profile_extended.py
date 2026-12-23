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
    # Profiling only. Compare the same four-connection workload on both adapters.
    threads=int(os.environ.get("PROFILE_READERS","4"))
    if threads not in (1,4): raise ValueError("Expected one or four readers")
    for orm in ('Kronos','Ktorm'):
        for op in ('page','seek','join','load'):
            label=orm+op+str(threads)
            method=target+'.read'
            params=['-p','op='+op]
            timings=['-wi','3','-w','2s','-i','6','-r','2s']

            rec=root/(label+'.jfr')
            flags=[*ci.JVM_ARGS,'-XX:FlightRecorderOptions=stackdepth=128',f'-XX:StartFlightRecording=settings={settings},filename={rec},dumponexit=true']
            args=[java,'-cp',cp,'org.openjdk.jmh.Main','^'+re.escape(method)+'$','-jvmArgs',' '.join(flags),'-t',threads,'-foe','true','-f','1',*timings,'-p','orm='+orm,*params]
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
