/* SPDX-License-Identifier: Apache-2.0 */
#ifndef IPCD_PROTO_H
#define IPCD_PROTO_H

#include <stdint.h>
#include <sys/iomsg.h>
#include <sys/neutrino.h>

#define IPCD_AUDIO_NAME  "ipcd-audio"
#define IPCD_CONFIG_NAME "ipcd-config"

#define IPCD_RATE       48000
#define IPCD_RATE_HIRES 192000

/* Message types start above the system range (_IO_BASE.._IO_MAX). */
enum {
    IPCD_PLAY = _IO_MAX + 1,  /* demo-client -> audio-srv */
    IPCD_PLAY_HIRES,          /* demo-client -> audio-srv */
    IPCD_GET_CONFIG,          /* audio-srv -> config-srv */
    IPCD_GET_CONFIG_HIRES,    /* audio-srv -> config-srv */
    IPCD_QUERY_CAPS,          /* config-srv -> audio-srv, buggy mode only */
};

struct ipcd_msg {
    uint16_t type;
    uint16_t subtype;
};

struct ipcd_reply {
    int32_t rate;
};

union ipcd_recv {
    struct ipcd_msg msg;
    uint16_t type;
    struct _pulse pulse;
};

#endif
