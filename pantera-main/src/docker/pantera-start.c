/**
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */

/*
 * pantera-start: the entrypoint of the Pantera image, which has no shell.
 *
 * It does what the `sh -c` command of the earlier images did before it ran
 * Java, then runs the command it is given (the image's CMD) in its own place,
 * so the JVM stays process 1:
 *
 *  1. ULIMIT_NOFILE and ULIMIT_NPROC, as `ulimit -n $ULIMIT_NOFILE ||
 *     ulimit -n $(ulimit -Hn)`: soft and hard limit become the value (its
 *     first word); when that is refused (above the hard limit, not a number),
 *     both become the hard limit. An empty or unset variable changes nothing.
 *  2. It prints "Ulimits - nofile: <soft> nproc: <soft>".
 *  3. In JVM_ARGS, the first "-XX:HeapDumpPath=<path>.hprof" of each line
 *     gets "-<yyyymmdd>-<HHMMSS>-<host>" before ".hprof" (the earlier
 *     sed -E 's#(-XX:HeapDumpPath=[^ ]*)[.]hprof#\1-<time>-<host>.hprof#'):
 *     the JVM never overwrites a dump, so a dump of an earlier start must not
 *     have the name. A set JVM_ARGS is exported with the new value.
 *  4. Every argument that is exactly "$JVM_ARGS" becomes the words of
 *     JVM_ARGS, as an unquoted $JVM_ARGS in sh: fields split at spaces, tabs
 *     and newlines (quotes are kept as characters), then pathname expansion
 *     of a field with a *, ? or [ that no backslash escapes; a pattern that
 *     matches no file stays as it is.
 *
 * Run as pantera-health (a link to this program) it is the image's health
 * probe, since the image has no curl: GET of an http:// URL whose host is a
 * numeric IPv4 or IPv6 address or localhost, no name lookup (default
 * http://127.0.0.1:8080/.health); exit 0 for a 2xx answer, 1 for anything
 * else: another answer, no answer within 10 seconds, no connection or a URL
 * it does not take. Docker reserves the health check exit code 2.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <glob.h>
#include <netinet/in.h>
#include <regex.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static const char PLACEHOLDER[] = "$JVM_ARGS";
static const char DUMP_PATH[] = "(-XX:HeapDumpPath=[^ ]*)[.]hprof";
static const char DEFAULT_HEALTH_URL[] = "http://127.0.0.1:8080/.health";
static const unsigned HEALTH_TIMEOUT_SECONDS = 10;
/* Any failure of the probe; Docker reserves the health check exit code 2. */
static const int UNHEALTHY = 1;

/* A growing list of strings. */
struct words {
    char **items;
    size_t len;
    size_t cap;
};

static void out_of_memory(void) {
    fputs("pantera-start: out of memory\n", stderr);
    exit(125);
}

static char *copy(const char *text, size_t len) {
    char *result = strndup(text, len);
    if (result == NULL) {
        out_of_memory();
    }
    return result;
}

static void push(struct words *list, char *item) {
    if (list->len + 1 >= list->cap) {
        size_t cap = list->cap == 0 ? 16 : list->cap * 2;
        char **items = realloc(list->items, cap * sizeof(char *));
        if (items == NULL) {
            out_of_memory();
        }
        list->items = items;
        list->cap = cap;
    }
    list->items[list->len++] = item;
    list->items[list->len] = NULL;
}

static int blank(char c) {
    return c == ' ' || c == '\t' || c == '\n';
}

/* Whether sh would expand the field: a *, ? or [ that no backslash escapes. */
static int pattern(const char *field) {
    for (const char *at = field; *at != '\0'; ++at) {
        if (*at == '\\') {
            if (*++at == '\0') {
                break;
            }
        } else if (*at == '*' || *at == '?' || *at == '[') {
            return 1;
        }
    }
    return 0;
}

