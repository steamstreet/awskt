// Starts each function named on stdin ("<name> <invocations> <endpoint>" per line) as a fresh
// process, lets it serve that many invocations from the mock, and prints one line of JSON per run.
// It runs inside the Lambda images, which have no scripting language with a precise clock.
//
// A native function is /bench/<name>/bootstrap. A JVM one is a package directory,
// /bench/<name>/package, started by the image's own /var/runtime/bootstrap.
#include <arpa/inet.h>
#include <fcntl.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

// Sends one request to the mock and copies the response's body to `out`, if there is one. A socket
// rather than curl, whose own CPU time would come out of the container's quota as the process starts.
static int request(const char *method, const char *path, FILE *out) {
    struct sockaddr_in to = {.sin_family = AF_INET, .sin_port = htons(9000)};
    inet_pton(AF_INET, "127.0.0.1", &to.sin_addr);
    int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (connect(s, (struct sockaddr *)&to, sizeof to) != 0) return -1;
    dprintf(s, "%s %s HTTP/1.1\r\nHost: mock\r\nConnection: close\r\nContent-Length: 0\r\n\r\n", method, path);
    FILE *in = fdopen(s, "r");
    char line[512];
    while (fgets(line, sizeof line, in) && strcmp(line, "\r\n") != 0) {}
    int c;
    while ((c = fgetc(in)) != EOF) if (out) fputc(c, out);
    fclose(in);
    return 0;
}

int main(void) {
    char name[128], endpoint[128], path[256];
    int count;
    while (scanf("%127s %d %127s", name, &count, endpoint) == 3) {
        snprintf(path, sizeof path, "/control/start?n=%d", count);
        if (request("POST", path, NULL) != 0) { perror("mock"); return 1; }

        setenv("AWS_ENDPOINT_URL", endpoint, 1);
        snprintf(path, sizeof path, "/bench/%s/package", name);
        if (access(path, F_OK) == 0) {
            setenv("LAMBDA_TASK_ROOT", path, 1);
            if (chdir(path) != 0) return 1;
            strcpy(path, "/var/runtime/bootstrap");
        } else {
            snprintf(path, sizeof path, "/bench/%s/bootstrap", name);
        }
        char *args[] = {path, NULL};
        posix_spawn_file_actions_t files;
        posix_spawn_file_actions_init(&files);
        posix_spawn_file_actions_addopen(&files, 1, "/tmp/out", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        posix_spawn_file_actions_adddup2(&files, 1, 2);
        // Lets a CPU quota refill, so that no start pays for the run before it.
        usleep(120000);

        struct timespec t;
        clock_gettime(CLOCK_MONOTONIC, &t);
        pid_t pid;
        if (posix_spawn(&pid, path, &files, NULL, args, environ) != 0) { perror(path); return 1; }
        posix_spawn_file_actions_destroy(&files);

        printf("{\"name\":\"%s\",\"endpoint\":\"%s\",\"start\":%lld,\"result\":", name, endpoint, t.tv_sec * 1000000000LL + t.tv_nsec);
        // Returns once the process polls for an event the run does not have, or after 60 seconds.
        if (request("GET", "/control/result", stdout) != 0) printf("null");

        long peak = -1;
        snprintf(path, sizeof path, "/proc/%d/status", pid);
        FILE *status = fopen(path, "r");
        char line[256];
        while (status && fgets(line, sizeof line, status)) sscanf(line, "VmHWM: %ld", &peak);
        if (status) fclose(status);
        // The command line shows the flags the managed Java runtime chose.
        snprintf(path, sizeof path, "/proc/%d/cmdline", pid);
        FILE *command = fopen(path, "r");
        printf(",\"command\":\"");
        for (int c; command && (c = fgetc(command)) != EOF;) putchar(c == 0 || c == '"' || c == '\\' ? ' ' : c);
        if (command) fclose(command);
        int exited = waitpid(pid, NULL, WNOHANG) != 0;
        if (!exited) { kill(pid, SIGKILL); waitpid(pid, NULL, 0); }
        printf("\",\"vm_hwm_kb\":%ld,\"exited_early\":%d}\n", peak, exited);
        fflush(stdout);
        if (exited && system("head -c 1500 /tmp/out >&2") != 0) return 1;
    }
    return 0;
}
