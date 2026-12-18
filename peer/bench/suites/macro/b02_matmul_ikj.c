extern int read(void);
extern int write(int);
int main0(void) {
    int n = read();
    int reps = read();
    int a[100][100];
    int b[100][100];
    int c[100][100];
    int i = 0;
    int j = 0;
    int k = 0;
    int r = 0;
    int x = 24681;
    while (i < n) {
        j = 0;
        while (j < n) {
            x = (x * 1103 + 12345) % 1000003;
            a[i][j] = x % 41 - 20;
            x = (x * 7919 + 104729) % 1000003;
            b[i][j] = x % 41 - 20;
            c[i][j] = 0;
            j = j + 1;
        }
        i = i + 1;
    }
    while (r < reps) {
        i = 0;
        while (i < n) {
            j = 0;
            while (j < n) {
                c[i][j] = 0;
                j = j + 1;
            }
            k = 0;
            while (k < n) {
                int aik = a[i][k];
                j = 0;
                while (j < n) {
                    c[i][j] = c[i][j] + aik * b[k][j];
                    j = j + 1;
                }
                k = k + 1;
            }
            i = i + 1;
        }
        r = r + 1;
    }
    int ans = 0;
    i = 0;
    while (i < n) {
        j = 0;
        while (j < n) {
            ans = (ans + c[i][j]) % 1000003;
            j = j + 1;
        }
        i = i + 1;
    }
    write(ans);
    return 0;
}
