"""Static x86 counts and Zen 4 model of a straight-line enqueue path. No timing claims."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
from run import HERE,run


def inspect(src,jar,begin,end):
    ir=run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],'Main','--emit-ir',src]).stdout
    asm=run(['clang-19','-Wno-override-module','-O0','-S','-x','ir','-','-o','-'],ir).stdout.decode()
    region=asm.split('# %'+begin+'\n')[1].split('# %'+end+'\n')[0]
    instructions=[s.split('#')[0].strip() for s in region.splitlines() if s.startswith('\t')]
    instructions=[s for s in instructions if s and not s.startswith('.')]
    branches=[s for s in instructions if s.startswith('j') and not s.startswith('jmp')]
    row=dict(ir_sha256=hashlib.sha256(ir).hexdigest(),instructions=len(instructions),
             conditional_jumps=len(branches),stack_references=sum('(%rsp)' in s for s in instructions),
             moves=sum(s.startswith('cmov') for s in instructions),code=instructions)
    if src.stem=='bfs':
        assert not branches
        code='.text\n'+'\n'.join(instructions)+'\n'
        mca=run(['llvm-mca-19','-mcpu=znver4','-iterations=100','-summary-view','-'],code.encode())
        row['model']=mca.stdout.decode().split('Instruction Info:')[0].strip()
        row['block_rthroughput']=float(re.search(r'Block RThroughput:\s*([\d.]+)',row['model']).group(1))
    print(src.stem,jar.stem,{k:v for k,v in row.items() if isinstance(v,(float,int))})
    return row


if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('output',type=Path)
    args=ap.parse_args()
    if args.output.exists():
        ap.error('choose a fresh output')
    result={}
    for path,start,stop in [('macro/bfs.spl','if.then.15','if.end.16'),
                            ('frontier/scatter_bins.spl','while.body.7','while.end.8')]:
        src=HERE/path
        result[src.stem]={k:inspect(src,Path('build')/(k+'.jar'),start,stop) for k in ('aligned40','flow40')}
    args.output.write_text(json.dumps(result,indent=2)+'\n')
