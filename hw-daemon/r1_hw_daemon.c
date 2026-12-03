// r1_hw_daemon.c — Root hardware mediation daemon for Rabbit R1 (arm64-v8a)
//
// Responsibilities:
// 1. Controls rotating camera stepper motor (/sys/devices/platform/step_motor_ms35774/orientation)
//    with automatic privacy parking (90 deg) on client disconnect or exit.
// 2. Intercepts physical side button (KEY_POWER on /dev/input/event0 & event1) via EVIOCGRAB
//    ONLY while an authenticated client has explicitly enabled ptt_mode (i.e. screen on & foreground).
//    Short press (<250ms) emits ptt_short; hold (>=250ms) emits ptt_down / ptt_up; >=5000ms aborts
//    grab as a safety release. Can also inject KEY_POWER via /dev/uinput for screen sleep.
// 3. Performs SHA-256 verified OTA APK installation onto /data via `pm install -r`.
//
// Transport: NDJSON over loopback TCP 127.0.0.1:17771 (SELinux-safe for unprivileged app),
// authenticated with a per-boot 256-bit random hex token written mode 0600 owned by com.av.r1.home
// (symlink-safe: see write_token_at). Unauthenticated connections are capped and time out.

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

// Paths and port can be overridden at build time (-D...) for an isolated test copy.
#ifndef LISTEN_PORT
#define LISTEN_PORT 17771
#endif
#define MOTOR_SYSFS "/sys/devices/platform/step_motor_ms35774/orientation"
#ifndef APP_DATA_DIR
#define APP_DATA_DIR "/data/data/com.av.r1.home"
#endif
#ifndef TMP_TOKEN_PATH
#define TMP_TOKEN_PATH "/data/local/tmp/r1_hw_token"
#endif
// Root-only staging for OTA installs (parent /data/local is not shell-writable).
#ifndef OTA_STAGE_DIR
#define OTA_STAGE_DIR "/data/local/r1-ota"
#endif
#define AUTH_TIMEOUT_S 10
#define MAX_PENDING_CLIENTS 4
#define HOLD_THRESHOLD_MS 250
#define SAFETY_RELEASE_MS 10000
#define MAX_EVDEVS 4

static volatile sig_atomic_t g_running = 1;
static char g_token[65];

static pthread_mutex_t g_client_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_client_fd = -1;
static bool g_ptt_mode = false;

static pthread_mutex_t g_ev_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_ev_fds[MAX_EVDEVS];
static int g_ev_count = 0;
static bool g_ev_grabbed = false;

static int g_uinput_fd = -1;

// ---- Time helper -----------------------------------------------------------

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

// ---- Minimal SHA-256 (FIPS 180-4) ------------------------------------------

typedef struct {
    uint32_t state[8];
    uint64_t bitlen;
    uint8_t data[64];
    size_t datalen;
} sha256_ctx;

static const uint32_t SHA256_K[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};

static inline uint32_t rotr32(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

static void sha256_transform(sha256_ctx *ctx, const uint8_t data[64]) {
    uint32_t m[64];
    for (int i = 0; i < 16; ++i) {
        m[i] = ((uint32_t)data[i*4] << 24) | ((uint32_t)data[i*4+1] << 16) |
               ((uint32_t)data[i*4+2] << 8) | ((uint32_t)data[i*4+3]);
    }
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr32(m[i-15], 7) ^ rotr32(m[i-15], 18) ^ (m[i-15] >> 3);
        uint32_t s1 = rotr32(m[i-2], 17) ^ rotr32(m[i-2], 19) ^ (m[i-2] >> 10);
        m[i] = m[i-16] + s0 + m[i-7] + s1;
    }
    uint32_t a=ctx->state[0], b=ctx->state[1], c=ctx->state[2], d=ctx->state[3];
    uint32_t e=ctx->state[4], f=ctx->state[5], g=ctx->state[6], h=ctx->state[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t t1 = h + S1 + ch + SHA256_K[i] + m[i];
        uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        h = g; g = f; f = e; e = d + t1;
        d = c; c = b; b = a; a = t1 + t2;
    }
    ctx->state[0] += a; ctx->state[1] += b; ctx->state[2] += c; ctx->state[3] += d;
    ctx->state[4] += e; ctx->state[5] += f; ctx->state[6] += g; ctx->state[7] += h;
}

