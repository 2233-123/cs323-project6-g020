extern int read(void);
extern int write(int);

struct Body {
    int x;
    int y;
    int vx;
    int vy;
    int mass;
};

int clamp_val(int v, int lo, int hi) {
    if (v < lo) {
        return lo;
    }
    if (v > hi) {
        return hi;
    }
    return v;
}

int main0(void) {
    int n = read();
    int steps = read();
    struct Body bodies[8192];
    int i = 0;
    int seed = 7777;
    while (i < n) {
        seed = (seed * 1103 + 12345) % 1000003;
        bodies[i].x = seed % 2001 - 1000;
        seed = (seed * 1103 + 12345) % 1000003;
        bodies[i].y = seed % 2001 - 1000;
        seed = (seed * 1103 + 12345) % 1000003;
        bodies[i].vx = seed % 41 - 20;
        seed = (seed * 1103 + 12345) % 1000003;
        bodies[i].vy = seed % 41 - 20;
        bodies[i].mass = i % 7 + 1;
        i = i + 1;
    }
    int s = 0;
    while (s < steps) {
        int cx = 0;
        int cy = 0;
        i = 0;
        while (i < n) {
            cx = cx + bodies[i].x * bodies[i].mass;
            cy = cy + bodies[i].y * bodies[i].mass;
            i = i + 1;
        }
        cx = cx / (n * 4 + 1);
        cy = cy / (n * 4 + 1);
        i = 0;
        while (i < n) {
            int dx = cx - bodies[i].x;
            int dy = cy - bodies[i].y;
            bodies[i].vx = clamp_val(bodies[i].vx + dx / 64, -50, 50);
            bodies[i].vy = clamp_val(bodies[i].vy + dy / 64, -50, 50);
            bodies[i].x = bodies[i].x + bodies[i].vx;
            bodies[i].y = bodies[i].y + bodies[i].vy;
            i = i + 1;
        }
        s = s + 1;
    }
    int ans = 0;
    i = 0;
    while (i < n) {
        ans = (ans + bodies[i].x * 3 + bodies[i].y * 5 + bodies[i].vx - bodies[i].vy) % 1000003;
        i = i + 1;
    }
    write(ans);
    return 0;
}