/*
 * Adds the words of an unquoted ${text} in sh to the list: fields at blanks,
 * then pathname expansion. A pattern that matches nothing stays as it is.
 */
static void expand(const char *text, struct words *list) {
    const char *at = text == NULL ? "" : text;
    while (*at != '\0') {
        while (blank(*at)) {
            ++at;
        }
        if (*at == '\0') {
            break;
        }
        const char *start = at;
        while (*at != '\0' && !blank(*at)) {
            ++at;
        }
        char *field = copy(start, (size_t) (at - start));
        if (pattern(field)) {
            glob_t found;
            if (glob(field, GLOB_NOCHECK, NULL, &found) == 0) {
                for (size_t idx = 0; idx < found.gl_pathc; ++idx) {
                    push(list, copy(found.gl_pathv[idx], strlen(found.gl_pathv[idx])));
                }
                globfree(&found);
                free(field);
                continue;
            }
            globfree(&found);
        }
        push(list, field);
    }
}

/* The value of `ulimit -n <word>`: 0 when it takes the word, -1 when not. */
static int limit_of(const char *word, rlim_t *value) {
    if (strcmp(word, "unlimited") == 0) {
        *value = RLIM_INFINITY;
        return 0;
    }
    if (*word == '\0') {
        return -1;
    }
    rlim_t result = 0;
    for (const char *digit = word; *digit != '\0'; ++digit) {
        if (*digit < '0' || *digit > '9') {
            return -1;
        }
        rlim_t add = (rlim_t) (*digit - '0');
        if (result > (RLIM_INFINITY - 1 - add) / 10) {
            return -1;
        }
        result = result * 10 + add;
    }
    *value = result;
    return 0;
}

/* `ulimit -X ${variable} || ulimit -X $(ulimit -HX) || true`. */
static void raise_limit(int resource, const char *variable) {
    struct words value = {0};
    expand(getenv(variable), &value);
    if (value.len == 0) {
        return;
    }
    struct rlimit limit;
    rlim_t wanted;
    if (limit_of(value.items[0], &wanted) == 0) {
        limit.rlim_cur = wanted;
        limit.rlim_max = wanted;
        if (setrlimit(resource, &limit) == 0) {
            return;
        }
    }
    if (getrlimit(resource, &limit) == 0) {
        limit.rlim_cur = limit.rlim_max;
        (void) setrlimit(resource, &limit);
    }
}

/* The soft limit as `ulimit -n` prints it. */
static void print_limit(int resource, char *buffer, size_t size) {
    struct rlimit limit;
    if (getrlimit(resource, &limit) != 0) {
        snprintf(buffer, size, "?");
    } else if (limit.rlim_cur == RLIM_INFINITY) {
        snprintf(buffer, size, "unlimited");
    } else {
        snprintf(buffer, size, "%llu", (unsigned long long) limit.rlim_cur);
    }
}

/* Appends len bytes of text to a growing string. */
static void append(char **text, size_t *len, const char *more, size_t count) {
    char *grown = realloc(*text, *len + count + 1);
    if (grown == NULL) {
        out_of_memory();
    }
    memcpy(grown + *len, more, count);
    *len += count;
    grown[*len] = '\0';
    *text = grown;
}

/*
 * JVM_ARGS with "-<time>-<host>" before the ".hprof" of the first dump path
 * of each line, without trailing newlines (as a command substitution).
 */