static void sha256_init(sha256_ctx *ctx) {
    ctx->datalen = 0; ctx->bitlen = 0;
    ctx->state[0]=0x6a09e667; ctx->state[1]=0xbb67ae85; ctx->state[2]=0x3c6ef372; ctx->state[3]=0xa54ff53a;
    ctx->state[4]=0x510e527f; ctx->state[5]=0x9b05688c; ctx->state[6]=0x1f83d9ab; ctx->state[7]=0x5be0cd19;
}

static void sha256_update(sha256_ctx *ctx, const uint8_t *data, size_t len) {
    for (size_t i = 0; i < len; ++i) {
        ctx->data[ctx->datalen++] = data[i];
        if (ctx->datalen == 64) {
            sha256_transform(ctx, ctx->data);
            ctx->bitlen += 512;
            ctx->datalen = 0;
        }
    }
}

static void sha256_final(sha256_ctx *ctx, uint8_t hash[32]) {
    size_t i = ctx->datalen;
    ctx->data[i++] = 0x80;
    if (i > 56) {
        while (i < 64) ctx->data[i++] = 0;
        sha256_transform(ctx, ctx->data);
        i = 0;
    }
    while (i < 56) ctx->data[i++] = 0;
    ctx->bitlen += (uint64_t)ctx->datalen * 8;
    for (int j = 7; j >= 0; --j) ctx->data[63 - j] = (uint8_t)(ctx->bitlen >> (j * 8));
    sha256_transform(ctx, ctx->data);
    for (int j = 0; j < 8; ++j) {
        hash[j*4]   = (ctx->state[j] >> 24) & 0xff;
        hash[j*4+1] = (ctx->state[j] >> 16) & 0xff;
        hash[j*4+2] = (ctx->state[j] >> 8) & 0xff;
        hash[j*4+3] = ctx->state[j] & 0xff;
    }
}

static bool sha256_file_hex(const char *path, char out_hex[65]) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;
    sha256_ctx ctx;
    sha256_init(&ctx);
    uint8_t buf[8192];
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        sha256_update(&ctx, buf, (size_t)n);
    }
    close(fd);
    if (n < 0) return false;
    uint8_t hash[32];
    sha256_final(&ctx, hash);
    static const char hex[] = "0123456789abcdef";
    for (int i = 0; i < 32; ++i) {
        out_hex[i*2] = hex[hash[i] >> 4];
        out_hex[i*2+1] = hex[hash[i] & 0xf];
    }
    out_hex[64] = '\0';
    return true;
}

// ---- Token generation & publishing -----------------------------------------

static void generate_token(void) {
    uint8_t raw[32];
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd < 0 || read(fd, raw, sizeof(raw)) != (ssize_t)sizeof(raw)) {
        fprintf(stderr, "r1-hw-daemon: failed reading /dev/urandom\n");
        exit(1);
    }
    close(fd);
    static const char hex[] = "0123456789abcdef";
    for (int i = 0; i < 32; ++i) {
        g_token[i*2] = hex[raw[i] >> 4];
        g_token[i*2+1] = hex[raw[i] & 0xf];
    }
    g_token[64] = '\0';
}

static bool write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, buf, len);
        if (n < 0) { if (errno == EINTR) continue; return false; }
        buf += n; len -= (size_t)n;
    }
    return true;
}

