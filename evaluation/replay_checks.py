"""Rebuild historical boundary programs using only the data checked into this repo."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
from run import HERE, run, check, compile_c, compile_spl

DATA = HERE.parent / 'measurements'


def historical():
    reference = json.loads((DATA / "adaptive-prior.json").read_bytes())["cases"]
    for group, name in [('extra','pair1456c-extra'), ('prior','pair1456c-edges'),
                        ('signed','pair-boundaries'), ('special','aim40-target-edges'),
                        ('form','adaptive-905')]:
        d = json.loads((DATA / (name+'.json')).read_bytes())
        for n,case in d.get('cases',d).items():
            if case.get("source"):
                tag = group+'_'+n
                if group != 'form':
                    assert hashlib.sha256(case['source'].encode()).hexdigest() == reference[tag]['sha']
                yield tag,case['source'],case['inputs']
    limits = [-2147483648,-1073741825,-1025,-1024,-9,-8,-1,0,1,7,8,9,1023,1024,1025,2147483647]
    yield 'basic_edges',(HERE/'edges.spl').read_text(),[
        [x,n,f] for x in limits for n,f in [(0,-1),(1,1),(2,1),(3,0),(12,0)]]
    yield 'basic_global',(HERE/'global_record.spl').read_text(),[[x] for x in (0,1,2,3,4,7,8,11,16,65)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('jar',type=Path)
    parser.add_argument('output',type=Path)
    args = parser.parse_args()
    if args.output.exists():
        parser.error('choose a new output file')
    out = {'jar':hashlib.sha256(args.jar.read_bytes()).hexdigest(), 'cases':{}}
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        for name,source,rows in historical():
            f = work/(name+'.spl')
            f.write_text(source)
            c = compile_c(f,work,True)
            data = [(r if isinstance(r,str) else ' '.join(map(str,r))+'\n').encode() for r in rows]
            expected = [run([c],d).stdout for d in data]
            modes = {}
            for mode in ('native','portable'):
                if mode == 'portable':
                    os.environ['SPL_NO_AVX2']='1'
                else:
                    os.environ.pop('SPL_NO_AVX2',None)
                exe,_,digest = compile_spl(f,args.jar,work)
                if mode == 'portable':
                    assert '+avx2' not in (work/(exe.name+'.ll')).read_text()
                for x,y in zip(data,expected):
                    check(exe,x,y)
                modes[mode] = digest
            out['cases'][name] = {'rows':len(rows),'sha':hashlib.sha256(f.read_bytes()).hexdigest(),'modes':modes}
            print(name,len(rows),flush=True)
    assert sum(q['rows'] for q in out['cases'].values()) == 6256
    args.output.write_text(json.dumps(out,indent=2)+'\n')


if __name__ == '__main__':
    main()
