CC      ?= gcc
AR      ?= ar
CFLAGS  ?= -O2 -Wall -Wextra -std=c11
CPPFLAGS += -Iinclude
LDFLAGS ?=
LDLIBS_GFX ?= -lm

LIB      = liboc.a
LIB_OBJS = src/oc.o src/oc_gfx.o

EXAMPLES = \
	examples/oc_ls \
	examples/oc_invoke \
	examples/oc_redstone \
	examples/oc_events \
	examples/oc_gfx_demo

.PHONY: all clean

all: $(LIB) $(EXAMPLES)

$(LIB): $(LIB_OBJS)
	$(AR) rcs $@ $^

src/oc.o: src/oc.c include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -c -o $@ $<

src/oc_gfx.o: src/oc_gfx.c include/oc_gfx.h include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -c -o $@ $<

examples/oc_ls: examples/oc_ls.c $(LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(LIB) $(LDFLAGS)

examples/oc_invoke: examples/oc_invoke.c $(LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(LIB) $(LDFLAGS)

examples/oc_redstone: examples/oc_redstone.c $(LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(LIB) $(LDFLAGS)

examples/oc_events: examples/oc_events.c $(LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(LIB) $(LDFLAGS)

examples/oc_gfx_demo: examples/oc_gfx_demo.c $(LIB) include/oc_gfx.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(LIB) $(LDFLAGS) $(LDLIBS_GFX)

clean:
	rm -f $(LIB) $(LIB_OBJS) $(EXAMPLES)
