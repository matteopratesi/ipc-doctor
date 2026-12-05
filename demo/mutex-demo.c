/* SPDX-License-Identifier: Apache-2.0 */
/*
 * mutex-demo: two threads lock two mutexes in opposite order and deadlock
 * (ABBA). main waits in pthread_join. One thread name is 30 characters long,
 * to show how pidin truncates it.
 *
 * usage: mutex-demo
 */
#define PROG "mutex-demo"

#include <unistd.h>

#include "ipcd_common.h"

struct worker {
    const char *name;
    pthread_mutex_t *first;
    pthread_mutex_t *second;
};

static pthread_mutex_t mutex_a = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t mutex_b = PTHREAD_MUTEX_INITIALIZER;
static pthread_barrier_t both_locked;

static void *run_worker(void *arg)
{
    const struct worker *w = arg;
    int rc;

    ipcd_set_thread_name(w->name);
    ipcd_lock(w->first);
    rc = pthread_barrier_wait(&both_locked);
    if (rc != 0 && rc != PTHREAD_BARRIER_SERIAL_THREAD)
        ipcd_die("pthread_barrier_wait", rc);
    /* Intentional deadlock: the other worker holds this mutex and waits for ours. */
    ipcd_lock(w->second);
    ipcd_unlock(w->second);
    ipcd_unlock(w->first);
    return NULL;
}

int main(int argc, char **argv)
{
    static struct worker workers[2] = {
        { "worker-ab", &mutex_a, &mutex_b },
        { "worker-ba-0123456789abcdefghij", &mutex_b, &mutex_a },
    };
    pthread_t tids[2];
    int err;

    (void)argv;
    if (argc != 1) {
        fprintf(stderr, "usage: " PROG "\n");
        return 2;
    }
    ipcd_set_thread_name("main");
    err = pthread_barrier_init(&both_locked, NULL, 2);
    if (err != 0)
        ipcd_die("pthread_barrier_init", err);
    for (int i = 0; i < 2; i++) {
        err = pthread_create(&tids[i], NULL, run_worker, &workers[i]);
        if (err != 0)
            ipcd_die("pthread_create", err);
    }
    ipcd_log("ready: pid %d", (int)getpid());
    for (int i = 0; i < 2; i++) {
        err = pthread_join(tids[i], NULL);
        if (err != 0)
            ipcd_die("pthread_join", err);
    }
    return 0;
}
