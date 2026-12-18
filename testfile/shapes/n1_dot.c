#include <stdio.h>
static int read_int(void){int n=0;if(scanf("%d",&n)!=1)return 0;return n;}
static int a[40000], b[40000];
int main(void){
    int n = read_int();
    int i = 0, k = 0, x = 12345, s = 0;
    while (i < n) { x = (x * 1103 + 12345) % 1000003; a[i] = x % 2001 - 1000; x = (x * 7919 + 104729) % 1000003; b[i] = x % 2001 - 1000; i = i + 1; }
    while (k < 256) { i = 0; s = 0; while (i < n) { s = (s + a[i] * b[i]) % 1000003; i = i + 1; } k = k + 1; }
    printf("%d\n", s);
    return 0;
}
