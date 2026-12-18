"""Confirm which IR edits actually change the x86 object built with the course flags."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
from compare import programs
from run import run


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('output', type=Path)
    p.add_argument('reports', nargs='+', type=Path)
    p.add_argument('--base', default='shape40')
    p.add_argument('--candidate', default='adaptive40')
    p.add_argument('--build', type=Path, default=Path('build'))
    args = p.parse_args()
    if args.output.exists():
        p.error('provide new output path')
    files = {src.stem: src for suite in ('all','team','general40','patterns','variants','transfer40','fresh40','flowtests','b04')
             for _,src,_,_,_ in programs(suite,Path('peer/bench'))}
    result = {}
    for path in args.reports:
        data = json.loads(path.read_bytes())
        jars = {k: args.build / (k+'.jar') for k in (args.base, args.candidate)}
        for k, jar in jars.items():
            assert sha(jar.read_bytes()) == data['jars'][k]
        for n,c in data['cases'].items():
            assert n not in result and sha(files[n].read_bytes()) == c['source_sha256']
            b = c['builds']
            if b[args.base]['ir_sha256'] == b[args.candidate]['ir_sha256']:
                result[n] = {'same_ir': True, 'same_object': True}
                continue
            row = {'same_ir': False}
            with tempfile.TemporaryDirectory() as work:
                obj = Path(work) / 'test.o'
                for k,jar in jars.items():
                    ir = run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],
                              'Main','--emit-ir',files[n]]).stdout
                    assert sha(ir) == b[k]['ir_sha256'], (n,k)
                    run(['clang-19','-Wno-override-module','-x','ir','-O0','-c','-o',obj,'-'],ir)
                    asm = run(['objdump','-dr',obj]).stdout.split(b'Disassembly of section',1)[-1]
                    row[k] = {'object':sha(obj.read_bytes()),'asm':sha(asm),'bytes':obj.stat().st_size}
            row['same_object'] = row[args.base]['object'] == row[args.candidate]['object']
            row['same_asm'] = row[args.base]['asm'] == row[args.candidate]['asm']
            if not row['same_object']:
                print(n, row[args.base]['bytes'], row[args.candidate]['bytes'], flush=True)
            result[n] = row
    args.output.write_text(json.dumps(result,indent=2)+'\n')


if __name__ == '__main__':
    main()
