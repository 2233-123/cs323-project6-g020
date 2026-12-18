"""Differential checks for guarded selections, movable row bounds and invariant remainders."""
import argparse
import hashlib
import json
import os
import tempfile
from pathlib import Path
from run import compile_c, compile_spl, run, check


def cases():
    combine="""int combine(int a[24], int b[24], int out[24], int n, int m) {
        int i=0; int j=0; int k=0;
        while (k<n+m) {
            if (j>=m || (i<n && a[i] CMP b[j])) {
                out[k]=a[i]; i=i+1;
            } else {
                out[k]=b[j]; j=1+j;
            }
            k=k+1;
        }
        write(i); write(j); return k;
    }
    int main0(){
        int a[24]; int b[24]; int z[24]; int n=read(); int m=read();
        int bias=read(); int overlap=read(); int k=0;
        while(k<24){a[k]=k/3; b[k]=bias+k/2; z[k]=0; k=k+1;}
        if(overlap==1){write(combine(a,b,a,n,m));}
        else{write(combine(a,b,z,n,m));}
        k=0; while(k<n+m){write(z[k]); write(a[k]);k=k+1;}
        return 0;
    }"""
    sizes=(0,1,2,4,7,11,12)
    rows=[[n,m,d,a] for n in sizes for m in sizes for d in (-80,0,2,90) for a in (0,1)]
    for tag,cmp in [('left','<='),('right','<')]:
        yield tag,combine.replace('CMP',cmp),rows,'edge.'
    # Store a computed value instead, or skip two indices. Both must reject the merge shortcut.
    yield 'computed',combine.replace('CMP','<').replace('out[k]=a[i];','out[k]=a[i]+7;'),rows[::7],'!picked.'
    yield 'side_effect',combine.replace('CMP','<').replace('i<n &&','(i=i+0)<n &&'),rows[::7],'!picked.'
    end="""int scan(int a[24],int b[24],int k,int d){
        int i=0; int sum=0;
        while(i<a[k]){
            STEP
            sum=sum+b[i]; i=i+1;
        }
        write(i);return sum;
    }
    int main0(){
        int a[24];int b[24];int n=read();int k=read();int d=read();int alias=read();
        int i=0;while(i<24){a[i]=13-i;b[i]=i; i=i+1;}
        a[k]=n;
        if(alias==0){write(scan(a,b,k,d));}else{write(scan(a,a,k,d));}
        write(a[k]);return 0;
    }"""
    rows=[[n,k,d,alias] for n in (-3,0,1,3,8,11,23,24) for k in (0,3,13,23)
          for d in (0,1,2) for alias in (0,1)]
    yield 'row_read',end.replace('STEP',''),rows,'batch1.'
    yield 'row_write',end.replace('STEP','b[k]=b[k]-d;'),rows,None
    yield 'changed_bound',end.replace('STEP','a[k]=a[k]-d;'),rows,None
    yield 'called_bound',('int trim(int c[24], int k, int d){c[k]=c[k]-d;return 0;}\n'+
                          end.replace('STEP','trim(a,k,d);')),rows,None
    # One side can be exhausted at the start, with an otherwise invalid index on that side.
    edge="""int main0(){
        int x[1]; int y[1]; int z[1]; int which=read(); int bad=read();
        int i=0; int j=0;
        x[0]=13; y[0]=7;
        if(which==1){j=bad;} else {i=bad;}
        if(which==1 || (which==2 && x[i]<y[j])){
            z[0]=x[i]; i=i+1;
        }else{ z[0]=y[j]; j=j+1; }
        write(z[0]);write(i);write(j);return 0;
    }"""
    yield 'no_overread',edge,[[k,p] for k in (0,1) for p in (-2147483648,-5,-1,1,2,2147483647)],'edge.'
    loop="""int main0(){
        int t=read();int n=read();int i=0;int s=0;int j=0;
        while(i<n){
            int limit=t%13;
            j=0;
            while(j<limit && j<8){
                s=s+t/5+t%7;
                UPDATE
                j=j+1;
            }
            i=i+1;
        }
        write(i);write(j);write(t);write(s);return 0;
    }"""
    rows=[[v,n] for v in (-500,-7,-1,0,1,3,5,11,12,13,19,271,993) for n in (-1,0,1,2,9,31)]
    for label,step in [('fixed',''),('mutable','t=t+1;'),('shadow','int q=9; s=s+q%4;')]:
        yield label,loop.replace('UPDATE',step),rows,None
    # A loop-local numerator is declared anew on every entry.
    yield 'local',loop.replace('int limit=t%13;', 'int v=t+i; int limit=v%13;').replace('UPDATE',''),rows,None
    yield 'zero_trip',loop.replace('int limit=t%13;', 'int limit=t%13;').replace('UPDATE','s=s+77/n;'),rows,None


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('jar',type=Path)
    ap.add_argument('output',type=Path)
    ap.add_argument('--split-edges',action='store_true',
                    help="verify two direct exhaustion blocks in Stream40")
    args=ap.parse_args()
    if args.output.exists():
        ap.error('choose a new output')
    result={'jar':hashlib.sha256(args.jar.read_bytes()).hexdigest(),'cases':{}}
    with tempfile.TemporaryDirectory() as tmp:
        for name,code,rows,marker in cases():
            work=Path(tmp)/name
            work.mkdir()
            src=work/(name+'.spl')
            src.write_text(code)
            ref=compile_c(src,work,True)
            inputs=[(' '.join(map(str,r))+'\n').encode() for r in rows]
            answers=[run([ref],x).stdout for x in inputs]
            modes={}
            for mode in ('native','portable'):
                if mode=='native':
                    os.environ.pop('SPL_NO_AVX2',None)
                else:
                    os.environ['SPL_NO_AVX2']='1'
                exe,_,digest=compile_spl(src,args.jar,work)
                ir=(work/(exe.name+'.ll')).read_text()
                assert mode!='portable' or '+avx2' not in ir
                for x,y in zip(inputs,answers):
                    check(exe,x,y)
                if args.split_edges and marker=='edge.':
                    assert all(tag in ir for tag in ('left.','right.','both.')),name
                elif marker:
                    assert (marker.lstrip('!') in ir) != marker.startswith('!'),name
                modes[mode]=digest
            print(name,len(rows),flush=True)
            actual='left./right./both.' if args.split_edges and marker=='edge.' else marker
            result['cases'][name]=dict(rows=len(rows),modes=modes,marker=actual,
                                      source_sha256=hashlib.sha256(src.read_bytes()).hexdigest())
    args.output.write_text(json.dumps(result,indent=2)+'\n')


if __name__=='__main__':
    main()
