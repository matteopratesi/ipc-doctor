/* SPDX-License-Identifier: Apache-2.0 */
/*
 * config-srv: answers rate requests from audio-srv.
 *
 * usage: config-srv [--mode fixed|buggy] [--delay-ms N]
 *
 * --mode buggy needs audio-srv running: it connects to it at startup.
 */
#define PROG "config-srv"

#include <time.h>
#include <unistd.h>

#include "ipcd_common.h"

static bool buggy;
static long delay_ms;
static int audio_coid = -1;

__attribute__((noreturn))
static void usage(void)
{
    fprintf(stderr, "usage: " PROG " [--mode fixed|buggy] [--delay-ms N]\n");
    exit(2);
}

static void parse_args(int argc, char **argv)
{
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--mode") == 0 && i + 1 < argc) {
            const char *mode = argv[++i];

            if (strcmp(mode, "buggy") == 0)
                buggy = true;
            else if (strcmp(mode, "fixed") == 0)
                buggy = false;
            else
                usage();
        } else if (strcmp(argv[i], "--delay-ms") == 0 && i + 1 < argc) {
            if (!ipcd_parse_long(argv[++i], 0, 3600000, &delay_ms))
                usage();
        } else {
            usage();
        }
    }
}

static void wait_delay(void)
{
    struct timespec ts = {
        .tv_sec = delay_ms / 1000,
        .tv_nsec = (delay_ms % 1000) * 1000000L,
    };

    while (nanosleep(&ts, &ts) == -1 && errno == EINTR)
        ;
}

/* Returns 0 or an errno value. */
static int hires_rate(int *rate)
{
    struct ipcd_msg query = { .type = IPCD_QUERY_CAPS };
    struct ipcd_reply caps = { 0 };

    if (!buggy) {
        *rate = IPCD_RATE_HIRES;
        return 0;
    }
    if (audio_coid == -1)
        return ENOTCONN;
    /*
     * Intentional bug: audio-srv is waiting for our reply and we send to
     * audio-srv. If no other audio-srv thread is receiving, this call never
     * returns: audio-srv REPLY-blocked on us, we SEND-blocked on audio-srv.
     */
    if (MsgSend(audio_coid, &query, sizeof query, &caps, sizeof caps) == -1)
        return errno;
    *rate = caps.rate < IPCD_RATE_HIRES ? caps.rate : IPCD_RATE_HIRES;
    return 0;
}

static void handle_get_config(rcvid_t rcvid, bool hires)
{
    struct ipcd_reply rep = { .rate = IPCD_RATE };
    int err = 0;

    if (delay_ms > 0)
        wait_delay();
    if (hires)
        err = hires_rate(&rep.rate);
    ipcd_reply(rcvid, err, &rep);
}

static void handle_pulse(const struct _pulse *p)
{
    switch (p->code) {
    case _PULSE_CODE_DISCONNECT:
        if (ConnectDetach(p->scoid) == -1)
            ipcd_log("ConnectDetach: %s", strerror(errno));
        break;
    case _PULSE_CODE_COIDDEATH:
        if (audio_coid != -1 && p->value.sival_int == audio_coid) {
            ipcd_log("audio-srv is gone");
            if (name_close(audio_coid) == -1)
                ipcd_log("name_close: %s", strerror(errno));
            audio_coid = -1;
        }
        break;
    default:
        /* _PULSE_CODE_UNBLOCK: every request is answered before the next receive. */
        break;
    }
}

int main(int argc, char **argv)
{
    name_attach_t *attach;

    parse_args(argc, argv);
    ipcd_set_thread_name("rx-0");
    if (buggy) {
        audio_coid = name_open(IPCD_AUDIO_NAME, 0);
        if (audio_coid == -1)
            ipcd_die("name_open " IPCD_AUDIO_NAME, errno);
    }
    attach = name_attach(NULL, IPCD_CONFIG_NAME, 0);
    if (attach == NULL)
        ipcd_die("name_attach " IPCD_CONFIG_NAME, errno);
    ipcd_log("ready: pid %d, chid %d, mode %s", (int)getpid(), attach->chid,
             buggy ? "buggy" : "fixed");

    for (;;) {
        union ipcd_recv msg = { 0 };
        struct _msg_info info;
        rcvid_t rcvid = MsgReceive(attach->chid, &msg, sizeof msg, &info);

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
        case IPCD_GET_CONFIG:
            handle_get_config(rcvid, false);
            break;
        case IPCD_GET_CONFIG_HIRES:
            handle_get_config(rcvid, true);
            break;
        default:
            if (msg.type <= _IO_MAX)
                ipcd_serve_system_msg(rcvid, &msg, info.pid);
            else if (MsgError(rcvid, ENOSYS) == -1)
                ipcd_log("MsgError: %s", strerror(errno));
            break;
        }
    }
}
