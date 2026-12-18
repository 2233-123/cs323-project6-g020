"""Count instructions in matching regions of two x86 builds, model one nonempty sparse row step."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
from run import HERE, run

# The labels describe the archived sources compiled with Clang 19 at -O0.
BLOCKS = {
    'merge_sort.spl': [('batch2.2','done.3'),('batch2.2','done.3')],
    'reserve/segment_filter.spl': [('repeat.7','exit.8'),('repeat.7','exit.8')],
    'holdout/sparse.spl': [('while.cond.13','while.end.15'),('batch1.13','done.14')],
    'b04/merge_tails.spl': [('repeat.11','exit.12'),('repeat.11','exit.12')]
}


def region(src, jar, labels):
    ir=run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],'Main','--emit-ir',src]).stdout
    full=run(['clang-19','-Wno-override-module','-O0','-S','-x','ir','-','-o','-'],ir).stdout.decode()
    start,stop=['# %'+s+'\n' for s in labels]
    assert start in full and stop in full.split(start)[1]
    part=full.split(start)[1].split(stop)[0]
    code=[line.split('#')[0].strip() for line in part.splitlines() if line.startswith('\t')]
    code=[s for s in code if s and not s.startswith('.')]
    row=dict(ir_sha256=hashlib.sha256(ir).hexdigest(),instructions=len(code),labels=labels,asm=code,
             stack_references=sum('(%rsp)' in s for s in code),
             cond_jumps=sum(s.startswith('j') and not s.startswith('jmp') for s in code),
             cmov=sum(s.startswith('cmov') for s in code))
    if src.stem=='sparse':
        # Nonempty steady state. Exclude the branch instructions on both sides. Do not simulate a cache.
        seq=[s for s in code if not s.startswith('j')]
        snippet=('.text\n'+'\n'.join(seq)+'\n').encode()
        mca=run(['llvm-mca-19','-mcpu=znver4','-iterations=100','-summary-view','-'],snippet)
        row['model']=mca.stdout.decode().split('Instruction Info:')[0].strip()
        row['block_rthroughput']=float(re.search(r'Block RThroughput:\s*([\d.]+)',row['model']).group(1))
    print(src.stem,jar.stem,{k:v for k,v in row.items() if isinstance(v,(int,float))})
    return row


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--stream',action='store_true',help='measure the split exhaustion blocks')
    p.add_argument('output',type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error('choose a new output')
    result={}
    for name,labels in BLOCKS.items():
        result[Path(name).stem]={k:region(HERE/name,Path('build')/(k+'.jar'),pair)
            for k,pair in zip(('guard40','stream40' if args.stream else 'branch40'),labels)}
    args.output.write_text(json.dumps(result,indent=2)+'\n')
