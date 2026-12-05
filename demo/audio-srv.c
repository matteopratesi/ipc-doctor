/* SPDX-License-Identifier: Apache-2.0 */
/*
 * audio-srv: serves demo-client and asks config-srv for the rate.
 *
 * usage: audio-srv [--threads N] [--lock-across-send]
 *
 * --threads N           receive threads, 1 to 8 (default 1)
 * --lock-across-send    hold dev_lock while waiting for config-srv
 */
#define PROG "audio-srv"

#include <stdint.h>
#include <unistd.h>

#include "ipcd_common.h"

#define MAX_THREADS 8

static int chid;
static bool lock_across_send;

static pthread_mutex_t dev_lock = PTHREAD_MUTEX_INITIALIZER;
static int dev_rate = IPCD_RATE;
static const int dev_max_rate = IPCD_RATE_HIRES;

__attribute__((noreturn))
static void usage(void)
{
    fprintf(stderr, "usage: " PROG " [--threads N] [--lock-across-send]\n");
    exit(2);
}

/* Called with dev_lock held. */
static void set_rate(int rate)
{
    if (rate != dev_rate) {
        dev_rate = rate;
        ipcd_log("rate %d", rate);
    }
}

/* Returns 0 or an errno value. */
static int ask_config(bool hires, int *rate)
{
    struct ipcd_msg req = { .type = hires ? IPCD_GET_CONFIG_HIRES : IPCD_GET_CONFIG };
    struct ipcd_reply rep = { 0 };
    int coid, err = 0;

    coid = name_open(IPCD_CONFIG_NAME, 0);
    if (coid == -1)
        return errno;
    if (lock_across_send) {
        /*
         * Intentional bug: dev_lock is held while config-srv works. With
         * config-srv --mode buggy, the IPCD_QUERY_CAPS callback lands on
         * another thread of ours and waits for dev_lock: mutex and message
         * deadlock.
         */
        ipcd_lock(&dev_lock);
        if (MsgSend(coid, &req, sizeof req, &rep, sizeof rep) == -1)
            err = errno;
        else
            set_rate(rep.rate);
        ipcd_unlock(&dev_lock);
    } else if (MsgSend(coid, &req, sizeof req, &rep, sizeof rep) == -1) {
        err = errno;
    } else {
        ipcd_lock(&dev_lock);
        set_rate(rep.rate);
        ipcd_unlock(&dev_lock);
    }
    if (name_close(coid) == -1)
        ipcd_log("name_close: %s", strerror(errno));
    if (err == 0)
        *rate = rep.rate;
    return err;
}

static void handle_play(rcvid_t rcvid, bool hires)
{
    struct ipcd_reply rep = { 0 };
    int err = ask_config(hires, &rep.rate);

    ipcd_reply(rcvid, err, &rep);
}

static void handle_query_caps(rcvid_t rcvid)
{
    struct ipcd_reply rep;

    ipcd_lock(&dev_lock);
    rep.rate = dev_max_rate;
    ipcd_unlock(&dev_lock);
    ipcd_reply(rcvid, 0, &rep);
}

static void handle_pulse(const struct _pulse *p)
{
    switch (p->code) {
    case _PULSE_CODE_DISCONNECT:
        if (ConnectDetach(p->scoid) == -1)
            ipcd_log("ConnectDetach: %s", strerror(errno));
        break;
    default:
        /*
         * _PULSE_CODE_UNBLOCK: the thread that holds the request replies to
         * it. _PULSE_CODE_COIDDEATH: connections to config-srv last one
         * request.
         */
        break;
    }
}

static void *rx_loop(void *arg)
{
    char name[16];

    snprintf(name, sizeof name, "rx-%d", (int)(intptr_t)arg);
    ipcd_set_thread_name(name);

    for (;;) {
        union ipcd_recv msg = { 0 };
        struct _msg_info info;
        rcvid_t rcvid = MsgReceive(chid, &msg, sizeof msg, &info);

        if (rcvid == -1) {
            if (errno == EINTR)
                continue;
            ipcd_die("MsgReceive", errno);
        }
        if (rcvid == 0) {
            handle_pulse(&msg.pulse);
            continue;
        }
        if (!ipcd_check_len(rcvid, &info))
            continue;
        switch (msg.type) {
        case IPCD_PLAY:
            handle_play(rcvid, false);
            break;
        case IPCD_PLAY_HIRES:
            handle_play(rcvid, true);
            break;
        case IPCD_QUERY_CAPS:
            handle_query_caps(rcvid);
            break;
        default:
            if (msg.type <= _IO_MAX)
                ipcd_serve_system_msg(rcvid, &msg, info.pid);
            else if (MsgError(rcvid, ENOSYS) == -1)
                ipcd_log("MsgError: %s", strerror(errno));
            break;
        }
    }
    return NULL;
}

int main(int argc, char **argv)
{
    name_attach_t *attach;
    long threads = 1;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--threads") == 0 && i + 1 < argc) {
            if (!ipcd_parse_long(argv[++i], 1, MAX_THREADS, &threads))
                usage();
        } else if (strcmp(argv[i], "--lock-across-send") == 0) {
            lock_across_send = true;
        } else {
            usage();
        }
    }

    attach = name_attach(NULL, IPCD_AUDIO_NAME, 0);
    if (attach == NULL)
        ipcd_die("name_attach " IPCD_AUDIO_NAME, errno);
    chid = attach->chid;
    ipcd_log("ready: pid %d, chid %d, threads %ld%s", (int)getpid(), chid, threads,
             lock_across_send ? ", lock across send" : "");

    for (long i = 1; i < threads; i++) {
        pthread_t tid;
        int err = pthread_create(&tid, NULL, rx_loop, (void *)(intptr_t)i);

        if (err != 0)
            ipcd_die("pthread_create", err);
    }
    rx_loop((void *)(intptr_t)0);
    return 0;
}
