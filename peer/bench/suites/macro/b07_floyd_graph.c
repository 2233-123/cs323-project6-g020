extern int read(void);
extern int write(int);
int dist[256][256];

int main0(void) {
    int n = read();
    int reps = read();
    int r = 0;
    int ans = 0;
    int x = 31415;
    while (r < reps) {
        int i = 0;
        int j = 0;
        int k = 0;
        while (i < n) {
            j = 0;
            while (j < n) {
                if (i == j) {
                    dist[i][j] = 0;
                } else {
                    x = (x * 1103 + 12345) % 1000003;
                    if (x % 5 == 0) {
                        dist[i][j] = 100000;
                    } else {
                        dist[i][j] = x % 97 + 1;
                    }
                }
                j = j + 1;
            }
            i = i + 1;
        }
        k = 0;
        while (k < n) {
            i = 0;
            while (i < n) {
                int dik = dist[i][k];
                j = 0;
                while (j < n) {
                    int through = dik + dist[k][j];
                    if (through < dist[i][j]) {
                        dist[i][j] = through;
                    }
                    j = j + 1;
                }
                i = i + 1;
            }
            k = k + 1;
        }
        i = 0;
        while (i < n) {
            j = 0;
            while (j < n) {
                ans = (ans + dist[i][j]) % 1000003;
                j = j + 1;
            }
            i = i + 1;
        }
        r = r + 1;
    }
    write(ans);
    return 0;
}
