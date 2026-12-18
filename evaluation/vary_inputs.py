"""Run the same binaries with several legal inputs. Every measurement gets a checked C twin."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import tempfile
from compare import programs, reference_program, check_build
from run import measure

PROBES = {
    'tiny_dot': [[k,8000000] for k in (1,3,4,5,7,8,12,15,16)],
    'sparse': [[n,r] for n,r in [(512,4500),(8192,400),(65535,56)]],
    'partial_picks': [[n,r] for n,r in [(127,18000),(16379,160)]],
    'clipped_counts': [[n,r] for n,r in [(127,20000),(8191,400)]],
    'bfs': [[n,r] for n,r in [(1021,3200),(8191,400),(65521,55)]],
    'small_sort': [[n,r] for n,r in [(1021,2600),(32768,85)]],
    'shift_match': [[n,r] for n,r in [(8192,700),(65535,100)]],
    'open_table': [[n,r] for n,r in [(4001,1200),(65531,70)]],
    'scatter_bins': [[n,r] for n,r in [(1024,3200),(32760,100)]],
}


def main(probes=PROBES):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    ap.add_argument('jars',nargs='+',type=Path)
    ap.add_argument('--only',nargs='+',choices=probes,default=list(probes))
    ap.add_argument('--rounds',type=int,default=8)
    ap.add_argument('--core',type=int,default=3)
    args = ap.parse_args()
    if args.output.exists() or len(set(j.stem for j in args.jars))!=len(args.jars) or args.rounds<2:
        ap.error("provide a fresh output, unique jars and at least two rounds")
    report = dict(jars={j.stem:hashlib.sha256(j.read_bytes()).hexdigest() for j in args.jars},
                  rounds=args.rounds,core=args.core,cases={})
    os.sched_setaffinity(0,{args.core})
    sources = {s.stem:s for group in ('all','transfer40','fresh40','b04') for _,s,*_ in programs(group,None)}
    for name in args.only:
        src=sources[name]
        data=[(" ".join(map(str,row))+"\n").encode() for row in probes[name]]
        with tempfile.TemporaryDirectory() as tmp:
            work=Path(tmp)
            ref,expected,issues=reference_program(src,None,work,data)
            assert not issues,(name,issues)
            exes, hashes = {}, {}
            for j in args.jars:
                exe, b = check_build(src,j,work,data,expected)
                assert not b['errors'], (name,b)
                hashes[j.stem]=b['ir_sha256']
                exes.setdefault(b['ir_sha256'],exe)
            for row,x,y in zip(probes[name],data,expected):
                key=name+'_'+'_'.join(map(str,row))
                builds={exe:{} for exe in exes.values()}
                measure(ref,builds,x,y,args.rounds)
                report['cases'][key]=dict(program=name,source_sha256=hashlib.sha256(src.read_bytes()).hexdigest(),
                    inputs=[x.decode()],answers=[y.decode()],builds={
                    k:dict(**builds[exes[h]],ir_sha256=h,errors=[]) for k,h in hashes.items()})
                print(key,flush=True)
    args.output.write_text(json.dumps(report,indent=2)+"\n")


if __name__=='__main__':
    main()
