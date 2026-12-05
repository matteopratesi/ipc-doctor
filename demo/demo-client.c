/* SPDX-License-Identifier: Apache-2.0 */
/*
 * demo-client: sends play requests to audio-srv.
 *
 * usage: demo-client play|play-hires|loop
 *
 * loop sends play once per second until an error.
 */
#define PROG "demo-client"

#include <unistd.h>

#include "ipcd_common.h"

__attribute__((noreturn))
static void usage(void)
{
    fprintf(stderr, "usage: " PROG " play|play-hires|loop\n");
    exit(2);
}

/* Returns the rate, or -1 after logging the error. */
static int play(int coid, bool hires)
{
    struct ipcd_msg msg = { .type = hires ? IPCD_PLAY_HIRES : IPCD_PLAY };
    struct ipcd_reply rep = { 0 };

    if (MsgSend(coid, &msg, sizeof msg, &rep, sizeof rep) == -1) {
        ipcd_log("%s: %s", hires ? "play-hires" : "play", strerror(errno));
        return -1;
    }
    return rep.rate;
}

int main(int argc, char **argv)
{
    bool hires = false, loop = false;
    int coid, rate;

    if (argc != 2)
        usage();
    if (strcmp(argv[1], "play-hires") == 0)
        hires = true;
    else if (strcmp(argv[1], "loop") == 0)
        loop = true;
    else if (strcmp(argv[1], "play") != 0)
        usage();

    ipcd_set_thread_name("main");
    coid = name_open(IPCD_AUDIO_NAME, 0);
    if (coid == -1)
        ipcd_die("name_open " IPCD_AUDIO_NAME, errno);

    if (loop) {
        while (play(coid, false) != -1)
            sleep(1);
        return 1;
    }
    rate = play(coid, hires);
    if (rate == -1)
        return 1;
    printf("%s ok: %d Hz\n", argv[1], rate);
    return 0;
}
