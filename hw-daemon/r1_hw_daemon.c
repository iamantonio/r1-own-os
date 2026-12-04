// r1_hw_daemon.c — Root hardware mediation daemon for Rabbit R1 (arm64-v8a)
//
// Responsibilities:
// 1. Controls rotating camera stepper motor (/sys/devices/platform/step_motor_ms35774/orientation)
//    with automatic privacy parking (90 deg) on client disconnect or exit.
// 2. Intercepts physical side button (KEY_POWER on /dev/input/event0 & event1) via EVIOCGRAB
//    ONLY while an authenticated client has explicitly enabled ptt_mode (i.e. screen on & foreground).
//    Short press (<250ms) emits ptt_short; hold (>=250ms) emits ptt_down / ptt_up; >=5000ms aborts
//    grab as a safety release. Can also inject KEY_POWER via /dev/uinput for screen sleep.
// 3. Installs SHA-256 verified OTA APKs the launcher streams to it, via `pm install -S`.
//
// Transport: NDJSON over loopback TCP 127.0.0.1:17771 (SELinux-safe for unprivileged app).
// Only the launcher is accepted: the kernel's socket table (/proc/net/tcp{,6}) says which uid
// owns the connecting socket, and it must be com.av.r1.home's (packages.list). No token file:
// the daemon runs in its own enforcing SELinux domain and never touches the app's files.
// Unauthenticated connections are capped and time out.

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
// Largest OTA APK accepted; it is read into memory once, hashed, then piped to pm.
#define MAX_OTA_BYTES (64u * 1024u * 1024u)
#define PM_TIMEOUT_MS 120000
#define AUTH_TIMEOUT_S 10
#define MAX_PENDING_CLIENTS 4
#define HOLD_THRESHOLD_MS 250
#define SAFETY_RELEASE_MS 10000
#define MAX_EVDEVS 4

static volatile sig_atomic_t g_running = 1;

static pthread_mutex_t g_client_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_client_fd = -1;
static bool g_ptt_mode = false;
static bool g_sleep_ptt = false;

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

// ---- Who is connecting -----------------------------------------------------
//
// Only the launcher may use the daemon. Instead of a shared secret in a file
// (which needed root to write into the app's private folder, something SELinux
// forbids this domain), the daemon asks the kernel who owns the connecting
// socket: /proc/net/tcp{,6} lists each local TCP socket with its owner uid.
// That uid must be com.av.r1.home's, from /data/system/packages.list.

#define APP_PACKAGE "com.av.r1.home"

static bool launcher_uid(uid_t *out) {
    FILE *f = fopen("/data/system/packages.list", "re");
    if (!f) return false;
    char line[1024];
    bool found = false;
    size_t n = strlen(APP_PACKAGE);
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, APP_PACKAGE, n) == 0 && line[n] == ' ') {
            unsigned long uid = strtoul(line + n + 1, NULL, 10);
            if (uid >= 10000) { *out = (uid_t)uid; found = true; }
            break;
        }
    }
    fclose(f);
    return found;
}

// Owner uid of the ESTABLISHED loopback client socket whose local port is
// `client_port` and remote port is our LISTEN_PORT (IPv4, or the IPv4-mapped
// IPv6 form Java uses). Both ends must be 127.0.0.1 and the row must have an
// inode (a live socket, not a TIME_WAIT leftover).
static bool is_loopback_hex(const char *addr) {
    return strcmp(addr, "0100007F") == 0 || strcmp(addr, "0000000000000000FFFF00000100007F") == 0;
}

