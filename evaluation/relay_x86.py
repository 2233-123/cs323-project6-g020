"""Matched loop blocks at -O0 and Zen 4 throughput estimates for the common straight-line paths."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
from run import HERE, run

# The labels describe the archived sources compiled with Clang 19 at -O0.
BLOCKS = {
    'variants/signal_flipped.spl': [('batch32.9','done.10',32),('batch32.9','done.10',32)],
    'challenge/coin_change.spl': [('batch8.9','done.10',8),('batch32.9','done.10',32)],
    'reserve/window_product.spl': [('while.body.8','while.end.9',1),('while.body.8','while.end.9',1)],
    'macro/sieve.spl': [('while.cond.5','while.end.7',1),('batch1.5','done.6',8)],
    'challenge/heap_sort.spl': [('while.body.1','if.then.6',1),('while.body.1','if.then.5',1)],
    'transfer/distance_field.spl': [('batch2.13','done.14',2),('batch8.13','done.14',8)]
}


def region(src, jar, labels):
    ir=run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],'Main','--emit-ir',src]).stdout
    full=run(['clang-19','-Wno-override-module','-O0','-S','-x','ir','-','-o','-'],ir).stdout.decode()
    start,stop=['# %'+s+'\n' for s in labels[:2]]
    assert start in full and stop in full.split(start)[1]
    part=full.split(start)[1].split(stop)[0]
    code=[line.split('#')[0].strip() for line in part.splitlines() if line.startswith('\t')]
    code=[s for s in code if s and not s.startswith('.')]
    row=dict(ir_sha256=hashlib.sha256(ir).hexdigest(),instructions=len(code),labels=labels,asm=code,
             stack_references=sum('(%rsp)' in s for s in code),
             cond_jumps=sum(s.startswith('j') and not s.startswith('jmp') for s in code),
             cmov=sum(s.startswith('cmov') for s in code))
    row['items']=labels[2]
    if src.stem not in ('heap_sort','distance_field'):
        # Both paths process the specified number of elements, no outlier, no tail, branches removed.
        seq=[s for s in code if not s.startswith('j')]
        snippet=('.text\n'+'\n'.join(seq)+'\n').encode()
        mca=run(['llvm-mca-19','-mcpu=znver4','-iterations=100','-summary-view','-'],snippet)
        row['model']=mca.stdout.decode().split('Instruction Info:')[0].strip()
        row['block_rthroughput']=float(re.search(r'Block RThroughput:\s*([\d.]+)',row['model']).group(1))
        row['cycles_per_item']=row['block_rthroughput']/labels[2]
    print(src.stem,jar.stem,{k:v for k,v in row.items() if isinstance(v,(int,float))})
    return row


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error('choose a new output')
    result={}
    for name,labels in BLOCKS.items():
        result[Path(name).stem]={k:region(HERE/name,Path('build')/(k+'.jar'),pair)
            for k,pair in zip(('stream40','relay40'),labels)}
    args.output.write_text(json.dumps(result,indent=2)+'\n')
