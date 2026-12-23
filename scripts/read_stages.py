"""Isolated scalar timing using the previous pilot's authenticated classes."""
import profile_kronos as p
import os,re
from pathlib import Path
out=p.PRIVATE
seal=os.environ['BUNDLE_SEAL']
cp=os.pathsep.join(str(p.BUNDLE/x) for x in p.ci.verify(p.BUNDLE,seal)['runtimeClasspathRelative'])
flag='--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED'
def run(cmd,label):
    log=out/(label+'.log')
    if p.ci.run(cmd,log,out):
        print('::error::'+str(re.findall(r'(?:\w+Exception|\w+Error|error: [a-z ]+|missing probe [0-9, \[\]]+)',log.read_text())[:8]))
        raise RuntimeError(label)
    return log.read_text()
classes=out/'classes'
classes.mkdir()
run(['javac',flag,'-proc:none','-cp',cp,'-d',classes,'scripts/ReadStages.java'],'compile')
(out/'manifest').write_text('Premain-Class: ReadStages\n')
jar=out/'timing.jar'
run(['jar','cfm',jar,out/'manifest','-C',classes,'.'],'pack')
for n in ('1','100'):
    v=p.workloads()['scalar-'+n][1]
    for orm in ('Kronos','Jimmer'):
        log=run([p.JAVA,flag,*p.ci.JVM_ARGS,'-javaagent:'+str(jar),'-cp',str(jar)+os.pathsep+cp,'ReadStages',orm,n,str(v['tableRows']),v['access']],orm+n)
        data=re.findall(r'^STAGE (-?\d+) (-?\d+)$',log,re.M)
        assert len(data)==8
        print('::notice title=Read stages::',orm,n,data)
p.ci.verify(p.BUNDLE,seal)