static bool peer_uid(unsigned client_port, uid_t *out) {
    const char *tables[] = { "/proc/net/tcp6", "/proc/net/tcp" };
    for (int t = 0; t < 2; ++t) {
        FILE *f = fopen(tables[t], "re");
        if (!f) continue;
        char line[512];
        bool found = false;
        if (!fgets(line, sizeof(line), f)) { fclose(f); continue; } // header
        while (fgets(line, sizeof(line), f)) {
            char local[64], remote[64];
            unsigned st, txq, rxq, tr, tm, retr, uid, timeout;
            unsigned long inode;
            if (sscanf(line, " %*u: %63s %63s %x %x:%x %x:%x %x %u %u %lu",
                       local, remote, &st, &txq, &rxq, &tr, &tm, &retr, &uid, &timeout, &inode) != 11) continue;
            if (st != 0x01 || inode == 0) continue; // TCP_ESTABLISHED, live socket
            char *lp = strrchr(local, ':'), *rp = strrchr(remote, ':');
            if (!lp || !rp) continue;
            *lp = '\0';
            *rp = '\0';
            if (!is_loopback_hex(local) || !is_loopback_hex(remote)) continue;
            if (strtoul(lp + 1, NULL, 16) == client_port && strtoul(rp + 1, NULL, 16) == LISTEN_PORT) {
                *out = (uid_t)uid;
                found = true;
                break;
            }
        }
        fclose(f);
        if (found) return true;
    }
    return false;
}

static bool loopback_peer_port(int fd, unsigned *port) {
    struct sockaddr_in peer;
    socklen_t len = sizeof(peer);
    if (getpeername(fd, (struct sockaddr *)&peer, &len) != 0 || peer.sin_family != AF_INET) return false;
    if (peer.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) return false;
    *port = ntohs(peer.sin_port);
    return true;
}

// True if the TCP peer on fd is the launcher.
static bool peer_is_launcher(int fd) {
    unsigned port, again;
    uid_t want, got;
    if (!loopback_peer_port(fd, &port)) return false;
    if (!launcher_uid(&want) || !peer_uid(port, &got) || got != want) return false;
    // Still the same connection after the lookup (not reset and reused meanwhile).
    return loopback_peer_port(fd, &again) && again == port;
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
    if (angle < 0 || angle > 180) return false;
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
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "r1-hw-daemon: /dev/uinput open failed (%s); screen sleep is unavailable\n", strerror(errno));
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
        // No shell fallback: the daemon's SELinux domain may not run `input`.
        fprintf(stderr, "r1-hw-daemon: /dev/uinput unavailable; cannot sleep the screen\n");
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
            g_sleep_ptt = false;
        }
    }
    pthread_mutex_unlock(&g_client_mu);
}

// ---- evdev KEY_POWER grab & thread -----------------------------------------

