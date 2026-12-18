from pathlib import Path
import sys,os,json,tempfile,hashlib
from concurrent.futures import ThreadPoolExecutor
sys.path.insert(0,"hw1736/evaluation")
from run import compile_c,compile_spl,run,check
folder=Path('hw1736/infer1823');jar=folder/'shape.jar'
sizes=[0,1,2,7,8,9,15,16,17,31,32,33,63,64,65,127,128,129,511,512,513,1023]
src="""int main0(){
 int n=read();int s=read();int a[1024];int i=0;
 while(i<n){a[i]=(i*37)%399-190;i=i+1;}
 i=0;
 while(i<n){int t=a[i];if(t>0){s=(t+s)%97;}i=i+1;}
 write(i);write(s);return 0;
}"""
copy="""int update(int a[1024],int b[1024],int n){
 int i=0; int sum=7;
 while(i<n){a[i]=b[i];sum=b[i]+sum;i=i+1;}
 return sum;
}
int main0(){
 int n=read();int a[1024];int b[1024];int i=0;
 while(i<1024){a[i]=i*2;b[i]=i*3-40;i=i+1;}
 write(update(a,b,n));write(update(b,b,n));
 i=0;while(i<n){write(a[i]);i=i+1;}return 0;
}"""
stride="""int collect(int a[2047],int b[2047],int n){
 int i=0;while(i<n){a[i]=b[i+i]+3;i=i+1;}
 return 0;
}
int main0(){
 int n=read();int a[2047];int b[2047];int i=0;
 while(i<2047){a[i]=0;b[i]=i-101;i=i+1;}
 collect(a,b,n);collect(b,b,n);
 i=0;while(i<n){write(a[i]);write(b[i]);i=i+1;}return 0;
}"""
cases={}
rows=[[n,x] for n in sizes for x in (-103,-1,0,42,96,97,128)]
short=[[n] for n in sizes]
cases["commuted_temp"]=(src,rows)
cases["oversize_positive"]=(src.replace("(i*37)%399-190","100000000-i"),rows)
cases["signed_product"]=(src.replace("if(t>0){s=(t+s)%97;}","s=(t*7+s)%97;"),rows)
cases["carry"]=(src.replace("int t=a[i];","int t=a[i]+s;"),rows)
cases["different_guard"]=(src.replace("s=(t+s)","s=(3+s)"),rows)
cases["copy_param"]=(copy,short)
cases["copy_overlap"]=(copy.replace("a[i]=b[i];sum=b[i]+sum","a[i+1]=b[i];sum=b[i]+sum"),short)
cases["copy_shift"]=(copy.replace("a[i]=b[i];sum=b[i]+sum","a[i]=b[i+1];sum=b[i+1]+sum"),short)
cases["stride"]=(stride,short+[[1024]])
cases["stride_reverse"]=(stride.replace("i=0;while(i<n){a[i]=b[i+i]+3;i=i+1","i=n-1;while(i>=0){a[i]=b[i+i]+3;i=i-1"),short+[[1024]])
cases["stride_reverse_add"]=(stride.replace("b[i+i]","b[i+i+0]"),short+[[1024]])
out={"jar":hashlib.sha256(jar.read_bytes()).hexdigest(),"cases":{}}
with tempfile.TemporaryDirectory() as t:
 w=Path(t)
 for name,(s,inputs) in cases.items():
  p=w/(name+'.spl');p.write_text(s)
  c=compile_c(p,w,True)
  data=[(" ".join(map(str,row))+"\n").encode() for row in inputs]
  answers=[run([c],d).stdout for d in data]
  hashes={}
  for mode in ['native','portable']:
   if mode=='native':os.environ.pop('SPL_NO_AVX2',None)
   else:os.environ['SPL_NO_AVX2']='1'
   exe,log,h=compile_spl(p,jar,w)
   ir=(w/(exe.name+'.ll')).read_text()
   if mode=='portable':assert '+avx2' not in ir
   for d,a in zip(data,answers):check(exe,d,a)
   hashes[mode]=h
  out['cases'][name]={"n":len(inputs),"sha":hashes,"source":s,"inputs":inputs}
  print(name,len(inputs),flush=True)
(folder/'specific.json').write_text(json.dumps(out,indent=2))
