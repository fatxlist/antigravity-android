#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <jni.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <limits.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

#ifndef SYS_pidfd_open
#define SYS_pidfd_open 434
#endif
#ifndef SYS_process_madvise
#define SYS_process_madvise 440
#endif
#ifndef MADV_COLD
#define MADV_COLD 20
#endif
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif

#define AGY_MAX_CPUS 32
#define AGY_MAX_TASKS 256
#define AGY_BATCH_IOV_MAX 64
#define AGY_DEFAULT_MIN_BYTES (64u * 1024u)

static int check_same_uid(int pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", pid);
    FILE *fp = fopen(path, "r");
    if (!fp) {
        return errno ? errno : ENOENT;
    }
    uid_t my_uid = getuid();
    char line[256];
    int ok = 0;
    while (fgets(line, sizeof(line), fp) != NULL) {
        if (strncmp(line, "Uid:", 4) == 0) {
            const char *p = line + 4;
            while (*p == ' ' || *p == '\t') p++;
            if (isdigit((unsigned char)*p)) {
                char *endp = NULL;
                unsigned long proc_uid = strtoul(p, &endp, 10);
                if (endp != p && proc_uid == (unsigned long)my_uid) {
                    ok = 1;
                }
            }
            break;
        }
    }
    fclose(fp);
    return ok ? 0 : EACCES;
}

static int is_all_digits(const char *s) {
    if (!s || !*s) return 0;
    for (const char *p = s; *p; p++) {
        if (!isdigit((unsigned char)*p)) return 0;
    }
    return 1;
}

