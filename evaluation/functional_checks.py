"""Validate any compiler against the same five boundary suites, ignoring pass-specific IR labels."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess
import tempfile
import adaptive_checks
import branch_checks
import flow_checks
import zen_checks
from replay_checks import historical
from run import compile_c,compile_spl,run


def tests():
    for prefix,group in [('branch',branch_checks.cases()),('exit',flow_checks.cases()),
                         ('adaptive',adaptive_checks.cases()),('zen',zen_checks.prefixes()),
                         ('zen',zen_checks.streams()),('history',historical())]:
        for name,code,rows,*_ in group:
            yield prefix+'_'+name,code,rows


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('jar',type=Path)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error('use a new filename')
    report=dict(jar=hashlib.sha256(args.jar.read_bytes()).hexdigest(),cases={})
    with tempfile.TemporaryDirectory() as tmp:
        base=Path(tmp)
        for name,code,rows in tests():
            work=base/name
            work.mkdir()
            src=work/(name+'.spl')
            src.write_text(code)
            ref=compile_c(src,work,True)
            inputs=[(r if isinstance(r,str) else ' '.join(map(str,r))+'\n').encode() for r in rows]
            expected=[run([ref],x).stdout for x in inputs]
            result=dict(rows=len(rows),source_sha256=hashlib.sha256(src.read_bytes()).hexdigest(),modes={})
            for mode in ('native','portable'):
                if mode=='native':
                    os.environ.pop('SPL_NO_AVX2',None)
                else:
                    os.environ['SPL_NO_AVX2']='1'
                state={'passed':0,'errors':[]}
                try:
                    exe,log,digest=compile_spl(src,args.jar,work)
                    ir=(work/(exe.name+'.ll')).read_text()
                    state.update(log=log,ir_sha256=digest,avx2='+avx2' in ir)
                    if mode=='portable' and state['avx2']:
                        state['errors'].append('unexpected AVX2 flag')
                    for i,(x,y) in enumerate(zip(inputs,expected),1):
                        z=subprocess.run([exe],input=x,capture_output=True,timeout=2)
                        if z.returncode==0 and z.stdout==y:
                            state['passed']+=1
                        elif len(state['errors'])<3:
                            state['errors'].append([i,z.returncode,x.decode()[:120],y.decode()[:80],z.stdout.decode(errors='replace')[:80]])
                except (RuntimeError,subprocess.TimeoutExpired) as exc:
                    state['errors'].append(str(exc)[:360])
                result['modes'][mode]=state
                if state['errors']:
                    print('failure',name,mode,state['errors'][0],flush=True)
            report['cases'][name]=result
            print(name,len(rows),*[r['passed'] for r in result['modes'].values()],flush=True)
    args.output.write_text(json.dumps(report,indent=2)+'\n')


if __name__=='__main__':
    main()
