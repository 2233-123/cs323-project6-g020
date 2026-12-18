"""Regression tests for short-circuit guards, row tails, loop state and alias invalidation."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import tempfile
from run import compile_c, compile_spl, run, check


def cases():
    # Width can exceed capacity when the SPL body protects the access itself.
    for width in (2,3,5,7,8,9):
        source="""int main0(){
            int a[2][CAP]; int w=read(); int row=read(); int seed=read();
            int j=0;
            while(j<CAP){a[0][j]=(j*31+seed)%17; a[1][j]=j-2; j=j+1;}
            int best=99; int pos=0-1; int skipped=0;
            j=0;
            while(j<w){
                if(j<CAP){
                    int v=a[row][j];
                    if(v<best){best=v; pos=j;}
                }else{skipped=skipped+1;}
                j=1+j;
            }
            write(pos); write(best); write(j); write(skipped);
            return 0;
        }""".replace('CAP',str(width))
        rows = [[w,r,s] for w in range(-1,width+5) for r in (0,1) for s in (-23,0,37)]
        yield 'partial'+str(width),source,rows,'stop.' if width<=8 else None

    # Never touch data[n] if the middle guard fails. Track each actual test.
    for size in (1,3,4,7,8,9):
        code="""int main0(){
            int n=read(); int cut=read(); int data[CAP]; int i=0;
            while(i<n){data[i]=i; i=i+1;}
            int tests=0; int sum=0; i=0;
            while(i<CAP && (tests=tests+1)<=n && data[i]<cut){
                sum=sum+data[i]; i=1+i;
            }
            write(i); write(tests); write(sum);
            return 0;
        }""".replace('CAP',str(size))
        rows=[[n,cut] for n in range(size+1) for cut in range(-1,size+2)]
        yield 'stop'+str(size),code,rows,'stop.' if size<=8 else None

    reverse="""int main0(){
        int a[8]; int pos=read(); int cut=read(); int i=0;
        while(i<8){a[i]=7-i; i=i+1;}
        int k=8; int x=0;
        while(k>0 && k>pos && a[k-1]<cut){ x=x+a[k-1]; k=k-1; }
        write(x); write(k); return 0;
    }"""
    yield 'reverse',reverse,[[p,t] for p in range(-1,10) for t in range(-1,10)],'stop.'
    changed="""int main0(){
        int end=read(); int k=0; int s=0;
        while(k<8 && k<end){
            if(k==1){ k=k+1; }
            s=s*5+k; k=k+1;
        }
        write(k); write(s); return 0;
    }"""
    yield 'two_updates',changed,[[n] for n in range(-1,13)],None
    outer="""int main0(){
        int n=read(); int mark=read(); int i=0; int sum=0; int checks=0;
        while(i<n){
            int j=0;
            while(j<i && (checks=checks+1)!=mark){
                if(j==3){n=n-1;}
                j=j+1;
            }
            i=i+1; sum=sum+j;
        }
        write(n);write(i);write(checks);write(sum);return 0;
    }"""
    yield 'outer',outer,[[n,m] for n in range(-1,15) for m in (-1,0,1,3,6,19,47)],'repeat.'
    alias="""int g[12]; int h[12];
    int change(int a[12],int b[12],int i,int j){
        int s=g[i]+a[i]+b[j];
        a[j]=s+7;
        h[i]=s+5;
        s=s+g[i]+a[i]+b[i];
        b[i]=s+1;
        return s+a[i]+g[i]+h[i]+a[j];
    }
    int main0(){
        int i=read(); int j=read(); int k=0;
        while(k<12){g[k]=k+11;h[k]=30-k;k=k+1;}
        write(change(g,g,i,j)); write(change(g,h,i,j));
        write(change(h,g,i,j)); write(change(h,h,i,j));
        write(g[i]); write(g[j]); write(h[i]); write(h[j]); return 0;
    }"""
    yield 'global_alias',alias,[[i,j] for i in range(12) for j in range(12)],None
    members="""struct Item { int x; int y; };
    int main0(){
        struct Item a[8]; struct Item q;
        int i=read(); int j=read(); int k=0;
        while(k<8){a[k].x=k; a[k].y=13-k; k=k+1;}
        int s=a[i].x; q=a[j]; q.x=39; a[j]=q;
        write(a[i].x); write(s); a[i].y=42; q=a[j];
        write(q.x);write(q.y);return 0;
    }"""
    yield 'record', members, [[i,j] for i in range(8) for j in range(8)],None
    short="""int main0(){
        int a[32]; int n=read(); int d=read(); int i=0;
        while(i<n){a[i]=i*31-d; i=i+1;}
        int sum=9; i=0;
        while(i<n){sum=sum+a[i]*a[i];i=i+1;}
        write(sum);write(i);return 0;
    }"""
    yield 'small_reduce',short,[[n,d] for n in range(33) for d in (-5,0,100)],None


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('jar',type=Path)
    p.add_argument('output',type=Path)
    args=p.parse_args()
    if args.output.exists():
        p.error("choose new output")
    result={'jar':hashlib.sha256(args.jar.read_bytes()).hexdigest(),'cases':{}}
    with tempfile.TemporaryDirectory() as folder:
        work=Path(folder)
        for name,code,rows,mark in cases():
            src=work/(name+'.spl')
            src.write_text(code)
            ref=compile_c(src,work,True)
            inputs=[(' '.join(map(str,x))+'\n').encode() for x in rows]
            expected=[run([ref],x).stdout for x in inputs]
            modes={}
            for mode in ('native','portable'):
                if mode=='native':
                    os.environ.pop('SPL_NO_AVX2',None)
                else:
                    os.environ['SPL_NO_AVX2']='1'
                exe,_,digest=compile_spl(src,args.jar,work)
                ir=(work/(exe.name+'.ll')).read_text()
                assert mode=='native' or '+avx2' not in ir
                for x,y in zip(inputs,expected):
                    check(exe,x,y)
                if mark:
                    assert mark in ir,name
                modes[mode]=digest
            result['cases'][name]=dict(rows=len(rows),modes=modes,mark=mark)
            print(name,len(rows),flush=True)
    args.output.write_text(json.dumps(result,indent=2)+'\n')


if __name__=='__main__':
    main()