JNIEXPORT jint JNICALL
Java_com_agy_core_NativeProcessBridge_nativeCpuTune(
        JNIEnv *env, jclass cls, jint pid, jstring jprofile, jint nice) {
    (void)cls;
    if (pid <= 1 || !jprofile) {
        return EINVAL;
    }
    const char *profile = (*env)->GetStringUTFChars(env, jprofile, NULL);
    if (!profile) {
        return ENOMEM;
    }
    int mode = -1;
    if (strcmp(profile, "efficiency") == 0) {
        mode = 0;
    } else if (strcmp(profile, "performance") == 0) {
        mode = 1;
    } else if (strcmp(profile, "all") == 0) {
        mode = 2;
    }
    (*env)->ReleaseStringUTFChars(env, jprofile, profile);
    if (mode < 0) {
        return EINVAL;
    }

    int clamped_nice = (int)nice;
    if (clamped_nice < -20) clamped_nice = -20;
    if (clamped_nice > 19) clamped_nice = 19;

    int uid_err = check_same_uid((int)pid);
    if (uid_err != 0) {
        return uid_err;
    }

    unsigned long freqs[AGY_MAX_CPUS];
    memset(freqs, 0, sizeof(freqs));
    unsigned long min_freq = ULONG_MAX;
    unsigned long max_freq = 0;

    for (int cpu = 0; cpu < AGY_MAX_CPUS; cpu++) {
        char path[96];
        snprintf(path, sizeof(path),
                 "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
        FILE *fp = fopen(path, "r");
        if (!fp) continue;
        unsigned long f = 0;
        if (fscanf(fp, "%lu", &f) == 1 && f > 0) {
            freqs[cpu] = f;
            if (f < min_freq) min_freq = f;
            if (f > max_freq) max_freq = f;
        }
        fclose(fp);
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    int have_set = 0;
    if (mode == 2) {
        for (int cpu = 0; cpu < AGY_MAX_CPUS; cpu++) {
            if (freqs[cpu] > 0 && cpu < CPU_SETSIZE) {
                CPU_SET((unsigned)cpu, &set);
                have_set = 1;
            }
        }
    } else if (min_freq < ULONG_MAX && min_freq < max_freq) {
        for (int cpu = 0; cpu < AGY_MAX_CPUS; cpu++) {
            if (freqs[cpu] == 0 || cpu >= CPU_SETSIZE) continue;
            if ((mode == 0 && freqs[cpu] == min_freq) ||
                (mode == 1 && freqs[cpu] > min_freq)) {
                CPU_SET((unsigned)cpu, &set);
                have_set = 1;
            }
        }
    }

    char task_dir[64];
    snprintf(task_dir, sizeof(task_dir), "/proc/%d/task", (int)pid);
    DIR *dir = opendir(task_dir);
    if (dir) {
        struct dirent *ent;
        int count = 0;
        while ((ent = readdir(dir)) != NULL && count < AGY_MAX_TASKS) {
            if (!is_all_digits(ent->d_name)) continue;
            long tid = strtol(ent->d_name, NULL, 10);
            if (tid <= 0) continue;
            if (have_set) {
                (void)sched_setaffinity((pid_t)tid, sizeof(set), &set);
            }
            (void)setpriority(PRIO_PROCESS, (id_t)tid, clamped_nice);
            count++;
        }
        closedir(dir);
    }
    return 0;
}

static void advise_batch(int pidfd, const struct iovec *iovs, size_t count, int advice) {
    if (count == 0) return;
    long ret = syscall((long)SYS_process_madvise, (long)pidfd, iovs, (long)count, (long)advice, 0L);
    if (ret >= 0) return;
    for (size_t i = 0; i < count; i++) {
        (void)syscall((long)SYS_process_madvise, (long)pidfd, &iovs[i], 1L, (long)advice, 0L);
    }
}

JNIEXPORT jint JNICALL
Java_com_agy_core_NativeProcessBridge_nativeMemReclaim(
        JNIEnv *env, jclass cls, jint pid, jstring jmode, jboolean anon_only, jint min_kb) {
    (void)cls;
    if (pid <= 1 || !jmode) {
        return EINVAL;
    }
    const char *mode_str = (*env)->GetStringUTFChars(env, jmode, NULL);
    if (!mode_str) {
        return ENOMEM;
    }
    int mode = -1;
    if (strcmp(mode_str, "cold") == 0) {
        mode = 0;
    } else if (strcmp(mode_str, "pageout") == 0) {
        mode = 1;
    } else if (strcmp(mode_str, "both") == 0) {
        mode = 2;
    }
    (*env)->ReleaseStringUTFChars(env, jmode, mode_str);
    if (mode < 0) {
        return EINVAL;
    }

    int uid_err = check_same_uid((int)pid);
    if (uid_err != 0) {
        return uid_err;
    }

    size_t min_bytes = (min_kb > 0) ? ((size_t)min_kb * 1024u) : AGY_DEFAULT_MIN_BYTES;

    char maps_path[64];
    snprintf(maps_path, sizeof(maps_path), "/proc/%d/maps", (int)pid);
    FILE *fp = fopen(maps_path, "r");
    if (!fp) {
        return errno ? errno : ENOENT;
    }

    struct iovec *iovs = NULL;
    size_t iov_cnt = 0;
    size_t iov_cap = 0;

    char line[1024];
    while (fgets(line, sizeof(line), fp) != NULL) {
        char addr[128], perms[16], off[32], dev[32], inode[32], pathname[512];
        pathname[0] = '\0';
        int n = sscanf(line, "%127s %15s %31s %31s %31s %511s",
                       addr, perms, off, dev, inode, pathname);
        if (n < 5) continue;

        size_t plen = strlen(perms);
        if (plen < 4 || perms[0] != 'r' || perms[1] != 'w' ||
            strchr(perms, 'x') != NULL || perms[plen - 1] != 'p') {
            continue;
        }
        if (strcmp(pathname, "[vdso]") == 0 ||
            strcmp(pathname, "[vvar]") == 0 ||
            strcmp(pathname, "[vsyscall]") == 0 ||
            strcmp(pathname, "[stack]") == 0 ||
            strcmp(pathname, "[uprobes]") == 0) {
            continue;
        }
        int is_anon = (pathname[0] == '\0' ||
                       strcmp(pathname, "[anon]") == 0 ||
                       strncmp(pathname, "[anon:", 6) == 0 ||
                       strcmp(pathname, "[heap]") == 0);
        if (anon_only && !is_anon) {
            continue;
        }

        char *dash = strchr(addr, '-');
        if (!dash) continue;
        *dash = '\0';
        char *e1 = NULL, *e2 = NULL;
        unsigned long long start = strtoull(addr, &e1, 16);
        unsigned long long end = strtoull(dash + 1, &e2, 16);
        if (!e1 || *e1 != '\0' || !e2 || *e2 != '\0' || end <= start) {
            continue;
        }
        unsigned long long diff = end - start;
        if (diff < (unsigned long long)min_bytes) {
            continue;
        }

        if (iov_cnt == iov_cap) {
            size_t new_cap = (iov_cap == 0) ? 64u : (iov_cap * 2u);
            struct iovec *next = (struct iovec *)realloc(iovs, new_cap * sizeof(struct iovec));
            if (!next) {
                free(iovs);
                fclose(fp);
                return ENOMEM;
            }
            iovs = next;
            iov_cap = new_cap;
        }
        iovs[iov_cnt].iov_base = (void *)(uintptr_t)start;
        iovs[iov_cnt].iov_len = (size_t)diff;
        iov_cnt++;
    }
    fclose(fp);

    if (iov_cnt == 0) {
        free(iovs);
        return 0;
    }

    int pidfd = (int)syscall((long)SYS_pidfd_open, (long)pid, 0L);
    if (pidfd < 0) {
        int err = errno ? errno : ENOSYS;
        free(iovs);
        return err;
    }

    for (size_t off_idx = 0; off_idx < iov_cnt; off_idx += AGY_BATCH_IOV_MAX) {
        size_t chunk = iov_cnt - off_idx;
        if (chunk > AGY_BATCH_IOV_MAX) chunk = AGY_BATCH_IOV_MAX;
        if (mode == 0) {
            advise_batch(pidfd, &iovs[off_idx], chunk, MADV_COLD);
        } else if (mode == 1) {
            advise_batch(pidfd, &iovs[off_idx], chunk, MADV_PAGEOUT);
        } else {
            advise_batch(pidfd, &iovs[off_idx], chunk, MADV_COLD);
            advise_batch(pidfd, &iovs[off_idx], chunk, MADV_PAGEOUT);
        }
    }

    close(pidfd);
    free(iovs);
    return 0;
}
