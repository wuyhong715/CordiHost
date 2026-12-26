// Local command client and newline-delimited MCP stdio transport.
// No shell evaluation, TCP listener, credentials or Android privileges.
#define _POSIX_C_SOURCE 200809L
#include <arpa/inet.h>
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

enum { LIMIT = 65536 };
static unsigned char data[LIMIT + 2];

static int transfer(int fd, void *p, size_t n, int sending) {
    unsigned char *b = p;
    while (n) {
        ssize_t count = sending ? write(fd, b, n) : read(fd, b, n);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return -1;
        b += count;
        n -= (size_t)count;
    }
    return 0;
}

static int call(size_t bytes) {
    const char *name = getenv("CORDI_SOCKET");
    if (!name || !*name) name = "/run/user/1000/cordi.sock";
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t length = strlen(name);
    if (length >= sizeof(addr.sun_path)) return -1;
    memcpy(addr.sun_path, name, length + 1);
    if (*name == '@') addr.sun_path[0] = 0;
    else length++;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd == -1) return -1;
    uint32_t header = htonl((uint32_t)bytes);
    int result = -1;
    if (connect(fd, (struct sockaddr *)&addr, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + length)) ||
        transfer(fd, &header, sizeof(header), 1) || transfer(fd, data, bytes, 1) ||
        transfer(fd, &header, sizeof(header), 0)) goto end;
    bytes = ntohl(header);
    if (!bytes || bytes > LIMIT || transfer(fd, data, bytes, 0)) goto end;
    if (data[0] == 2) { result = 0; goto end; } // JSON-RPC notification
    if (data[0] > 1) goto end;
    result = data[0];
    FILE *out = result ? stderr : stdout;
    if (bytes > 1) {
        fwrite(data + 1, 1, bytes - 1, out);
        if (data[bytes - 1] != '\n') fputc('\n', out);
        fflush(out);
    }
end:
    close(fd);
    return result;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    int result = 0;
    if (argc == 2 && !strcmp(argv[1], "mcp")) {
        while (fgets((char *)data + 1, LIMIT + 1, stdin)) {
            size_t n = strcspn((char *)data + 1, "\r\n");
            if (n == LIMIT) { fputs("MCP line exceeds 65535 bytes\n", stderr); return 2; }
            if (n == 0) continue;
            data[0] = 'J';
            result = call(n + 1);
            if (result) break;
        }
    } else {
        data[0] = 'C';
        size_t n = 1;
        for (int i = 1; i < argc; i++) {
            size_t len = strlen(argv[i]);
            if (len + 1 > LIMIT - n) { fputs("Arguments too long\n", stderr); return 2; }
            if (i > 1) data[n++] = 0;
            memcpy(data + n, argv[i], len);
            n += len;
        }
        result = call(n);
    }
    if (result < 0) {
        fputs("CordiHost bridge unavailable. Check the active session.\n", stderr);
        return 2;
    }
    return result;
}
