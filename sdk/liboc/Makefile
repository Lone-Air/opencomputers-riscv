CC          ?= gcc
AR          ?= ar
PYTHON      ?= python3
PREFIX      ?= /usr/local
BINDIR      ?= $(PREFIX)/bin
LIBDIR      ?= $(PREFIX)/lib
INCLUDEDIR  ?= $(PREFIX)/include
PKGCONFIGDIR ?= $(LIBDIR)/pkgconfig
DESTDIR     ?=

VERSION     := 0.15.1
SOVERSION   := 1

CFLAGS      ?= -O2 -Wall -Wextra -std=c11
PICFLAGS    := -fPIC
CPPFLAGS    += -Iinclude
LDFLAGS     ?=
LDLIBS_GFX  ?= -lm

STATIC_LIB    = liboc.a
SHARED_SONAME = liboc.so.$(SOVERSION)
SHARED_LIB    = liboc.so
LIB_OBJS      = src/oc.o src/oc_gfx.o

EXAMPLES = \
	examples/oc_ls \
	examples/oc_invoke \
	examples/oc_redstone \
	examples/oc_events \
	examples/oc_gfx_demo

.PHONY: all static shared examples examples-shared install uninstall clean

all: $(STATIC_LIB) $(SHARED_SONAME) $(SHARED_LIB) $(EXAMPLES)

static: $(STATIC_LIB)

shared: $(SHARED_SONAME) $(SHARED_LIB)

$(STATIC_LIB): $(LIB_OBJS)
	$(AR) rcs $@ $^

$(SHARED_SONAME): $(LIB_OBJS)
	$(CC) -shared -Wl,-soname,$(SHARED_SONAME) -o $@ $(LIB_OBJS) $(LDFLAGS)

$(SHARED_LIB): $(SHARED_SONAME)
	ln -sf $(SHARED_SONAME) $@

src/oc.o: src/oc.c include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) $(PICFLAGS) -c -o $@ $<

src/oc_gfx.o: src/oc_gfx.c include/oc_gfx.h include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) $(PICFLAGS) -c -o $@ $<

examples: $(EXAMPLES)

