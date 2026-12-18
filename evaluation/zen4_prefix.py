"""Inspect the full-row basic block with the LLVM 19 Zen 4 scheduling model."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
from run import HERE, run


def inspect(jar, src):
    ir = run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],
              'Main','--emit-ir',src]).stdout
    asm = run(['clang-19','-Wno-override-module','-S','-O0','-x','ir','-','-o','-'],ir).stdout.decode()
    # Include spills, address calculation and all comparisons. Drop the unconditional jump.
    bb = re.findall(r'# %fullrow\.\d+\n(.*?)(?=^\s*\.LBB|^# %bb)',asm,re.S|re.M)
    assert len(bb)==1, src
    code = [s.split('#')[0].strip() for s in bb[0].splitlines()]
    code = [s for s in code if s and not s.startswith(('.', 'jmp'))]
    assert any('bsfl' in s or 'tzcnt' in s for s in code)
    sample = ('.text\n'+'\n'.join(code)+'\n').encode()
    mca = run(['llvm-mca-19','-mcpu=znver4','-iterations=100','-summary-view','-'],sample)
    fields = mca.stdout.decode().split('Instruction Info:')[0]
    throughput = float(re.search(r'Block RThroughput:\s*([\d.]+)',fields).group(1))
    print(src.stem,jar.stem,len(code),throughput,flush=True)
    return dict(jar_sha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
                ir_sha256=hashlib.sha256(ir).hexdigest(),asm=code,model=fields.strip(),
                warnings=mca.stderr.decode(),block_rthroughput=throughput)


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error("choose new output")
    result = {}
    for group,name in [('fresh40','catalog_compare'),('variants','match_dynamic'),('transfer40','row_prefix')]:
        src = HERE/group/(name+'.spl')
        result[name] = {v:inspect(Path('build')/(v+'.jar'),src) for v in ('adaptive40','aligned40')}
    args.output.write_text(json.dumps(result,indent=2)+'\n')
