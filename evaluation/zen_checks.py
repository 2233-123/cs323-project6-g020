"""Compare the streaming and short prefix paths with sanitized C under both AVX modes."""
from pathlib import Path
import argparse
import hashlib
import itertools
import json
import os
import tempfile

from run import check, compile_c, compile_spl, run


LENGTHS = [0,1,3,7,8,9,15,16,17,23,24,30,31,32,33,34,47,62,63,64,65,66,95,96,97,
           126,127,128,129,130,255,256,257,511,512,513,1023,1024]


def prefixes():
    code = """int main0() {
        int a[3][CAP]; int b[3][CAP]; int mark=read(); int offset=read();
        int k=0; int row=1;
        while(k<CAP) {
            a[row][k]=k+offset;
            b[row-1][k]=k+offset;
            if(k==mark){b[row-1][k]=0-k-333;}
            k=k+1;
        }
        k=0;
        while(k<SIZE && a[row][k]==b[row-1][k]) { k=k+1; }
        write(k);
        return 0;
    }"""
    for size in range(1,11):
        yield f"prefix{size}", code.replace("CAP",str(size)).replace("SIZE",str(size)), [
            [m,off] for m in range(-1,size+1) for off in (-10,0,41)
        ], "cttz" if 2<=size<=8 else "plain"
    # A shorter row is legal if the original loop always stops at the mismatch.
    capped=code.replace("CAP","3").replace("SIZE","8")
    yield "short_row",capped,[[m,0] for m in range(3)],"plain"
    source=code.replace("CAP","8").replace("SIZE","8")
    yield "not_zero",source.replace("k=0;\n        while(k<8 &&","k=2;\n        while(k<8 &&"),[[m,7] for m in range(9)],"plain"
    yield "side_effect",source.replace("{ k=k+1; }","{ write(k); k=k+1; }"),[[m,2] for m in range(9)],"plain"
    yield "moving_row",source.replace("a[row][k]==","a[1+k-k][k]=="),[[m,0] for m in range(9)],"plain"
    # Elements after the mismatch need not be initialized.
    yield "early", source.replace("while(k<8)","while(k<=mark)"),[[m,9] for m in range(8)],"cttz"


def streams():
    tmpl = """int main0() {
        int a[1024]; int b[1024]; int n=read(); int s=read(); int spot=read();
        int i=0;
        while(i<1024){a[i]=(i*43+23)%19-9; b[i]=i%7-3; i=i+1;}
        if(spot>=0 && spot<1024){a[spot]=10001;b[spot]=7;}
        i=0;
        BODY
        write(s); write(i);
        i=0;
        while(i<n){write(a[i]);i=i+1;}
        return 0;
    }"""
    for tag,loop in {
        "signed":"while(i<n){s=(s+a[i]*b[i])%97;i=i+1;}",
        "positive":"while(i<n){if(a[i]>0){s=(s+a[i])%97;}i=i+1;}",
        "min":"while(i<n){if(a[i]<s){s=a[i];}i=i+1;}",
        "pair":"while(i+1<n){int v=a[i]+s-s;int w=a[i+1];if(v>w){w=v;}if(w>s){s=w;}i=i+2;}",
        "pair_free":"while(i+1<n){int v=a[i];int w=a[i+1];if(v>w){w=v;}if(w>s){s=w;}i=i+2;}",
        "reverse":"i=n-1;while(i>=0){a[i]=a[i]+b[i]*2;i=i-1;}",
        "stride":"while(i<n/2){a[i]=b[2*i];i=i+1;}",
        "select":"while(i<n){if(a[i]>0){a[i]=0-a[i];}else{a[i]=a[i];}i=i+1;}",
        "overlap":"i=n-17;while(i>=0){a[i]=a[i+16]+3;i=i-1;}",
    }.items():
        rows=[[n,s,-1] for n in LENGTHS for s in (-9,0,17)]
        rows += [[n,13,p] for n in (257,513,1023)
                 for p in (0,7,8,15,16,30,31,32,33,62,63,64,95,96,127,128,n-2,n-1)]
        if tag in ("signed","positive"):
            rows += [[n,s,-1] for n in LENGTHS for s in (97,-97,200)]
        marker="plain" if tag=="pair" else ("8" if tag=="overlap" else "32")
        if tag=="stride":
            loop="int end=n/2;while(i<end){a[i]=b[2*i];i=i+1;}"
        yield tag,tmpl.replace("BODY",loop),rows,marker
    guard="""int main0(){
        int hi=read(); int lo=read(); int i=0; int t=0;
        while(i<hi){t=t+i;i=i+1;}
        write(i);write(t); i=100;
        while(i>=lo){t=t-i;i=i-1;}
        write(i);write(t);return 0;
    }"""
    yield "limits",guard,list(itertools.product([-2147483648,-2147483647,-1,0,1,31,32,33],[2147483647,2147483646,101,100,99,69,68,67])),"any"


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("jar",type=Path)
    p.add_argument("output",type=Path)
    args=p.parse_args()
    out={"jar":hashlib.sha256(args.jar.read_bytes()).hexdigest(),"cases":{}}
    with tempfile.TemporaryDirectory() as tmp:
        work=Path(tmp)
        for name,code,rows,marker in itertools.chain(prefixes(),streams()):
            src=work/(name+".spl")
            src.write_text(code)
            ref=compile_c(src,work,True)
            data=[(" ".join(map(str,x))+"\n").encode() for x in rows]
            expected=[run([ref],x).stdout for x in data]
            modes={}
            for mode in ("native","portable"):
                if mode=="native":os.environ.pop("SPL_NO_AVX2",None)
                else:os.environ["SPL_NO_AVX2"]="1"
                exe,_,digest=compile_spl(src,args.jar,work)
                ir=(work/(exe.name+".ll")).read_text()
                if mode=="portable":assert "+avx2" not in ir
                if marker=="cttz":assert "call i32 @llvm.cttz" in ir,name
                if marker=="plain":assert "call i32 @llvm.cttz" not in ir and "<32 x i32>" not in ir,name
                if marker in ("8","32"):assert "<"+marker+" x i32>" in ir,name
                if marker=="8":assert "<32 x i32>" not in ir,name
                for x,y in zip(data,expected): check(exe,x,y)
                modes[mode]=digest
            out["cases"][name]={"marker":marker,"rows":len(rows),"modes":modes}
            print(name,len(rows),marker,flush=True)
    args.output.write_text(json.dumps(out,indent=2)+"\n")


if __name__=="__main__":
    main()