examples/oc_ls: examples/oc_ls.c $(STATIC_LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(STATIC_LIB) $(LDFLAGS)

examples/oc_invoke: examples/oc_invoke.c $(STATIC_LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(STATIC_LIB) $(LDFLAGS)

examples/oc_redstone: examples/oc_redstone.c $(STATIC_LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(STATIC_LIB) $(LDFLAGS)

examples/oc_events: examples/oc_events.c $(STATIC_LIB) include/oc.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(STATIC_LIB) $(LDFLAGS)

examples/oc_gfx_demo: examples/oc_gfx_demo.c $(STATIC_LIB) include/oc_gfx.h
	$(CC) $(CPPFLAGS) $(CFLAGS) -o $@ $< $(STATIC_LIB) $(LDFLAGS) $(LDLIBS_GFX)

examples-shared: $(SHARED_SONAME) $(SHARED_LIB)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o examples/oc_ls examples/oc_ls.c -L. -loc -Wl,-rpath,'$$ORIGIN/..' $(LDFLAGS)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o examples/oc_invoke examples/oc_invoke.c -L. -loc -Wl,-rpath,'$$ORIGIN/..' $(LDFLAGS)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o examples/oc_redstone examples/oc_redstone.c -L. -loc -Wl,-rpath,'$$ORIGIN/..' $(LDFLAGS)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o examples/oc_events examples/oc_events.c -L. -loc -Wl,-rpath,'$$ORIGIN/..' $(LDFLAGS)
	$(CC) $(CPPFLAGS) $(CFLAGS) -o examples/oc_gfx_demo examples/oc_gfx_demo.c -L. -loc -Wl,-rpath,'$$ORIGIN/..' $(LDFLAGS) $(LDLIBS_GFX)

liboc.pc: liboc.pc.in
	sed -e 's|@PREFIX@|$(PREFIX)|g' \
	    -e 's|@LIBDIR@|$(LIBDIR)|g' \
	    -e 's|@INCLUDEDIR@|$(INCLUDEDIR)|g' \
	    -e 's|@VERSION@|$(VERSION)|g' $< > $@

install: $(SHARED_SONAME) $(SHARED_LIB) $(STATIC_LIB) liboc.pc
	mkdir -p "$(DESTDIR)$(LIBDIR)" "$(DESTDIR)$(INCLUDEDIR)" "$(DESTDIR)$(PKGCONFIGDIR)"
	cp -f $(SHARED_SONAME) "$(DESTDIR)$(LIBDIR)/$(SHARED_SONAME)"
	chmod 755 "$(DESTDIR)$(LIBDIR)/$(SHARED_SONAME)"
	ln -sf $(SHARED_SONAME) "$(DESTDIR)$(LIBDIR)/$(SHARED_LIB)"
	cp -f $(STATIC_LIB) "$(DESTDIR)$(LIBDIR)/$(STATIC_LIB)"
	chmod 644 "$(DESTDIR)$(LIBDIR)/$(STATIC_LIB)"
	cp -f include/oc.h include/oc_gfx.h "$(DESTDIR)$(INCLUDEDIR)/"
	chmod 644 "$(DESTDIR)$(INCLUDEDIR)/oc.h" "$(DESTDIR)$(INCLUDEDIR)/oc_gfx.h"
	cp -f liboc.pc "$(DESTDIR)$(PKGCONFIGDIR)/liboc.pc"
	chmod 644 "$(DESTDIR)$(PKGCONFIGDIR)/liboc.pc"
	@if command -v "$(PYTHON)" >/dev/null 2>&1 && [ -d python/oc ]; then \
		SITE_DIR=$$("$(PYTHON)" -c 'import sysconfig; print(sysconfig.get_paths()["purelib"])' 2>/dev/null); \
		if [ -n "$$SITE_DIR" ]; then \
			mkdir -p "$(DESTDIR)$$SITE_DIR/oc"; \
			cp -f python/oc/*.py "$(DESTDIR)$$SITE_DIR/oc/"; \
			chmod 644 "$(DESTDIR)$$SITE_DIR/oc/"*.py; \
			cp -f python/oc_gfx.py "$(DESTDIR)$$SITE_DIR/oc_gfx.py"; \
			chmod 644 "$(DESTDIR)$$SITE_DIR/oc_gfx.py"; \
			echo "Installed Python oc & oc_gfx -> $(DESTDIR)$$SITE_DIR"; \
		fi; \
	fi
	@if [ -f python/py_burn.py ]; then \
		mkdir -p "$(DESTDIR)$(BINDIR)"; \
		cp -f python/py_burn.py "$(DESTDIR)$(BINDIR)/oc-burn"; \
		chmod 755 "$(DESTDIR)$(BINDIR)/oc-burn"; \
		cp -f python/py_burn.py "$(DESTDIR)$(BINDIR)/py_burn.py"; \
		chmod 755 "$(DESTDIR)$(BINDIR)/py_burn.py"; \
		echo "Installed oc-burn & py_burn.py -> $(DESTDIR)$(BINDIR)"; \
	fi
	@if [ -z "$(DESTDIR)" ]; then \
		for f in /etc/ld-musl-*.path; do \
			if [ -f "$$f" ] && ! grep -qxF "$(LIBDIR)" "$$f" 2>/dev/null; then \
				echo "$(LIBDIR)" >> "$$f" 2>/dev/null || true; \
			fi; \
		done; \
		if command -v ldconfig >/dev/null 2>&1; then \
			ldconfig 2>/dev/null || true; \
		fi; \
	fi

uninstall:
	rm -f "$(DESTDIR)$(LIBDIR)/$(SHARED_SONAME)" \
	      "$(DESTDIR)$(LIBDIR)/$(SHARED_LIB)" \
	      "$(DESTDIR)$(LIBDIR)/$(STATIC_LIB)" \
	      "$(DESTDIR)$(INCLUDEDIR)/oc.h" \
	      "$(DESTDIR)$(INCLUDEDIR)/oc_gfx.h" \
	      "$(DESTDIR)$(PKGCONFIGDIR)/liboc.pc" \
	      "$(DESTDIR)$(BINDIR)/oc-burn" \
	      "$(DESTDIR)$(BINDIR)/py_burn.py"
	@if command -v "$(PYTHON)" >/dev/null 2>&1; then \
		SITE_DIR=$$("$(PYTHON)" -c 'import sysconfig; print(sysconfig.get_paths()["purelib"])' 2>/dev/null); \
		if [ -n "$$SITE_DIR" ]; then \
			rm -rf "$(DESTDIR)$$SITE_DIR/oc" "$(DESTDIR)$$SITE_DIR/oc_gfx.py"; \
		fi; \
	fi
	@if [ -z "$(DESTDIR)" ] && command -v ldconfig >/dev/null 2>&1; then \
		ldconfig 2>/dev/null || true; \
	fi

clean:
	rm -f $(STATIC_LIB) $(SHARED_SONAME) $(SHARED_LIB) $(LIB_OBJS) $(EXAMPLES) liboc.pc