static char *renamed_dumps(const char *args) {
    regex_t pattern;
    if (regcomp(&pattern, DUMP_PATH, REG_EXTENDED) != 0) {
        fputs("pantera-start: cannot compile the dump path pattern\n", stderr);
        exit(125);
    }
    time_t now = time(NULL);
    struct tm local;
    char stamp[32] = "";
    tzset();
    if (localtime_r(&now, &local) != NULL) {
        strftime(stamp, sizeof(stamp), "%Y%m%d-%H%M%S", &local);
    }
    char host[256] = "";
    if (gethostname(host, sizeof(host) - 1) != 0) {
        host[0] = '\0';
    }
    char *result = NULL;
    size_t len = 0;
    append(&result, &len, "", 0);
    const char *line = args;
    for (;;) {
        const char *end = strchr(line, '\n');
        size_t count = end == NULL ? strlen(line) : (size_t) (end - line);
        char *text = copy(line, count);
        regmatch_t match[2];
        if (regexec(&pattern, text, 2, match, 0) == 0) {
            append(&result, &len, text, (size_t) match[1].rm_eo);
            append(&result, &len, "-", 1);
            append(&result, &len, stamp, strlen(stamp));
            append(&result, &len, "-", 1);
            append(&result, &len, host, strlen(host));
            append(&result, &len, ".hprof", 6);
            append(&result, &len, text + match[0].rm_eo, strlen(text + match[0].rm_eo));
        } else {
            append(&result, &len, text, count);
        }
        free(text);
        if (end == NULL) {
            break;
        }
        append(&result, &len, "\n", 1);
        line = end + 1;
    }
    regfree(&pattern);
    while (len > 0 && result[len - 1] == '\n') {
        result[--len] = '\0';
    }
    return result;
}

static int usage(void) {
    fputs("usage: pantera-start <program> [<argument>...]\n", stderr);
    return 2;
}

static int start(int argc, char **argv) {
    if (argc < 2) {
        return usage();
    }
    raise_limit(RLIMIT_NOFILE, "ULIMIT_NOFILE");
    raise_limit(RLIMIT_NPROC, "ULIMIT_NPROC");
    char nofile[32];
    char nproc[32];
    print_limit(RLIMIT_NOFILE, nofile, sizeof(nofile));
    print_limit(RLIMIT_NPROC, nproc, sizeof(nproc));
    printf("Ulimits - nofile: %s nproc: %s\n", nofile, nproc);
    const char *given = getenv("JVM_ARGS");
    char *args = renamed_dumps(given == NULL ? "" : given);
    if (given != NULL && setenv("JVM_ARGS", args, 1) != 0) {
        out_of_memory();
    }
    struct words command = {0};
    for (int idx = 1; idx < argc; ++idx) {
        if (strcmp(argv[idx], PLACEHOLDER) == 0) {
            expand(args, &command);
        } else {
            push(&command, argv[idx]);
        }
    }
    fflush(stdout);
    if (command.len == 0) {
        /* Every argument was "$JVM_ARGS", and JVM_ARGS has no words. */
        return usage();
    }
    execvp(command.items[0], command.items);
    int failure = errno;
    fprintf(stderr, "pantera-start: cannot run %s: %s\n", command.items[0], strerror(failure));
    return failure == ENOENT ? 127 : 126;
}

static void health_timeout(int signal) {
    (void) signal;
    static const char message[] = "pantera-health: no answer in time\n";
    ssize_t ignored = write(STDERR_FILENO, message, sizeof(message) - 1);
    (void) ignored;
    _exit(UNHEALTHY);
}