// Write the token as a NEW file in dirfd, owned by uid:gid, then rename it into
// place. We run as root and the directories are writable by less privileged
// users, so never open an existing name: O_EXCL|O_NOFOLLOW on a fresh temp name
// cannot be redirected by a planted symlink or hard link, and renameat replaces
// whatever entry sits at the final name without following it.
static bool write_token_at(int dirfd, const char *name, uid_t uid, gid_t gid) {
    char tmp[64];
    for (int attempt = 0; attempt < 4; ++attempt) {
        snprintf(tmp, sizeof(tmp), ".%s.%d.%d", name, (int)getpid(), attempt);
        int fd = openat(dirfd, tmp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
        if (fd < 0) {
            if (errno == EEXIST) { (void)unlinkat(dirfd, tmp, 0); continue; }
            return false;
        }
        bool ok = fchown(fd, uid, gid) == 0 && fchmod(fd, 0600) == 0
                && write_all(fd, g_token, 64) && write_all(fd, "\n", 1) && fsync(fd) == 0;
        close(fd);
        if (ok && renameat(dirfd, tmp, dirfd, name) == 0) return true;
        (void)unlinkat(dirfd, tmp, 0);
        return false;
    }
    return false;
}

static bool g_app_token_published = false;

static void publish_tokens(void) {
    // Root-only token for ADB / CLI diagnostics.
    char tmpdir[256];
    snprintf(tmpdir, sizeof(tmpdir), "%s", TMP_TOKEN_PATH);
    char *slash = strrchr(tmpdir, '/');
    if (slash && slash != tmpdir) {
        *slash = '\0';
        int dfd = open(tmpdir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (dfd >= 0) {
            (void)write_token_at(dfd, slash + 1, 0, 0);
            close(dfd);
        }
    }

    // App-owned token in the app's private files directory. The app data dir
    // itself belongs to the system installer; "files" belongs to the app, so it
    // is opened without following symlinks and created via the parent's fd.
    if (g_app_token_published) return;
    int appfd = open(APP_DATA_DIR, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (appfd < 0) return; // app not installed yet; retried on the next connection
    struct stat st;
    if (fstat(appfd, &st) != 0 || st.st_uid == 0) { close(appfd); return; }
    int filesfd = openat(appfd, "files", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (filesfd < 0 && errno == ENOENT && mkdirat(appfd, "files", 0700) == 0) {
        filesfd = openat(appfd, "files", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (filesfd >= 0) (void)fchown(filesfd, st.st_uid, st.st_gid);
    }
    close(appfd);
    if (filesfd < 0) return;
    if (write_token_at(filesfd, "hw_token", st.st_uid, st.st_gid)) g_app_token_published = true;
    close(filesfd);
}

// Constant-time comparison for the auth token.
static bool token_equals(const char *got) {
    size_t n = strlen(got);
    unsigned char diff = (unsigned char)(n != 64);
    for (size_t i = 0; i < 64; ++i) {
        unsigned char c = i < n ? (unsigned char)got[i] : 0;
        diff |= (unsigned char)(c ^ (unsigned char)g_token[i]);
    }
    return diff == 0;
}

// ---- Stepper motor control -------------------------------------------------

static int motor_read_angle(void) {
    int fd = open(MOTOR_SYSFS, O_RDONLY);
    if (fd < 0) return -1;
    char buf[32];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';
    return atoi(buf);
}

static bool motor_set_angle(int angle) {
    if (angle != 0 && angle != 90 && angle != 180) return false;
    int fd = open(MOTOR_SYSFS, O_WRONLY);
    if (fd < 0) return false;
    char buf[16];
    int len = snprintf(buf, sizeof(buf), "%d\n", angle);
    ssize_t w = write(fd, buf, (size_t)len);
    close(fd);
    return w == len;
}

// ---- uinput virtual power key for screen sleep -----------------------------

static void uinput_init(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        fprintf(stderr, "r1-hw-daemon: /dev/uinput open failed (%s); sleep injection will use input keyevent\n", strerror(errno));
        return;
    }
    if (ioctl(fd, UI_SET_EVBIT, EV_KEY) < 0 || ioctl(fd, UI_SET_KEYBIT, KEY_POWER) < 0) {
        close(fd);
        return;
    }
    struct uinput_setup us;
    memset(&us, 0, sizeof(us));
    us.id.bustype = BUS_VIRTUAL;
    us.id.vendor = 0x18d1;
    us.id.product = 0x4ee7;
    snprintf(us.name, UINPUT_MAX_NAME_SIZE, "r1-hw-uinput");
    if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
        close(fd);
        return;
    }
    g_uinput_fd = fd;
}

static void inject_power_click(void) {
    if (g_uinput_fd >= 0) {
        struct input_event ev;
        memset(&ev, 0, sizeof(ev));
        ev.type = EV_KEY; ev.code = KEY_POWER; ev.value = 1;
        (void)write(g_uinput_fd, &ev, sizeof(ev));
        ev.type = EV_SYN; ev.code = SYN_REPORT; ev.value = 0;
        (void)write(g_uinput_fd, &ev, sizeof(ev));
        usleep(30000);
        ev.type = EV_KEY; ev.code = KEY_POWER; ev.value = 0;
        (void)write(g_uinput_fd, &ev, sizeof(ev));
        ev.type = EV_SYN; ev.code = SYN_REPORT; ev.value = 0;
        (void)write(g_uinput_fd, &ev, sizeof(ev));
    } else {
        (void)system("/system/bin/input keyevent 26 >/dev/null 2>&1");
    }
}

// ---- Client send helper ----------------------------------------------------

static void send_client_line(const char *line) {
    pthread_mutex_lock(&g_client_mu);
    if (g_client_fd >= 0) {
        size_t len = strlen(line);
        ssize_t n = send(g_client_fd, line, len, MSG_NOSIGNAL);
        if (n < 0) {
            // handle_client owns and closes the fd; just wake it up.
            (void)shutdown(g_client_fd, SHUT_RDWR);
            g_client_fd = -1;
            g_ptt_mode = false;
        }
    }
    pthread_mutex_unlock(&g_client_mu);
}

// ---- evdev KEY_POWER grab & thread -----------------------------------------

static void evdev_open_power_devices(void) {
    const char *candidates[] = { "/dev/input/event0", "/dev/input/event1" };
    for (int i = 0; i < 2 && g_ev_count < MAX_EVDEVS; ++i) {
        int fd = open(candidates[i], O_RDONLY | O_NONBLOCK);
        if (fd >= 0) {
            g_ev_fds[g_ev_count++] = fd;
        }
    }
}

static void evdev_set_grab(bool grab) {
    pthread_mutex_lock(&g_ev_mu);
    if (g_ev_grabbed != grab) {
        for (int i = 0; i < g_ev_count; ++i) {
            (void)ioctl(g_ev_fds[i], EVIOCGRAB, grab ? 1 : 0);
        }
        g_ev_grabbed = grab;
    }
    pthread_mutex_unlock(&g_ev_mu);
}

static void *evdev_thread(void *arg) {
    (void)arg;
    bool pressed = false;
    bool hold_emitted = false;
    int64_t down_time = 0;

    while (g_running) {
        struct pollfd pfds[MAX_EVDEVS];
        for (int i = 0; i < g_ev_count; ++i) {
            pfds[i].fd = g_ev_fds[i];
            pfds[i].events = POLLIN;
            pfds[i].revents = 0;
        }
        int timeout_ms = pressed ? 40 : 200;
        int rc = poll(pfds, (nfds_t)g_ev_count, timeout_ms);

        bool ptt_active = false;
        pthread_mutex_lock(&g_client_mu);
        ptt_active = (g_client_fd >= 0 && g_ptt_mode);
        pthread_mutex_unlock(&g_client_mu);

        if (!ptt_active) {
            if (g_ev_grabbed) evdev_set_grab(false);
            pressed = false;
            hold_emitted = false;
            // Drain stale events when ungrabbed
            if (rc > 0) {
                struct input_event ev;
                for (int i = 0; i < g_ev_count; ++i) {
                    if (pfds[i].revents & POLLIN) {
                        while (read(g_ev_fds[i], &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {}
                    }
                }
            }
            continue;
        }

        if (!g_ev_grabbed) evdev_set_grab(true);

        if (rc > 0) {
            struct input_event ev;
            for (int i = 0; i < g_ev_count; ++i) {
                if (!(pfds[i].revents & POLLIN)) continue;
                while (read(g_ev_fds[i], &ev, sizeof(ev)) == (ssize_t)sizeof(ev)) {
                    if (ev.type != EV_KEY || ev.code != KEY_POWER) continue;
                    if (ev.value == 1 && !pressed) {
                        pressed = true;
                        hold_emitted = false;
                        down_time = now_ms();
                    } else if (ev.value == 0 && pressed) {
                        int64_t dur = now_ms() - down_time;
                        pressed = false;
                        if (hold_emitted) {
                            char msg[96];
                            snprintf(msg, sizeof(msg), "{\"event\":\"ptt_up\",\"duration_ms\":%lld}\n", (long long)dur);
                            send_client_line(msg);
                        } else {
                            send_client_line("{\"event\":\"ptt_short\"}\n");
                        }
                        hold_emitted = false;
                    }
                }
            }
        }

        if (pressed) {
            int64_t elapsed = now_ms() - down_time;
            if (!hold_emitted && elapsed >= HOLD_THRESHOLD_MS) {
                hold_emitted = true;
                send_client_line("{\"event\":\"ptt_down\"}\n");
            } else if (elapsed >= SAFETY_RELEASE_MS) {
                // Hard safety release: never swallow a >=5s power hold
                pressed = false;
                hold_emitted = false;
                send_client_line("{\"event\":\"ptt_cancel\",\"reason\":\"safety_release\"}\n");
                pthread_mutex_lock(&g_client_mu);
                g_ptt_mode = false;
                pthread_mutex_unlock(&g_client_mu);
                evdev_set_grab(false);
            }
        }
    }
    evdev_set_grab(false);
    return NULL;
}

// ---- Minimal JSON field extraction (flat commands only) --------------------

static bool json_get_string(const char *json, const char *key, char *out, size_t out_sz) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += strlen(pat);
    while (*p && (*p == ' ' || *p == '\t' || *p == ':')) p++;
    if (*p != '"') return false;
    p++;
    size_t i = 0;
    while (*p && *p != '"' && i + 1 < out_sz) {
        if (*p == '\\' && p[1]) p++;
        out[i++] = *p++;
    }
    out[i] = '\0';
    return *p == '"';
}

static bool json_get_int(const char *json, const char *key, int *out) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += strlen(pat);
    while (*p && (*p == ' ' || *p == '\t' || *p == ':')) p++;
    if (!(*p == '-' || isdigit((unsigned char)*p))) return false;
    *out = atoi(p);
    return true;
}

static bool json_get_bool(const char *json, const char *key, bool *out) {
    char pat[64];
    snprintf(pat, sizeof(pat), "\"%s\"", key);
    const char *p = strstr(json, pat);
    if (!p) return false;
    p += strlen(pat);
    while (*p && (*p == ' ' || *p == '\t' || *p == ':')) p++;
    if (strncmp(p, "true", 4) == 0) { *out = true; return true; }
    if (strncmp(p, "false", 5) == 0) { *out = false; return true; }
    return false;
}

// ---- Verified OTA install --------------------------------------------------

// Copy the APK into a root-only staging dir before hashing and installing it, so
// nothing can swap the file between the SHA-256 check and `pm install`.
static bool stage_ota_copy(const char *src, char out_path[], size_t out_len) {
    struct stat st;
    if (mkdir(OTA_STAGE_DIR, 0700) != 0 && errno != EEXIST) return false;
    if (lstat(OTA_STAGE_DIR, &st) != 0 || !S_ISDIR(st.st_mode) || st.st_uid != 0) return false;
    (void)chmod(OTA_STAGE_DIR, 0700);
    int in = open(src, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (in < 0) return false;
    if (fstat(in, &st) != 0 || !S_ISREG(st.st_mode)) { close(in); return false; }
    snprintf(out_path, out_len, "%s/update-%d.apk", OTA_STAGE_DIR, (int)getpid());
    (void)unlink(out_path);
    int out = open(out_path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0644);
    if (out < 0) { close(in); return false; }
    char buf[65536];
    ssize_t n;
    bool ok = true;
    while ((n = read(in, buf, sizeof(buf))) > 0) {
        if (!write_all(out, buf, (size_t)n)) { ok = false; break; }
    }
    if (n < 0) ok = false;
    close(in);
    if (fsync(out) != 0) ok = false;
    close(out);
    if (!ok) (void)unlink(out_path);
    return ok;
}

static bool safe_ota_path(const char *p) {
    if (strstr(p, "..") != NULL) return false;
    if (strncmp(p, "/data/user/0/com.av.r1.home/", 28) == 0) return true;
    if (strncmp(p, "/data/data/com.av.r1.home/", 26) == 0) return true;
    if (strncmp(p, "/data/local/tmp/", 16) == 0) return true;
    return false;
}

static bool run_pm_install(const char *apk_path) {
    pid_t pid = fork();
    if (pid < 0) return false;
    if (pid == 0) {
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        execl("/system/bin/pm", "pm", "install", "-r", "--user", "0", apk_path, (char *)NULL);
        _exit(127);
    }
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) return false;
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

// ---- Client connection loop ------------------------------------------------

// Any local app can connect to the loopback port, so unauthenticated
// connections are capped and must authenticate within AUTH_TIMEOUT_S.
static pthread_mutex_t g_pending_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_pending_clients = 0;
static __thread bool t_holds_pending_slot = false;

static bool take_pending_slot(void) {
    pthread_mutex_lock(&g_pending_mu);
    bool ok = g_pending_clients < MAX_PENDING_CLIENTS;
    if (ok) g_pending_clients++;
    pthread_mutex_unlock(&g_pending_mu);
    return ok;
}

static void release_pending_slot(void) {
    if (!t_holds_pending_slot) return;
    t_holds_pending_slot = false;
    pthread_mutex_lock(&g_pending_mu);
    if (g_pending_clients > 0) g_pending_clients--;
    pthread_mutex_unlock(&g_pending_mu);
}

static void handle_client(int fd) {
    FILE *fp = fdopen(dup(fd), "r");
    if (!fp) { close(fd); return; }

    bool authed = false;
    char line[2048];
    while (g_running && fgets(line, sizeof(line), fp)) {
        char cmd[64] = {0};
        if (!json_get_string(line, "cmd", cmd, sizeof(cmd))) {
            const char *err = "{\"ok\":false,\"error\":\"missing_cmd\"}\n";
            (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            continue;
        }

        if (!authed) {
            if (strcmp(cmd, "auth") != 0) {
                const char *err = "{\"ok\":false,\"error\":\"auth_required\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
                break;
            }
            char tok[128] = {0};
            if (!json_get_string(line, "token", tok, sizeof(tok)) || !token_equals(tok)) {
                const char *err = "{\"ok\":false,\"error\":\"invalid_token\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
                break;
            }
            authed = true;
            struct timeval no_timeout = { 0, 0 }; // authenticated client may idle
            (void)setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &no_timeout, sizeof(no_timeout));
            release_pending_slot();
            pthread_mutex_lock(&g_client_mu);
            if (g_client_fd >= 0 && g_client_fd != fd) {
                (void)shutdown(g_client_fd, SHUT_RDWR);
            }
            g_client_fd = fd;
            pthread_mutex_unlock(&g_client_mu);

            char ok[160];
            snprintf(ok, sizeof(ok), "{\"ok\":true,\"event\":\"authed\",\"motor\":%d}\n", motor_read_angle());
            (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            continue;
        }

        if (strcmp(cmd, "ping") == 0) {
            const char *ok = "{\"ok\":true,\"pong\":true}\n";
            (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
        } else if (strcmp(cmd, "motor") == 0) {
            int angle = -1;
            if (!json_get_int(line, "angle", &angle) || !motor_set_angle(angle)) {
                const char *err = "{\"ok\":false,\"error\":\"motor_set_failed\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else {
                char ok[96];
                snprintf(ok, sizeof(ok), "{\"ok\":true,\"motor\":%d}\n", angle);
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
        } else if (strcmp(cmd, "motor_get") == 0) {
            char ok[96];
            snprintf(ok, sizeof(ok), "{\"ok\":true,\"motor\":%d}\n", motor_read_angle());
            (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
        } else if (strcmp(cmd, "ptt_mode") == 0) {
            bool en = false;
            if (!json_get_bool(line, "enabled", &en)) {
                const char *err = "{\"ok\":false,\"error\":\"missing_enabled\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else {
                pthread_mutex_lock(&g_client_mu);
                g_ptt_mode = en;
                pthread_mutex_unlock(&g_client_mu);
                if (!en) evdev_set_grab(false);
                char ok[96];
                snprintf(ok, sizeof(ok), "{\"ok\":true,\"ptt_mode\":%s}\n", en ? "true" : "false");
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
        } else if (strcmp(cmd, "sleep") == 0) {
            pthread_mutex_lock(&g_client_mu);
            g_ptt_mode = false;
            pthread_mutex_unlock(&g_client_mu);
            evdev_set_grab(false);
            (void)motor_set_angle(90);
            inject_power_click();
            const char *ok = "{\"ok\":true,\"cmd\":\"sleep\"}\n";
            (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
        } else if (strcmp(cmd, "sim_ptt") == 0) {
            char st[32] = {0};
            if (json_get_string(line, "state", st, sizeof(st))) {
                if (strcmp(st, "down") == 0) send_client_line("{\"event\":\"ptt_down\",\"simulated\":true}\n");
                else if (strcmp(st, "up") == 0) send_client_line("{\"event\":\"ptt_up\",\"duration_ms\":1200,\"simulated\":true}\n");
                else if (strcmp(st, "short") == 0) send_client_line("{\"event\":\"ptt_short\",\"simulated\":true}\n");
            }
            const char *ok = "{\"ok\":true,\"cmd\":\"sim_ptt\"}\n";
            (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
        } else if (strcmp(cmd, "ota_install") == 0) {
            char path[512] = {0};
            char want_sha[128] = {0};
            char got_sha[65] = {0};
            char staged[256] = {0};
            // Replies carry "cmd" so the app can report failures, not just success.
            if (!json_get_string(line, "path", path, sizeof(path)) ||
                !json_get_string(line, "sha256", want_sha, sizeof(want_sha)) ||
                !safe_ota_path(path)) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"invalid_ota_args\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else if (!stage_ota_copy(path, staged, sizeof(staged))) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"stage_failed\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else if (!sha256_file_hex(staged, got_sha) || strcasecmp(got_sha, want_sha) != 0) {
                (void)unlink(staged);
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"sha256_mismatch\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else if (!run_pm_install(staged)) {
                (void)unlink(staged);
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"pm_install_failed\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else {
                (void)unlink(staged);
                const char *ok = "{\"ok\":true,\"cmd\":\"ota_install\"}\n";
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
        } else {
            const char *err = "{\"ok\":false,\"error\":\"unknown_cmd\"}\n";
            (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
        }
    }

    fclose(fp);
    bool was_active = false;
    pthread_mutex_lock(&g_client_mu);
    if (g_client_fd == fd) {
        g_client_fd = -1;
        g_ptt_mode = false;
        was_active = true;
    }
    pthread_mutex_unlock(&g_client_mu);
    if (was_active) {
        evdev_set_grab(false);
        // Always privacy-park camera when active client disconnects
        (void)motor_set_angle(90);
    }
    close(fd);
}

static void *client_thread_fn(void *arg) {
    int cfd = (int)(intptr_t)arg;
    int one = 1;
    t_holds_pending_slot = true; // taken by the accept loop
    (void)setsockopt(cfd, SOL_SOCKET, SO_KEEPALIVE, &one, sizeof(one));
    struct timeval auth_timeout = { AUTH_TIMEOUT_S, 0 };
    (void)setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &auth_timeout, sizeof(auth_timeout));
    handle_client(cfd);
    release_pending_slot();
    return NULL;
}

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

int main(void) {
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN);

    generate_token();
    publish_tokens();
    (void)motor_set_angle(90);
    evdev_open_power_devices();
    uinput_init();

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) { perror("socket"); return 1; }
    int one = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(LISTEN_PORT);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        return 1;
    }
    if (listen(srv, 4) < 0) {
        perror("listen");
        return 1;
    }

    pthread_t tid;
    pthread_create(&tid, NULL, evdev_thread, NULL);

    fprintf(stderr, "r1-hw-daemon: listening on 127.0.0.1:%d (evdevs=%d, motor=%d)\n",
            LISTEN_PORT, g_ev_count, motor_read_angle());

    while (g_running) {
        struct pollfd p = { .fd = srv, .events = POLLIN, .revents = 0 };
        int rc = poll(&p, 1, 1000);
        if (rc > 0 && (p.revents & POLLIN)) {
            int cfd = accept4(srv, NULL, NULL, SOCK_CLOEXEC);
            if (cfd >= 0) {
                publish_tokens(); // app data may appear after boot; no-op once published
                if (!take_pending_slot()) {
                    close(cfd);
                    continue;
                }
                pthread_t ctid;
                if (pthread_create(&ctid, NULL, client_thread_fn, (void *)(intptr_t)cfd) == 0) {
                    pthread_detach(ctid);
                } else {
                    pthread_mutex_lock(&g_pending_mu);
                    g_pending_clients--;
                    pthread_mutex_unlock(&g_pending_mu);
                    close(cfd);
                }
            }
        }
    }

    evdev_set_grab(false);
    (void)motor_set_angle(90);
    if (g_uinput_fd >= 0) {
        ioctl(g_uinput_fd, UI_DEV_DESTROY);
        close(g_uinput_fd);
    }
    close(srv);
    pthread_join(tid, NULL);
    return 0;
}
