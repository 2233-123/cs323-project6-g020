#include <stdio.h>
static int read_int(void){int n=0;if(scanf("%d",&n)!=1)return 0;return n;}
static int a[80001], b[80001];
int main(void){

    int m = read_int();
    int i = 0;
    int j = 0;
    int k = 0;
    int x = 12345;
    int s = 0;
    while (i < 40000) {
        x = (x * 1103 + 12345) % 1000003;
        a[i] = x % 2001 - 1000;
        i = i + 1;
    }
    while (k < 200000) {
        j = 0;
        while (j < m) {
            b[j] = a[j] + k;
            j = j + 1;
        }
        k = k + 1;
    }
    i = 0;
    while (i < 16384) {
        s = (s + b[i]) % 1000003;
        i = i + 1;
    }
    printf("%d\n", s);
    return 0;
    return 0;
}
