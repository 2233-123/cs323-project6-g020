extern int read(void);
extern int write(int);
int main0(void) {
    int n = read();
    int a[256];
    int i = 0;
    while (i < n) {
        a[i] = i * 3 + 1;
        i = i + 1;
    }
    i = 1;
    while (i < n) {
        a[i] = (a[i] + a[i - 1]) % 10007;
        i = i + 1;
    }
    i = 0;
    while (i < n - 1) {
        a[i] = (a[i + 1] * 2 - a[i]) % 10007;
        i = i + 1;
    }
    i = 2;
    while (i < n) {
        a[i] = (a[i - 2] + a[i - 1] + a[i]) % 10007;
        i = i + 1;
    }
    int s = 0;
    i = 0;
    while (i < n) {
        s = (s * 31 + a[i]) % 1000003;
        i = i + 1;
    }
    write(s);
    return 0;
}
