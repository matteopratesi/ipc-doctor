# SPDX-License-Identifier: Apache-2.0
# Needs the QNX SDP 8.0 environment: run scripts/build-demo.sh.

CC = qcc
CFLAGS = -Vgcc_ntox86_64 -Wall -Wextra -g -O0
OUT = build/x86_64
PROGRAMS = audio-srv config-srv demo-client mutex-demo
HEADERS = ipcd_common.h ipcd_proto.h

all: $(addprefix $(OUT)/,$(PROGRAMS))

$(OUT)/%: %.c $(HEADERS) | $(OUT)
	$(CC) $(CFLAGS) -o $@ $<

$(OUT):
	mkdir -p $@

clean:
	rm -rf build

.PHONY: all clean
