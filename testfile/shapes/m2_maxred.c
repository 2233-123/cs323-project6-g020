#include <stdio.h>
static int read_int(void){int n=0;if(scanf("%d",&n)!=1)return 0;return n;}
static int a[40000];
int main(void){
    int n = read_int();
    int i = 0, k = 0, x = 12345, m = 0, s = 0;
    while (i < n) { x = (x * 1103 + 12345) % 1000003; a[i] = x % 2001 - 1000; i = i + 1; }
    while (k < 1024) {
        i = 0; m = 0;
        while (i < n) { if (a[i] > m) { m = a[i]; } i = i + 1; }
        s = (s + m) % 1000003;
        k = k + 1;
    }
    printf("%d\n", s);
    return 0;
}
