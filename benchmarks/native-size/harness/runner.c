// Starts each binary named on stdin ("<name> <invocations> <endpoint>" per line) as a fresh process, lets it
// serve that many invocations from the mock, and prints one line of JSON per run. It runs inside
// the Lambda image, which has curl but no scripting language that can read a precise clock.
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <fcntl.h>
#include <unistd.h>

extern char **environ;

int main(void) {
    char name[128], endpoint[128], path[256], command[256];
    int count;
    while (scanf("%127s %d %127s", name, &count, endpoint) == 3) {
        snprintf(command, sizeof command, "curl -sf -o /dev/null -X POST 'http://127.0.0.1:9000/control/start?n=%d'", count);
        if (system(command) != 0) return 1;

        setenv("AWS_ENDPOINT_URL", endpoint, 1);
        snprintf(path, sizeof path, "/bench/%s/bootstrap", name);
        char *args[] = {path, NULL};
        posix_spawn_file_actions_t files;
        posix_spawn_file_actions_init(&files);
        posix_spawn_file_actions_addopen(&files, 1, "/tmp/out", O_WRONLY | O_CREAT | O_TRUNC, 0644);
        posix_spawn_file_actions_adddup2(&files, 1, 2);

        struct timespec t;
        clock_gettime(CLOCK_MONOTONIC, &t);
        pid_t pid;
        if (posix_spawn(&pid, path, &files, NULL, args, environ) != 0) { perror(path); return 1; }
        posix_spawn_file_actions_destroy(&files);

        printf("{\"name\":\"%s\",\"endpoint\":\"%s\",\"start\":%lld,\"result\":", name, endpoint, t.tv_sec * 1000000000LL + t.tv_nsec);
        fflush(stdout);
        // Returns once the process polls for an event the run does not have, or after 30 seconds.
        snprintf(command, sizeof command, "curl -sf http://127.0.0.1:9000/control/result");
        if (system(command) != 0) printf("null");

        long peak = -1;
        snprintf(path, sizeof path, "/proc/%d/status", pid);
        FILE *status = fopen(path, "r");
        char line[256];
        while (status && fgets(line, sizeof line, status)) sscanf(line, "VmHWM: %ld", &peak);
        if (status) fclose(status);
        int exited = waitpid(pid, NULL, WNOHANG) != 0;
        if (!exited) { kill(pid, SIGKILL); waitpid(pid, NULL, 0); }
        printf(",\"vm_hwm_kb\":%ld,\"exited_early\":%d}\n", peak, exited);
        fflush(stdout);
        if (exited && system("head -c 1500 /tmp/out >&2") != 0) return 1;
    }
    return 0;
}
