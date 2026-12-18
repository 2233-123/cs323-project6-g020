"""Timing diagnostic: keep array capacity fixed while varying the active slice."""
from pathlib import Path
import json,sys,os,hashlib,tempfile
from run import compile_c,compile_spl,check,measure,run

SOURCE="""int main0(){
 int a[32768];int n=read();int passes=read();int seed=31;int i=0;
 while(i<n){seed=(seed*197+1)%65521; a[i]=seed-30000;i=i+1;}
 int t=0;int sum=0;
 while(t<passes){
    int m=0-40000;
    i=0;
    while(i<n){if(a[i]>m){m=a[i];}i=i+1;}
    sum=(sum+m)%1000003;
    a[t%n]=sum%7777;
    t=t+1;
 }
 write(sum);return 0;
}"""
MAP="""int main0(){
 int a[32768];int n=read();int passes=read();int seed=31;int i=0;
 while(i<n){seed=(seed*197+1)%65521; a[i]=seed-30000;i=i+1;}
 int t=0;int sum=0;
 while(t<passes){
    i=0;
    while(i<n){a[i]=a[i]+3;i=i+1;}
    t=t+1;
 }
 i=0;
 while(i<n){sum=(sum+a[i])%1000003;i=i+1;}
 write(sum);return 0;
}"""
def main():
    os.sched_setaffinity(0,{3})
    dest=Path(sys.argv[1])
    jars=list(map(Path,sys.argv[2:]))
    data={'rounds':8,'core':3,'jars':{j.stem:hashlib.sha256(j.read_bytes()).hexdigest() for j in jars},'cases':{}}
    with tempfile.TemporaryDirectory() as t:
        w=Path(t)
        for name,code in [('maximum',SOURCE),('update',MAP)]:
            src=w/(name+'.spl')
            src.write_text(code)
            refs=[compile_c(src,w,sanitize=b) for b in [False,True]]
            exes=[compile_spl(src,j,w) for j in jars]
            for n in (15,31,32,63,64,96,127,128,129,256,1024,8192,32768):
                row=f'{n} {max(1,8000000//n)}\n'.encode()
                ans=run([refs[0]],row).stdout
                check(refs[1],row,ans)
                rec={'inputs':row.decode(),'answer':ans.decode(),'builds':{}}
                for j,(exe,log,digest) in zip(jars,exes):
                    check(exe,row,ans)
                    rec['builds'][j.stem]={'ir_sha256':digest}
                print(name,n,flush=True)
                measure(refs[0],{e:rec['builds'][j.stem] for j,(e,_,_) in zip(jars,exes)},row,ans,8)
                data['cases'][name+str(n)]=rec
    dest.write_text(json.dumps(data,indent=2)+'\n')

if __name__=='__main__':
    main()
