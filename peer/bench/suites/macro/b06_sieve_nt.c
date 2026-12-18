extern int read(void);
extern int write(int);
extern int __spl_pow(int, int);
int comp[200005];

int main0(void) {
    int limit = read();
    int reps = read();
    int r = 0;
    int total = 0;
    while (r < reps) {
        int i = 0;
        while (i <= limit) {
            comp[i] = 0;
            i = i + 1;
        }
        i = 2;
        while (i * i <= limit) {
            if (comp[i] == 0) {
                int j = i * i;
                while (j <= limit) {
                    comp[j] = 1;
                    j = j + i;
                }
            }
            i = i + 1;
        }
        int cnt = 0;
        int acc = 0;
        i = 2;
        while (i <= limit) {
            if (comp[i] == 0) {
                cnt = cnt + 1;
                acc = (acc + __spl_pow(i % 7, 3) + i / 5) % 1000003;
            }
            i = i + 1;
        }
        total = (total + cnt + acc) % 1000003;
        r = r + 1;
    }
    write(total);
    return 0;
}
