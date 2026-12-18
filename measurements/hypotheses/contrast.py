"""Perturb the work distribution without changing either historical compiler."""
import argparse
import hashlib
import json
import os
import sys
import tempfile
from pathlib import Path

ROOT=Path(__file__).resolve().parents[2]
sys.path.insert(0,str(ROOT/'evaluation'))
from compare import check_build, reference_program
from run import measure

PROBES={
 'variants/lag_order':[[32768,350,g] for g in (1,7,8,32,79,16384)],
 'transfer40/outlier_map':[[16383,420,p] for p in (-1,0,8207)],
 'variants/match_dynamic':[[24573,220,w] for w in (1,3,5,6)],
 'transfer40/row_prefix':[[8192,400,w] for w in (1,3,5,6,7)],
 'contention/tokenizer':[[65535,55,k] for k in (2,4,6,8,10,12,14)],
}


def main():
    p=argparse.ArgumentParser()
    p.add_argument('output',type=Path)
    p.add_argument('peer',type=Path)
    p.add_argument('balanced',type=Path)
    p.add_argument('--rounds',type=int,default=8)
    p.add_argument('--core',type=int,default=3)
    args=p.parse_args()
    if args.output.exists():p.error('use a fresh filename')
    os.sched_setaffinity(0,{args.core})
    jars={'peer':args.peer,'pair1456c':args.balanced}
    out={'jars':{k:hashlib.sha256(j.read_bytes()).hexdigest() for k,j in jars.items()},
         'core':args.core,'rounds':args.rounds,'cases':{}}
    with tempfile.TemporaryDirectory() as tmp:
        w=Path(tmp)
        for name,rows in PROBES.items():
            src=ROOT/'evaluation'/(name+'.spl')
            if src.stem=='tokenizer':
                code=src.read_text().replace('int seed = 713;', 'int seed = 713; int cut=read();')
                code=code.replace('tokens[i] >= 10','tokens[i] >= cut').replace('tokens[i] < 10','tokens[i] < cut')
                src=w/'token_cuts.spl'
                src.write_text(code)
            data=[(' '.join(map(str,x))+'\n').encode() for x in rows]
            ref,answers,issues=reference_program(src,None,w,data)
            assert not issues
            builds={}
            for version,jar in jars.items():
                exe,b=check_build(src,jar,w,data,answers)
                assert not b['errors'], (name,version,b['errors'])
                builds[version]=(exe,b)
            for row,x,y in zip(rows,data,answers):
                rec={k:dict(meta) for k,(_,meta) in builds.items()}
                measure(ref,{exe:rec[k] for k,(exe,_) in builds.items()},x,y,args.rounds)
                tag=src.stem+'_'+str(row[-1])
                out['cases'][tag]=dict(source_sha256=hashlib.sha256(src.read_bytes()).hexdigest(),
                    inputs=[x.decode()],answers=[y.decode()],ubsan_failures=issues,builds=rec)
                print(tag,flush=True)
    args.output.write_text(json.dumps(out,indent=2)+'\n')


if __name__=='__main__':
    main()
