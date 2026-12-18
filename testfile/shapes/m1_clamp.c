#include <stdio.h>
static int read_int(void){int n=0;if(scanf("%d",&n)!=1)return 0;return n;}
static int a[40000], b[40000];
int main(void){
    int n = read_int();
    int i = 0, k = 0, x = 12345, s = 0, v = 0;
    while (i < n) { x = (x * 1103 + 12345) % 1000003; a[i] = x % 2001 - 1000; i = i + 1; }
    while (k < 1024) { i = 0; while (i < n) { v = a[i]; if (v < 0) { b[i] = 0 - v; } else { b[i] = v; } i = i + 1; } k = k + 1; }
    i = 0;
    while (i < n) { s = (s + b[i]) % 1000003; i = i + 1; }
    printf("%d\n", s);
    return 0;
}
