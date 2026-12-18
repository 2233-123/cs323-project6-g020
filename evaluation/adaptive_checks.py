"""Check guarded maps, loop-carried dependencies and full / partial short rows."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
from run import check, compile_c, compile_spl, run

SIZES = [0, 1, 7, 8, 9, 15, 31, 32, 33, 64, 65, 129, 511, 512, 513, 1024]
GAPS = [0, 1, 7, 8, 9, 31, 32, 33, 63, 64, 65]


def cases():
    template = """int main0() {
        int a[1024]; int n=read(); int pos=read(); int val=read();
        int i=0;
        while(i<n){ a[i]=i%3-1; i=i+1; }
        if(pos>=0 && pos<n) { a[pos]=val; }
        i=0;
        while(n>i) { a[i]=a[i]%MOD; i=1+i; }
        write(i);
        i=0; while(i<n) { write(a[i]); i=i+1; }
        return 0;
    }"""
    for m in (1, 2, 97, 65521, 1073741824, 1073741825, 2147483647):
        values = {-(2**31), 2**31-1, -1, 0, 1}
        for a in (-2*m, -m, m, 2*m):
            values.update(v for v in (a-1, a, a+1) if -(2**31) <= v < 2**31)
        rows = [[n, n-1, -(2**31)] for n in SIZES]
        rows += [[97, p, v] for p in (0, 7, 8, 30, 31, 32, 63, 64, 95, 96)
                 for v in sorted(values)]
        yield f"rem{m}", template.replace("MOD", str(m)), rows, "reduced" if m <= 2**30 else "!reduced"

    template = """int main0() {
        int a[1024]; int n=read(); int d=read(); int pos=read();
        int i=0;
        while(i<n) { a[i]=i%19-11; i=i+1; }
        if(pos>=0 && pos<n) { a[pos]=400000; }
        BODY
        write(i); i=0;
        while(i<n) { write(a[i]); i=i+1; }
        return 0;
    }"""
    inputs = [[n, d, p] for n in SIZES for d in GAPS for p in (-1, n//2)]
    for tag, body in [
        ("fwd", "i=d; while(n>i){a[i]=(a[i]+a[i-d])%97; i=i+1;}"),
        ("rev", "i=n-d-1; while(0<=i){a[i]=(a[i+d]-a[i])%97; i=i-1;}"),
    ]:
        yield tag, template.replace("BODY", body), inputs, "reduced"
    template = """int mutate(int a[1024], int b[1024], int n) {
        int i=1; while(i<n){a[i]=(b[i-1]+a[i])%97; i=1+i;} return i;
    }
    int main0(){
        int a[1024]; int b[1024]; int n=read(); int flag=read(); int i=0;
        while(i<n){a[i]=i%71-42; b[i]=i%59-31; i=i+1;}
        if(flag==1){write(mutate(a,a,n));}else{write(mutate(a,b,n));}
        i=0; while(i<n){write(a[i]); write(b[i]); i=i+1;}
        return 0;
    }"""
    yield "alias", template, [[n, flag] for n in SIZES for flag in (0, 1)], None
    template = """int main0(){
        int a[2][CAP]; int w=read(); int mark=read(); int j=0;
        while(j<CAP){a[0][j]=j+1; a[1][j]=j+1; j=j+1;}
        if(mark>=0 && mark<CAP){a[1][mark]=0;}
        j=0; int s=0;
        BODY
        write(j); write(s); write(w);
        return 0;
    }"""
    for size in (2, 5, 7, 8, 9):
        source = template.replace("CAP", str(size))
        rows = [[w, p] for w in range(-1, size+1) for p in range(-1, size+1)]
        for tag, body in [
            ("prefix", "while(j<w && a[0][j]==a[1][j]){j=1+j;}"),
            ("sum", "while(j<w){s=s+a[1][j]; j=j+1;}"),
            ("changing", "while(j<w){s=s+a[1][j]; w=w-1; j=j+1;}"),
        ]:
            marker = "fullrow" if size <= 8 and tag!="changing" else "!fullrow"
            yield tag+str(size), source.replace("BODY",body), rows, marker


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar",type=Path)
    parser.add_argument("output",type=Path)
    parser.add_argument("--checked-rows",action="store_true",
                        help="expect individually guarded read-only short rows in Flow40")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("choose a new output file")
    result = {"jar": hashlib.sha256(args.jar.read_bytes()).hexdigest(), "cases": {}}
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)
        for name, code, rows, marker in cases():
            if args.checked_rows and name.startswith("sum") and marker == "fullrow":
                marker = "stop."
            src = work / (name + ".spl")
            src.write_text(code)
            ref = compile_c(src, work, sanitize=True)
            data = [(" ".join(map(str, row))+"\n").encode() for row in rows]
            expected = [run([ref], x).stdout for x in data]
            modes = {}
            for mode in ("native", "portable"):
                if mode == "native":
                    os.environ.pop("SPL_NO_AVX2", None)
                else:
                    os.environ["SPL_NO_AVX2"] = "1"
                exe, _, digest = compile_spl(src, args.jar, work)
                ir = (work / (exe.name + ".ll")).read_text()
                if mode == "portable":
                    assert "+avx2" not in ir
                if marker:
                    assert (marker.lstrip("!") in ir) == (not marker.startswith("!")), name
                for x, y in zip(data, expected):
                    check(exe,x,y)
                modes[mode] = digest
            result["cases"][name] = {"marker":marker, "rows":len(rows), "modes":modes}
            print(name, len(rows), marker, flush=True)
    args.output.write_text(json.dumps(result,indent=2)+"\n")


if __name__ == "__main__":
    main()
