extern int read(void);
extern int write(int);
int main0(void) {
    int n = read();
    int seed = read();
    int a[256];
    int i = 0;
    int x = seed;
    while (i < n) {
        x = (x * 1103 + 12345) % 100003;
        a[i] = x % 2001 - 1000;
        i = i + 1;
    }
    int s1 = 0;
    i = 0;
    while (i < n) {
        s1 = (s1 + a[i]) % 1000003;
        i = i + 1;
    }
    write(s1);

    int s2 = 8;
    i = 0;
    while (i < n) {
        s2 = (s2 + a[i]) % 13;
        i = i + 1;
    }
    write(s2);

    int s3 = 5;
    i = 0;
    while (i < n) {
        if (a[i] != 0) {
            s3 = (s3 + a[i]) % 97;
        }
        i = i + 1;
    }
    write(s3);
    return 0;
}
