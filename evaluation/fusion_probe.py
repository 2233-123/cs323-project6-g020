"""Disable one existing compiler option per run and check outputs before timing."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile
import time
from compare import programs, reference_program, check_build
from run import measure

CASES = {
    'signal_flipped':('VEC','UNROLL'),
    'lag_base':('VEC','IVSR'),
    'energy_test':('VEC','UNROLL'),
    'match_base':('VEC','ROTATE'),
    'match_dynamic':('ROTATE','VEC'),
    'coin_change':('VEC','IVSR'),
    'merge_sort':('ROTATE','IVSR'),
    'segment_filter':('ROTATE','IVSR'),
    'shift_match':('ROTATE','IVSR'),
    'sparse':('ROTATE','IVSR'),
    'bfs':('ROTATE','IVSR'),
    'small_sort':('ROTATE','UNROLL'),
    'parity_scan':('VEC','UNROLL'),
    'signed_dot':('VEC','IVSR')
}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('jar',type=Path)
    p.add_argument('output',type=Path)
    p.add_argument('--wait-for',type=Path)
    p.add_argument('--rounds',type=int,default=8)
    p.add_argument('--core',type=int,default=3)
    args=p.parse_args()
    if args.output.exists():
        p.error("use new output")
    sources={s.stem:(s,inputs) for g in ('all','variants','general40','patterns')
             for _,s,_,inputs,_ in programs(g,None)}
    assert CASES.keys()<=sources.keys(),CASES.keys()-sources.keys()
    data=dict(jar=hashlib.sha256(args.jar.read_bytes()).hexdigest(),core=args.core,rounds=args.rounds,cases={})
    batches=[]
    with tempfile.TemporaryDirectory() as tmp:
        base=Path(tmp)
        for name,flags in CASES.items():
            work=base/name
            work.mkdir()
            src,inputs=sources[name]
            c,answers,issues=reference_program(src,None,work,inputs)
            assert not issues
            record=dict(inputs=[s.decode() for s in inputs],answers=[s.decode() for s in answers],
                        source_sha256=hashlib.sha256(src.read_bytes()).hexdigest(),builds={})
            by_ir={}
            for flag in ('full',*flags):
                key='full' if flag=='full' else 'SPL_NO_'+flag
                jar=work/(key+'.jar')
                shutil.copyfile(args.jar,jar)
                if flag!='full':
                    os.environ[key]='1'
                try:
                    exe,b=check_build(src,jar,work,inputs,answers)
                finally:
                    if flag!='full':
                        del os.environ[key]
                if b['errors']:
                    print('failure',name,flag,b['errors'][:1])
                record['builds'][key]=b
                by_ir.setdefault(b['ir_sha256'],(exe,b))
            data['cases'][name]=record
            if not any(v['errors'] for v in record['builds'].values()):
                batches.append((name,c,by_ir,inputs[-1],answers[-1]))
            print("verified",name,len(by_ir),flush=True)
        if args.wait_for:
            for _ in range(600):
                if args.wait_for.is_file() and args.wait_for.stat().st_size:
                    break
                time.sleep(1)
            else:
                raise TimeoutError(args.wait_for)
        os.sched_setaffinity(0,{args.core})
        for name,c,by_ir,x,y in batches:
            measure(c,dict(by_ir.values()),x,y,args.rounds)
            for b in data['cases'][name]['builds'].values():
                measured=by_ir[b['ir_sha256']][1]
                for field in ('speedup','cpu_us_c_spl','cv_percent_c_spl'):
                    b[field]=measured[field]
    args.output.write_text(json.dumps(data,indent=2)+'\n')


if __name__=='__main__':
    main()
