// Standalone, unprivileged PTY owner. Runs only as the app uid.
// Input frames: big-endian uint16 size + data. Size 0 means cols,rows (two u16).
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>

static int read_all(int fd, unsigned char *p, size_t size) {
    while (size) {
        ssize_t n = read(fd, p, size);
        if (n == -1 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        size -= n;
    }
    return 0;
}

static int write_all(int fd, const unsigned char *p, size_t size) {
    while (size) {
        ssize_t n = write(fd, p, size);
        if (n == -1 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        size -= n;
    }
    return 0;
}

static unsigned u16(const unsigned char *p) {
    return ((unsigned)p[0] << 8) | p[1];
}

static int receive(int master) {
    unsigned char buffer[4096];
    if (read_all(0, buffer, 2)) return -1;
    unsigned len = u16(buffer);
    if (len > sizeof(buffer)) return -1;
    if (len) {
        if (read_all(0, buffer, len)) return -1;
        return write_all(master, buffer, len);
    }
    if (read_all(0, buffer, 4)) return -1;
    unsigned cols = u16(buffer), rows = u16(buffer + 2);
    if (cols < 1 || rows < 1 || cols > 512 || rows > 256) return -1;
    struct winsize w = {.ws_col = cols, .ws_row = rows};
    return ioctl(master, TIOCSWINSZ, &w);
}

int main(int argc, char **argv) {
    if (getuid() < 10000) return 64;
    if (argc == 3 && !strcmp(argv[2], "--list")) {
        execl(argv[1], "busybox", "--list", (char *)NULL);
        return 65;
    }
    if (argc < 2) return 64;
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    char name[PATH_MAX];
    if (master < 0 || grantpt(master) || unlockpt(master) ||
        ptsname_r(master, name, sizeof(name))) return 66;
    int slave = open(name, O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (slave < 0) return 67;
    struct winsize w = {.ws_col = 80, .ws_row = 24};
    if (ioctl(master, TIOCSWINSZ, &w) == -1) return 68;
    pid_t pid = fork();
    if (pid == -1) return 69;
    if (!pid) {
        close(master);
        if (setsid() == -1 || ioctl(slave, TIOCSCTTY, 0) == -1 ||
            prctl(PR_SET_PDEATHSIG, SIGHUP) == -1) _exit(70);
        for (int i = 0; i < 3; ++i) if (dup2(slave, i) == -1) _exit(71);
        close(slave);
        if (argc >= 3) {
            execv(argv[1], &argv[1]);
            _exit(72);
        }
        if (strcmp(argv[1], "/system/bin/sh") != 0) {
            execl(argv[1], "busybox", "ash", "-i", (char *)NULL);
        }
        execl("/system/bin/sh", "sh", "-i", (char *)NULL);
        _exit(72);
    }
    close(slave);
    signal(SIGPIPE, SIG_IGN);
    struct pollfd fds[2] = {{master, POLLIN, 0}, {0, POLLIN, 0}};
    for (;;) {
        int n = poll(fds, 2, -1);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) break;
        if (fds[0].revents) {
            unsigned char buffer[8192];
            ssize_t len = read(master, buffer, sizeof(buffer));
            if (len < 0 && errno == EINTR) continue;
            if (len <= 0 || write_all(1, buffer, len)) break;
        }
        if (fds[1].revents && receive(master)) break;
    }
    close(master);
    int status;
    while (waitpid(pid, &status, 0) == -1) if (errno != EINTR) return 73;
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}