static void evdev_open_power_devices(void) {
    const char *candidates[] = { "/dev/input/event0", "/dev/input/event1" };
    for (int i = 0; i < 2 && g_ev_count < MAX_EVDEVS; ++i) {
        int fd = open(candidates[i], O_RDONLY | O_NONBLOCK | O_CLOEXEC);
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

        bool want_grab = false;
        bool is_sleep_grab = false;
        pthread_mutex_lock(&g_client_mu);
        if (g_client_fd >= 0 && g_ptt_mode) {
            want_grab = true;
            is_sleep_grab = false;
        } else if (g_client_fd >= 0 && g_sleep_ptt && g_uinput_fd >= 0) {
            want_grab = true;
            is_sleep_grab = true;
        }
        pthread_mutex_unlock(&g_client_mu);

        if (!want_grab) {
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
                        } else if (is_sleep_grab) {
                            evdev_set_grab(false);
                            inject_power_click();
                            pthread_mutex_lock(&g_client_mu);
                            g_sleep_ptt = false;
                            pthread_mutex_unlock(&g_client_mu);
                            is_sleep_grab = false;
                            send_client_line("{\"event\":\"ptt_wake_short\"}\n");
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
            int64_t safety_ms = is_sleep_grab ? 5000 : SAFETY_RELEASE_MS;
            if (!hold_emitted && elapsed >= HOLD_THRESHOLD_MS) {
                hold_emitted = true;
                if (is_sleep_grab) {
                    inject_power_click();
                    send_client_line("{\"event\":\"ptt_wake_down\"}\n");
                } else {
                    send_client_line("{\"event\":\"ptt_down\"}\n");
                }
            } else if (elapsed >= safety_ms) {
                // Hard safety release: never swallow a long power hold
                pressed = false;
                hold_emitted = false;
                evdev_set_grab(false);
                pthread_mutex_lock(&g_client_mu);
                g_sleep_ptt = false;
                g_ptt_mode = false;
                pthread_mutex_unlock(&g_client_mu);
                send_client_line("{\"event\":\"ptt_cancel\",\"reason\":\"safety_release\"}\n");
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

// The launcher streams the APK over the authenticated socket; those exact bytes
// are hashed and piped to `pm install -S`, so nothing can swap them between the
// SHA-256 check and the install, and the daemon never opens the app's files.
static uint8_t *read_stream(FILE *fp, size_t len) {
    if (len == 0 || len > MAX_OTA_BYTES) return NULL;
    uint8_t *buf = malloc(len);
    if (!buf) return NULL;
    if (fread(buf, 1, len, fp) != len) { free(buf); return NULL; }
    return buf;
}

static bool write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, buf, len);
        if (n < 0) { if (errno == EINTR) continue; return false; }
        buf += n; len -= (size_t)n;
    }
    return true;
}

static void sha256_hex(const uint8_t *data, size_t len, char out_hex[65]) {
    sha256_ctx ctx;
    uint8_t hash[32];
    static const char hex[] = "0123456789abcdef";
    sha256_init(&ctx);
    sha256_update(&ctx, data, len);
    sha256_final(&ctx, hash);
    for (int i = 0; i < 32; ++i) {
        out_hex[i*2] = hex[hash[i] >> 4];
        out_hex[i*2+1] = hex[hash[i] & 0xf];
    }
    out_hex[64] = '\0';
}

static bool run_pm_install_bytes(const uint8_t *apk, size_t len) {
    int p[2];
    if (pipe2(p, O_CLOEXEC) != 0) return false; // dup2 onto stdin clears it for pm
    pid_t pid = fork();
    if (pid < 0) { close(p[0]); close(p[1]); return false; }
    if (pid == 0) {
        dup2(p[0], STDIN_FILENO);
        close(p[0]);
        close(p[1]);
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        char size[32];
        snprintf(size, sizeof(size), "%zu", len);
        execl("/system/bin/pm", "pm", "install", "-r", "--user", "0", "-S", size, (char *)NULL);
        _exit(127);
    }
    close(p[0]);
    bool wrote = write_all(p[1], (const char *)apk, len);
    close(p[1]);
    // Bounded: while pm runs nothing else is read from the launcher (e.g. the
    // ptt_mode:false sent at screen-off), so a stuck install must not hang us.
    int status = 0;
    for (int waited_ms = 0;; waited_ms += 100) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid) break;
        if (r < 0) return false;
        if (waited_ms >= PM_TIMEOUT_MS) {
            kill(pid, SIGKILL);
            (void)waitpid(pid, &status, 0);
            fprintf(stderr, "r1-hw-daemon: pm install timed out\n");
            return false;
        }
        usleep(100000);
    }
    return wrote && WIFEXITED(status) && WEXITSTATUS(status) == 0;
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
    FILE *fp = fdopen(fcntl(fd, F_DUPFD_CLOEXEC, 0), "r");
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
            // Any token an older launcher sends is ignored: the socket's owner decides.
            if (!peer_is_launcher(fd)) {
                const char *err = "{\"ok\":false,\"error\":\"not_launcher\"}\n";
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
                g_ptt_mode = false;
                g_sleep_ptt = false;
            }
            g_client_fd = fd;
            pthread_mutex_unlock(&g_client_mu);

            char ok[160];
            snprintf(ok, sizeof(ok), "{\"ok\":true,\"event\":\"authed\",\"motor\":%d,\"caps\":[\"ota_stream\",\"motor_gimbal\",\"sleep_ptt\"]}\n", motor_read_angle());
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
                bool should_ungrab = (!en && !g_sleep_ptt);
                pthread_mutex_unlock(&g_client_mu);
                if (should_ungrab) evdev_set_grab(false);
                char ok[96];
                snprintf(ok, sizeof(ok), "{\"ok\":true,\"ptt_mode\":%s}\n", en ? "true" : "false");
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
        } else if (strcmp(cmd, "sleep_ptt") == 0) {
            bool en = false;
            if (!json_get_bool(line, "enabled", &en)) {
                const char *err = "{\"ok\":false,\"error\":\"missing_enabled\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else if (en && g_uinput_fd < 0) {
                pthread_mutex_lock(&g_client_mu);
                g_sleep_ptt = false;
                pthread_mutex_unlock(&g_client_mu);
                const char *err = "{\"ok\":false,\"error\":\"uinput_unavailable\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else {
                pthread_mutex_lock(&g_client_mu);
                g_sleep_ptt = en;
                bool should_ungrab = (!en && !g_ptt_mode);
                pthread_mutex_unlock(&g_client_mu);
                if (should_ungrab) evdev_set_grab(false);
                char ok[96];
                snprintf(ok, sizeof(ok), "{\"ok\":true,\"sleep_ptt\":%s}\n", en ? "true" : "false");
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
        } else if (strcmp(cmd, "sleep") == 0) {
            pthread_mutex_lock(&g_client_mu);
            g_ptt_mode = false;
            g_sleep_ptt = false;
            pthread_mutex_unlock(&g_client_mu);
            evdev_set_grab(false);
            (void)motor_set_angle(90);
            inject_power_click();
            bool keep_sleep = false;
            if (json_get_bool(line, "sleep_ptt", &keep_sleep) && keep_sleep && g_uinput_fd >= 0) {
                usleep(120000);
                pthread_mutex_lock(&g_client_mu);
                g_sleep_ptt = true;
                pthread_mutex_unlock(&g_client_mu);
            }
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
        } else if (strcmp(cmd, "ota_install_stream") == 0) {
            // {"cmd":"ota_install_stream","sha256":"...","size":N}\n, then N raw bytes.
            char want_sha[128] = {0};
            char got_sha[65] = {0};
            int size = 0;
            uint8_t *apk = NULL;
            // Replies carry "cmd" so the app can report failures, not just success.
            if (!json_get_string(line, "sha256", want_sha, sizeof(want_sha)) ||
                !json_get_int(line, "size", &size) || size <= 0 || (unsigned)size > MAX_OTA_BYTES) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"invalid_ota_args\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
                break; // the payload that follows can't be skipped safely
            }
            if ((apk = read_stream(fp, (size_t)size)) == NULL) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"read_failed\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
                break;
            }
            sha256_hex(apk, (size_t)size, got_sha);
            if (strcasecmp(got_sha, want_sha) != 0) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"sha256_mismatch\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else if (!run_pm_install_bytes(apk, (size_t)size)) {
                const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"pm_install_failed\"}\n";
                (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
            } else {
                const char *ok = "{\"ok\":true,\"cmd\":\"ota_install\"}\n";
                (void)send(fd, ok, strlen(ok), MSG_NOSIGNAL);
            }
            free(apk);
        } else if (strcmp(cmd, "ota_install") == 0) {
            // Path-based installs need this daemon to open the app's files, which its
            // SELinux domain may not; launchers that stream use ota_install_stream.
            const char *err = "{\"ok\":false,\"cmd\":\"ota_install\",\"error\":\"use_ota_install_stream\"}\n";
            (void)send(fd, err, strlen(err), MSG_NOSIGNAL);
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
        g_sleep_ptt = false;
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

    (void)motor_set_angle(90);
    evdev_open_power_devices();
    uinput_init();

    int srv = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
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
