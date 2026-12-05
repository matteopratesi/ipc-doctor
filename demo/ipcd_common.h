/* SPDX-License-Identifier: Apache-2.0 */
/* Helpers shared by the demo programs. Define PROG before including. */
#ifndef IPCD_COMMON_H
#define IPCD_COMMON_H

#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/dispatch.h>
#include <sys/neutrino.h>
#include <sys/types.h>

#include "ipcd_proto.h"

__attribute__((format(printf, 1, 2)))
static inline void ipcd_log(const char *fmt, ...)
{
    va_list ap;

    flockfile(stderr);
    fprintf(stderr, "%s: ", PROG);
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    funlockfile(stderr);
}

__attribute__((noreturn))
static inline void ipcd_die(const char *what, int err)
{
    ipcd_log("%s: %s", what, strerror(err));
    exit(1);
}

static inline bool ipcd_parse_long(const char *s, long min, long max, long *out)
{
    char *end;
    long v;

    errno = 0;
    v = strtol(s, &end, 10);
    if (errno != 0 || end == s || *end != '\0' || v < min || v > max)
        return false;
    *out = v;
    return true;
}

static inline void ipcd_set_thread_name(const char *name)
{
    int err = pthread_setname_np(pthread_self(), name);

    if (err != 0)
        ipcd_die("pthread_setname_np", err);
}

static inline void ipcd_lock(pthread_mutex_t *m)
{
    int err = pthread_mutex_lock(m);

    if (err != 0)
        ipcd_die("pthread_mutex_lock", err);
}

static inline void ipcd_unlock(pthread_mutex_t *m)
{
    int err = pthread_mutex_unlock(m);

    if (err != 0)
        ipcd_die("pthread_mutex_unlock", err);
}

static inline void ipcd_reply(rcvid_t rcvid, int err, const struct ipcd_reply *rep)
{
    int rc = err != 0 ? MsgError(rcvid, err) : MsgReply(rcvid, EOK, rep, sizeof *rep);

    if (rc == -1)
        ipcd_log("reply: %s", strerror(errno));
}

/*
 * Every message is read as type and subtype, system range included.
 * A shorter one gets EBADMSG. Returns false in that case.
 */
static inline bool ipcd_check_len(rcvid_t rcvid, const struct _msg_info *info)
{
    if (info->msglen >= (ssize_t)sizeof(struct ipcd_msg))
        return true;
    if (MsgError(rcvid, EBADMSG) == -1)
        ipcd_log("MsgError: %s", strerror(errno));
    return false;
}

/*
 * Messages in the system range: EOK for _IO_CONNECT, ENOSYS for the rest.
 * The first message of each type is logged.
 */
static inline void ipcd_serve_system_msg(rcvid_t rcvid, const union ipcd_recv *msg,
                                         pid_t from)
{
    static atomic_bool seen[_IO_MAX + 1];
    int rc;

    if (msg->type <= _IO_MAX && !atomic_exchange(&seen[msg->type], true))
        ipcd_log("first system message 0x%x subtype 0x%x from pid %d",
                 msg->type, msg->msg.subtype, (int)from);
    if (msg->type == _IO_CONNECT)
        rc = MsgReply(rcvid, EOK, NULL, 0);
    else
        rc = MsgError(rcvid, ENOSYS);
    if (rc == -1)
        ipcd_log("reply to pid %d: %s", (int)from, strerror(errno));
}

#endif
