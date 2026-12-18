#include <stdio.h>
static int read_int(void){int n=0;if(scanf("%d",&n)!=1)return 0;return n;}
static int a[64][64], b[64][64], c[64][64];
int main(void){
    int i = 0, j = 0, t = 0, k = 0, x = 12345, s = 0;
    while (i < 64) { j = 0; while (j < 64) { x = (x * 1103 + 12345) % 1000003; a[i][j] = x % 101 - 50; x = (x * 7919 + 104729) % 1000003; b[i][j] = x % 101 - 50; j = j + 1; } i = i + 1; }
    while (k < 30) {
        i = 0;
        while (i < 64) { j = 0; while (j < 64) { s = 0; t = 0; while (t < 64) { s = s + a[i][t] * b[t][j]; t = t + 1; } c[i][j] = s; j = j + 1; } i = i + 1; }
        k = k + 1;
    }
    s = 0; i = 0;
    while (i < 64) { j = 0; while (j < 64) { s = (s + c[i][j]) % 1000003; j = j + 1; } i = i + 1; }
    printf("%d\n", s);
    return 0;
}
