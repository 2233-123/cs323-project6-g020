"""Generate matched merge variants, segmented scans and irregular row traversals."""
from pathlib import Path
import json

HERE = Path(__file__).resolve().parent/'b04'
MERGE="""int a[32768];
int b[32768];
int out[65536];
int main0() {
    int n=read();
    int m=read();
    int laps=read();
    int skew=read();
    int seed=317;
    int i=0;
    int x=0;
    while(i<n){
        seed=(seed*137+53)%65521;
        x=x+seed%9;
        a[i]=x;
        i=i+1;
    }
    x=skew;
    i=0;
    while(i<m){
        seed=(seed*157+73)%65521;
        x=x+seed%9;
        b[i]=x;
        i=i+1;
    }
    int t=0;
    int score=0;
    while(t<laps){
        i=0;
        int j=0;
        int k=0;
        BODY
        if(n+m>0){score=(score+out[t%(n+m)])%1000003;}
        t=t+1;
    }
    i=0;
    while(i<n+m){score=(score*23+out[i])%1000003; i=i+1;}
    write(score);
    return 0;
}"""
WRITERS={
    "merge_limits": "while(k<n+m){\n            if(j>=m || (i<n && a[i]<=b[j])){\n                out[k]=a[i]; i=i+1;\n            }else{\n                out[k]=b[j]; j=j+1;\n            }\n            k=k+1;\n        }",
    "merge_tails": "while(i<n && j<m){\n            if(a[i]<=b[j]){\n                out[k]=a[i]; i=i+1;\n            }else{\n                out[k]=b[j]; j=j+1;\n            }\n            k=k+1;\n        }\n        while(i<n){out[k]=a[i]; i=i+1; k=k+1;}\n        while(j<m){out[k]=b[j]; j=j+1; k=k+1;}",
    "merge_reverse": "while(k<n+m){\n            if(i>=n || (j<m && b[j]<a[i])){\n                out[k]=b[j]; j=1+j;\n            }else{\n                out[k]=a[i]; i=1+i;\n            }\n            k=1+k;\n        }",
    "merge_nested": "while(k<n+m){\n            if(j>=m){out[k]=a[i];i=i+1;}\n            else{\n                if(i<n && a[i]<=b[j]){out[k]=a[i];i=i+1;}\n                else{out[k]=b[j];j=j+1;}\n            }\n            k=k+1;\n        }"
}
MERGE_INPUTS=[[0,0,1,0],[0,8,2,5],[9,0,1,-10],[1,1,17,0],[6,3,2,-5],[45,718,5,33],[2049,4000,3,-300000],[4001,2021,5,300000],[317,57,3,17],[32765,32767,101,7]]
SEGMENT="""int data[32768];
int main0(){
    int n=read();
    int passes=read();
    int neg=read();
    int seed=31;
    int i=0;
    while(i<n){
        seed=(seed*157+13)%65521;
        data[i]=seed%31-neg;
        i=i+1;
    }
    int t=0;
    int sum=0;
    int runs=0;
    while(t<passes){
        i=0;
        int cap=t%19;
        while(i<n){
            int base=i;
            int left=INIT;
            while(GUARD){
                left=left-data[i];
                i=i+1;
            }
            if(base<i){sum=sum+left; runs=runs+1;}
            if(i<n){i=i+1;}
        }
        if(n>0){data[t%n]=t%23-neg;}
        t=t+1;
    }
    write(sum);
    write(runs);
    return 0;
}"""
SEG_INPUTS=[[0,1,0],[1,2,32],[7,3,0],[8,3,1],[11,7,31],[19,13,11],
            [513,5,0],[4096,10,29],[8192,13,2],[32765,220,14]]
INDIRECT="""int permutation[131072];
int off[16385];
int weight[16384];
int main0(){
    int n=read();
    int scans=read();
    int span=read();
    int i=0;
    int cursor=0;
    int seed=217;
    while(i<n){
        off[i]=cursor;
        seed=(seed*137+91)%65521;
        int width=seed%span;
        int j=0;
        while(j<width){
            seed=(seed*109+17)%65521;
            permutation[cursor]=seed%n;
            cursor=cursor+1;
            j=j+1;
        }
        weight[i]=seed%101-52;
        i=i+1;
    }
    off[n]=cursor;
    int score=17;
    int t=0;
    while(t<scans){
        i=0;
        while(i<n){
            int j=off[i];
            LIMIT
            int sum=0;
            while(TEST){
                sum=sum+weight[permutation[j]];
                j=j+1;
            }
            weight[i]=(weight[i]+sum)%199;
            score=(score+sum)%1000003;
            i=i+1;
        }
        t=t+1;
    }
    write(score);
    return 0;
}"""
ROW_INPUTS=[[0,1,1],[1,4,9],[3,2,2],[7,3,1],[21,13,4],[127,5,7],
            [257,6,2],[4096,2,5],[16384,2,8],[16381,380,9]]


def main():
    HERE.mkdir(exist_ok=True)
    inputs={}
    def put(name,code,rows):
        (HERE/(name+'.spl')).write_bytes((code+'\n').encode())
        inputs[name]=rows
    for name,body in WRITERS.items():
        put(name,MERGE.replace('BODY',body),MERGE_INPUTS)
    for name,init,guard in (
        ('cut_inner','11+t%19','i<n && left>0 && data[i]>=0'),
        ('cut_outer','11+cap','i<n && left>0 && data[i]>=0'),
        ('cut_order','11+t%19','left>0 && i<n && data[i]>=0')):
        put(name,SEGMENT.replace('INIT',init).replace('GUARD',guard),SEG_INPUTS)
    for name,decl,test in (
        ('rows_end','', 'j<off[i+1]'),('rows_local','int end=off[i+1];','j<end'),
        ('rows_reverse','', 'off[1+i]>j')):
        put(name,INDIRECT.replace('            LIMIT\n',('            '+decl+'\n') if decl else '').replace('TEST',test),ROW_INPUTS)
    (HERE/'inputs.json').write_bytes((json.dumps(inputs,indent=2)+'\n').encode())


if __name__=='__main__':
    main()
