extern int read(void);
extern int write(int);
int img[132][132];
int out[132][132];

int main0(void) {
    int n = read();
    int reps = read();
    int i = 0;
    int j = 0;
    int x = 97531;
    while (i < n) {
        j = 0;
        while (j < n) {
            x = (x * 1103 + 12345) % 1000003;
            img[i][j] = x % 256;
            out[i][j] = 0;
            j = j + 1;
        }
        i = i + 1;
    }
    int r = 0;
    while (r < reps) {
        i = 1;
        while (i < n - 1) {
            j = 1;
            while (j < n - 1) {
                int v = img[i - 1][j - 1] + img[i - 1][j] * 2 + img[i - 1][j + 1]
                      + img[i][j - 1] * 2 + img[i][j] * 4 + img[i][j + 1] * 2
                      + img[i + 1][j - 1] + img[i + 1][j] * 2 + img[i + 1][j + 1];
                out[i][j] = v / 16;
                j = j + 1;
            }
            i = i + 1;
        }
        i = 1;
        while (i < n - 1) {
            j = 1;
            while (j < n - 1) {
                img[i][j] = out[i][j];
                j = j + 1;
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
            ans = (ans * 31 + img[i][j]) % 1000003;
            j = j + 1;
        }
        i = i + 1;
    }
    write(ans);
    return 0;
}
