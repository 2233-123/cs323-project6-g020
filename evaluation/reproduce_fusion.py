"""Reproduce a prefix-value mismatch and a use-before-definition under the SPL harness."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import tempfile
from run import HERE,run,compile_c,RUNTIME


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('output',type=Path)
    p.add_argument('jars',type=Path,nargs='+')
    args=p.parse_args()
    if args.output.exists():
        p.error("choose a fresh output")
    result={}
    with tempfile.TemporaryDirectory() as tmp:
        work=Path(tmp)
        for case,data in [('prefix',b'16\n'),('order',b'16 2 3\n')]:
            src=HERE/'fusion_review'/(case+'.spl')
            ref=compile_c(src,work,True)
            expected=run([ref],data).stdout
            builds={}
            for jar in args.jars:
                for option in (['default','SPL_NO_VEC'] if jar.stem=='fusion40' else ['default']):
                    if option!='default':
                        os.environ[option]='1'
                    proc=run(['java','-Xmx128m','-cp',str(jar)+':'+os.environ['ANTLR_JAR'],'Main','--emit-ir',src])
                    if option!='default':
                        del os.environ[option]
                    ir=proc.stdout
                    record={'jar':hashlib.sha256(jar.read_bytes()).hexdigest(),'log':proc.stderr.decode(),
                            'ir_sha256':hashlib.sha256(ir).hexdigest()}
                    try:
                        run(['opt-19','-passes=verify','-disable-output','-'],ir)
                    except RuntimeError as exc:
                        record.update(verified=False,error=str(exc))
                    else:
                        exe=work/(case+'.bin')
                        run(['clang-19','-O0','-x','ir','-','-x','c',RUNTIME,'-o',exe],ir)
                        actual=run([exe],data).stdout
                        record.update(verified=True,correct=expected==actual,actual=actual.decode())
                    builds[jar.stem+'_'+option]=record
                    print(case,jar.stem,option,record.get('actual',record.get('error')))
            result[case]=dict(input=data.decode(),expected=expected.decode(),builds=builds)
    args.output.write_text(json.dumps(result,indent=2)+'\n')


if __name__=='__main__':
    main()
