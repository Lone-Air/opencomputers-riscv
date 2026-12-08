CLANG ?= clang
PYTHON ?= python3
LINKER := ../../tools/rv64link.py
CFLAGS := --target=riscv64-unknown-elf -march=rv64imac_zicsr -mabi=lp64 -mcmodel=medany -Oz -mno-relax -ffreestanding -nostdlib -fno-builtin -Wall -Wextra

DISCS_DIR := ../../src/main/resources/assets/ocriscv/discs
ALPINE_OUT   := $(DISCS_DIR)/alpine_rv/boot/kernel.bin
TINYCORE_OUT := $(DISCS_DIR)/tinycore_rv/boot/kernel.bin
DEBIAN_OUT   := $(DISCS_DIR)/debian_rv/boot/kernel.bin

DEPS := minilinux.c distros.h ../common/oc_sdk.h $(LINKER)

.PHONY: all clean

all: $(ALPINE_OUT) $(TINYCORE_OUT) $(DEBIAN_OUT)

$(ALPINE_OUT): $(DEPS)
	mkdir -p $(dir $@)
	$(CLANG) $(CFLAGS) -DDISTRO_ALPINE -c minilinux.c -o /tmp/oc_alpine_rv.o
	$(PYTHON) $(LINKER) /tmp/oc_alpine_rv.o --base 0x80004000 --entry _start --bin $@
	rm -f /tmp/oc_alpine_rv.o

$(TINYCORE_OUT): $(DEPS)
	mkdir -p $(dir $@)
	$(CLANG) $(CFLAGS) -DDISTRO_TINYCORE -c minilinux.c -o /tmp/oc_tinycore_rv.o
	$(PYTHON) $(LINKER) /tmp/oc_tinycore_rv.o --base 0x80004000 --entry _start --bin $@
	rm -f /tmp/oc_tinycore_rv.o

$(DEBIAN_OUT): $(DEPS)
	mkdir -p $(dir $@)
	$(CLANG) $(CFLAGS) -DDISTRO_DEBIAN -c minilinux.c -o /tmp/oc_debian_rv.o
	$(PYTHON) $(LINKER) /tmp/oc_debian_rv.o --base 0x80004000 --entry _start --bin $@
	rm -f /tmp/oc_debian_rv.o

clean:
	rm -f /tmp/oc_alpine_rv.o /tmp/oc_tinycore_rv.o /tmp/oc_debian_rv.o