static int health(int argc, char **argv) {
    if (argc > 2) {
        fputs("usage: pantera-health [http://<numeric address or localhost>[:<port>][/<path>]]\n", stderr);
        return UNHEALTHY;
    }
    const char *url = argc == 2 ? argv[1] : DEFAULT_HEALTH_URL;
    if (strncmp(url, "http://", 7) != 0) {
        fprintf(stderr, "pantera-health: %s: only http:// URLs are probed\n", url);
        return UNHEALTHY;
    }
    const char *authority = url + 7;
    const char *path = strchr(authority, '/');
    size_t authority_len = path == NULL ? strlen(authority) : (size_t) (path - authority);
    char *hostport = copy(authority, authority_len);
    char *host = hostport;
    char *port_text = NULL;
    if (*host == '[') {
        char *close = strchr(host, ']');
        if (close == NULL) {
            fprintf(stderr, "pantera-health: %s: unreadable address\n", url);
            return UNHEALTHY;
        }
        *close = '\0';
        ++host;
        if (close[1] == ':') {
            port_text = close + 2;
        }
    } else {
        char *colon = strchr(host, ':');
        if (colon != NULL) {
            *colon = '\0';
            port_text = colon + 1;
        }
    }
    long port = 80;
    if (port_text != NULL) {
        char *rest;
        port = strtol(port_text, &rest, 10);
        if (*port_text == '\0' || *rest != '\0' || port < 1 || port > 65535) {
            fprintf(stderr, "pantera-health: %s: unreadable port\n", url);
            return UNHEALTHY;
        }
    }
    if (strcmp(host, "localhost") == 0) {
        host = "127.0.0.1";
    }
    struct sockaddr_storage address = {0};
    socklen_t address_len;
    struct sockaddr_in *ipv4 = (struct sockaddr_in *) &address;
    struct sockaddr_in6 *ipv6 = (struct sockaddr_in6 *) &address;
    if (inet_pton(AF_INET, host, &ipv4->sin_addr) == 1) {
        ipv4->sin_family = AF_INET;
        ipv4->sin_port = htons((unsigned short) port);
        address_len = sizeof(*ipv4);
    } else if (inet_pton(AF_INET6, host, &ipv6->sin6_addr) == 1) {
        ipv6->sin6_family = AF_INET6;
        ipv6->sin6_port = htons((unsigned short) port);
        address_len = sizeof(*ipv6);
    } else {
        fprintf(stderr, "pantera-health: %s: give a numeric address or localhost\n", url);
        return UNHEALTHY;
    }
    signal(SIGALRM, health_timeout);
    alarm(HEALTH_TIMEOUT_SECONDS);
    int sock = socket(address.ss_family, SOCK_STREAM, 0);
    if (sock < 0 || connect(sock, (struct sockaddr *) &address, address_len) != 0) {
        fprintf(stderr, "pantera-health: %s: %s\n", url, strerror(errno));
        return UNHEALTHY;
    }
    char request[2048];
    int request_len = snprintf(
        request, sizeof(request),
        "GET %s HTTP/1.0\r\nHost: %.*s\r\nUser-Agent: pantera-health\r\nConnection: close\r\n\r\n",
        path == NULL ? "/" : path, (int) authority_len, authority
    );
    if (request_len < 0 || (size_t) request_len >= sizeof(request)) {
        fprintf(stderr, "pantera-health: %s: URL too long\n", url);
        return UNHEALTHY;
    }
    for (int sent = 0; sent < request_len;) {
        ssize_t count = write(sock, request + sent, (size_t) (request_len - sent));
        if (count <= 0) {
            fprintf(stderr, "pantera-health: %s: %s\n", url, strerror(errno));
            return UNHEALTHY;
        }
        sent += (int) count;
    }
    char answer[256];
    size_t got = 0;
    while (got < sizeof(answer) - 1 && memchr(answer, '\n', got) == NULL) {
        ssize_t count = read(sock, answer + got, sizeof(answer) - 1 - got);
        if (count <= 0) {
            break;
        }
        got += (size_t) count;
    }
    answer[got] = '\0';
    close(sock);
    answer[strcspn(answer, "\r\n")] = '\0';
    int status = 0;
    if (strncmp(answer, "HTTP/", 5) == 0) {
        const char *space = strchr(answer, ' ');
        if (space != NULL) {
            status = atoi(space + 1);
        }
    }
    if (status >= 200 && status < 300) {
        return 0;
    }
    fprintf(stderr, "pantera-health: %s: %s\n", url, got == 0 ? "no answer" : answer);
    return UNHEALTHY;
}

int main(int argc, char **argv) {
    const char *name = strrchr(argv[0], '/');
    name = name == NULL ? argv[0] : name + 1;
    if (strcmp(name, "pantera-health") == 0) {
        return health(argc, argv);
    }
    return start(argc, argv);
}
