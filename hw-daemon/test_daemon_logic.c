// Host-compilable unit tests for r1_hw_daemon motor bounds and JSON command parsing.
// Build & run on host: cc -Wall -Wextra -Werror -o test_daemon_logic test_daemon_logic.c && ./test_daemon_logic

#include <assert.h>
#include <ctype.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static bool motor_angle_valid(int angle) {
    return angle >= 0 && angle <= 180;
}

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

static void test_motor_bounds(void) {
    assert(!motor_angle_valid(-180));
    assert(!motor_angle_valid(-1));
    for (int a = 0; a <= 180; ++a) {
        assert(motor_angle_valid(a));
    }
    assert(!motor_angle_valid(181));
    assert(!motor_angle_valid(360));
}

static void test_motor_json(void) {
    char cmd[64] = {0};
    int angle = -999;

    const char *m1 = "{\"cmd\":\"motor\",\"angle\":135}\n";
    assert(json_get_string(m1, "cmd", cmd, sizeof(cmd)));
    assert(strcmp(cmd, "motor") == 0);
    assert(json_get_int(m1, "angle", &angle));
    assert(angle == 135);
    assert(motor_angle_valid(angle));

    const char *m2 = "{\"cmd\": \"motor\", \"angle\": -1}\n";
    assert(json_get_int(m2, "angle", &angle));
    assert(angle == -1);
    assert(!motor_angle_valid(angle));

    const char *m3 = "{\"cmd\":\"motor\",\"angle\":181}\n";
    assert(json_get_int(m3, "angle", &angle));
    assert(angle == 181);
    assert(!motor_angle_valid(angle));

    const char *m4 = "{\"cmd\":\"motor\"}\n";
    assert(!json_get_int(m4, "angle", &angle));
}

static void test_sleep_ptt_json(void) {
    char cmd[64] = {0};
    bool en = false;

    const char *s1 = "{\"cmd\":\"sleep_ptt\",\"enabled\":true}\n";
    assert(json_get_string(s1, "cmd", cmd, sizeof(cmd)));
    assert(strcmp(cmd, "sleep_ptt") == 0);
    assert(json_get_bool(s1, "enabled", &en));
    assert(en == true);

    const char *s2 = "{\"cmd\":\"sleep_ptt\",\"enabled\":false}\n";
    assert(json_get_bool(s2, "enabled", &en));
    assert(en == false);

    const char *s3 = "{\"cmd\":\"sleep_ptt\"}\n";
    assert(!json_get_bool(s3, "enabled", &en));

    const char *s4 = "{\"cmd\":\"sleep\",\"sleep_ptt\":true}\n";
    assert(json_get_string(s4, "cmd", cmd, sizeof(cmd)));
    assert(strcmp(cmd, "sleep") == 0);
    bool keep_sleep = false;
    assert(json_get_bool(s4, "sleep_ptt", &keep_sleep));
    assert(keep_sleep == true);

    const char *s5 = "{\"cmd\":\"sleep\"}\n";
    keep_sleep = false;
    assert(!json_get_bool(s5, "sleep_ptt", &keep_sleep));
    assert(keep_sleep == false);
}

int main(void) {
    test_motor_bounds();
    test_motor_json();
    test_sleep_ptt_json();
    printf("test_daemon_logic: all assertions passed\n");
    return 0;
}
