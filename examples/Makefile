CROSS ?= riscv64-unknown-elf-
CC := $(CROSS)gcc
OBJCOPY := $(CROSS)objcopy

CFLAGS := -march=rv64imac_zicsr -mabi=lp64 -mcmodel=medany -Os -ffreestanding -nostdlib -fno-builtin -Wall -Wextra
LDFLAGS := -T link.ld -nostdlib

all: hello_gpu.bin hello_gpu.elf

hello_gpu.elf: hello_gpu.c oc_abi.h link.ld
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ hello_gpu.c

hello_gpu.bin: hello_gpu.elf
	$(OBJCOPY) -O binary $< $@

clean:
	rm -f hello_gpu.elf hello_gpu.bin
