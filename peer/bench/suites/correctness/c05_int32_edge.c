extern int read(void);
extern int write(int);
extern int __spl_pow(int, int);
int main0(void) {
    int n = read();
    int a[64];
    int b[64];
    int i = 0;
    while (i < n) {
        a[i] = i * 7 - 25;
        b[i] = 0;
        i = i + 1;
    }
    i = 0;
    while (i < n) {
        b[i] = a[i] / 3 + a[i] % 3 + a[i] / (-7) + a[i] % (-7);
        i = i + 1;
    }
    int s = 0;
    i = 0;
    while (i < n) {
        s = s + b[i];
        i = i + 1;
    }
    write(s);

    write(__spl_pow(2, 0));
    write(__spl_pow(2, -3));
    write(__spl_pow(-3, 3));
    write(__spl_pow(2, __spl_pow(3, 2)));
    write(__spl_pow(n % 5, 4));
    return 0;
}
