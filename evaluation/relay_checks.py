"""Check Relay40's range proofs, merged reductions, dynamic step and guarded local updates."""
import argparse
import hashlib
import json
import os
import tempfile
from pathlib import Path
from run import compile_c,compile_spl,run,check

SIZES=[0,1,2,7,8,9,15,16,17,31,32,33,63,64,65,127,256,511,512,513,777,1023,1024]
GAPS=[1,7,8,9,15,16,17,31,32,33,64]


def tests():
    # The array is always assigned a remainder. Use nonliteral signs and two traversal directions.
    code="""int main0(){
        int data[1024]; int n=read(); int gap=read(); int seed=read(); int i=0;
        while (i<n) { data[i]=(seed-i*37)%113; i=i+1; }
        BODY
        write(i); i=0; while(i<n){write(data[i]); i=i+1;} return 0;
    }"""
    rows=[[n,d,s] for n in SIZES for d in GAPS for s in (-483,289)]
    for name,loop in [
        ('proven','i=gap;while(i<n){data[i]=(data[i]+data[i-gap])%113;i=i+1;}'),
        ('reverse','i=n-gap-1;while(i>=0){int v=data[i+gap]-data[i];data[i]=v%113;i=i-1;}')]:
        yield name,code.replace('BODY',loop),rows,'!reduced.'
    # Each of the following must retain the general test, including aliasing through parameters.
    template="""EXTRA
    int main0(){
        int a[1024]; int n=read(); int bad=read(); int at=read(); int i=0;
        while(i<n){a[i]=i%7;i=i+1;}
        CHANGE
        i=0; while(i<n){a[i]=a[i]%29;i=i+1;}
        i=0;while(i<n){write(a[i]);i=i+1;} return 0;
    }"""
    inputs=[[n,x,k] for n in (8,31,32,33,64,511,512,513,1024)
            for x in (-2147483648,-59,58,2147483647) for k in (0,7,n-1)]
    for name,extra,change in [
        ('mutator','int set(int q[1024],int k,int x){q[k]=x;return 0;}','set(a,at,bad);'),
        ('parens','','(a[at])=bad;'),
        ('unknown','','a[at]=bad;'),
        ('shadow','','if(at>=0){int a[4];a[0]=bad; write(a[0]);} a[at]=bad;'),
        ('larger','','a[at]=bad%100003;')]:
        yield name,template.replace('EXTRA',extra).replace('CHANGE',change),inputs,'reduced.'
    # Large positive inputs exercise unsigned pair sums, the overflow fallback, and a nonzero start.
    # Original scalar adds are safe because the modulus is 2 and large inputs are even.
    select="""int main0(){
        int n=read(); int start=read(); int val=read(); int s=read(); int a[1024]; int i=0;
        while(i<n){a[i]=val;i=i+1;}
        i=start;while(i<n){int x=a[i];if(1<=x){s=(s+x)%2;}i=i+1;}
        write(s);write(i);return 0;
    }"""
    yield 'pairs',select,[[n,k,x,s] for n in SIZES for k in (0,2,7)
                          for x in (-2147483648,-1,0,2,1073741824,2147483646) for s in (0,1)],'<8 x i64>'
    step="""int main0(){
        int i=read(); int n=read(); int d=read(); int count=0;
        while(i<=n){count=count+1;i=i+d;}
        write(count);write(i);return 0;
    }"""
    rows=[[b,b+k*d,d] for b in (-2147483648,-17,0,2147483000) for d in (1,2,3,7,19)
          for k in (0,1,5,6,7,8,14,15,16,22)]
    rows+=[[1,0,d] for d in (-2147483648,-1,0,2147483647)]+[[0,0,2147483647],[-2147483648,-1,2147483647]]
    yield 'step',step,rows,'batch1.'
    yield 'step_shadow',step.replace('count=count+1;', 'int d=3;count=count+1;'),[[0,n,d] for d in (0,1,7,9) for n in SIZES],None
    yield 'step_moving',step.replace('count=count+1;', 'd=d+1;count=count+1;'),[[0,n,d] for d in (1,2,17) for n in SIZES],None
    heap="""int main0(){
        int a[32]; int n=read(); int i=read(); int j=0;
        while(j<n){a[j]=(j*43)%17;j=j+1;}
        if(i+1<n && a[i+1]>a[i]){i=i+1;}
        write(i);return 0;
    }"""
    yield 'child',heap,[[n,j] for n in range(33) for j in (0,max(n-1,0),n,n+1)],None
    # A large scalar without an established range must never enter the one-correction fast path.
    scalar="""int main0(){
        int v=read();int x=read();int k=read();
        if(k>0){v=x;}
        int y=v%1073741824;
        write(y);return 0;
    }"""
    yield 'int_min',scalar,[[v,x,k] for v in (-2147483648,-1073741824,0,2147483647)
                          for x in (-2147483648,0,2147483647) for k in (0,1)],None


def main():
    p=argparse.ArgumentParser()
    p.add_argument("jar",type=Path)
    p.add_argument("output",type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error("use a fresh path")
    d=dict(jar=hashlib.sha256(args.jar.read_bytes()).hexdigest(),cases={})
    with tempfile.TemporaryDirectory() as tmp:
        for name,code,rows,marker in tests():
            work=Path(tmp)/name
            work.mkdir()
            src=work/(name+'.spl')
            src.write_text(code)
            c=compile_c(src,work,True)
            data=[(' '.join(map(str,r))+'\n').encode() for r in rows]
            answers=[run([c],x).stdout for x in data]
            modes={}
            for mode in ('native','portable'):
                if mode=='native':
                    os.environ.pop('SPL_NO_AVX2',None)
                else:
                    os.environ['SPL_NO_AVX2']='1'
                exe,_,digest=compile_spl(src,args.jar,work)
                ir=(work/(exe.name+'.ll')).read_text()
                assert mode!='portable' or '+avx2' not in ir
                for x,y in zip(data,answers):
                    check(exe,x,y)
                if marker:
                    assert (marker.lstrip('!') in ir) != marker.startswith('!'), (name,mode,marker)
                modes[mode]=digest
            d['cases'][name]=dict(rows=len(rows),marker=marker,modes=modes)
            print(name,len(rows),flush=True)
    args.output.write_text(json.dumps(d,indent=2)+'\n')


if __name__=='__main__':
    main()
